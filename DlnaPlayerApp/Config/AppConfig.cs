using DlnaPlayerApp.Utils;
using System;
using System.Configuration;

namespace DlnaPlayerApp.Config
{
    internal class AppConfig
    {
        public string MediaDir { get; set; }
        public int HttpPort { get; set; } = 1573;
        public int WebSocketPort { get; set; } = 1574;
        public int CallbackPort { get; set; } = 1575;
        private string _skipTime = "00:00:00";
        public string SkipTime {
            get { return _skipTime; }
            set
            {
                if (IsValidSkipTime(value))
                {
                    _skipTime = value;
                }
            }
        }

        private static AppConfig _default;
        public static AppConfig Default
        {
            get
            {
                if (_default == null)
                {
                    _default = new AppConfig();
                    _default.LoadConfig();
                }
                return _default;
            }
        }

        public static bool IsValidSkipTime(string skipTime)
        {
            return TryParseTime(skipTime, out _);
        }

        /// <summary>
        /// 统一校验 时:分:秒 文本，避免未校验的时间拼进 SOAP Seek 请求。
        /// </summary>
        public static bool TryParseTime(string timeText, out TimeSpan time)
        {
            time = TimeSpan.Zero;
            if (string.IsNullOrWhiteSpace(timeText))
            {
                return false;
            }
            var parts = timeText.Trim().Split(':');
            if (parts.Length != 3 ||
                !int.TryParse(parts[0], out var hours) ||
                !int.TryParse(parts[1], out var minutes) ||
                !int.TryParse(parts[2], out var seconds))
            {
                return false;
            }
            if (hours < 0 || minutes < 0 || minutes > 59 || seconds < 0 || seconds > 59)
            {
                return false;
            }
            time = new TimeSpan(hours, minutes, seconds);
            return true;
        }

        public static bool NeedSkip(string skipTime)
        {
            return TryParseTime(skipTime, out var time) && time > TimeSpan.Zero;
        }

        private void LoadConfig()
        {
            MediaDir = ConfigurationManager.AppSettings[nameof(MediaDir)];
            if (int.TryParse(ConfigurationManager.AppSettings[nameof(HttpPort)], out int port))
            {
                HttpPort = port;
            }
            if (int.TryParse(ConfigurationManager.AppSettings[nameof(WebSocketPort)], out int wsPort))
            {
                WebSocketPort = wsPort;
            }
            if (int.TryParse(ConfigurationManager.AppSettings[nameof(CallbackPort)], out int callbackPort))
            {
                CallbackPort = callbackPort;
            }
            SkipTime = ConfigurationManager.AppSettings[nameof(SkipTime)];
        }

        public void SaveConfig()
        {
            // 获取配置文件
            var config = ConfigurationManager.OpenExeConfiguration(ConfigurationUserLevel.None);

            // 修改键值对
            ModifyValue(config, nameof(MediaDir), MediaDir);
            ModifyValue(config, nameof(HttpPort), HttpPort.ToString());
            ModifyValue(config, nameof(WebSocketPort), WebSocketPort.ToString());
            ModifyValue(config, nameof(CallbackPort), CallbackPort.ToString());
            ModifyValue(config, nameof(SkipTime), SkipTime);

            // 保存配置更改
            config.Save(ConfigurationSaveMode.Modified);

            // 强制重新加载配置文件
            ConfigurationManager.RefreshSection("appSettings");
        }

        private void ModifyValue(Configuration config, string key, string value)
        {
            // 如果键存在，则更新值；否则添加新的键值对
            if (config.AppSettings.Settings[key] != null)
            {
                config.AppSettings.Settings[key].Value = value;
            }
            else
            {
                config.AppSettings.Settings.Add(key, value);
            }
        }
    }
}
