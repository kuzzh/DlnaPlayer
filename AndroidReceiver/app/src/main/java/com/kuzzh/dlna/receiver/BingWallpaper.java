package com.kuzzh.dlna.receiver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

final class BingWallpaper {
    // 国内版当日图接口，返回当日图片地址与标题，图片本身由必应 CDN 提供。
    private static final String API_URL = "https://cn.bing.com/HPImageArchive.aspx?format=js&idx=0&n=1&mkt=zh-CN";
    private static final String IMAGE_BASE = "https://cn.bing.com";
    private static final long MAX_IMAGE_BYTES = 12L * 1024 * 1024;

    static final class Info {
        String startDate = "";
        String title = "";
        String imageUrl = "";
    }

    private BingWallpaper() {
    }

    static Info fetchToday() throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(API_URL).openConnection();
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(10000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "DlnaReceiver/1.3");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + connection.getResponseCode());
            }
            StringBuilder text = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buffer = new char[2048];
                int count;
                while ((count = reader.read(buffer)) != -1) {
                    text.append(buffer, 0, count);
                    if (text.length() > 65536) {
                        throw new IOException("bing response too large");
                    }
                }
            }
            JSONObject root = new JSONObject(text.toString());
            JSONArray images = root.optJSONArray("images");
            if (images == null || images.length() == 0) {
                throw new IOException("bing response has no image");
            }
            JSONObject first = images.optJSONObject(0);
            if (first == null) {
                throw new IOException("bing response has no image");
            }
            Info info = new Info();
            info.startDate = first.optString("startdate", "").trim();
            info.title = first.optString("title", "").trim();
            String url = first.optString("url", "").trim();
            if (url.startsWith("/")) {
                url = IMAGE_BASE + url;
            }
            // 电视按 1080p 全屏展示，统一取 1920x1080 源图，避免 1366x768 版本被拉伸发虚。
            info.imageUrl = url.replace("_1366x768", "_1920x1080");
            if (info.startDate.isEmpty() || info.imageUrl.isEmpty()) {
                throw new IOException("bing image info incomplete");
            }
            return info;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    static void download(String imageUrl, File dest) throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(imageUrl).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(20000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "DlnaReceiver/1.3");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + connection.getResponseCode());
            }
            long total = 0;
            try (InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(dest)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    total += count;
                    if (total > MAX_IMAGE_BYTES) {
                        throw new IOException("wallpaper too large");
                    }
                }
                output.flush();
            }
            if (total <= 0) {
                throw new IOException("empty wallpaper");
            }
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
