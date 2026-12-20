package com.kuzzh.dlna.receiver;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.ExoPlayer;
import com.google.android.exoplayer2.MediaItem;
import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.PlaybackParameters;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.util.MimeTypes;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class DmrController {
    private static final String TAG = "DlnaReceiver";

    interface UiListener {
        void onControllerChanged(Snapshot snapshot);
    }

    interface EventListener {
        void onTransportStateChanged(Snapshot snapshot);

        void onPlaybackEnded(Snapshot snapshot);
    }

    static final class Snapshot {
        public String uri = "";
        public String metadata = "";
        public String title = "";
        public String transportState = "NO_MEDIA_PRESENT";
        public String transportStatus = "OK";
        public String speed = "1";
        public String duration = "0:00:00";
        public String relTime = "0:00:00";
        public long durationMs;
        public long positionMs;
        public int volume;
        public boolean muted;
        public boolean buffering;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExoPlayer player;

    private String currentUri = "";
    private String metadata = "";
    private String title = "";
    private String preparedUri;
    private long pendingSeekMs = -1L;
    private float speed = 1.0f;
    private int volume = 60;
    private boolean muted = false;

    private volatile UiListener uiListener;
    private volatile EventListener eventListener;

    DmrController(Context context) {
        player = new ExoPlayer.Builder(context.getApplicationContext()).build();
        player.setHandleAudioBecomingNoisy(true);
        try {
            player.setWakeMode(C.WAKE_MODE_NETWORK);
        } catch (Exception e) {
            Log.w(TAG, "setWakeMode failed", e);
        }
        player.setVolume(volume / 100.0f);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int playbackState) {
                if (playbackState == Player.STATE_ENDED) {
                    preparedUri = null;
                    pendingSeekMs = -1L;
                    Snapshot snapshot = snapshotInternal();
                    EventListener listener = eventListener;
                    if (listener != null) {
                        listener.onPlaybackEnded(snapshot);
                    }
                    UiListener ui = uiListener;
                    if (ui != null) {
                        ui.onControllerChanged(snapshot);
                    }
                } else {
                    notifyStateChangedInternal();
                }
            }

            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                notifyStateChangedInternal();
            }

            @Override
            public void onPlaybackParametersChanged(PlaybackParameters playbackParameters) {
                notifyStateChangedInternal();
            }

            @Override
            public void onPlayerError(PlaybackException error) {
                Log.e(TAG, "playback error: " + error.getErrorCodeName() + " " + error.getMessage(), error);
                preparedUri = null;
                notifyStateChangedInternal();
            }
        });
    }

    ExoPlayer getPlayer() {
        return player;
    }

    void setUiListener(UiListener listener) {
        uiListener = listener;
    }

    void setEventListener(EventListener listener) {
        eventListener = listener;
    }

    private <T> T callOnMain(Callable<T> callable) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return callable.call();
        }
        FutureTask<T> task = new FutureTask<>(callable);
        mainHandler.post(task);
        try {
            return task.get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            throw new IllegalStateException("播放器响应超时");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }

    void setAvTransportUri(final String uri, final String meta) throws Exception {
        callOnMain(new Callable<Void>() {
            @Override
            public Void call() {
                player.stop();
                player.clearMediaItems();
                player.setPlaybackParameters(PlaybackParameters.DEFAULT);
                currentUri = uri == null ? "" : uri.trim();
                metadata = meta == null ? "" : meta;
                title = extractTitle(metadata, currentUri);
                preparedUri = null;
                pendingSeekMs = -1L;
                speed = 1.0f;
                notifyStateChangedInternal();
                return null;
            }
        });
    }

    void play(final float requestedSpeed) throws Exception {
        callOnMain(new Callable<Void>() {
            @Override
            public Void call() {
                if (currentUri.isEmpty()) {
                    throw new IllegalStateException("未设置媒体地址");
                }
                float targetSpeed = requestedSpeed;
                if (Float.isNaN(targetSpeed) || targetSpeed <= 0f) {
                    targetSpeed = 1.0f;
                }
                speed = Math.max(0.25f, Math.min(4.0f, targetSpeed));
                int state = player.getPlaybackState();
                if (!currentUri.equals(preparedUri) || state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
                    player.setMediaItem(buildMediaItem(currentUri, metadata));
                    preparedUri = currentUri;
                    if (pendingSeekMs >= 0L) {
                        player.seekTo(pendingSeekMs);
                        pendingSeekMs = -1L;
                    }
                    player.setPlaybackParameters(new PlaybackParameters(speed));
                    // 先置 playWhenReady 再 prepare，避免短暂出现 PAUSED_PLAYBACK 状态事件
                    player.setPlayWhenReady(true);
                    player.prepare();
                } else {
                    player.setPlaybackParameters(new PlaybackParameters(speed));
                    player.setPlayWhenReady(true);
                }
                notifyStateChangedInternal();
                return null;
            }
        });
    }

    void pause() throws Exception {
        callOnMain(new Callable<Void>() {
            @Override
            public Void call() {
                player.setPlayWhenReady(false);
                notifyStateChangedInternal();
                return null;
            }
        });
    }

    void stop() throws Exception {
        callOnMain(new Callable<Void>() {
            @Override
            public Void call() {
                player.setPlayWhenReady(false);
                player.stop();
                preparedUri = null;
                pendingSeekMs = -1L;
                notifyStateChangedInternal();
                return null;
            }
        });
    }

    void seek(final long positionMs) throws Exception {
        callOnMain(new Callable<Void>() {
            @Override
            public Void call() {
                if (currentUri.isEmpty()) {
                    throw new IllegalStateException("未设置媒体地址");
                }
                long target = Math.max(0L, positionMs);
                long duration = safeDuration();
                if (duration > 0L && target > duration) {
                    target = duration;
                }
                if (player.getPlaybackState() == Player.STATE_IDLE) {
                    pendingSeekMs = target;
                } else {
                    player.seekTo(target);
                    pendingSeekMs = -1L;
                }
                return null;
            }
        });
    }

    void setVolume(final int percent) throws Exception {
        callOnMain(new Callable<Void>() {
            @Override
            public Void call() {
                volume = Math.max(0, Math.min(100, percent));
                applyVolume();
                return null;
            }
        });
    }

    void setMute(final boolean mute) throws Exception {
        callOnMain(new Callable<Void>() {
            @Override
            public Void call() {
                muted = mute;
                applyVolume();
                return null;
            }
        });
    }

    private void applyVolume() {
        player.setVolume(muted ? 0.0f : volume / 100.0f);
    }

    Snapshot getSnapshot() throws Exception {
        return callOnMain(new Callable<Snapshot>() {
            @Override
            public Snapshot call() {
                return snapshotInternal();
            }
        });
    }

    Snapshot snapshotOnMainThread() {
        return snapshotInternal();
    }

    private Snapshot snapshotInternal() {
        Snapshot snapshot = new Snapshot();
        snapshot.uri = currentUri;
        snapshot.metadata = metadata;
        snapshot.title = title;
        snapshot.volume = volume;
        snapshot.muted = muted;
        snapshot.speed = Upnp.formatSpeed(speed);

        int playbackState = player.getPlaybackState();
        snapshot.buffering = playbackState == Player.STATE_BUFFERING;

        String transportState;
        if (currentUri.isEmpty()) {
            transportState = "NO_MEDIA_PRESENT";
        } else if (playbackState == Player.STATE_ENDED) {
            transportState = "STOPPED";
        } else if (player.getPlayWhenReady() && playbackState != Player.STATE_IDLE) {
            transportState = "PLAYING";
        } else if (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) {
            transportState = "PAUSED_PLAYBACK";
        } else {
            transportState = "STOPPED";
        }
        snapshot.transportState = transportState;

        long duration = 0L;
        long position = 0L;
        if (playbackState != Player.STATE_IDLE) {
            duration = safeDuration();
            position = Math.max(0L, player.getCurrentPosition());
            if (duration > 0L && position > duration) {
                position = duration;
            }
        } else if (pendingSeekMs > 0L) {
            position = pendingSeekMs;
        }
        snapshot.durationMs = duration;
        snapshot.positionMs = position;
        snapshot.duration = Upnp.formatTime(duration);
        snapshot.relTime = Upnp.formatTime(position);
        return snapshot;
    }

    private long safeDuration() {
        long duration = player.getDuration();
        return (duration == C.TIME_UNSET || duration < 0L) ? 0L : duration;
    }

    private static MediaItem buildMediaItem(String uri, String metadata) {
        MediaItem.Builder builder = new MediaItem.Builder().setUri(uri);
        String lowerUri = uri.toLowerCase(java.util.Locale.US);
        String lowerMeta = metadata == null ? "" : metadata.toLowerCase(java.util.Locale.US);
        String mimeType = null;
        if (lowerUri.contains(".m3u8") || lowerMeta.contains("mpegurl") || lowerMeta.contains("m3u8")) {
            mimeType = MimeTypes.APPLICATION_M3U8;
        } else if (lowerUri.contains(".mpd") || lowerMeta.contains("dash+xml")) {
            mimeType = MimeTypes.APPLICATION_MPD;
        }
        if (mimeType != null) {
            builder.setMimeType(mimeType);
        }
        return builder.build();
    }

    private static String extractTitle(String metadata, String uri) {
        if (metadata != null && !metadata.isEmpty()) {
            Matcher matcher = Pattern.compile("(?is)<dc:title[^>]*>(.*?)</dc:title>").matcher(metadata);
            if (matcher.find()) {
                String value = Upnp.unescapeXml(matcher.group(1)).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
            Matcher plain = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(metadata);
            if (plain.find()) {
                String value = Upnp.unescapeXml(plain.group(1)).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        if (uri != null && !uri.isEmpty()) {
            try {
                String segment = Uri.parse(uri).getLastPathSegment();
                if (segment != null && !segment.isEmpty()) {
                    return Uri.decode(segment);
                }
            } catch (Exception ignored) {
            }
            return uri;
        }
        return "";
    }

    private void notifyStateChangedInternal() {
        Snapshot snapshot = snapshotInternal();
        EventListener listener = eventListener;
        if (listener != null) {
            listener.onTransportStateChanged(snapshot);
        }
        UiListener ui = uiListener;
        if (ui != null) {
            ui.onControllerChanged(snapshot);
        }
    }

    void release() {
        try {
            callOnMain(new Callable<Void>() {
                @Override
                public Void call() {
                    player.release();
                    return null;
                }
            });
        } catch (Exception e) {
            Log.w(TAG, "release failed", e);
        }
        mainHandler.removeCallbacksAndMessages(null);
    }
}
