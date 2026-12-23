package com.kuzzh.dlna.receiver;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;
import android.util.Log;
import android.widget.ProgressBar;
import android.widget.Toast;

import androidx.core.content.FileProvider;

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

final class UpdateManager {
    private static final String TAG = "DlnaReceiver";
    // 进程内只检查一次，避免 HOME 任务切换或重复 onCreate 反复弹窗打扰。
    private static boolean sChecked;

    private static final class UpdateInfo {
        int versionCode;
        String versionName = "";
        String apkUrl = "";
        String changelog = "";
    }

    private final Activity activity;
    private final Handler uiHandler;

    UpdateManager(Activity activity, Handler uiHandler) {
        this.activity = activity;
        this.uiHandler = uiHandler;
    }

    void checkOnce() {
        synchronized (UpdateManager.class) {
            if (sChecked) {
                return;
            }
            sChecked = true;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // 开机进桌面时网络可能正在连接，先给桌面落稳的时间再发检查请求。
                    Thread.sleep(1500L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                final UpdateInfo info;
                try {
                    info = fetchLatest();
                } catch (Exception e) {
                    Log.w(TAG, "update check failed: " + e.getMessage());
                    return;
                }
                if (info == null || info.versionCode <= currentVersionCode()) {
                    return;
                }
                Log.i(TAG, "update available: " + info.versionName + " (" + info.versionCode + ")");
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        showUpdateDialog(info);
                    }
                });
            }
        }, "dlna-update-check").start();
    }

    private UpdateInfo fetchLatest() throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(Upnp.UPDATE_INFO_URL).openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(8000);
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
                        throw new IOException("update info too large");
                    }
                }
            }
            JSONObject json = new JSONObject(text.toString());
            UpdateInfo info = new UpdateInfo();
            info.versionCode = json.optInt("versionCode", 0);
            info.versionName = json.optString("versionName", "").trim();
            info.apkUrl = json.optString("apkUrl", "").trim();
            info.changelog = json.optString("changelog", "").trim();
            if (info.versionCode <= 0 || info.apkUrl.isEmpty()) {
                return null;
            }
            return info;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private int currentVersionCode() {
        try {
            PackageInfo info = activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0);
            return info.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private boolean isAlive() {
        if (activity.isFinishing()) {
            return false;
        }
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1 || !activity.isDestroyed();
    }

    private void showUpdateDialog(final UpdateInfo info) {
        if (!isAlive()) {
            return;
        }
        StringBuilder message = new StringBuilder("DLNA 接收器新版本 ");
        message.append(info.versionName.isEmpty() ? String.valueOf(info.versionCode) : info.versionName);
        if (!info.changelog.isEmpty()) {
            message.append("\n\n").append(info.changelog);
        }
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("发现新版本")
                .setMessage(message.toString())
                .setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        startUpdate(info);
                    }
                })
                .setNegativeButton("稍后再说", null)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                // 遥控器操作时直接聚焦到确认按钮，避免焦点落在标题上无法选择。
                AlertDialog alert = (AlertDialog) d;
                if (alert.getButton(AlertDialog.BUTTON_POSITIVE) != null) {
                    alert.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
                }
            }
        });
        dialog.show();
    }

    private void startUpdate(final UpdateInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            showInstallPermissionDialog();
            return;
        }
        download(info);
    }

    private void showInstallPermissionDialog() {
        if (!isAlive()) {
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("需要安装权限")
                .setMessage("请允许 DLNA 接收器安装未知应用，返回后再次启动即可检查更新。")
                .setPositiveButton("去设置", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName()));
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try {
                            activity.startActivity(intent);
                        } catch (Exception e) {
                            Log.w(TAG, "open install settings failed: " + e.getMessage());
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                AlertDialog alert = (AlertDialog) d;
                if (alert.getButton(AlertDialog.BUTTON_POSITIVE) != null) {
                    alert.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
                }
            }
        });
        dialog.show();
    }

    private void download(final UpdateInfo info) {
        if (!isAlive()) {
            return;
        }
        final ProgressBar progressBar = new ProgressBar(activity, null,
                android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("正在下载更新")
                .setView(progressBar)
                .setCancelable(false)
                .create();
        dialog.show();

        final File target = new File(activity.getCacheDir(), "DlnaReceiver-update.apk");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    downloadToFile(info.apkUrl, target, progressBar);
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            dialog.dismiss();
                            installApk(target);
                        }
                    });
                } catch (Exception e) {
                    Log.w(TAG, "update download failed: " + e.getMessage());
                    if (target.exists()) {
                        // 残缺包交给系统安装必然失败，先删掉避免下次误用。
                        target.delete();
                    }
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            dialog.dismiss();
                            showErrorDialog("更新下载失败，请检查网络后重试。");
                        }
                    });
                }
            }
        }, "dlna-update-download").start();
    }

    private void downloadToFile(String apkUrl, final File target, final ProgressBar progressBar)
            throws Exception {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(apkUrl).openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(15000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "DlnaReceiver/1.3");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + connection.getResponseCode());
            }
            final long total = connection.getContentLength();
            if (total > 0) {
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        progressBar.setIndeterminate(false);
                        progressBar.setMax(100);
                        progressBar.setProgress(0);
                    }
                });
            }
            long downloaded = 0;
            long lastPosted = -1;
            try (InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(target)) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                    downloaded += count;
                    if (total > 0) {
                        final int percent = (int) (downloaded * 100 / total);
                        // 进度回调若逐块发送会灌满主线程消息队列，按百分比变化节流。
                        if (percent != lastPosted) {
                            lastPosted = percent;
                            uiHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    progressBar.setProgress(percent);
                                }
                            });
                        }
                    }
                }
                output.flush();
            }
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private void installApk(File apk) {
        if (!isAlive()) {
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "open installer failed: " + e.getMessage());
            showErrorDialog("无法打开安装程序，请稍后重试。");
        }
    }

    private void showErrorDialog(String message) {
        if (!isAlive()) {
            return;
        }
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
    }
}
