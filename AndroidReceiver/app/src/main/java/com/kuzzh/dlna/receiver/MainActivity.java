package com.kuzzh.dlna.receiver;

import android.app.Activity;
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

public class MainActivity extends Activity implements DmrController.UiListener {
    private static final String TAG = "DlnaReceiver";

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable addressRefresher = new Runnable() {
        @Override
        public void run() {
            updateIdleInfo();
            uiHandler.postDelayed(this, 2000L);
        }
    };

    private PlayerView playerView;
    private View idlePanel;
    private View nowBar;
    private TextView idleDeviceName;
    private TextView idleAddress;
    private TextView statusText;

    private DmrController controller;
    private GenaManager genaManager;
    private DmrHttpServer httpServer;
    private SsdpServer ssdpServer;
    private String uuid;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(Color.BLACK);
            getWindow().setNavigationBarColor(Color.BLACK);
        }
        setContentView(R.layout.activity_main);

        playerView = (PlayerView) findViewById(R.id.player_view);
        idlePanel = findViewById(R.id.idle_panel);
        nowBar = findViewById(R.id.now_bar);
        idleDeviceName = (TextView) findViewById(R.id.idle_device_name);
        idleAddress = (TextView) findViewById(R.id.idle_address);
        statusText = (TextView) findViewById(R.id.status_text);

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
        idlePanel.setVisibility(hasMedia ? View.GONE : View.VISIBLE);
        nowBar.setVisibility(hasMedia ? View.VISIBLE : View.GONE);
        if (!hasMedia) {
            updateIdleInfo();
            return;
        }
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
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersive();
        uiHandler.removeCallbacks(addressRefresher);
        uiHandler.post(addressRefresher);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(addressRefresher);
        super.onPause();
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

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacksAndMessages(null);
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
        super.onDestroy();
    }
}
