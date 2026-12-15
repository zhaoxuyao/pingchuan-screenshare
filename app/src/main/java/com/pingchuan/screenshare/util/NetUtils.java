package com.pingchuan.screenshare.util;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 网络与设备信息工具。所有方法都不需要危险权限。
 */
public final class NetUtils {

    private static final Pattern IPV4 = Pattern.compile(
            "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");
    private static final Pattern HOST_NAME = Pattern.compile(
            "^[A-Za-z0-9]([A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?)*$");

    private NetUtils() {
    }

    /** 设备名称：优先系统设备名，其次厂商型号；保证非空且长度适中。 */
    public static String getDeviceName(Context ctx) {
        String name = null;
        try {
            if (ctx != null) {
                name = Settings.Global.getString(ctx.getContentResolver(), "device_name");
            }
        } catch (Throwable ignored) {
        }
        if (TextUtils.isEmpty(name)) {
            try {
                name = Settings.Secure.getString(ctx.getContentResolver(), "bluetooth_name");
            } catch (Throwable ignored) {
            }
        }
        if (TextUtils.isEmpty(name)) {
            name = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
            String model = Build.MODEL == null ? "" : Build.MODEL;
            if (model.toLowerCase(Locale.ROOT).startsWith(name.toLowerCase(Locale.ROOT))) {
                name = model;
            } else if (!name.isEmpty()) {
                name = name + " " + model;
            } else {
                name = model;
            }
        }
        if (TextUtils.isEmpty(name)) {
            name = "Android 设备";
        }
        name = name.trim().replace('\n', ' ').replace('\r', ' ');
        if (name.length() > 40) {
            name = name.substring(0, 40);
        }
        return name;
    }

    /** 当前设备的局域网 IPv4 地址（排除回环与蜂窝/VPN 网卡优先），首选地址排最前。 */
    public static List<String> getLocalIpv4Addresses() {
        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                while (ifaces.hasMoreElements()) {
                    NetworkInterface nif = ifaces.nextElement();
                    try {
                        if (!nif.isUp() || nif.isLoopback()) {
                            continue;
                        }
                    } catch (Throwable t) {
                        continue;
                    }
                    String lowerName = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
                    // 蜂窝 / VPN / 虚拟隧道地址对局域网投屏没有意义。
                    boolean likelyLan = lowerName.startsWith("wlan") || lowerName.startsWith("eth")
                            || lowerName.startsWith("ap") || lowerName.startsWith("swlan")
                            || lowerName.startsWith("softap") || lowerName.startsWith("wifi")
                            || lowerName.contains("wlan") || lowerName.contains("wifi");
                    boolean excluded = lowerName.startsWith("rmnet") || lowerName.startsWith("ccmni")
                            || lowerName.startsWith("tun") || lowerName.startsWith("ppp")
                            || lowerName.startsWith("dummy") || lowerName.startsWith("p2p")
                            || lowerName.startsWith("v4-") || lowerName.startsWith("sit");
                    if (excluded) {
                        continue;
                    }
                    Enumeration<InetAddress> addrs = nif.getInetAddresses();
                    while (addrs != null && addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (!(a instanceof Inet4Address)) {
                            continue;
                        }
                        if (a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) {
                            continue;
                        }
                        String ip = a.getHostAddress();
                        if (TextUtils.isEmpty(ip) || ip == null) {
                            continue;
                        }
                        if (likelyLan) {
                            if (!preferred.contains(ip)) preferred.add(ip);
                        } else {
                            if (!others.contains(ip)) others.add(ip);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // 只有一张网卡时（部分热点/模拟器命名特殊），也接受站点本地 IPv4 兜底。
        if (preferred.isEmpty() && others.isEmpty()) {
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                while (ifaces != null && ifaces.hasMoreElements()) {
                    NetworkInterface nif = ifaces.nextElement();
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    Enumeration<InetAddress> addrs = nif.getInetAddresses();
                    while (addrs != null && addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (a instanceof Inet4Address && a.isSiteLocalAddress() && !a.isLoopbackAddress()) {
                            String ip = a.getHostAddress();
                            if (ip != null && !others.contains(ip)) others.add(ip);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        List<String> out = new ArrayList<>(preferred);
        for (String ip : others) {
            if (!out.contains(ip)) out.add(ip);
        }
        // 小网段排序：192.168.x.x 最优先。
        Collections.sort(out, new Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                int ra = rank(a), rb = rank(b);
                if (ra != rb) return ra - rb;
                return a.compareTo(b);
            }
        });
        return out;
    }

    private static int rank(String ip) {
        if (ip == null) return 9;
        if (ip.startsWith("192.168.")) return 0;
        if (ip.startsWith("10.")) return 1;
        if (ip.startsWith("172.")) return 2;
        return 5;
    }

    public static String getPrimaryIpv4() {
        List<String> ips = getLocalIpv4Addresses();
        return ips.isEmpty() ? "0.0.0.0" : ips.get(0);
    }

    /** 各网卡的 IPv4 子网广播地址（用于 UDP 发现）。 */
    public static List<String> getSubnetBroadcasts() {
        Set<String> out = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                try {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                } catch (Throwable t) {
                    continue;
                }
                String lowerName = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
                if (lowerName.startsWith("rmnet") || lowerName.startsWith("ccmni")
                        || lowerName.startsWith("tun") || lowerName.startsWith("ppp")) {
                    continue;
                }
                for (InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    if (ia == null || ia.getBroadcast() == null) continue;
                    if (ia.getAddress() instanceof Inet4Address) {
                        String b = ia.getBroadcast().getHostAddress();
                        if (!TextUtils.isEmpty(b)) out.add(b);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return new ArrayList<>(out);
    }

    /** 手动输入容错：去掉协议头、路径、端口，返回纯 host。 */
    public static String normalizeHost(String input) {
        if (input == null) return "";
        String s = input.trim();
        if (s.isEmpty()) return "";
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        s = s.trim();
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end > 0) {
                s = s.substring(1, end);
            }
        } else {
            int firstColon = s.indexOf(':');
            if (firstColon >= 0 && firstColon == s.lastIndexOf(':')) {
                s = s.substring(0, firstColon);
            }
        }
        return s.trim();
    }

    /** 从 "ip" / "ip:port" 中解析端口；非法时返回 defaultPort。 */
    public static int parsePort(String input, int defaultPort) {
        if (input == null || input.trim().isEmpty()) return defaultPort;
        String s = input.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end > 0 && end + 1 < s.length() && s.charAt(end + 1) == ':') {
                try {
                    int p = Integer.parseInt(s.substring(end + 2).trim());
                    if (p >= 1 && p <= 65535) return p;
                } catch (Throwable ignored) {
                }
            }
            return defaultPort;
        }
        int firstColon = s.indexOf(':');
        if (firstColon > 0 && firstColon == s.lastIndexOf(':')) {
            try {
                int p = Integer.parseInt(s.substring(firstColon + 1).trim());
                if (p >= 1 && p <= 65535) return p;
            } catch (Throwable ignored) {
            }
        }
        return defaultPort;
    }

    /** 校验手动输入的 host：IPv4 或局域网主机名。 */
    public static boolean isValidHost(String host) {
        if (host == null) return false;
        String h = host.trim();
        if (h.isEmpty() || h.length() > 253) return false;
        if (IPV4.matcher(h).matches()) return true;
        if ("localhost".equalsIgnoreCase(h)) return true;
        return HOST_NAME.matcher(h).matches();
    }
}
