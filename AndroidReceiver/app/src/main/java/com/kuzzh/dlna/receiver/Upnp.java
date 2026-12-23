package com.kuzzh.dlna.receiver;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

final class Upnp {
    static final int HTTP_PORT = 49494;

    static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    static final String AVT_SERVICE_TYPE = "urn:schemas-upnp-org:service:AVTransport:1";
    static final String CM_SERVICE_TYPE = "urn:schemas-upnp-org:service:ConnectionManager:1";
    static final String RC_SERVICE_TYPE = "urn:schemas-upnp-org:service:RenderingControl:1";

    static final String SERVER = "Android/5.0 UPnP/1.0 DlnaReceiver/1.0";
    // 更新元数据发布在本机 ZServer 的静态目录，与电视同网段可达；不可达时更新检查静默跳过。
    static final String UPDATE_INFO_URL = "http://192.168.1.248:5001/dlna-receiver/latest.json";
    static final String CONTENT_DIRECTORY = "urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/";

    // 协议列表覆盖常见中文视频 App 投屏的 MP4/HLS/TS 及 DlnaPlayer 的本地 HTTP 媒体。
    static final String SINK_PROTOCOL_INFO =
            "http-get:*:*:*,"
            + "http-get:*:video/mp4:*,"
            + "http-get:*:video/mp4:DLNA.ORG_OP=01,"
            + "http-get:*:video/x-matroska:*,"
            + "http-get:*:video/x-matroska:DLNA.ORG_OP=01,"
            + "http-get:*:video/mpeg:*,"
            + "http-get:*:video/mp2t:*,"
            + "http-get:*:video/vnd.dlna.mpeg-tts:*,"
            + "http-get:*:video/quicktime:*,"
            + "http-get:*:video/x-msvideo:*,"
            + "http-get:*:video/avi:*,"
            + "http-get:*:video/3gpp:*,"
            + "http-get:*:video/webm:*,"
            + "http-get:*:video/x-flv:*,"
            + "http-get:*:video/vnd.mpegurl:*,"
            + "http-get:*:application/vnd.apple.mpegurl:*,"
            + "http-get:*:application/x-mpegURL:*,"
            + "http-get:*:application/dash+xml:*,"
            + "http-get:*:application/vnd.ms-sstr+xml:*,"
            + "http-get:*:audio/mpeg:*,"
            + "http-get:*:audio/mp4:*,"
            + "http-get:*:audio/aac:*,"
            + "http-get:*:audio/x-wav:*,"
            + "http-get:*:audio/flac:*,"
            + "http-get:*:audio/ogg:*";

    private Upnp() {
    }

    static String getDeviceUuid(Context context) {
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences("dlna_receiver", Context.MODE_PRIVATE);
        String value = prefs.getString("uuid", null);
        if (value == null) {
            value = "uuid:" + UUID.randomUUID().toString();
            prefs.edit().putString("uuid", value).apply();
        }
        return value;
    }

    static String friendlyName() {
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        return model.isEmpty() ? "DLNA Receiver" : "DLNA Receiver (" + model + ")";
    }

    static String escapeXml(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 32);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                case '\'':
                    sb.append("&apos;");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    static String unescapeXml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&amp;", "&");
    }

    static String formatTime(long milliseconds) {
        long totalSeconds = Math.max(0L, milliseconds / 1000L);
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
    }

    static long parseTimeMs(String text) {
        if (text == null) {
            return -1L;
        }
        String value = text.trim();
        boolean negative = value.startsWith("-");
        if (negative) {
            value = value.substring(1);
        }
        String[] parts = value.split(":");
        try {
            double seconds;
            if (parts.length == 3) {
                long hours = Long.parseLong(parts[0]);
                long minutes = Long.parseLong(parts[1]);
                seconds = hours * 3600.0 + minutes * 60.0 + Double.parseDouble(parts[2]);
            } else if (parts.length == 2) {
                long minutes = Long.parseLong(parts[0]);
                seconds = minutes * 60.0 + Double.parseDouble(parts[1]);
            } else if (parts.length == 1) {
                seconds = Double.parseDouble(parts[0]);
            } else {
                return -1L;
            }
            long millis = Math.round(seconds * 1000.0);
            return negative ? -millis : millis;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    static String httpDate() {
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("GMT"));
        return format.format(new Date());
    }

    static String formatSpeed(float speed) {
        if (Math.abs(speed - Math.round(speed)) < 0.001f) {
            return String.valueOf(Math.round(speed));
        }
        return String.valueOf(speed);
    }
}
