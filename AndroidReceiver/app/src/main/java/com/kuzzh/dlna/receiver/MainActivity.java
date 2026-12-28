package com.kuzzh.dlna.receiver;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.google.android.exoplayer2.ui.PlayerView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity implements DmrController.UiListener {
    private static final String TAG = "DlnaReceiver";
    private static final long NOW_BAR_HIDE_DELAY_MS = 10000L;
    private static final long WEATHER_REFRESH_MS = 30L * 60L * 1000L;
    private static final long WEATHER_RETRY_MS = 60L * 1000L;
    private static MainActivity sCurrent;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable addressRefresher = new Runnable() {
        @Override
        public void run() {
            updateIdleInfo();
            uiHandler.postDelayed(this, 2000L);
        }
    };
    private final Runnable nowBarHider = new Runnable() {
        @Override
        public void run() {
            nowBar.setVisibility(View.GONE);
        }
    };
    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            updateClock();
            checkWallpaperDate();
            updateProgress();
            uiHandler.postDelayed(this, 1000L);
        }
    };

    private PlayerView playerView;
    private View idlePanel;
    private View nowBar;
    private ImageView wallpaperImage;
    private View wallpaperScrim;
    private TextView wallpaperCaption;
    private TextView idleDeviceName;
    private TextView idleAddress;
    private TextView statusText;
    private TextView clockTime;
    private TextView clockDate;
    private TextView weatherText;
    private TextView versionText;
    private View progressBarContainer;
    private TextView currentTimeText;
    private TextView durationTimeText;
    private ProgressBar playbackProgress;
    private final SimpleDateFormat clockTimeFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat clockDateFormat = new SimpleDateFormat("yyyy年M月d日 EEEE", Locale.CHINA);
    private final SimpleDateFormat wallpaperDateFormat = new SimpleDateFormat("yyyyMMdd", Locale.US);

    private DmrController controller;
    private GenaManager genaManager;
    private DmrHttpServer httpServer;
    private SsdpServer ssdpServer;
    private String uuid;
    private String lastMediaKey;
    private String lastTransportState;
    private ScheduledThreadPoolExecutor weatherExecutor;
    private ScheduledThreadPoolExecutor wallpaperExecutor;
    private final AtomicBoolean wallpaperFetching = new AtomicBoolean(false);
    private Bitmap currentWallpaper;
    private String lastTickerDate;
    private long lastPositionMs = -1L;
    private long progressVisibleUntilMs;
    private String lastProgressUri;
    private boolean showingHome = true;
    private volatile boolean destroyed;
    private boolean weatherLoaded;
    private boolean receiverStopped;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MainActivity previous = sCurrent;
        sCurrent = this;
        if (previous != null && previous != this) {
            // HOME 与普通启动可能落在不同任务，系统会短暂保留两个实例；先释放旧实例占用的端口和播放器。
            previous.stopReceiver();
            if (previous.getTaskId() != getTaskId()) {
                previous.finishAndRemoveTask();
            }
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(Color.BLACK);
            getWindow().setNavigationBarColor(Color.BLACK);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams attributes = getWindow().getAttributes();
            attributes.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(attributes);
        }
        setContentView(R.layout.activity_main);

        playerView = (PlayerView) findViewById(R.id.player_view);
        idlePanel = findViewById(R.id.idle_panel);
        nowBar = findViewById(R.id.now_bar);
        idleDeviceName = (TextView) findViewById(R.id.idle_device_name);
        idleAddress = (TextView) findViewById(R.id.idle_address);
        statusText = (TextView) findViewById(R.id.status_text);
        clockTime = (TextView) findViewById(R.id.clock_time);
        clockDate = (TextView) findViewById(R.id.clock_date);
        weatherText = (TextView) findViewById(R.id.weather_text);
        wallpaperImage = (ImageView) findViewById(R.id.wallpaper_image);
        wallpaperScrim = findViewById(R.id.wallpaper_scrim);
        wallpaperCaption = (TextView) findViewById(R.id.wallpaper_caption);
        versionText = (TextView) findViewById(R.id.version_text);
        progressBarContainer = findViewById(R.id.progress_bar_container);
        currentTimeText = (TextView) findViewById(R.id.current_time_text);
        durationTimeText = (TextView) findViewById(R.id.duration_time_text);
        playbackProgress = (ProgressBar) findViewById(R.id.playback_progress);
        try {
            PackageInfo packageInfo = getPackageManager().getPackageInfo(getPackageName(), 0);
            versionText.setText("版本 " + packageInfo.versionName);
        } catch (Exception e) {
            versionText.setText("");
        }
        updateClock();
        lastTickerDate = wallpaperDateFormat.format(new Date());
        startWeather();
        startWallpaper();

        uuid = Upnp.getDeviceUuid(this);
        controller = new DmrController(this);
        controller.setUiListener(this);
        playerView.setPlayer(controller.getPlayer());

        genaManager = new GenaManager(controller);
        controller.setEventListener(genaManager);
        try {
            httpServer = new DmrHttpServer(this, controller, genaManager, uuid, Upnp.HTTP_PORT);
            httpServer.start();
            ssdpServer = new SsdpServer(this, uuid, Upnp.HTTP_PORT);
            ssdpServer.start();
        } catch (Exception e) {
            Log.e(TAG, "Failed to start receiver", e);
        }
        updateIdleInfo();
        onControllerChanged(controller.snapshotOnMainThread());
        new UpdateManager(this, uiHandler).checkOnce();
    }

    private void updateIdleInfo() {
        if (idleDeviceName == null || idleAddress == null) {
            return;
        }
        idleDeviceName.setText(Upnp.friendlyName());
        idleAddress.setText("http://" + NetworkUtils.getLocalIpAddress() + ":" + Upnp.HTTP_PORT + "/description.xml");
    }

    @Override
    public void onControllerChanged(final DmrController.Snapshot snapshot) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    onControllerChanged(snapshot);
                }
            });
            return;
        }
        boolean hasMedia = snapshot.uri != null && !snapshot.uri.isEmpty();
        boolean home = !hasMedia || "STOPPED".equals(snapshot.transportState);
        if (home) {
            uiHandler.removeCallbacks(nowBarHider);
            nowBar.setVisibility(View.GONE);
            playerView.setVisibility(View.GONE);
            progressBarContainer.setVisibility(View.GONE);
            idlePanel.setVisibility(View.VISIBLE);
            showingHome = true;
            updateCaptionVisibility();
            lastMediaKey = null;
            lastTransportState = snapshot.transportState;
            updateIdleInfo();
            return;
        }
        showingHome = false;
        wallpaperCaption.setVisibility(View.GONE);
        idlePanel.setVisibility(View.GONE);
        playerView.setVisibility(View.VISIBLE);
        String label;
        if (snapshot.buffering && "PLAYING".equals(snapshot.transportState)) {
            label = "缓冲中…";
        } else if ("PLAYING".equals(snapshot.transportState)) {
            label = "正在播放";
        } else if ("PAUSED_PLAYBACK".equals(snapshot.transportState)) {
            label = "已暂停";
        } else {
            label = "已停止";
        }
        String title = snapshot.title == null || snapshot.title.isEmpty() ? snapshot.uri : snapshot.title;
        statusText.setText(label + " · " + title);

        String mediaKey = snapshot.uri + "\u0000" + snapshot.title;
        boolean playing = "PLAYING".equals(snapshot.transportState);
        if (playing) {
            // 播放中只在进入播放或切换视频时短暂提示，避免状态回调重置计时导致标题常驻。
            boolean showBriefly = !"PLAYING".equals(lastTransportState) || !mediaKey.equals(lastMediaKey);
            if (showBriefly) {
                uiHandler.removeCallbacks(nowBarHider);
                nowBar.setVisibility(View.VISIBLE);
                uiHandler.postDelayed(nowBarHider, NOW_BAR_HIDE_DELAY_MS);
            }
        } else {
            uiHandler.removeCallbacks(nowBarHider);
            nowBar.setVisibility(View.VISIBLE);
        }
        lastMediaKey = mediaKey;
        lastTransportState = snapshot.transportState;
        updateProgress();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersive();
        uiHandler.removeCallbacks(addressRefresher);
        uiHandler.post(addressRefresher);
        uiHandler.removeCallbacks(clockTicker);
        uiHandler.post(clockTicker);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(addressRefresher);
        uiHandler.removeCallbacks(clockTicker);
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override
    public void onBackPressed() {
        if (isDefaultHome()) {
            return;
        }
        super.onBackPressed();
    }

    private boolean isDefaultHome() {
        Intent homeIntent = new Intent(Intent.ACTION_MAIN);
        homeIntent.addCategory(Intent.CATEGORY_HOME);
        ResolveInfo info = getPackageManager().resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY);
        return info != null && info.activityInfo != null
                && getPackageName().equals(info.activityInfo.packageName)
                && getClass().getName().equals(info.activityInfo.name);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersive();
        }
    }

    private void applyImmersive() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                togglePlayback();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                resumePlayback();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                pausePlayback();
                return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                stopPlayback();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                seekRelative(-10000L);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                seekRelative(10000L);
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    private void togglePlayback() {
        try {
            DmrController.Snapshot snapshot = controller.snapshotOnMainThread();
            if (snapshot.uri.isEmpty()) {
                return;
            }
            if ("PLAYING".equals(snapshot.transportState)) {
                controller.pause();
            } else {
                controller.play(1.0f);
            }
        } catch (Exception e) {
            Log.w(TAG, "toggle failed", e);
        }
    }

    private void resumePlayback() {
        try {
            DmrController.Snapshot snapshot = controller.snapshotOnMainThread();
            if (!snapshot.uri.isEmpty()) {
                controller.play(1.0f);
            }
        } catch (Exception e) {
            Log.w(TAG, "resume failed", e);
        }
    }

    private void pausePlayback() {
        try {
            DmrController.Snapshot snapshot = controller.snapshotOnMainThread();
            if (!snapshot.uri.isEmpty()) {
                controller.pause();
            }
        } catch (Exception e) {
            Log.w(TAG, "pause failed", e);
        }
    }

    private void stopPlayback() {
        try {
            DmrController.Snapshot snapshot = controller.snapshotOnMainThread();
            if (!snapshot.uri.isEmpty()) {
                controller.stop();
            }
        } catch (Exception e) {
            Log.w(TAG, "stop failed", e);
        }
    }

    private void seekRelative(long deltaMs) {
        try {
            DmrController.Snapshot snapshot = controller.snapshotOnMainThread();
            if (snapshot.uri.isEmpty()) {
                return;
            }
            long target = Math.max(0L, snapshot.positionMs + deltaMs);
            if (snapshot.durationMs > 0L) {
                target = Math.min(snapshot.durationMs, target);
            }
            controller.seek(target);
        } catch (Exception e) {
            Log.w(TAG, "seek failed", e);
        }
    }

    private void updateClock() {
        Date now = new Date();
        clockTime.setText(clockTimeFormat.format(now));
        clockDate.setText(clockDateFormat.format(now));
    }

    private void updateProgress() {
        if (controller == null || progressBarContainer == null) {
            return;
        }
        DmrController.Snapshot snapshot = controller.snapshotOnMainThread();
        boolean hasMedia = snapshot.uri != null && !snapshot.uri.isEmpty();
        boolean home = !hasMedia || "STOPPED".equals(snapshot.transportState);
        if (home) {
            progressBarContainer.setVisibility(View.GONE);
            lastPositionMs = -1L;
            progressVisibleUntilMs = 0L;
            lastProgressUri = null;
            return;
        }
        long duration = Math.max(0L, snapshot.durationMs);
        long position = Math.max(0L, snapshot.positionMs);
        if (duration > 0L && position > duration) {
            position = duration;
        }
        if (!snapshot.uri.equals(lastProgressUri)) {
            lastProgressUri = snapshot.uri;
            lastPositionMs = -1L;
            progressVisibleUntilMs = 0L;
        }
        long now = SystemClock.uptimeMillis();
        // 播放位置跳变超过 3 秒即视为一次快进/快退，短暂显示进度条后按常规播放器那样自动隐藏。
        if (lastPositionMs >= 0L && Math.abs(position - lastPositionMs) > 3000L) {
            progressVisibleUntilMs = now + 3000L;
        }
        boolean paused = "PAUSED_PLAYBACK".equals(snapshot.transportState);
        boolean show = paused || now < progressVisibleUntilMs;
        progressBarContainer.setVisibility(show ? View.VISIBLE : View.GONE);
        lastPositionMs = position;
        if (!show) {
            return;
        }
        currentTimeText.setText(Upnp.formatTime(position));
        durationTimeText.setText(Upnp.formatTime(duration));
        if (duration > 0L) {
            playbackProgress.setMax((int) Math.min(duration, Integer.MAX_VALUE));
            playbackProgress.setProgress((int) position);
        } else {
            playbackProgress.setMax(1);
            playbackProgress.setProgress(0);
        }
    }

    private void startWeather() {
        weatherExecutor = new ScheduledThreadPoolExecutor(1);
        weatherExecutor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        weatherExecutor.execute(new Runnable() {
            @Override
            public void run() {
                refreshWeather();
            }
        });
    }

    private void refreshWeather() {
        boolean success = false;
        try {
            final String line = WeatherClient.fetchLine();
            success = true;
            Log.i(TAG, "weather: " + line);
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    weatherLoaded = true;
                    weatherText.setText(line);
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "weather fetch failed: " + e.getMessage());
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed && !weatherLoaded) {
                        weatherText.setText(R.string.weather_unavailable);
                    }
                }
            });
        }
        if (!destroyed) {
            try {
                weatherExecutor.schedule(new Runnable() {
                    @Override
                    public void run() {
                        refreshWeather();
                    }
                }, success ? WEATHER_REFRESH_MS : WEATHER_RETRY_MS, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ignored) {
            }
        }
    }

    private File wallpaperFile() {
        return new File(getCacheDir(), "wallpaper.jpg");
    }

    private SharedPreferences wallpaperPrefs() {
        return getSharedPreferences("dlna_receiver", MODE_PRIVATE);
    }

    private void startWallpaper() {
        wallpaperExecutor = new ScheduledThreadPoolExecutor(1);
        wallpaperExecutor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        if (!wallpaperFetching.compareAndSet(false, true)) {
            return;
        }
        try {
            wallpaperExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        applyCachedWallpaper();
                        refreshWallpaperFromNetwork();
                    } finally {
                        wallpaperFetching.set(false);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            wallpaperFetching.set(false);
        }
    }

    private void queueWallpaperRefresh() {
        if (wallpaperExecutor == null || destroyed) {
            return;
        }
        if (!wallpaperFetching.compareAndSet(false, true)) {
            return;
        }
        try {
            wallpaperExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        refreshWallpaperFromNetwork();
                    } finally {
                        wallpaperFetching.set(false);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            wallpaperFetching.set(false);
        }
    }

    private void checkWallpaperDate() {
        String today = wallpaperDateFormat.format(new Date());
        if (lastTickerDate == null) {
            lastTickerDate = today;
            return;
        }
        if (!today.equals(lastTickerDate)) {
            lastTickerDate = today;
            // 跨日后桌面仍开着时也要换图，不能只在下次启动才刷新。
            queueWallpaperRefresh();
        }
    }

    private void applyCachedWallpaper() {
        File file = wallpaperFile();
        if (!file.exists() || file.length() <= 0) {
            return;
        }
        String title = wallpaperPrefs().getString("wallpaper_title", "");
        Bitmap bitmap = decodeSampled(file);
        if (bitmap != null) {
            postWallpaper(bitmap, title);
        }
    }

    private void refreshWallpaperFromNetwork() {
        try {
            BingWallpaper.Info info = BingWallpaper.fetchToday();
            SharedPreferences prefs = wallpaperPrefs();
            String savedDate = prefs.getString("wallpaper_date", "");
            File file = wallpaperFile();
            boolean sameDay = info.startDate.equals(savedDate) && file.exists() && file.length() > 0;
            if (!sameDay) {
                File temp = new File(getCacheDir(), "wallpaper.jpg.tmp");
                // 先完整下载到临时文件再替换，下载中断不会毁掉正在显示的旧壁纸。
                BingWallpaper.download(info.imageUrl, temp);
                if (file.exists()) {
                    file.delete();
                }
                if (!temp.renameTo(file)) {
                    temp.delete();
                    throw new IllegalStateException("save wallpaper failed");
                }
                prefs.edit()
                        .putString("wallpaper_date", info.startDate)
                        .putString("wallpaper_title", info.title)
                        .apply();
            }
            Bitmap bitmap = decodeSampled(file);
            if (bitmap != null) {
                postWallpaper(bitmap, info.title);
            }
            Log.i(TAG, "wallpaper: " + info.startDate + " " + info.title);
        } catch (Exception e) {
            Log.w(TAG, "wallpaper fetch failed: " + e.getMessage());
        }
    }

    private Bitmap decodeSampled(File file) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null;
            }
            int reqWidth = Math.min(getResources().getDisplayMetrics().widthPixels, 1920);
            int reqHeight = Math.min(getResources().getDisplayMetrics().heightPixels, 1080);
            // 老电视内存有限，按接近屏幕的尺寸采样解码，避免整图解码溢出。
            int sampleSize = 1;
            while (bounds.outHeight / (sampleSize * 2) >= reqHeight
                    && bounds.outWidth / (sampleSize * 2) >= reqWidth) {
                sampleSize *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sampleSize;
            return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        } catch (Exception e) {
            Log.w(TAG, "wallpaper decode failed: " + e.getMessage());
            return null;
        }
    }

    private void postWallpaper(final Bitmap bitmap, final String title) {
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    bitmap.recycle();
                    return;
                }
                Bitmap previous = currentWallpaper;
                currentWallpaper = bitmap;
                wallpaperImage.setImageBitmap(bitmap);
                wallpaperImage.setVisibility(View.VISIBLE);
                wallpaperScrim.setVisibility(View.VISIBLE);
                wallpaperCaption.setText(title == null ? "" : title);
                updateCaptionVisibility();
                if (previous != null && previous != bitmap) {
                    previous.recycle();
                }
            }
        });
    }

    private void updateCaptionVisibility() {
        if (wallpaperCaption == null) {
            return;
        }
        CharSequence text = wallpaperCaption.getText();
        boolean visible = showingHome && text != null && text.length() > 0;
        wallpaperCaption.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    @Override
    protected void onDestroy() {
        if (sCurrent == this) {
            sCurrent = null;
        }
        stopReceiver();
        super.onDestroy();
    }

    private void stopReceiver() {
        if (receiverStopped) {
            return;
        }
        receiverStopped = true;
        destroyed = true;
        uiHandler.removeCallbacksAndMessages(null);
        if (weatherExecutor != null) {
            weatherExecutor.shutdownNow();
        }
        if (wallpaperExecutor != null) {
            wallpaperExecutor.shutdownNow();
        }
        if (currentWallpaper != null) {
            currentWallpaper.recycle();
            currentWallpaper = null;
        }
        if (controller != null) {
            controller.setUiListener(null);
        }
        if (httpServer != null) {
            httpServer.stop();
        }
        if (ssdpServer != null) {
            ssdpServer.stop();
        }
        if (genaManager != null) {
            genaManager.stop();
        }
        if (controller != null) {
            controller.setEventListener(null);
            controller.release();
        }
        if (playerView != null) {
            playerView.setPlayer(null);
        }
    }
}
