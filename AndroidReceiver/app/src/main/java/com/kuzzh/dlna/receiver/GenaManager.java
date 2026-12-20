package com.kuzzh.dlna.receiver;

import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class GenaManager implements DmrController.EventListener {
    private static final String TAG = "DlnaReceiver";

    private static final class Subscription {
        String sid;
        String service;
        volatile String callback;
        volatile long expiresAt;
        int nextSeq;
    }

    private final DmrController controller;
    private final Map<String, Subscription> subscriptions = new HashMap<>();
    private final ScheduledThreadPoolExecutor sender;

    GenaManager(DmrController controller) {
        this.controller = controller;
        this.sender = new ScheduledThreadPoolExecutor(1);
        this.sender.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    String subscribe(String service, String callbackHeader, String timeoutHeader, String sidHeader) {
        long now = System.currentTimeMillis();
        String callback = parseCallback(callbackHeader);
        long timeoutSeconds = parseTimeoutSeconds(timeoutHeader);
        synchronized (subscriptions) {
            cleanupExpired(now);
            if (sidHeader != null && !sidHeader.trim().isEmpty()) {
                Subscription existing = subscriptions.get(sidHeader.trim());
                if (existing == null) {
                    return null;
                }
                if (callback != null && !callback.isEmpty()) {
                    existing.callback = callback;
                }
                existing.expiresAt = now + timeoutSeconds * 1000L;
                return existing.sid;
            }
            if (callback == null || callback.isEmpty()) {
                return null;
            }
            Subscription subscription = new Subscription();
            subscription.sid = "uuid:" + UUID.randomUUID().toString();
            subscription.service = service;
            subscription.callback = callback;
            subscription.expiresAt = now + timeoutSeconds * 1000L;
            subscription.nextSeq = 0;
            subscriptions.put(subscription.sid, subscription);
            final Subscription created = subscription;
            // 留出时间让订阅方先保存 SUBSCRIBE 响应里的 SID，避免首个 NOTIFY 因 SID 尚未写入被丢弃。
            sender.schedule(new Runnable() {
                @Override
                public void run() {
                    sendInitialEvent(created);
                }
            }, 150L, TimeUnit.MILLISECONDS);
            return subscription.sid;
        }
    }

    boolean unsubscribe(String sid) {
        if (sid == null) {
            return false;
        }
        synchronized (subscriptions) {
            return subscriptions.remove(sid.trim()) != null;
        }
    }

    private void cleanupExpired(long now) {
        Iterator<Map.Entry<String, Subscription>> iterator = subscriptions.entrySet().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().getValue().expiresAt < now) {
                iterator.remove();
            }
        }
    }

    private static String parseCallback(String header) {
        if (header == null) {
            return null;
        }
        Matcher matcher = Pattern.compile("<([^>]+)>").matcher(header);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        String value = header.trim();
        return value.isEmpty() ? null : value;
    }

    private static long parseTimeoutSeconds(String header) {
        if (header != null) {
            Matcher matcher = Pattern.compile("Second-(\\d+)", Pattern.CASE_INSENSITIVE).matcher(header);
            if (matcher.find()) {
                try {
                    long seconds = Long.parseLong(matcher.group(1));
                    if (seconds > 0L) {
                        return seconds;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 1800L;
    }

    private void sendInitialEvent(Subscription subscription) {
        try {
            DmrController.Snapshot snapshot = controller.getSnapshot();
            if (Upnp.AVT_SERVICE_TYPE.equals(subscription.service)) {
                notifySubscription(subscription, propertySet(buildAvtEvent(snapshot, false)));
            } else if (Upnp.RC_SERVICE_TYPE.equals(subscription.service)) {
                notifySubscription(subscription, propertySet(buildRcsEvent(snapshot)));
            }
        } catch (Exception e) {
            Log.w(TAG, "initial GENA event failed", e);
        }
    }

    @Override
    public void onTransportStateChanged(final DmrController.Snapshot snapshot) {
        final String eventXml = buildAvtEvent(snapshot, false);
        sender.execute(new Runnable() {
            @Override
            public void run() {
                broadcastAvt(eventXml);
            }
        });
    }

    @Override
    public void onPlaybackEnded(final DmrController.Snapshot snapshot) {
        final String zeroTrackXml = buildAvtEvent(snapshot, true);
        final String stoppedXml = buildAvtEvent(snapshot, false);
        sender.execute(new Runnable() {
            @Override
            public void run() {
                // DlnaPlayer 依据“曲目信息归零 -> STOPPED”这一顺序判断自然播放结束并自动下一集。
                broadcastAvt(zeroTrackXml);
                try {
                    Thread.sleep(220L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                broadcastAvt(stoppedXml);
            }
        });
    }

    private void broadcastAvt(String eventXml) {
        String body = propertySet(eventXml);
        List<Subscription> targets = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (subscriptions) {
            cleanupExpired(now);
            for (Subscription subscription : subscriptions.values()) {
                if (Upnp.AVT_SERVICE_TYPE.equals(subscription.service)) {
                    targets.add(subscription);
                }
            }
        }
        for (Subscription subscription : targets) {
            notifySubscription(subscription, body);
        }
    }

    private static String propertySet(String eventXml) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">"
                + "<e:property><LastChange>" + Upnp.escapeXml(eventXml) + "</LastChange></e:property>"
                + "</e:propertyset>";
    }

    private static String buildAvtEvent(DmrController.Snapshot snapshot, boolean zeroTrackOnly) {
        StringBuilder xml = new StringBuilder(512);
        xml.append("<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\"><InstanceID val=\"0\">");
        if (zeroTrackOnly) {
            xml.append("<NumberOfTracks val=\"1\"/>");
            xml.append("<CurrentTrack val=\"1\"/>");
            xml.append("<CurrentMediaDuration val=\"00:00:00\"/>");
            xml.append("<CurrentTrackDuration val=\"00:00:00\"/>");
        } else {
            boolean hasMedia = snapshot.uri != null && !snapshot.uri.isEmpty();
            xml.append("<TransportState val=\"").append(Upnp.escapeXml(snapshot.transportState)).append("\"/>");
            xml.append("<TransportStatus val=\"OK\"/>");
            xml.append("<CurrentMediaDuration val=\"").append(Upnp.escapeXml(snapshot.duration)).append("\"/>");
            xml.append("<CurrentTrackDuration val=\"").append(Upnp.escapeXml(snapshot.duration)).append("\"/>");
            xml.append("<NumberOfTracks val=\"").append(hasMedia ? "1" : "0").append("\"/>");
            xml.append("<CurrentTrack val=\"").append(hasMedia ? "1" : "0").append("\"/>");
            xml.append("<CurrentSpeed val=\"").append(Upnp.escapeXml(snapshot.speed)).append("\"/>");
            xml.append("<TransportPlaySpeed val=\"").append(Upnp.escapeXml(snapshot.speed)).append("\"/>");
            xml.append("<CurrentTransportActions val=\"Play,Pause,Stop,Seek\"/>");
        }
        xml.append("</InstanceID></Event>");
        return xml.toString();
    }

    private static String buildRcsEvent(DmrController.Snapshot snapshot) {
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\"><InstanceID val=\"0\">"
                + "<PresetNameList val=\"FactoryDefaults\"/>"
                + "<Volume channel=\"Master\" val=\"" + snapshot.volume + "\"/>"
                + "<Mute channel=\"Master\" val=\"" + (snapshot.muted ? "1" : "0") + "\"/>"
                + "</InstanceID></Event>";
    }

    private void notifySubscription(Subscription subscription, String bodyXml) {
        if (subscription.expiresAt < System.currentTimeMillis()) {
            return;
        }
        String callback = subscription.callback;
        if (callback == null || callback.isEmpty()) {
            return;
        }
        Socket socket = null;
        try {
            URL url = new URL(callback);
            if (!"http".equalsIgnoreCase(url.getProtocol())) {
                return;
            }
            String host = url.getHost();
            int port = url.getPort() == -1 ? 80 : url.getPort();
            String path = url.getFile();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            String hostHeader = url.getPort() == -1 ? host : host + ":" + port;
            int seq = subscription.nextSeq++;
            byte[] body = bodyXml.getBytes(StandardCharsets.UTF_8);
            String header = "NOTIFY " + path + " HTTP/1.1\r\n"
                    + "HOST: " + hostHeader + "\r\n"
                    + "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n"
                    + "CONTENT-LENGTH: " + body.length + "\r\n"
                    + "NT: upnp:event\r\n"
                    + "NTS: upnp:propchange\r\n"
                    + "SID: " + subscription.sid + "\r\n"
                    + "SEQ: " + seq + "\r\n"
                    + "CONNECTION: close\r\n\r\n";
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 2500);
            socket.setSoTimeout(2500);
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
            // 对端 EventWebServer 只调用一次 Socket.Receive，单次写入可降低请求被拆成两段而解析失败的概率。
            byte[] headerBytes = header.getBytes(StandardCharsets.US_ASCII);
            byte[] packet = new byte[headerBytes.length + body.length];
            System.arraycopy(headerBytes, 0, packet, 0, headerBytes.length);
            System.arraycopy(body, 0, packet, headerBytes.length, body.length);
            out.write(packet);
            out.flush();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[256];
            in.read(buffer);
        } catch (Exception e) {
            Log.w(TAG, "GENA NOTIFY failed: " + callback + " " + e.getMessage());
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    void stop() {
        sender.shutdownNow();
        synchronized (subscriptions) {
            subscriptions.clear();
        }
    }
}
