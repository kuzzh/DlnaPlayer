package com.kuzzh.dlna.receiver;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

final class WeatherClient {
    private static final String TAG = "DlnaReceiver";
    private static final String ENDPOINT = "http://wttr.in/?format=j1";
    private static final String IP_API_ENDPOINT = "http://ip-api.com/json";
    private static final String IP_INFO_ENDPOINT = "http://ipinfo.io/json";
    private static final String CIP_CC_ENDPOINT = "http://cip.cc/";
    private static final String IPIP_ENDPOINT = "http://myip.ipip.net/";

    private static final class IpInfo {
        String city = "";
        String query = "";
    }

    private WeatherClient() {
    }

    static String fetchLine() throws Exception {
        // wttr.in 自带 IP 定位曾把本机宽带段标到外省小地点位，改走第三方坐标定位后按坐标查询，失败再回退旧方式。
        try {
            IpInfo ip = fetchIpInfo();
            if (ip != null && !ip.query.isEmpty()) {
                return parse(get("http://wttr.in/" + ip.query + "?format=j1", 15000), ip.city);
            }
        } catch (Exception ignored) {
        }
        return parse(get(ENDPOINT, 10000), "");
    }

    private static IpInfo fetchIpInfo() throws Exception {
        // 电视在国内网络直连，国外定位接口可能连不上还慢，按国内服务优先、国外接口兜底的顺序定位。
        IpInfo domestic = fetchDomesticCity();
        if (domestic != null) {
            return domestic;
        }
        try {
            JSONObject json = new JSONObject(get(IP_API_ENDPOINT, 10000));
            if ("success".equals(json.optString("status", ""))) {
                double lat = json.optDouble("lat", Double.NaN);
                double lon = json.optDouble("lon", Double.NaN);
                if (!Double.isNaN(lat) && !Double.isNaN(lon)) {
                    IpInfo info = new IpInfo();
                    info.city = json.optString("city", "").trim();
                    info.query = String.format(Locale.US, "%f,%f", lat, lon);
                    return info;
                }
            }
        } catch (Exception ignored) {
            Log.w(TAG, "ip-api geo failed: " + ignored.getMessage());
        }
        try {
            JSONObject json = new JSONObject(get(IP_INFO_ENDPOINT, 10000));
            IpInfo info = new IpInfo();
            info.city = json.optString("city", "").trim();
            info.query = json.optString("loc", "").trim();
            return info.query.isEmpty() ? null : info;
        } catch (Exception e) {
            Log.w(TAG, "ipinfo geo failed: " + e.getMessage());
            return null;
        }
    }

    private static IpInfo fetchDomesticCity() {
        try {
            String city = parseCipCc(get(CIP_CC_ENDPOINT, 10000));
            if (!city.isEmpty()) {
                return cityInfo(city);
            }
        } catch (Exception e) {
            Log.w(TAG, "cip.cc geo failed: " + e.getMessage());
        }
        try {
            String city = parseIpip(get(IPIP_ENDPOINT, 10000));
            if (!city.isEmpty()) {
                return cityInfo(city);
            }
        } catch (Exception e) {
            Log.w(TAG, "ipip geo failed: " + e.getMessage());
        }
        return null;
    }

    private static IpInfo cityInfo(String city) throws Exception {
        IpInfo info = new IpInfo();
        info.city = city;
        info.query = URLEncoder.encode(city, "UTF-8");
        return info;
    }

    private static String parseCipCc(String body) {
        for (String line : body.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("地址")) {
                int colon = trimmed.indexOf(':');
                if (colon < 0) {
                    colon = trimmed.indexOf('：');
                }
                if (colon >= 0) {
                    String[] parts = trimmed.substring(colon + 1).trim().split("\\s+");
                    if (parts.length >= 2) {
                        String city = parts[parts.length - 1];
                        return "未知".equals(city) ? "" : city;
                    }
                }
            }
        }
        return "";
    }

    private static String parseIpip(String body) {
        int index = body.indexOf("来自于");
        if (index < 0) {
            return "";
        }
        String segment = body.substring(index)
                .replace("来自于：", "")
                .replace("来自于:", "")
                .trim();
        String[] parts = segment.split("\\s+");
        // 返回格式为“国家 省份 城市 运营商”，城市固定在第三段。
        if (parts.length >= 3) {
            String city = parts[2];
            return "未知".equals(city) ? "" : city;
        }
        return "";
    }

    private static String get(String urlText, int readTimeoutMs) throws Exception {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(urlText);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(readTimeoutMs);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "DlnaReceiver/1.0");
            connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("Weather HTTP " + code);
            }
            String body;
            try (InputStream input = connection.getInputStream()) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
                StringBuilder text = new StringBuilder();
                char[] buffer = new char[4096];
                int count;
                while ((count = reader.read(buffer)) != -1) {
                    text.append(buffer, 0, count);
                }
                body = text.toString();
            }
            return body;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String parse(String body, String cityOverride) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONArray conditions = root.getJSONArray("current_condition");
        if (conditions.length() == 0) {
            throw new IOException("Weather response has no current condition");
        }
        JSONObject current = conditions.getJSONObject(0);
        String temperature = current.optString("temp_C", "").trim();
        if (temperature.isEmpty()) {
            throw new IOException("Weather response has no temperature");
        }
        String weatherCode = current.optString("weatherCode", "").trim();
        String english = "";
        JSONArray descriptions = current.optJSONArray("weatherDesc");
        if (descriptions != null && descriptions.length() > 0) {
            english = descriptions.optJSONObject(0) == null ? "" : descriptions.optJSONObject(0).optString("value", "").trim();
        }

        String city = cityOverride == null ? "" : cityOverride.trim();
        JSONArray areas = root.optJSONArray("nearest_area");
        if (city.isEmpty() && areas != null && areas.length() > 0) {
            JSONObject area = areas.optJSONObject(0);
            if (area != null) {
                city = firstValue(area.optJSONArray("areaName"));
            }
        }
        String description = describe(weatherCode, english);
        if (city.isEmpty()) {
            return description + " " + temperature + "°C";
        }
        return city + " · " + description + " " + temperature + "°C";
    }

    private static String firstValue(JSONArray values) {
        if (values == null || values.length() == 0) {
            return "";
        }
        JSONObject item = values.optJSONObject(0);
        return item == null ? "" : item.optString("value", "").trim();
    }

    private static String describe(String code, String fallback) {
        switch (code) {
            case "113":
                return "晴";
            case "116":
                return "局部多云";
            case "119":
                return "多云";
            case "122":
                return "阴";
            case "143":
            case "248":
            case "260":
                return "雾";
            case "149":
                return "霾";
            case "176":
            case "263":
            case "266":
            case "293":
                return "毛毛雨";
            case "296":
            case "353":
                return "小雨";
            case "299":
            case "302":
                return "中雨";
            case "305":
            case "308":
            case "356":
            case "359":
                return "大雨";
            case "179":
            case "182":
            case "185":
            case "317":
            case "320":
                return "雨夹雪";
            case "200":
            case "386":
            case "389":
                return "雷阵雨";
            case "227":
            case "230":
            case "323":
            case "326":
            case "329":
            case "332":
            case "335":
            case "338":
            case "368":
            case "371":
            case "374":
            case "377":
                return "雪";
            case "350":
                return "冰粒";
            case "362":
            case "365":
                return "雨夹雪";
            case "392":
            case "395":
                return "雷雪";
            default:
                return fallback.isEmpty() ? "天气" : fallback;
        }
    }
}
