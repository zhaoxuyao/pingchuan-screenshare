package com.pingchuan.screenshare.core;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.pingchuan.screenshare.core.TestKit.*;

/**
 * UDP 发现测试：ReceiverDiscovery 应答 + busy 标志 + 忽略垃圾包；SenderDiscovery 回环扫描；
 * 无接收端时不抛异常；close 释放端口；DiscoveredDevice 值语义。
 */
public final class DiscoveryTests {

    private DiscoveryTests() {
    }

    public static void runAll() throws Exception {
        receiverRepliesAndBusyFlag();
        receiverIgnoresGarbage();
        receiverBadBusySupplierFallsBackToNotBusy();
        senderDiscoveryLoopback();
        senderDiscoveryFindsBusyDevice();
        senderDiscoveryWithoutReceiver();
        receiverCloseReleasesPort();
        discoveredDeviceValueSemantics();
    }

    // ------------------------------------------------------------------

    /** 发送发现包并等待回复；无回复返回 null。 */
    private static String pingOnce(DatagramSocket probe, int port, String payload, int timeoutMs) throws Exception {
        byte[] data = payload.getBytes(StandardCharsets.UTF_8);
        probe.send(new DatagramPacket(data, data.length, InetAddress.getByName("127.0.0.1"), port));
        byte[] buf = new byte[2048];
        DatagramPacket reply = new DatagramPacket(buf, buf.length);
        probe.setSoTimeout(timeoutMs);
        try {
            probe.receive(reply);
            return new String(reply.getData(), reply.getOffset(), reply.getLength(), StandardCharsets.UTF_8);
        } catch (SocketTimeoutException e) {
            return null;
        }
    }

    /** 发现线程异步绑定端口：重试到收到回复为止（最多约 3 秒）。 */
    private static String pingUntilReply(DatagramSocket probe, int port, String payload) throws Exception {
        for (int i = 0; i < 30; i++) {
            String r = pingOnce(probe, port, payload, 250);
            if (r != null) {
                return r;
            }
            sleep(80);
        }
        return null;
    }

    static void receiverRepliesAndBusyFlag() throws Exception {
        int udp = freeUdpPort();
        AtomicBoolean busy = new AtomicBoolean(false);
        ReceiverDiscovery rd = new ReceiverDiscovery(udp, 8989, "小明的手机", busy::get);
        rd.start();
        rd.start(); // 幂等
        try (DatagramSocket probe = new DatagramSocket()) {
            String reply = pingUntilReply(probe, udp, Protocol.encodeDiscover());
            check(reply != null, "receiver should reply to discovery ping on 127.0.0.1 (port " + udp + ")");
            check(reply.endsWith("\n"), "HERE reply ends with newline: " + reply);
            Protocol.Here here = Protocol.parseHere(reply);
            checkEq("小明的手机", here.name, "HERE name");
            checkEq(8989, here.port, "HERE tcp port");
            check(!here.busy, "HERE busy=false initially");

            // busy 标志实时反映 supplier
            busy.set(true);
            String reply2 = pingUntilReply(probe, udp, Protocol.encodeDiscover());
            check(reply2 != null, "receiver should reply again");
            Protocol.Here here2 = Protocol.parseHere(reply2);
            check(here2.busy, "HERE busy=true after supplier set");
            checkEq("小明的手机", here2.name, "name stable");

            // 带空白/CRLF 的发现包（trim 后比较）也接受
            busy.set(false);
            String reply3 = pingUntilReply(probe, udp, "  PINGCHUAN_DISCOVER_V1\r\n");
            check(reply3 != null, "trimmed discover accepted");
            check(!Protocol.parseHere(reply3).busy, "busy=false again");
        } finally {
            rd.close();
            rd.close(); // 幂等
        }
    }

    static void receiverIgnoresGarbage() throws Exception {
        int udp = freeUdpPort();
        ReceiverDiscovery rd = new ReceiverDiscovery(udp, 8989, "Test", () -> false);
        rd.start();
        try (DatagramSocket probe = new DatagramSocket()) {
            check(pingUntilReply(probe, udp, Protocol.encodeDiscover()) != null, "receiver up");
            // 非发现包不应有回复（只消耗一次 250ms 超时）
            check(pingOnce(probe, udp, "HELLO 1 YQ==\n", 250) == null, "HELLO must not trigger HERE");
            check(pingOnce(probe, udp, "PINGCHUAN_DISCOVER_V2\n", 250) == null, "wrong version ignored");
            check(pingOnce(probe, udp, "PINGCHUAN_HERE_V1|YQ==|8989|0\n", 250) == null, "HERE is not a ping");
            check(pingOnce(probe, udp, "", 250) == null, "empty datagram ignored");
            // 垃圾包之后仍能正常应答
            check(pingOnce(probe, udp, Protocol.encodeDiscover(), 1000) != null, "still replies after garbage");
        } finally {
            rd.close();
        }
    }

    static void receiverBadBusySupplierFallsBackToNotBusy() throws Exception {
        int udp = freeUdpPort();
        AtomicInteger calls = new AtomicInteger();
        ReceiverDiscovery rd = new ReceiverDiscovery(udp, 8989, null, () -> {
            calls.incrementAndGet();
            throw new IllegalStateException("UI bug");
        });
        rd.start();
        try (DatagramSocket probe = new DatagramSocket()) {
            String reply = pingUntilReply(probe, udp, Protocol.encodeDiscover());
            check(reply != null, "receiver replies even if busySupplier throws");
            Protocol.Here here = Protocol.parseHere(reply);
            checkEq("", here.name, "null device name → empty");
            check(!here.busy, "throwing supplier → busy=false");
            check(calls.get() >= 1, "supplier consulted");
        } finally {
            rd.close();
        }
        // null supplier
        int udp2 = freeUdpPort();
        ReceiverDiscovery rd2 = new ReceiverDiscovery(udp2, 8989, "NullSupplier", null);
        rd2.start();
        try (DatagramSocket probe = new DatagramSocket()) {
            String reply = pingUntilReply(probe, udp2, Protocol.encodeDiscover());
            check(reply != null, "receiver with null supplier replies");
            check(!Protocol.parseHere(reply).busy, "null supplier → busy=false");
        } finally {
            rd2.close();
        }
    }

    static void senderDiscoveryLoopback() throws Exception {
        int udp = freeUdpPort();
        ReceiverDiscovery rd = new ReceiverDiscovery(udp, 8989, "回环测试设备", () -> false);
        rd.start();
        try (DatagramSocket probe = new DatagramSocket()) {
            check(pingUntilReply(probe, udp, Protocol.encodeDiscover()) != null, "receiver ready");
        }
        try {
            SenderDiscovery sd = new SenderDiscovery(udp, 8989);
            long t0 = System.currentTimeMillis();
            List<DiscoveredDevice> devices = sd.scan(2000);
            long elapsed = System.currentTimeMillis() - t0;
            check(elapsed >= 1500 && elapsed < 6000, "scan blocks for roughly durationMs, was " + elapsed);
            check(devices != null, "scan never returns null");
            DiscoveredDevice found = null;
            for (DiscoveredDevice d : devices) {
                if ("127.0.0.1".equals(d.host) && d.port == 8989) {
                    check(found == null, "loopback device deduped (only once): " + devices);
                    found = d;
                }
            }
            check(found != null, "SenderDiscovery must discover loopback receiver; got " + devices);
            checkEq("回环测试设备", found.name, "discovered name");
            check(!found.busy, "discovered busy=false");
            // 去重键是 host:port。接收端绑定通配地址时，探测经由 127.0.0.1 与本机各网卡广播发出，
            // 回包源地址会不同（同一台机器表现为多个 host:port），这是允许的；但同一 host:port 只能出现一次。
            java.util.Set<String> keys = new java.util.HashSet<>();
            for (DiscoveredDevice d : devices) {
                check(keys.add(d.host + ":" + d.port), "duplicate host:port in scan result: " + devices);
                check(d.port > 0 && d.port <= 65535, "valid port: " + d);
                check(d.name != null && !d.name.isEmpty(), "name present: " + d);
            }
            check(found.key().equals("127.0.0.1:8989"), "loopback entry key");
        } finally {
            rd.close();
        }
    }

    static void senderDiscoveryFindsBusyDevice() throws Exception {
        int udp = freeUdpPort();
        ReceiverDiscovery rd = new ReceiverDiscovery(udp, 9100, "BusyDevice", () -> true);
        rd.start();
        try (DatagramSocket probe = new DatagramSocket()) {
            check(pingUntilReply(probe, udp, Protocol.encodeDiscover()) != null, "receiver ready");
        }
        try {
            List<DiscoveredDevice> devices = new SenderDiscovery(udp, 8989).scan(1500);
            DiscoveredDevice found = null;
            for (DiscoveredDevice d : devices) {
                if ("127.0.0.1".equals(d.host)) {
                    found = d;
                }
            }
            check(found != null, "busy device discovered: " + devices);
            checkEq("BusyDevice", found.name, "busy device name");
            checkEq(9100, found.port, "busy device port from HERE (not local default)");
            check(found.busy, "busy flag true");
        } finally {
            rd.close();
        }
    }

    static void senderDiscoveryWithoutReceiver() throws Exception {
        int deadUdp = freeUdpPort();
        SenderDiscovery sd = new SenderDiscovery(deadUdp, 8989);
        List<DiscoveredDevice> devices = sd.scan(900);
        check(devices != null && devices.isEmpty(), "no receiver → empty list, no exception: " + devices);
        // duration 0：仍应安全返回
        List<DiscoveredDevice> d2 = sd.scan(0);
        check(d2 != null, "scan(0) returns a list");
        // 再次扫描正常
        List<DiscoveredDevice> d3 = sd.scan(600);
        check(d3 != null && d3.isEmpty(), "repeat scan ok");
    }

    static void receiverCloseReleasesPort() throws Exception {
        int udp = freeUdpPort();
        ReceiverDiscovery rd = new ReceiverDiscovery(udp, 8989, "First", () -> false);
        rd.start();
        try (DatagramSocket probe = new DatagramSocket()) {
            check(pingUntilReply(probe, udp, Protocol.encodeDiscover()) != null, "first receiver up");
            rd.close();
            // 关闭后不再应答（等待线程退出）
            sleep(500);
            probe.setSoTimeout(300);
            String after = pingOnce(probe, udp, Protocol.encodeDiscover(), 300);
            check(after == null, "closed receiver must not reply, got: " + after);

            // 端口可被新实例重新绑定（证明 released）
            ReceiverDiscovery rd2 = new ReceiverDiscovery(udp, 8989, "Second", () -> false);
            rd2.start();
            try {
                String reply = pingUntilReply(probe, udp, Protocol.encodeDiscover());
                check(reply != null, "new receiver can bind the same UDP port after close");
                checkEq("Second", Protocol.parseHere(reply).name, "new receiver name");
            } finally {
                rd2.close();
            }
        }
    }

    static void discoveredDeviceValueSemantics() {
        DiscoveredDevice a = new DiscoveredDevice("A", "192.168.1.5", 8989, false);
        DiscoveredDevice b = new DiscoveredDevice("B-renamed", "192.168.1.5", 8989, true);
        DiscoveredDevice c = new DiscoveredDevice("A", "192.168.1.5", 9000, false);
        DiscoveredDevice d = new DiscoveredDevice("A", "192.168.1.6", 8989, false);
        check(a.equals(b), "equals by host:port regardless of name/busy");
        checkEq(a.hashCode(), b.hashCode(), "hashCode by host:port");
        check(!a.equals(c), "different port not equal");
        check(!a.equals(d), "different host not equal");
        check(!a.equals(null), "not equal null");
        check(!a.equals("x"), "not equal other type");
        checkEq("192.168.1.5:8989", a.key(), "key");
        checkContains(a.toString(), "192.168.1.5", "toString contains host");
        checkEq("", new DiscoveredDevice(null, "h", 1, false).name, "null name → empty");
        checkEq("", new DiscoveredDevice("n", null, 1, false).host, "null host → empty");
    }
}
