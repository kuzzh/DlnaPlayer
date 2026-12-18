using DlnaLib;
using DlnaLib.Event;
using DlnaLib.Model;
using DlnaLib.Utils;
using DlnaPlayerApp.Config;
using DlnaPlayerApp.Utils;
using DlnaPlayerApp.WebSocket;
using DlnaPlayerApp.WebSocket.Protocol;
using log4net;
using Newtonsoft.Json.Linq;
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;
using System.Windows.Forms;
using WaitWnd;

namespace DlnaPlayerApp
{
    public partial class frmMain : Form
    {
        private static readonly ILog logger = LogManager.GetLogger(typeof(frmMain));

        private readonly List<DlnaDevice> _dlnaDevices = new List<DlnaDevice>();

        private readonly List<string> SupporetdVideoFormats = new List<string>
        {
            "*.mp4","*.avi","*.wmv"
        };
        private int _currentPlayIndex = -1;

        private readonly WaitWndFun _waitForm = new WaitWndFun();

        private readonly List<VideoItem> _videoItems = new List<VideoItem>();

        // 上一个播放的 ListViewItem
        private ListViewItem _prevPlayingListViewItem;

        private string _seekPosition;

        // 填充缓存设备时会触发选中事件，此时不能把第一项误存为当前设备
        private bool _loadingDevices;

        private ListViewItem SelectedItem
        {
            get
            {
                if (lvPlaylist.Items.Count <= 0 || lvPlaylist.SelectedItems.Count <= 0)
                {
                    return null;
                }
                return lvPlaylist.SelectedItems[0];
            }
        }

        public static frmMain MainForm;

        public frmMain()
        {
            MainForm = this;

            InitializeComponent();

            MinimumSize = Size;

            InitLogAppender();

            SetListViewItemHeight(20);

            // 为了使lblCurrentMediaInfo文字过长时也显示并且在末尾添加省略号
            lblCurrentMediaInfo.Spring = true;
            statusStrip1.Renderer = new StatusStripRenderer();

            tbSkipTime.Text = AppConfig.Default.SkipTime;

            if (MRUListConfig.Default.MRUPlayedList.Count > 0)
            {
                btnContinuePlay.Visible = true;
            }
            else
            {
                btnContinuePlay.Visible = false;
            }

            btnPlayOrPause.Enabled = false;
            btnStop.Enabled = false;

            DlnaManager.Instance.DeviceFound += OnDeviceFound;
            DlnaManager.Instance.DiscoverFinished += OnDiscoverFinished;
            DlnaManager.Instance.PlayPositionInfo += OnPlayPositionInfo;
            DlnaManager.Instance.DevicePropertyChanged += OnDevicePropertyChanged;
            EventWebServer.Instance.PlayNext += OnPlayNext;
            EventWebServer.Instance.PlayStateChanged += OnPlayStateChanged;
        }

        private void OnPlayStateChanged(object sender, PlayStateChangedEventArgs e)
        {
            if (InvokeRequired)
            {
                BeginInvoke(new Action(() => OnPlayStateChanged(sender, e)));
                return;
            }
            DlnaManager.Instance.CurrentDevice.State = e.State;

            if (e.State == EnumTransportState.PLAYING)
            {
                cbCurrentDevice.Enabled = false;
                btnDiscoverDevices.Enabled = false;
                btnPlayOrPause.Text = "暂停";
                btnPlayOrPause.Enabled = true;
                btnStop.Enabled = true;
                btnContinuePlay.Visible = false;
            }
            else if (e.State == EnumTransportState.PAUSED ||
                e.State == EnumTransportState.PAUSED_PLAYBACK)
            {
                cbCurrentDevice.Enabled = false;
                btnDiscoverDevices.Enabled = false;
                btnPlayOrPause.Text = "播放";
                btnPlayOrPause.Enabled = true;
                btnStop.Enabled = true;
            }
            else if (e.State == EnumTransportState.STOPPED)
            {
                cbCurrentDevice.Enabled = true;
                btnDiscoverDevices.Enabled = true;
                btnPlayOrPause.Text = "播放";
                btnPlayOrPause.Enabled = false;
                btnStop.Enabled = false;
            }
        }

        private async void OnDevicePropertyChanged(object sender, DevicePropertyChangedEventArgs e)
        {
            DeviceConfig.Default.SaveConfig();

            // 设备地址变化后旧的事件订阅已失效，需要按新地址重新订阅
            if (e.Device == DlnaManager.Instance.CurrentDevice &&
                !string.IsNullOrEmpty(e.Device.EventSubURL) &&
                !e.Device.IsSubscribedEvents)
            {
                await DlnaManager.SubscribeAVTransportEvents(e.Device, AppHelper.BuildCallbackUrl(e.Device.BaseUrl));
            }
        }

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);

            try
            {
                NginxUtils.StopServer();
                NginxUtils.StartServer();
                WebSocketManager.Start();
                EventWebServer.Instance.Start(IPAddress.Any, AppConfig.Default.CallbackPort, 100, "");

                tbMediaDir.Text = AppConfig.Default.MediaDir;

                LoadPlaylist(AppConfig.Default.MediaDir, true);

                _loadingDevices = true;
                foreach (var device in DeviceConfig.Default.Devices)
                {
                    AddDevice(device, false);
                }
                _loadingDevices = false;

                var initialDevice = DeviceConfig.Default.CurrentDevice;
                if (initialDevice == null || string.IsNullOrEmpty(initialDevice.ControlUrl))
                {
                    initialDevice = DeviceConfig.Default.Devices.FirstOrDefault(d => !string.IsNullOrEmpty(d.ControlUrl));
                }
                if (initialDevice != null)
                {
                    cbCurrentDevice.SelectedItem = initialDevice;
                }

                // 渲染器的 UPnP 端口重启后会变化，启动时重新发现并刷新缓存中的设备地址
                btnDiscoverDevices.Enabled = false;
                DlnaManager.Instance.DiscoverDLNADevices();
            }
            catch (Exception ex)
            {
                string msg = "";
                GetInnerExceptions(ex, ref msg);
                MessageBox.Show(msg, "错误", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            //if (MessageBox.Show("确定要退出吗？", "询问", MessageBoxButtons.OKCancel, MessageBoxIcon.Question) == DialogResult.Cancel)
            //{
            //    e.Cancel = true;
            //    return;
            //}
            DlnaManager.Instance.Dispose();
            NginxUtils.StopServer();
            EventWebServer.Instance.Stop();
            WebSocketManager.Stop();

            base.OnFormClosing(e);
        }

        private async void btnDiscoverDevices_Click(object sender, EventArgs e)
        {
            foreach (var dlnaDevice in _dlnaDevices)
            {
                await DlnaManager.UnsubscribeAVTransportEventsAsync(dlnaDevice);
            }
            _dlnaDevices.Clear();
            cbCurrentDevice.Items.Clear();
            DeviceConfig.Default.Devices.Clear();
            DeviceConfig.Default.CurrentDevice = null;
            DeviceConfig.Default.SaveConfig();
            btnDiscoverDevices.Enabled = false;

            DlnaManager.Instance.DiscoverDLNADevices();
        }

        private async void cbCurrentDevice_SelectedIndexChanged(object sender, EventArgs e)
        {
            if (_loadingDevices)
            {
                return;
            }

            var currentDevice = (DlnaDevice)cbCurrentDevice.SelectedItem;

            DlnaManager.Instance.CurrentDevice = currentDevice;
            DeviceConfig.Default.CurrentDevice = currentDevice;
            DeviceConfig.Default.SaveConfig();

            await DlnaManager.SubscribeAVTransportEvents(currentDevice, AppHelper.BuildCallbackUrl(currentDevice.BaseUrl));
        }

        private void btnSelectDir_Click(object sender, EventArgs e)
        {
            using (var dlg = new FolderBrowserDialog())
            {
                dlg.SelectedPath = tbMediaDir.Text;
                if (dlg.ShowDialog() == DialogResult.OK)
                {
                    var selectedDir = dlg.SelectedPath;
                    if (selectedDir == tbMediaDir.Text)
                    {
                        return;
                    }

                    tbMediaDir.Text = selectedDir;
                    //LoadPlaylist(selectedDir, true);
                }
            }
        }

        private void 播放ToolStripMenuItem_Click(object sender, EventArgs e)
        {
            lvPlaylist_MouseDoubleClick(null, null);
        }

        private void 复制链接ToolStripMenuItem_Click(object sender, EventArgs e)
        {
            if (lvPlaylist.SelectedItems.Count <= 0 || DlnaManager.Instance.CurrentDevice == null)
            {
                return;
            }

            var mediaLinkBuilder = new StringBuilder();
            foreach (ListViewItem item in lvPlaylist.SelectedItems)
            {
                mediaLinkBuilder.AppendLine(AppHelper.BuildMediaUrl(item.Tag.ToString(), DlnaManager.Instance.CurrentDevice.BaseUrl));
            }

            Clipboard.SetText(mediaLinkBuilder.ToString());
        }

        private void btnPlayOrPause_Click(object sender, EventArgs e)
        {
            _waitForm.Show(this, () =>
            {
                try
                {
                    if (DlnaManager.Instance.CurrentDevice == null)
                    {
                        LogUtils.Warn(logger, "操作失败，未选择设备");
                        return;
                    }
                    if (DlnaManager.Instance.CurrentDevice.State == EnumTransportState.PAUSED ||
                        DlnaManager.Instance.CurrentDevice.State == EnumTransportState.PAUSED_PLAYBACK)
                    {
                        if (!DlnaManager.Instance.ResumePlayback(out string errorMsg))
                        {
                            LogUtils.Error(logger, $"播放失败：{errorMsg}");
                        }
                    }
                    else if (DlnaManager.Instance.CurrentDevice.State == EnumTransportState.PLAYING)
                    {
                        if (!DlnaManager.Instance.PausePlayback(out string errorMsg))
                        {
                            LogUtils.Error(logger, $"暂停失败：{errorMsg}");
                        }
                    }
                    else
                    {
                        LogUtils.Warn(logger, $"操作失败：当前播放状态为 {DlnaManager.Instance.CurrentDevice.State}");
                    }
                }
                catch (Exception ex)
                {
                    LogUtils.Error(logger, $"操作失败：{ex.Message}");
                }
            });
        }

        private void btnContinuePlay_Click(object sender, EventArgs e)
        {
            ContinuePlay(MRUListConfig.Default.MRUPlayedList.LastOrDefault());
        }

        private void ContinuePlay(MediaPlayInfo record)
        {
            if (record == null)
            {
                LogUtils.Info(logger, "没有可继续播放的记录");
                return;
            }

            _waitForm.Show(this, () =>
            {
                try
                {
                    if (!TryPlayFromRecord(record, out string errorMsg))
                    {
                        LogUtils.Error(logger, errorMsg);
                    }
                }
                catch (Exception ex)
                {
                    LogUtils.Error(logger, $"继续播放失败：{ex.Message}");
                }
            });
        }

        private bool TryPlayFromRecord(MediaPlayInfo record, out string errorMsg)
        {
            errorMsg = "";
            if (record == null || string.IsNullOrEmpty(record.MediaFile))
            {
                errorMsg = "继续播放失败：播放记录不完整";
                return false;
            }

            var device = _dlnaDevices.FirstOrDefault(d => d.DeviceName == record.Device);
            if (device == null)
            {
                errorMsg = $"继续播放失败：设备[{record.Device}]不存在";
                return false;
            }

            var index = FindPlaylistIndexByFileName(record.MediaFile);
            if (index < 0)
            {
                errorMsg = $"继续播放失败：播放列表中找不到文件[{record.MediaFile}]";
                return false;
            }

            var filePath = (string)Invoke(new Func<string>(() => lvPlaylist.Items[index].Tag.ToString()));
            _currentPlayIndex = index;
            DlnaManager.Instance.CurrentDevice = device;

            var videoUrl = AppHelper.BuildMediaUrl(filePath, device.BaseUrl);
            DlnaManager.Instance.StopPlayback(out _);

            if (!DlnaManager.Instance.SendVideoToDLNA(videoUrl, out errorMsg))
            {
                errorMsg = $"继续播放失败：{errorMsg}";
                return false;
            }

            // 等新曲目上报后再跳转，避免把旧进度发给上一首仍在播放的渲染器
            var playedTime = (record.PlayedTime ?? "").Split('/')[0].Trim();
            _seekPosition = AppConfig.TryParseTime(playedTime, out var position) && position > TimeSpan.Zero
                ? playedTime
                : null;

            BeginInvoke(new Action(() =>
            {
                if (index >= lvPlaylist.Items.Count)
                {
                    return;
                }
                var playItem = lvPlaylist.Items[index];
                playItem.Selected = true;
                playItem.Focused = true;
                lvPlaylist.Select();
            }));

            LogUtils.Info(logger, $"继续播放：{record.MediaFile} 进度 {record.PlayedTime} 设备 {record.Device}");
            return true;
        }

        private int FindPlaylistIndexByFileName(string fileName)
        {
            if (InvokeRequired)
            {
                return (int)Invoke(new Func<int>(() => FindPlaylistIndexByFileName(fileName)));
            }
            for (var i = 0; i < lvPlaylist.Items.Count; i++)
            {
                if (Path.GetFileName(lvPlaylist.Items[i].Tag.ToString()) == fileName)
                {
                    return i;
                }
            }
            return -1;
        }

        private void btnClearLog_Click(object sender, EventArgs e)
        {
            tbLog.Clear();
        }

        private void lvPlaylist_MouseDoubleClick(object sender, MouseEventArgs e)
        {
            if (lvPlaylist.SelectedItems.Count <= 0)
            {
                return;
            }

            var item = lvPlaylist.SelectedItems[0];

            if (item != null)
            {
                _currentPlayIndex = item.Index - 1;
                OnPlayNext(null, new EventArgs());
            }
        }

        public void RefreshList()
        {
            if (InvokeRequired)
            {
                BeginInvoke(new Action(() => RefreshList()));
                return;
            }
            btnRefreshPlaylist.PerformClick();
        }

        private void btnRefreshPlaylist_Click(object sender, EventArgs e)
        {
            LoadPlaylist(AppConfig.Default.MediaDir, false);
        }

        private void btnStop_Click(object sender, EventArgs e)
        {
            if (DlnaManager.Instance.CurrentDevice == null)
            {
                LogUtils.Error(logger, "停止播放失败，未选择设备");
                return;
            }
            _waitForm.Show(this, () =>
            {
                if (!DlnaManager.Instance.StopPlayback(out string errorMsg))
                {
                    LogUtils.Error(logger, errorMsg);
                }
            });
        }

        private void btnQRCode_Click(object sender, EventArgs e)
        {
            if (DlnaManager.Instance.CurrentDevice == null)
            {
                LogUtils.Warn(logger, "未选择设备");
                return;
            }

            var qrForm = new Form
            {
                Text = "扫码手机访问",
                Size = new Size(400, 400),
                StartPosition = FormStartPosition.CenterParent
            };

            var url = $"{AppHelper.GetWebBaseUrl(DlnaManager.Instance.CurrentDevice.BaseUrl)}/html/control.html";
            var qrImage = new PictureBox
            {
                Dock = DockStyle.Fill,
                SizeMode = PictureBoxSizeMode.StretchImage,
                Image = AppHelper.GenerateQRCodeImage(url),
            };
            qrForm.Controls.Add(qrImage);

            var label = new LinkLabel
            {
                Text = url,
                TextAlign = ContentAlignment.MiddleCenter,
                Dock = DockStyle.Bottom
            };
            label.Click += (sender1, e1) =>
            {
                Process.Start(url);
            };
            label.MouseDoubleClick += (sender1, e1) =>
            {
                Clipboard.SetText(label.Text);
                MessageBox.Show("复制成功！", "提示");
            };
            qrForm.Controls.Add(label);

            qrForm.ShowDialog(this);
        }

        private void btnMRU_Click(object sender, EventArgs e)
        {
            var records = MRUListConfig.Default.MRUPlayedList;
            if (records.Count == 0)
            {
                LogUtils.Info(logger, "最近播放列表为空");
                return;
            }

            using (var form = new Form
            {
                Text = "最近播放",
                Size = new Size(700, 420),
                StartPosition = FormStartPosition.CenterParent,
                MinimizeBox = false,
                MaximizeBox = false,
                ShowInTaskbar = false
            })
            {
                var listView = new ListView
                {
                    Dock = DockStyle.Fill,
                    View = View.Details,
                    FullRowSelect = true,
                    MultiSelect = false,
                    HideSelection = false
                };
                listView.Columns.Add("文件", 310);
                listView.Columns.Add("进度", 130);
                listView.Columns.Add("设备", 200);
                foreach (var record in Enumerable.Reverse(records))
                {
                    var item = new ListViewItem(record.MediaFile ?? "");
                    item.SubItems.Add(record.PlayedTime ?? "");
                    item.SubItems.Add(record.Device ?? "");
                    item.Tag = record;
                    listView.Items.Add(item);
                }

                MediaPlayInfo selected = null;
                listView.DoubleClick += (s, args) =>
                {
                    if (listView.SelectedItems.Count <= 0)
                    {
                        return;
                    }
                    selected = listView.SelectedItems[0].Tag as MediaPlayInfo;
                    form.Close();
                };
                form.Controls.Add(listView);
                form.Controls.Add(new Label
                {
                    Text = "双击记录继续播放",
                    Dock = DockStyle.Bottom,
                    Height = 24,
                    TextAlign = ContentAlignment.MiddleLeft
                });
                form.ShowDialog(this);

                if (selected != null)
                {
                    ContinuePlay(selected);
                }
            }
        }

        private void tbSkipTime_TextChanged(object sender, EventArgs e)
        {
            var skipTime = tbSkipTime.Text;
            if (AppConfig.IsValidSkipTime(skipTime))
            {
                AppConfig.Default.SkipTime = tbSkipTime.Text;
                AppConfig.Default.SaveConfig();
            }

        }

        private void btnSkipTime_Click(object sender, EventArgs e)
        {
            SeekTo(tbSkipTime.Text, "跳过片头");
        }

        private void btnToolStripSeekJump_Click(object sender, EventArgs e)
        {
            SeekTo(toolStripSeekTime.Text, "跳转");
        }

        private void SeekTo(string position, string actionName)
        {
            if (!AppConfig.TryParseTime(position, out _))
            {
                LogUtils.Error(logger, $"{actionName}失败：时间格式应为 时:分:秒，当前为 {position}");
                return;
            }
            if (DlnaManager.Instance.CurrentDevice == null)
            {
                LogUtils.Error(logger, $"{actionName}失败：未选择播放设备");
                return;
            }

            // 手动跳转后不再补偿旧的自动跳转目标，避免与用户输入的时间冲突
            _seekPosition = null;
            _waitForm.Show(this, () =>
            {
                if (!DlnaManager.Instance.Seek(position, out string errorMsg))
                {
                    LogUtils.Error(logger, $"{actionName}失败：{errorMsg}");
                }
                else
                {
                    LogUtils.Info(logger, $"{actionName}成功：已跳转到 {position}");
                }
            });
        }

        private void tbMediaDir_TextChanged(object sender, EventArgs e)
        {
            LoadPlaylist(tbMediaDir.Text.Trim(), true);
        }

        private void tbMediaDir_DoubleClick(object sender, EventArgs e)
        {
            // 打开当前目录
            if (Directory.Exists(tbMediaDir.Text.Trim()))
            {
                Process.Start("explorer.exe", tbMediaDir.Text.Trim());
            }
        }

        private void lvPlaylist_MouseDown(object sender, MouseEventArgs e)
        {
            if (e.Button != MouseButtons.Right)
            {
                return;
            }
            var item = lvPlaylist.GetItemAt(e.X, e.Y);
            if (item != null)
            {
                item.Selected = true;
                item.Focused = true;
            }
        }
    }
}
