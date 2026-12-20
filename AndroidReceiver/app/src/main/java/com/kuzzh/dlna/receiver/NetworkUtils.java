package com.kuzzh.dlna.receiver;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Locale;

final class NetworkUtils {
    private NetworkUtils() {
    }

    static String getLocalIpAddress() {
        String best = null;
        int bestScore = -1;
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.US);
                if (name.startsWith("dummy") || name.contains("rmnet") || name.startsWith("tun")
                        || name.contains("p2p") || name.startsWith("sit") || name.startsWith("ip6")) {
                    continue;
                }
                for (InetAddress address : Collections.list(nif.getInetAddresses())) {
                    if (!(address instanceof Inet4Address) || address.isLoopbackAddress() || address.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = address.getHostAddress();
                    int score = 0;
                    if (ip.startsWith("192.168.")) {
                        score += 40;
                    } else if (ip.startsWith("10.")) {
                        score += 30;
                    } else if (ip.startsWith("172.")) {
                        score += 20;
                    }
                    if (name.startsWith("eth") || name.startsWith("wlan") || name.startsWith("en")) {
                        score += 10;
                    }
                    if (name.startsWith("wlan")) {
                        score += 2;
                    }
                    if (score > bestScore) {
                        best = ip;
                        bestScore = score;
                    }
                }
            }
        } catch (Exception ignored) {
            // 枚举失败时退回 loopback，只影响展示，不影响后续重试。
        }
        return best == null ? "127.0.0.1" : best;
    }
}
