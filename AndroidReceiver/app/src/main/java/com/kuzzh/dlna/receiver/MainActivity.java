package com.kuzzh.dlna.receiver;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

import com.google.android.exoplayer2.ui.PlayerView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
            uiHandler.postDelayed(this, 1000L);
        }
    };

    private PlayerView playerView;
    private View idlePanel;
    private View nowBar;
    private TextView idleDeviceName;
    private TextView idleAddress;
    private TextView statusText;
    private TextView clockTime;
    private TextView clockDate;
    private TextView weatherText;
    private final SimpleDateFormat clockTimeFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat clockDateFormat = new SimpleDateFormat("yyyy年M月d日 EEEE", Locale.CHINA);

    private DmrController controller;
    private GenaManager genaManager;
    private DmrHttpServer httpServer;
    private SsdpServer ssdpServer;
    private String uuid;
    private String lastMediaKey;
    private String lastTransportState;
    private ScheduledThreadPoolExecutor weatherExecutor;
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
        updateClock();
        startWeather();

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
            idlePanel.setVisibility(View.VISIBLE);
            lastMediaKey = null;
            lastTransportState = snapshot.transportState;
            updateIdleInfo();
            return;
        }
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
