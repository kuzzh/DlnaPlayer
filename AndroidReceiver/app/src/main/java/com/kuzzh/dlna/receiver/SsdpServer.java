package com.kuzzh.dlna.receiver;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;

final class SsdpServer {
    private static final String TAG = "DlnaReceiver";
    private static final String SSDP_ADDRESS = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final long NOTIFY_INTERVAL_MS = 30000L;

    private static final String[] ALL_TYPES = new String[]{
            "upnp:rootdevice",
            Upnp.DEVICE_TYPE,
            Upnp.AVT_SERVICE_TYPE,
            Upnp.CM_SERVICE_TYPE,
            Upnp.RC_SERVICE_TYPE
    };

    private final Context context;
    private final String uuid;
    private final int httpPort;
    private volatile boolean running;
    private volatile MulticastSocket socket;
    private Thread thread;
    private WifiManager.MulticastLock multicastLock;

    SsdpServer(Context context, String uuid, int httpPort) {
        this.context = context.getApplicationContext();
        this.uuid = uuid;
        this.httpPort = httpPort;
    }

    void start() {
        if (running) {
            return;
        }
        acquireMulticastLock();
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                runLoop();
            }
        }, "dlna-ssdp");
        thread.start();
    }

    void stop() {
        running = false;
        MulticastSocket current = socket;
        if (current != null) {
            try {
                current.close();
            } catch (Exception ignored) {
            }
        }
        WifiManager.MulticastLock lock = multicastLock;
        if (lock != null && lock.isHeld()) {
            try {
                lock.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("DlnaReceiver");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "MulticastLock failed: " + e.getMessage());
        }
    }

    private void runLoop() {
        MulticastSocket localSocket = null;
        try {
            localSocket = new MulticastSocket(null);
            localSocket.setReuseAddress(true);
            localSocket.bind(new InetSocketAddress(SSDP_PORT));
            socket = localSocket;

            InetAddress group = InetAddress.getByName(SSDP_ADDRESS);
            try {
                localSocket.setTimeToLive(4);
            } catch (Exception ignored) {
            }
            localSocket.setSoTimeout(1000);
            boolean joined = false;
            boolean joinFailureLogged = false;
            long nextJoinAt = 0L;
            long nextNotifyAt = 0L;
            byte[] buffer = new byte[8192];
            while (running) {
                long now = System.currentTimeMillis();
                if (!joined) {
                    // 开机进入桌面时网络可能尚未就绪，持续重试组播组加入直到拿到可用 IPv4。
                    if (now >= nextJoinAt) {
                        joined = tryJoinGroup(localSocket, group);
                        nextJoinAt = now + 2000L;
                        if (joined) {
                            Log.i(TAG, "SSDP listening on " + SSDP_PORT + " joined=true");
                            nextNotifyAt = 0L;
                            joinFailureLogged = false;
                        } else if (!joinFailureLogged) {
                            Log.w(TAG, "SSDP waiting for a usable network");
                            joinFailureLogged = true;
                        }
                    }
                    if (!joined) {
                        try {
                            Thread.sleep(200L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                }
                try {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    localSocket.receive(packet);
                    handlePacket(localSocket, packet);
                } catch (SocketTimeoutException ignored) {
                } catch (IOException e) {
                    if (!running) {
                        break;
                    }
                    Log.d(TAG, "SSDP receive: " + e.getMessage());
                }
                now = System.currentTimeMillis();
                if (now >= nextNotifyAt) {
                    sendNotify("ssdp:alive");
                    nextNotifyAt = now + NOTIFY_INTERVAL_MS;
                }
            }
        } catch (Exception e) {
            if (running) {
                Log.e(TAG, "SSDP server failed", e);
            }
        } finally {
            sendNotify("ssdp:byebye");
            if (localSocket != null) {
                try {
                    localSocket.close();
                } catch (Exception ignored) {
                }
            }
            socket = null;
        }
    }

    private boolean tryJoinGroup(MulticastSocket localSocket, InetAddress group) {
        boolean joined = false;
        try {
            for (NetworkInterface networkInterface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!networkInterface.isUp() || networkInterface.isLoopback() || !networkInterface.supportsMulticast()) {
                    continue;
                }
                boolean hasIpv4 = false;
                for (InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress()) {
                        hasIpv4 = true;
                        break;
                    }
                }
                if (!hasIpv4) {
                    continue;
                }
                try {
                    localSocket.joinGroup(new InetSocketAddress(group, SSDP_PORT), networkInterface);
                    joined = true;
                } catch (Exception ignored) {
                }
            }
            if (!joined) {
                try {
                    localSocket.joinGroup(group);
                    joined = true;
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            Log.d(TAG, "SSDP join retry failed: " + e.getMessage());
        }
        return joined;
    }

    private void handlePacket(MulticastSocket localSocket, DatagramPacket packet) {
        String request = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.ISO_8859_1);
        String upper = request.toUpperCase(Locale.US);
        if (!upper.startsWith("M-SEARCH")) {
            return;
        }
        String st = headerValue(request, "ST");
        if (st == null || st.isEmpty()) {
            st = "ssdp:all";
        }
        sendResponses(localSocket, packet.getAddress(), packet.getPort(), st);
    }

    private static String headerValue(String message, String name) {
        String prefix = name + ":";
        for (String line : message.split("\r\n")) {
            if (line.length() >= prefix.length()
                    && line.substring(0, prefix.length()).equalsIgnoreCase(prefix)) {
                return line.substring(prefix.length()).trim();
            }
        }
        return null;
    }

    private void sendResponses(MulticastSocket localSocket, InetAddress targetAddress, int targetPort, String st) {
        if ("ssdp:all".equalsIgnoreCase(st) || "ssdp:all".equals(st)) {
            sendSearchResponse(localSocket, targetAddress, targetPort, "upnp:rootdevice");
            sendSearchResponse(localSocket, targetAddress, targetPort, uuid);
            for (String type : ALL_TYPES) {
                if (!"upnp:rootdevice".equals(type)) {
                    sendSearchResponse(localSocket, targetAddress, targetPort, type);
                }
            }
            return;
        }
        if (st.equalsIgnoreCase(uuid)) {
            sendSearchResponse(localSocket, targetAddress, targetPort, uuid);
            return;
        }
        for (String type : ALL_TYPES) {
            if (type.equalsIgnoreCase(st)) {
                sendSearchResponse(localSocket, targetAddress, targetPort, type);
                return;
            }
        }
    }

    private String location() {
        return "http://" + NetworkUtils.getLocalIpAddress() + ":" + httpPort + "/description.xml";
    }

    private String usnFor(String type) {
        if ("upnp:rootdevice".equals(type)) {
            return uuid + "::upnp:rootdevice";
        }
        if (type.equalsIgnoreCase(uuid)) {
            return uuid;
        }
        return uuid + "::" + type;
    }

    private void sendSearchResponse(MulticastSocket localSocket, InetAddress address, int port, String type) {
        try {
            String message = "HTTP/1.1 200 OK\r\n"
                    + "CACHE-CONTROL: max-age=1800\r\n"
                    + "DATE: " + Upnp.httpDate() + "\r\n"
                    + "EXT:\r\n"
                    + "LOCATION: " + location() + "\r\n"
                    + "SERVER: " + Upnp.SERVER + "\r\n"
                    + "ST: " + type + "\r\n"
                    + "USN: " + usnFor(type) + "\r\n"
                    + "BOOTID.UPNP.ORG: 1\r\n"
                    + "CONFIGID.UPNP.ORG: 1\r\n"
                    + "\r\n";
            byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
            localSocket.send(new DatagramPacket(bytes, bytes.length, address, port));
        } catch (Exception e) {
            Log.d(TAG, "SSDP response failed: " + e.getMessage());
        }
    }

    private void sendNotify(String nts) {
        MulticastSocket localSocket = socket;
        if (localSocket == null) {
            return;
        }
        try {
            InetAddress group = InetAddress.getByName(SSDP_ADDRESS);
            for (String type : ALL_TYPES) {
                String message = "NOTIFY * HTTP/1.1\r\n"
                        + "HOST: " + SSDP_ADDRESS + ":" + SSDP_PORT + "\r\n"
                        + "CACHE-CONTROL: max-age=1800\r\n"
                        + "LOCATION: " + location() + "\r\n"
                        + "NT: " + type + "\r\n"
                        + "NTS: " + nts + "\r\n"
                        + "SERVER: " + Upnp.SERVER + "\r\n"
                        + "USN: " + usnFor(type) + "\r\n"
                        + "BOOTID.UPNP.ORG: 1\r\n"
                        + "CONFIGID.UPNP.ORG: 1\r\n"
                        + "\r\n";
                byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
                localSocket.send(new DatagramPacket(bytes, bytes.length, group, SSDP_PORT));
            }
            String uuidMessage = "NOTIFY * HTTP/1.1\r\n"
                    + "HOST: " + SSDP_ADDRESS + ":" + SSDP_PORT + "\r\n"
                    + "CACHE-CONTROL: max-age=1800\r\n"
                    + "LOCATION: " + location() + "\r\n"
                    + "NT: " + uuid + "\r\n"
                    + "NTS: " + nts + "\r\n"
                    + "SERVER: " + Upnp.SERVER + "\r\n"
                    + "USN: " + uuid + "\r\n"
                    + "BOOTID.UPNP.ORG: 1\r\n"
                    + "CONFIGID.UPNP.ORG: 1\r\n"
                    + "\r\n";
            byte[] uuidBytes = uuidMessage.getBytes(StandardCharsets.UTF_8);
            localSocket.send(new DatagramPacket(uuidBytes, uuidBytes.length, group, SSDP_PORT));
        } catch (Exception e) {
            if (running) {
                Log.d(TAG, "SSDP notify " + nts + " failed: " + e.getMessage());
            }
        }
    }
}
