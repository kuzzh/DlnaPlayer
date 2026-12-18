using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using System.Net.Sockets;
using System.Net;
using System.Security;
using System.Text;
using log4net;
using System.Threading;
using System.IO;
using System.Threading.Tasks;
using DlnaLib.Event;
using DlnaLib.Model;
using DlnaLib.Utils;

namespace DlnaLib
{
    public sealed class DlnaManager : IDisposable
    {
        private static readonly ILog logger = LogManager.GetLogger(typeof(DlnaManager));
        private const int PLAY_STATE_QUERY_INTERVAL = 1000;

        private bool disposedValue;

        private Timer _playStateQueryTimer;

        private readonly object _discoverLock = new object();
        private CancellationTokenSource _discoverCts;

        // 单线程渲染器被并发请求同时占用时会排队超时，所有控制/状态请求都经这把锁串行化
        private readonly object _deviceRequestLock = new object();
        private const int DeviceRequestTimeoutMs = 5000;
        private const int QueryFailureRediscoverThreshold = 3;
        private const int DeviceRediscoverIntervalMs = 30000;
        private DateTime _lastDeviceRediscoverUtc = DateTime.MinValue;
        private int _consecutiveQueryFailures;
        private bool _queryFailureLogged;

        public event EventHandler<DeviceFoundEventArgs> DeviceFound;
        public event EventHandler<EventArgs> DiscoverFinished;
        public event EventHandler<PlayMediaInfoEventArgs> PlayMediaInfo;
        public event EventHandler<PlayPositionInfoEventArgs> PlayPositionInfo;
        public event EventHandler<DevicePropertyChangedEventArgs> DevicePropertyChanged;

        public DlnaDevice CurrentDevice { get; set; }

        private DlnaManager()
        {
            _playStateQueryTimer = new Timer(PlayStateQueryTimerCallback, null, PLAY_STATE_QUERY_INTERVAL, Timeout.Infinite);
        }

        private static DlnaManager _instance;
        public static DlnaManager Instance
        {
            get
            {
                if (_instance == null)
                {
                    _instance = new DlnaManager();
                }
                return _instance;
            }
        }

        private void PlayStateQueryTimerCallback(object state)
        {
            try
            {
                if (CurrentDevice == null)
                {
                    return;
                }

                // 控制命令进行中时跳过这一轮，避免轮询占用单线程渲染器导致命令超时
                if (!Monitor.TryEnter(_deviceRequestLock))
                {
                    return;
                }

                try
                {
                    QueryPlayState();
                }
                finally
                {
                    Monitor.Exit(_deviceRequestLock);
                }
            }
            catch (Exception ex)
            {
                LogUtils.Error(logger, ex.Message);
            }
            finally
            {
                _playStateQueryTimer.Change(PLAY_STATE_QUERY_INTERVAL, Timeout.Infinite);
            }
        }

        private void QueryPlayState()
        {
            var device = CurrentDevice;
            PositionInfo positionInfo = null;
            TransportInfo transportInfo = null;
            var queryFailed = false;
            if (device.SupportGetPositionInfo)
            {
                positionInfo = GetPositionInfo(out var positionFailed);
                if (positionInfo != null)
                {
                    device.CurrentTrackURI = positionInfo.TrackURI;
                }
                queryFailed = positionFailed;
            }
            if (device.SupportGetTransportInfo && !queryFailed)
            {
                transportInfo = GetTransportInfo();
                queryFailed = transportInfo == null && device.SupportGetTransportInfo;
            }

            if (queryFailed)
            {
                _consecutiveQueryFailures++;
                if (!_queryFailureLogged)
                {
                    _queryFailureLogged = true;
                    LogUtils.Warn(logger, "设备状态查询超时或失败，投屏可能仍在继续，将自动重试");
                }
            }
            else
            {
                if (_consecutiveQueryFailures > 0)
                {
                    LogUtils.Info(logger, "设备状态查询已恢复");
                }
                _consecutiveQueryFailures = 0;
                _queryFailureLogged = false;
            }

            // 单次超时不代表端口已变；连续多次失败才限频 SSDP 重新定位，避免投屏中打扰渲染器
            if (_consecutiveQueryFailures >= QueryFailureRediscoverThreshold &&
                DateTime.UtcNow - _lastDeviceRediscoverUtc >= TimeSpan.FromMilliseconds(DeviceRediscoverIntervalMs) &&
                ReferenceEquals(device, CurrentDevice))
            {
                _lastDeviceRediscoverUtc = DateTime.UtcNow;
                if (RefreshDeviceLocation(device, 2000, out var locationChanged) && locationChanged)
                {
                    _consecutiveQueryFailures = 0;
                    _queryFailureLogged = false;
                    LogUtils.Info(logger, $"设备状态查询失败，已重新定位设备地址：{device.DeviceName} - {device.DeviceLocation}");
                    DevicePropertyChanged?.Invoke(this, new DevicePropertyChangedEventArgs(device));
                }
            }

            PlayPositionInfo?.Invoke(this, new PlayPositionInfoEventArgs(device, positionInfo, transportInfo));
        }

        public void DiscoverDLNADevices(int discoverTimeSec = 5)
        {
            var cts = new CancellationTokenSource();
            lock (_discoverLock)
            {
                _discoverCts?.Cancel();
                _discoverCts = cts;
            }

            Task.Run(() => RunDiscoveryAsync(discoverTimeSec, cts));
        }

        public void StopDiscoverDLNADevices()
        {
            lock (_discoverLock)
            {
                _discoverCts?.Cancel();
            }
        }

        private async Task RunDiscoveryAsync(int discoverTimeSec, CancellationTokenSource cts)
        {
            var token = cts.Token;
            var deviceTasks = new List<Task>();
            try
            {
                using (var udpClient = new UdpClient(AddressFamily.InterNetwork))
                {
                    udpClient.Client.Bind(new IPEndPoint(IPAddress.Any, 0));

                    var endPoint = new IPEndPoint(IPAddress.Parse("239.255.255.250"), 1900);
                    var message = "M-SEARCH * HTTP/1.1\r\n" +
                                     "HOST: 239.255.255.250:1900\r\n" +
                                     "MAN: \"ssdp:discover\"\r\n" +
                                     "MX: 2\r\n" +
                                     "ST: ssdp:all\r\n\r\n";
                    var bytes = Encoding.ASCII.GetBytes(message);
                    await udpClient.SendAsync(bytes, bytes.Length, endPoint).ConfigureAwait(false);

                    // 同一设备会对 ssdp:all 返回多条响应，重复拉取描述会拖慢发现并挤掉后响应的设备
                    var foundLocations = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
                    var deadline = DateTime.UtcNow.AddSeconds(discoverTimeSec);

                    while (!token.IsCancellationRequested)
                    {
                        var remaining = deadline - DateTime.UtcNow;
                        if (remaining <= TimeSpan.Zero)
                        {
                            break;
                        }

                        var receiveTask = udpClient.ReceiveAsync();
                        var completed = await Task.WhenAny(receiveTask, Task.Delay(remaining, token)).ConfigureAwait(false);
                        if (completed != receiveTask)
                        {
                            break;
                        }

                        UdpReceiveResult result;
                        try
                        {
                            result = await receiveTask.ConfigureAwait(false);
                        }
                        catch (Exception ex)
                        {
                            LogUtils.Error(logger, ex.Message);
                            continue;
                        }

                        var response = Encoding.Default.GetString(result.Buffer);
                        var lines = response.Split(new string[] { "\r\n" }, StringSplitOptions.RemoveEmptyEntries);
                        var locationLine = lines.FirstOrDefault(line => line.StartsWith("LOCATION:", StringComparison.InvariantCultureIgnoreCase));
                        if (locationLine == null)
                        {
                            continue;
                        }

                        var parts = locationLine.Split(new char[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
                        if (parts.Length < 2)
                        {
                            continue;
                        }
                        var deviceLocation = parts[1].Trim();

                        if (!foundLocations.Add(deviceLocation))
                        {
                            continue;
                        }

                        // 描述下载异步进行，不能阻塞继续接收后面的 SSDP 响应
                        deviceTasks.Add(LoadDeviceAsync(deviceLocation, token));
                    }
                }
            }
            catch (OperationCanceledException)
            {
            }
            catch (Exception ex)
            {
                LogUtils.Error(logger, ex.Message);
            }
            finally
            {
                try
                {
                    await Task.WhenAll(deviceTasks).ConfigureAwait(false);
                }
                catch (Exception)
                {
                    // 单个设备描述失败不能阻止本轮发现结束通知
                }

                bool isCurrent;
                lock (_discoverLock)
                {
                    isCurrent = ReferenceEquals(_discoverCts, cts);
                    if (isCurrent)
                    {
                        _discoverCts = null;
                    }
                }
                cts.Dispose();

                if (isCurrent)
                {
                    try
                    {
                        DiscoverFinished?.Invoke(this, null);
                    }
                    catch (Exception ex)
                    {
                        LogUtils.Error(logger, ex.Message);
                    }
                }
            }
        }

        private async Task LoadDeviceAsync(string deviceLocation, CancellationToken cancellationToken)
        {
            try
            {
                var device = await DlnaDevice.CreateAsync(deviceLocation, cancellationToken).ConfigureAwait(false);
                if (cancellationToken.IsCancellationRequested || !device.IsValid())
                {
                    return;
                }
                DeviceFound?.Invoke(this, new DeviceFoundEventArgs(device));
            }
            catch (OperationCanceledException)
            {
            }
            catch (Exception ex)
            {
                LogUtils.Error(logger, ex.Message);
            }
        }

        /// <summary>
        /// 部分渲染器（例如 Actions-Micro）的 UPnP HTTP 端口重启后会变化，缓存的地址会失效，
        /// 需要在控制失败时用 SSDP 重新定位同一台设备。
        /// </summary>
        public static bool RefreshDeviceLocation(DlnaDevice device, int timeoutMs = 2000)
        {
            return RefreshDeviceLocation(device, timeoutMs, out _);
        }

        public static bool RefreshDeviceLocation(DlnaDevice device, int timeoutMs, out bool locationChanged)
        {
            locationChanged = false;
            if (device == null || string.IsNullOrEmpty(device.DeviceId) || device.DeviceId == "Unknown")
            {
                return false;
            }

            var location = FindDeviceLocation(device.DeviceId, timeoutMs);
            if (string.IsNullOrEmpty(location))
            {
                return false;
            }

            if (string.Equals(location, device.DeviceLocation, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }

            var freshDevice = new DlnaDevice(location);
            if (!freshDevice.IsValid() || string.IsNullOrEmpty(freshDevice.ControlUrl))
            {
                return false;
            }

            device.DeviceLocation = freshDevice.DeviceLocation;
            device.BaseUrl = freshDevice.BaseUrl;
            device.ControlUrl = freshDevice.ControlUrl;
            device.EventSubURL = freshDevice.EventSubURL;
            device.DeviceName = freshDevice.DeviceName;
            device.IsSubscribedEvents = false;
            device.SID = string.Empty;
            locationChanged = true;

            LogUtils.Info(logger, $"设备地址已更新：{device.DeviceName} - {location}");
            return true;
        }

        private static string FindDeviceLocation(string deviceId, int timeoutMs)
        {
            try
            {
                using (var udpClient = new UdpClient(AddressFamily.InterNetwork))
                {
                    udpClient.Client.ReceiveTimeout = timeoutMs;

                    var endPoint = new IPEndPoint(IPAddress.Parse("239.255.255.250"), 1900);
                    var message = "M-SEARCH * HTTP/1.1\r\n" +
                                     "HOST: 239.255.255.250:1900\r\n" +
                                     "MAN: \"ssdp:discover\"\r\n" +
                                     "MX: 2\r\n" +
                                     "ST: ssdp:all\r\n\r\n";
                    var bytes = Encoding.ASCII.GetBytes(message);
                    udpClient.Send(bytes, bytes.Length, endPoint);

                    var remoteEndPoint = new IPEndPoint(IPAddress.Any, 0);
                    var deadline = DateTime.Now.AddMilliseconds(timeoutMs);
                    while (DateTime.Now < deadline)
                    {
                        byte[] receivedBytes;
                        try
                        {
                            receivedBytes = udpClient.Receive(ref remoteEndPoint);
                        }
                        catch (SocketException)
                        {
                            break;
                        }

                        var response = Encoding.Default.GetString(receivedBytes);
                        var lines = response.Split(new string[] { "\r\n" }, StringSplitOptions.RemoveEmptyEntries);

                        var usn = lines.FirstOrDefault(line => line.StartsWith("USN:", StringComparison.InvariantCultureIgnoreCase));
                        var location = lines.FirstOrDefault(line => line.StartsWith("LOCATION:", StringComparison.InvariantCultureIgnoreCase));
                        if (usn == null || location == null)
                        {
                            continue;
                        }
                        if (usn.IndexOf(deviceId, StringComparison.OrdinalIgnoreCase) < 0)
                        {
                            continue;
                        }

                        var parts = location.Split(new char[] { ' ' }, StringSplitOptions.RemoveEmptyEntries);
                        if (parts.Length > 1)
                        {
                            return parts[1];
                        }
                    }
                }
            }
            catch (Exception ex)
            {
                LogUtils.Error(logger, ex.Message);
            }

            return null;
        }

        public static async Task SubscribeAVTransportEvents(DlnaDevice dlnaDevice, string callbackUrl)
        {
            await Task.Factory.StartNew(() =>
            {
                if (dlnaDevice == null || dlnaDevice.EventSubURL == null)
                {
                    return;
                }

                if (dlnaDevice.IsSubscribedEvents)
                {
                    return;
                }

                var request = WebRequest.Create(new Uri(dlnaDevice.EventSubURL)) as HttpWebRequest;
                // 局域网设备必须直连，走系统代理会返回 400/502 并导致控制失败
                request.Proxy = null;
                request.Timeout = DeviceRequestTimeoutMs;
                request.ReadWriteTimeout = DeviceRequestTimeoutMs;
                request.Method = "SUBSCRIBE";
                request.UserAgent = "DlnaPlayer/1.0";
                request.Headers["CALLBACK"] = $"<{callbackUrl}>";
                request.Headers["NT"] = "upnp:event";
                request.Headers["TIMEOUT"] = "Second-360000";

                try
                {
                    lock (Instance._deviceRequestLock)
                    {
                        if (dlnaDevice.IsSubscribedEvents)
                        {
                            return;
                        }

                        request.ContentLength = 0;
                        using (var requestStream = request.GetRequestStream())
                        {
                        }
                        // 必须关闭响应释放连接，否则默认每主机 2 个连接会被订阅占满，后续查询全部排队超时
                        using (var response = request.GetResponse() as HttpWebResponse)
                        {
                            if (response != null && response.StatusCode == HttpStatusCode.OK)
                            {
                                dlnaDevice.IsSubscribedEvents = true;
                                dlnaDevice.SID = response.Headers["SID"] ?? string.Empty;
                                LogUtils.Info(logger, "Subscribe dlna events success");
                            }
                            else
                            {
                                LogUtils.Error(logger, "Subscribe dlna events failed, Status Code: " + response?.StatusCode);
                            }
                        }
                    }
                }
                catch (Exception ex)
                {
                    LogUtils.Error(logger, ex.Message);
                }
            });
        }

        public static async Task UnsubscribeAVTransportEventsAsync(DlnaDevice dlnaDevice)
        {
            await Task.Factory.StartNew(() =>
            {
                if (dlnaDevice == null)
                {
                    return;
                }

                if (!dlnaDevice.IsSubscribedEvents)
                {
                    return;
                }

                var request = WebRequest.Create(new Uri(dlnaDevice.EventSubURL)) as HttpWebRequest;
                request.Proxy = null;
                request.Timeout = DeviceRequestTimeoutMs;
                request.ReadWriteTimeout = DeviceRequestTimeoutMs;
                request.Method = "UNSUBSCRIBE";
                request.UserAgent = "DlnaPlayer/1.0";
                request.Headers["SID"] = dlnaDevice.SID;

                try
                {
                    lock (Instance._deviceRequestLock)
                    {
                        if (!dlnaDevice.IsSubscribedEvents)
                        {
                            return;
                        }

                        request.ContentLength = 0;
                        using (var requestStream = request.GetRequestStream())
                        {
                        }
                        using (var response = request.GetResponse() as HttpWebResponse)
                        {
                            if (response != null && response.StatusCode == HttpStatusCode.OK)
                            {
                                dlnaDevice.IsSubscribedEvents = false;
                                dlnaDevice.SID = string.Empty;
                                LogUtils.Info(logger, "Unsubscribe dlna events success");
                            }
                            else
                            {
                                LogUtils.Error(logger, "Unsubscribe dlna events failed, Status Code: " + response?.StatusCode);
                            }
                        }
                    }
                }
                catch (Exception ex)
                {
                    LogUtils.Error(logger, ex.Message);
                }
            });
        }

        private HttpWebRequest CreateSoapRequest(string action)
        {
            return CreateSoapRequest(CurrentDevice.ControlUrl, action);
        }

        private static HttpWebRequest CreateSoapRequest(string controlUrl, string action)
        {
            var request = (HttpWebRequest)WebRequest.Create(controlUrl);
            request.Proxy = null;
            request.Method = "POST";
            request.ContentType = "text/xml";
            request.Timeout = DeviceRequestTimeoutMs;
            request.ReadWriteTimeout = DeviceRequestTimeoutMs;
            // 渲染器重启后连接池里的旧连接已不可用，短连接可以避免复用失效连接
            request.KeepAlive = false;
            request.Headers.Add("SOAPAction", $"\"urn:schemas-upnp-org:service:AVTransport:1#{action}\"");
            return request;
        }

        public bool SendVideoToDLNA(string videoUrl, out string errorMsg)
        {
            lock (_deviceRequestLock)
            {
                return SendVideoToDLNA(videoUrl, true, out errorMsg);
            }
        }

        private bool SendVideoToDLNA(string videoUrl, bool allowRefreshDevice, out string errorMsg)
        {
            try
            {
                errorMsg = "";

                if (CurrentDevice == null)
                {
                    errorMsg = "未选择播放设备";
                    return false;
                }
                if (string.IsNullOrEmpty(CurrentDevice.ControlUrl))
                {
                    errorMsg = "当前设备不支持播放控制";
                    return false;
                }

                var request = CreateSoapRequest("SetAVTransportURI");

                // 发送视频URL
                var body = $@"<?xml version=""1.0""?>
                            <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                                <s:Body>
                                    <u:SetAVTransportURI xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                        <InstanceID>0</InstanceID>
                                        <CurrentURI>{SecurityElement.Escape(videoUrl)}</CurrentURI>
                                        <CurrentURIMetaData></CurrentURIMetaData>
                                    </u:SetAVTransportURI>
                                </s:Body>
                            </s:Envelope>";

                var byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                using (var response = request.GetResponse() as HttpWebResponse)
                {
                    if (response == null || response.StatusCode != HttpStatusCode.OK)
                    {
                        errorMsg = GetResponseText(response);
                        LogUtils.Debug(logger, errorMsg);
                        return false;
                    }
                }

                CurrentDevice.CurrentTrackURI = videoUrl;

                // Actions-Micro 等渲染器收到 SetAVTransportURI 后不会自动播放，必须再显式调用 Play
                if (!StartPlayback(out errorMsg))
                {
                    // 不支持状态查询的渲染器可能在收到 URI 后自行播放，不能仅凭 Play 失败判定投屏失败
                    if (CurrentDevice.SupportGetTransportInfo)
                    {
                        var transportInfo = GetTransportInfo();
                        if (transportInfo == null || transportInfo.CurrentTransportState != EnumTransportState.PLAYING)
                        {
                            return false;
                        }
                    }
                    errorMsg = "";
                }
                return true;
            }
            catch (WebException ex) when (allowRefreshDevice && ex.Response == null && RefreshDeviceLocation(CurrentDevice))
            {
                DevicePropertyChanged?.Invoke(this, new DevicePropertyChangedEventArgs(CurrentDevice));
                return SendVideoToDLNA(videoUrl, false, out errorMsg);
            }
            catch (Exception ex)
            {
                errorMsg = ex.Message;
            }
            return false;
        }

        private TransportInfo GetTransportInfo()
        {
            try
            {
                if (CurrentDevice == null || CurrentDevice.ControlUrl == null)
                {
                    return null;
                }
                var request = CreateSoapRequest("GetTransportInfo");

                // 发送获取播放状态信息的请求
                var body = @"<?xml version=""1.0""?>
                    <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                        <s:Body>
                            <u:GetTransportInfo xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                <InstanceID>0</InstanceID>
                            </u:GetTransportInfo>
                        </s:Body>
                    </s:Envelope>";

                var byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                // 获取响应
                using (var response = (HttpWebResponse)request.GetResponse())
                using (var reader = new StreamReader(response.GetResponseStream()))
                {
                    var responseXml = reader.ReadToEnd();
                    var transportInfo = TransportInfo.ParseXml(responseXml);
                    if (transportInfo != null)
                    {
                        CurrentDevice.State = transportInfo.CurrentTransportState;
                    }
                    return transportInfo;
                }
            }
            catch (Exception ex)
            {
                if (IsTransportFailure(ex))
                {
                    LogUtils.Debug(logger, ex.Message);
                }
                else
                {
                    LogUtils.Error(logger, ex.Message);
                }

                if (ex is WebException webException)
                {
                    using (var webResponse = webException.Response as HttpWebResponse)
                    {
                        if (webResponse != null && webResponse.StatusCode == HttpStatusCode.NotImplemented)
                        {
                            CurrentDevice.SupportGetTransportInfo = false;
                            DevicePropertyChanged?.Invoke(this, new DevicePropertyChangedEventArgs(CurrentDevice));
                        }
                    }
                }
            }

            return null; // 默认情况下假定视频未完成播放
        }

        private PlayMediaInfo GetMediaInfo()
        {
            try
            {
                if (CurrentDevice == null)
                {
                    return null;
                }
                var request = CreateSoapRequest("GetMediaInfo");

                // 发送获取播放状态信息的请求
                var body = @"<?xml version=""1.0""?>
                    <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                        <s:Body>
                            <u:GetMediaInfo xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                <InstanceID>0</InstanceID>
                            </u:GetMediaInfo>
                        </s:Body>
                    </s:Envelope>";

                var byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                // 获取响应
                using (var response = (HttpWebResponse)request.GetResponse())
                using (var reader = new StreamReader(response.GetResponseStream()))
                {
                    var responseXml = reader.ReadToEnd();
                    var mediaInfo = Model.PlayMediaInfo.ParseXml(responseXml);
                    return mediaInfo;
                }
            }
            catch (Exception ex)
            {
                if (IsTransportFailure(ex))
                {
                    LogUtils.Debug(logger, ex.Message);
                }
                else
                {
                    LogUtils.Error(logger, ex.Message);
                }

                if (ex is WebException webException)
                {
                    using (var webResponse = webException.Response as HttpWebResponse)
                    {
                        if (webResponse != null && webResponse.StatusCode == HttpStatusCode.NotImplemented)
                        {
                            CurrentDevice.SupportGetMediaInfo = false;
                            DevicePropertyChanged?.Invoke(this, new DevicePropertyChangedEventArgs(CurrentDevice));
                        }
                    }
                }
            }

            return null;
        }

        private PositionInfo GetPositionInfo(out bool transportFailed)
        {
            transportFailed = false;
            try
            {
                if (CurrentDevice == null || CurrentDevice.ControlUrl == null)
                {
                    return null;
                }
                var request = CreateSoapRequest("GetPositionInfo");

                // 发送获取播放状态信息的请求
                var body = @"<?xml version=""1.0""?>
                    <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                        <s:Body>
                            <u:GetPositionInfo xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                <InstanceID>0</InstanceID>
                            </u:GetPositionInfo>
                        </s:Body>
                    </s:Envelope>";

                var byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                // 获取响应
                using (var response = (HttpWebResponse)request.GetResponse())
                using (var reader = new StreamReader(response.GetResponseStream()))
                {
                    var responseXml = reader.ReadToEnd();
                    return PositionInfo.ParseXml(responseXml);
                }
            }
            catch (Exception ex)
            {
                transportFailed = IsTransportFailure(ex);
                if (transportFailed)
                {
                    LogUtils.Debug(logger, ex.Message);
                }
                else
                {
                    LogUtils.Error(logger, ex.Message);
                }

                if (ex is WebException webException)
                {
                    using (var webResponse = webException.Response as HttpWebResponse)
                    {
                        if (webResponse != null && webResponse.StatusCode == HttpStatusCode.NotImplemented)
                        {
                            CurrentDevice.SupportGetPositionInfo = false;
                            DevicePropertyChanged?.Invoke(this, new DevicePropertyChangedEventArgs(CurrentDevice));
                        }
                    }
                }
            }
            return null;
        }

        private static bool IsTransportFailure(Exception ex)
        {
            if (ex is WebException webException)
            {
                if (webException.Response != null)
                {
                    return false;
                }
                switch (webException.Status)
                {
                    case WebExceptionStatus.Timeout:
                    case WebExceptionStatus.ConnectFailure:
                    case WebExceptionStatus.ConnectionClosed:
                    case WebExceptionStatus.KeepAliveFailure:
                    case WebExceptionStatus.PipelineFailure:
                    case WebExceptionStatus.ReceiveFailure:
                    case WebExceptionStatus.SendFailure:
                    case WebExceptionStatus.RequestCanceled:
                        return true;
                    default:
                        return false;
                }
            }
            return ex is IOException || ex is SocketException;
        }

        public bool StartPlayback(out string errorMsg)
        {
            lock (_deviceRequestLock)
            {
                return StartPlaybackCore(out errorMsg);
            }
        }

        private bool StartPlaybackCore(out string errorMsg)
        {
            try
            {
                errorMsg = "";

                if (CurrentDevice == null)
                {
                    errorMsg = "开始播放失败：未选择设备";
                    return false;
                }
                var request = CreateSoapRequest("Play");

                // 发送控制命令
                string body = @"<?xml version=""1.0""?>
                            <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                                <s:Body>
                                    <u:Play xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                        <InstanceID>0</InstanceID>
                                        <Speed>1</Speed>
                                    </u:Play>
                                </s:Body>
                            </s:Envelope>";

                byte[] byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                // 获取响应
                using (var response = (HttpWebResponse)request.GetResponse())
                {
                    if (response.StatusCode == HttpStatusCode.OK)
                    {
                        return true;
                    }
                    errorMsg = GetResponseText(response);
                }
            }
            catch (Exception ex)
            {
                errorMsg = ex.Message;
            }
            return false;
        }

        public bool PausePlayback(out string errorMsg)
        {
            lock (_deviceRequestLock)
            {
                return PausePlaybackCore(out errorMsg);
            }
        }

        private bool PausePlaybackCore(out string errorMsg)
        {
            try
            {
                errorMsg = "";
                if (CurrentDevice == null)
                {
                    errorMsg = "暂停播放失败：未选择设备";
                    return false;
                }
                var request = CreateSoapRequest("Pause");

                // 发送控制命令
                var body = @"<?xml version=""1.0""?>
                            <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                                <s:Body>
                                    <u:Pause xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                        <InstanceID>0</InstanceID>
                                    </u:Pause>
                                </s:Body>
                            </s:Envelope>";

                var byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                // 获取响应
                using (var response = (HttpWebResponse)request.GetResponse())
                {
                    if (response.StatusCode == HttpStatusCode.OK)
                    {
                        return true;
                    }
                    errorMsg = GetResponseText(response);
                }
            }
            catch (Exception ex)
            {
                errorMsg = ex.Message;
            }
            return false;
        }

        public bool ResumePlayback(out string errorMsg)
        {
            lock (_deviceRequestLock)
            {
                return ResumePlaybackCore(out errorMsg);
            }
        }

        private bool ResumePlaybackCore(out string errorMsg)
        {
            try
            {
                errorMsg = "";
                if (CurrentDevice == null)
                {
                    errorMsg = "继续播放失败：未选择设备";
                    return false;
                }
                var request = CreateSoapRequest("Play");

                // 发送控制命令
                var body = @"<?xml version=""1.0""?>
                            <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                                <s:Body>
                                    <u:Play xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                        <InstanceID>0</InstanceID>
                                        <Speed>1</Speed>
                                    </u:Play>
                                </s:Body>
                            </s:Envelope>";

                var byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                // 获取响应
                using (var response = (HttpWebResponse)request.GetResponse())
                {
                    if (response.StatusCode == HttpStatusCode.OK)
                    {
                        return true;
                    }
                    errorMsg = GetResponseText(response);
                }
            }
            catch (Exception ex)
            {
                errorMsg = ex.Message;
            }
            return false;
        }

        public bool StopPlayback(out string errorMsg)
        {
            lock (_deviceRequestLock)
            {
                return StopPlaybackCore(out errorMsg);
            }
        }

        private bool StopPlaybackCore(out string errorMsg)
        {
            try
            {
                errorMsg = "";

                if (CurrentDevice == null)
                {
                    errorMsg = "停止播放失败：未选择设备";
                    return false;
                }
                var request = CreateSoapRequest("Stop");

                // 发送控制命令
                string body = @"<?xml version=""1.0""?>
                            <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                                <s:Body>
                                    <u:Stop xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                        <InstanceID>0</InstanceID>
                                    </u:Stop>
                                </s:Body>
                            </s:Envelope>";

                byte[] byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                // 获取响应
                using (var response = (HttpWebResponse)request.GetResponse())
                {
                    if (response.StatusCode == HttpStatusCode.OK)
                    {
                        return true;
                    }
                    errorMsg = GetResponseText(response);
                }
            }
            catch (Exception ex)
            {
                errorMsg = ex.Message;
            }
            return false;
        }

        public bool Seek(string position, out string errorMsg)
        {
            if (!TryNormalizeSeekPosition(position, out var normalized, out errorMsg))
            {
                return false;
            }
            lock (_deviceRequestLock)
            {
                return SeekCore(normalized, out errorMsg);
            }
        }

        private static bool TryNormalizeSeekPosition(string position, out string normalized, out string errorMsg)
        {
            normalized = null;
            errorMsg = "";
            if (string.IsNullOrWhiteSpace(position))
            {
                errorMsg = "跳转失败：时间不能为空";
                return false;
            }

            var formats = new[] { @"hh\:mm\:ss", @"h\:mm\:ss", @"hh\:m\:ss", @"h\:m\:ss" };
            if (!TimeSpan.TryParseExact(position.Trim(), formats, CultureInfo.InvariantCulture, out var target) || target < TimeSpan.Zero)
            {
                errorMsg = $"跳转失败：时间格式应为 时:分:秒，当前为 {position}";
                return false;
            }

            normalized = $"{(int)target.TotalHours:00}:{target.Minutes:00}:{target.Seconds:00}";
            return true;
        }

        private bool SeekCore(string position, out string errorMsg)
        {
            try
            {
                errorMsg = "";

                if (CurrentDevice == null)
                {
                    errorMsg = "跳转进度失败：未选择设备";
                    return false;
                }
                var request = CreateSoapRequest("Seek");

                // 发送控制命令
                string body = $@"<?xml version=""1.0""?>
                            <s:Envelope xmlns:s=""http://schemas.xmlsoap.org/soap/envelope/"" s:encodingStyle=""http://schemas.xmlsoap.org/soap/encoding/"">
                                <s:Body>
                                    <u:Seek xmlns:u=""urn:schemas-upnp-org:service:AVTransport:1"">
                                        <InstanceID>0</InstanceID>
                                        <Unit>REL_TIME</Unit>
                                        <Target>{position}</Target>
                                    </u:Seek>
                                </s:Body>
                            </s:Envelope>";

                byte[] byteBody = Encoding.UTF8.GetBytes(body);
                request.ContentLength = byteBody.Length;

                using (var stream = request.GetRequestStream())
                {
                    stream.Write(byteBody, 0, byteBody.Length);
                }

                // 获取响应
                using (var response = (HttpWebResponse)request.GetResponse())
                {
                    if (response.StatusCode == HttpStatusCode.OK)
                    {
                        return true;
                    }
                    errorMsg = GetResponseText(response);
                }
            }
            catch (Exception ex)
            {
                errorMsg = ex.Message;
            }
            return false;
        }

        private static string GetResponseText(HttpWebResponse response)
        {
            if (response == null)
            {
                return "HttpWebResponse is null";
            }
            using (var responseStream = response.GetResponseStream())
            {
                using (var memoryStream = new MemoryStream())
                {
                    responseStream.CopyTo(memoryStream);

                    var responseBytes = memoryStream.ToArray();
                    var responseText = Encoding.UTF8.GetString(responseBytes);

                    return responseText;
                }
            }
        }

        private void Dispose(bool disposing)
        {
            if (!disposedValue)
            {
                if (disposing)
                {
                    StopDiscoverDLNADevices();
                }
                disposedValue = true;
            }
        }

        public void Dispose()
        {
            // Do not change this code. Put cleanup code in 'Dispose(bool disposing)' method
            Dispose(disposing: true);
            GC.SuppressFinalize(this);
        }
    }
}
