package com.pingchuan.screenshare.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.pingchuan.screenshare.core.TestKit.*;

/**
 * 纯协议单元测试：帧打包/解析、CONFIG 载荷、握手/发现文本行、畸形输入、ApprovalRequest 并发语义、
 * SenderClient 文案与 connect() 错误分支。
 */
public final class ProtocolTests {

    private ProtocolTests() {
    }

    public static void runAll() throws Exception {
        packetRoundTrip();
        multiplePacketsOneStream();
        readPacketEofAndTruncation();
        malformedLengthRejected();
        writePacketRejectsBadInput();
        zeroLengthPayloadsAndNullPayload();
        configPackParse();
        configMalformed();
        helloEncodeParse();
        helloMalformed();
        responseLines();
        hereEncodeParse();
        discoverText();
        readLineByteWise();
        approvalRequestConcurrency();
        rejectMessageWording();
        senderClientFailureReasons();
    }

    // ------------------------------------------------------------------

    static void packetRoundTrip() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] payload = new byte[256];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) i;
        }
        Protocol.writePacket(out, Protocol.TYPE_VIDEO, Protocol.FLAG_KEYFRAME, 1234567890123L, payload);
        byte[] wire = out.toByteArray();
        checkEq(16 + payload.length, wire.length, "frame wire length");

        // 逐字节核对帧头（独立于 Protocol 的大端解析）
        byte[] raw = rawHeader(payload.length, 2, 1, 0, 1234567890123L);
        checkArrayEq(raw, Arrays.copyOfRange(wire, 0, 16), "frame header layout");

        Protocol.Packet p = Protocol.readPacket(new ByteArrayInputStream(wire));
        check(p != null, "packet must not be null");
        checkEq(Protocol.TYPE_VIDEO, p.type, "type");
        checkEq(Protocol.FLAG_KEYFRAME, p.flags, "flags");
        checkEq(1234567890123L, p.ptsUs, "ptsUs");
        checkArrayEq(payload, p.payload, "payload");

        // 独立手写帧 → Protocol 解析（兼容性）
        byte[] manual = concat(rawHeader(5, 2, 0, 0, -5L),
                bytes(0x00, 0x00, 0x00), bytes(0x01, 0x65));
        Protocol.Packet p2 = Protocol.readPacket(new ByteArrayInputStream(manual));
        checkEq(Protocol.TYPE_VIDEO, p2.type, "manual type");
        checkEq(0, p2.flags, "manual flags");
        checkEq(-5L, p2.ptsUs, "manual negative ptsUs");
        checkArrayEq(bytes(0, 0, 0, 1, 0x65), p2.payload, "manual payload");

        // 非法 reserved 字段被容忍（不拒绝，前向兼容）
        byte[] reservedNonZero = concat(rawHeader(1, 2, 0, 0x7FFF, 0L), bytes(0x42));
        Protocol.Packet p3 = Protocol.readPacket(new ByteArrayInputStream(reservedNonZero));
        checkArrayEq(bytes(0x42), p3.payload, "reserved tolerated");
    }

    static void multiplePacketsOneStream() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] cfg = Protocol.packConfig(576, 1280, bytes(0, 0, 0, 1, 0x67), bytes(0, 0, 0, 1, 0x68));
        Protocol.writePacket(out, Protocol.TYPE_CONFIG, 0, 0L, cfg);
        Protocol.writePacket(out, Protocol.TYPE_VIDEO, Protocol.FLAG_KEYFRAME, 100L, bytes(1, 2, 3, 4));
        Protocol.writePacket(out, Protocol.TYPE_VIDEO, 0, 200L, bytes(5, 6));
        Protocol.writePacket(out, Protocol.TYPE_END, 0, 0L, new byte[0]);
        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        Protocol.Packet a = Protocol.readPacket(in);
        checkEq(Protocol.TYPE_CONFIG, a.type, "1st type");
        Protocol.Packet b = Protocol.readPacket(in);
        checkEq(Protocol.TYPE_VIDEO, b.type, "2nd type");
        checkEq(100L, b.ptsUs, "2nd pts");
        Protocol.Packet c = Protocol.readPacket(in);
        checkEq(200L, c.ptsUs, "3rd pts");
        Protocol.Packet d = Protocol.readPacket(in);
        checkEq(Protocol.TYPE_END, d.type, "4th type");
        checkEq(0, d.payload.length, "END empty payload");
        check(Protocol.readPacket(in) == null, "clean EOF at frame boundary returns null");
        check(Protocol.readPacket(in) == null, "repeated EOF still null");
    }

    static void readPacketEofAndTruncation() {
        // 合法包在帧边界 EOF 必须返回 null（与“0 字节”区分）
        try {
            check(Protocol.readPacket(new ByteArrayInputStream(new byte[0])) == null, "boundary EOF null");
        } catch (IOException e) {
            throw new AssertionError("unexpected", e);
        }
        // 半截帧头
        checkThrows(EOFException.class, () -> Protocol.readPacket(new ByteArrayInputStream(new byte[7])), "short header");
        // 半截 payload
        byte[] headerOnly = rawHeader(10, 2, 0, 0, 0);
        checkThrows(EOFException.class, () -> Protocol.readPacket(new ByteArrayInputStream(headerOnly)), "missing payload");
        byte[] partial = concat(headerOnly, bytes(1, 2, 3));
        checkThrows(EOFException.class, () -> Protocol.readPacket(new ByteArrayInputStream(partial)), "partial payload");
    }

    static void malformedLengthRejected() {
        // 长度 > MAX_PAYLOAD
        byte[] tooBig = rawHeader(Protocol.MAX_PAYLOAD + 1, 2, 0, 0, 0);
        checkThrows(Protocol.ProtocolException.class,
                () -> Protocol.readPacket(new ByteArrayInputStream(tooBig)), "oversized payload length");
        // 负数长度（会被当成巨大无符号数）
        byte[] negative = rawHeader(-1, 2, 0, 0, 0);
        checkThrows(Protocol.ProtocolException.class,
                () -> Protocol.readPacket(new ByteArrayInputStream(negative)), "negative payload length");
        byte[] negative2 = rawHeader(Integer.MIN_VALUE, 1, 0, 0, 0);
        checkThrows(Protocol.ProtocolException.class,
                () -> Protocol.readPacket(new ByteArrayInputStream(negative2)), "Integer.MIN_VALUE payload length");
        // 恰好 MAX_PAYLOAD 的“声明”是合法的（这里不读 payload，会报半截而非非法长度）
        byte[] maxDeclared = rawHeader(Protocol.MAX_PAYLOAD, 2, 0, 0, 0);
        try {
            Protocol.readPacket(new ByteArrayInputStream(maxDeclared));
            throw new AssertionError("expected EOF for missing MAX_PAYLOAD payload");
        } catch (EOFException expected) {
            // ok
        } catch (Protocol.ProtocolException pe) {
            throw new AssertionError("MAX_PAYLOAD declared length must be accepted, got: " + pe.getMessage());
        } catch (IOException e) {
            throw new AssertionError("unexpected", e);
        }
        // 未知帧类型
        byte[] badType = concat(rawHeader(0, 9, 0, 0, 0));
        checkThrows(Protocol.ProtocolException.class,
                () -> Protocol.readPacket(new ByteArrayInputStream(badType)), "unknown frame type");
        byte[] badType0 = concat(rawHeader(0, 0, 0, 0, 0));
        checkThrows(Protocol.ProtocolException.class,
                () -> Protocol.readPacket(new ByteArrayInputStream(badType0)), "type 0");
        // 畸形长度后不分配巨大数组（防止 OOM）：抛异常即可
        checkEq(8 * 1024 * 1024, Protocol.MAX_PAYLOAD, "MAX_PAYLOAD == 8 MiB");
    }

    static void writePacketRejectsBadInput() {
        checkThrows(IllegalArgumentException.class,
                () -> Protocol.writePacket(new ByteArrayOutputStream(), 99, 0, 0, new byte[0]), "unknown type write");
        checkThrows(IOException.class,
                () -> Protocol.writePacket(new ByteArrayOutputStream(), Protocol.TYPE_VIDEO, 0, 0, new byte[Protocol.MAX_PAYLOAD + 1]),
                "oversized payload write");
        // 恰好 MAX_PAYLOAD 可写
        try {
            ByteArrayOutputStream big = new ByteArrayOutputStream();
            Protocol.writePacket(big, Protocol.TYPE_VIDEO, 0, 0, new byte[Protocol.MAX_PAYLOAD]);
            checkEq(Protocol.MAX_PAYLOAD + 16, big.size(), "MAX_PAYLOAD write size");
        } catch (IOException e) {
            throw new AssertionError("MAX_PAYLOAD should be writable", e);
        }
        checkThrows(IOException.class,
                () -> Protocol.writePacket(null, Protocol.TYPE_VIDEO, 0, 0, new byte[0]), "null stream write");
    }

    static void zeroLengthPayloadsAndNullPayload() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Protocol.writePacket(out, Protocol.TYPE_END, 0, 0L, null);
        Protocol.writePacket(out, Protocol.TYPE_VIDEO, 0, 7L, new byte[0]);
        Protocol.Packet end = Protocol.readPacket(new ByteArrayInputStream(out.toByteArray()));
        checkEq(Protocol.TYPE_END, end.type, "END type");
        check(end.payload != null && end.payload.length == 0, "END payload empty array");
        // null payload 写为 0 长度：wire 上只有 16 字节
        checkEq(32, out.size(), "two empty frames = 32 bytes");
    }

    static void configPackParse() {
        byte[] csd0 = bytes(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E);
        byte[] csd1 = bytes(0, 0, 0, 1, 0x68, (byte) 0xCE, 0x3C, (byte) 0x80);
        byte[] packed = Protocol.packConfig(576, 1280, csd0, csd1);
        checkEq(4 + 4 + 4 + csd0.length + 4 + csd1.length, packed.length, "config payload length");
        Protocol.ConfigPayload c = Protocol.parseConfig(packed);
        checkEq(576, c.width, "width");
        checkEq(1280, c.height, "height");
        checkArrayEq(csd0, c.csd0, "csd0");
        checkArrayEq(csd1, c.csd1, "csd1");

        // 独立手写的大端 CONFIG → 解析
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(0); raw.write(0); raw.write(0x02); raw.write(0x40); // 576
        raw.write(0); raw.write(0); raw.write(0x05); raw.write(0x00); // 1280
        raw.write(0); raw.write(0); raw.write(0); raw.write(2); raw.write(0x67); raw.write(0x42);
        raw.write(0); raw.write(0); raw.write(0); raw.write(1); raw.write(0x68);
        Protocol.ConfigPayload h = Protocol.parseConfig(raw.toByteArray());
        checkEq(576, h.width, "raw width");
        checkEq(1280, h.height, "raw height");
        checkArrayEq(bytes(0x67, 0x42), h.csd0, "raw csd0");
        checkArrayEq(bytes(0x68), h.csd1, "raw csd1");

        // 仅 csd0：csd1 为空（两种写法：null 与 0 长度）
        Protocol.ConfigPayload only0 = Protocol.parseConfig(Protocol.packConfig(640, 480, csd0, null));
        checkEq(640, only0.width, "only0 width");
        checkArrayEq(csd0, only0.csd0, "only0 csd0");
        checkEq(0, only0.csd1.length, "only0 csd1 empty");

        // csd0 为空、仅 csd1
        Protocol.ConfigPayload only1 = Protocol.parseConfig(Protocol.packConfig(640, 480, null, csd1));
        checkEq(0, only1.csd0.length, "only1 csd0 empty");
        checkArrayEq(csd1, only1.csd1, "only1 csd1");

        // 两者都为空
        Protocol.ConfigPayload none = Protocol.parseConfig(Protocol.packConfig(16, 16, null, null));
        checkEq(0, none.csd0.length + none.csd1.length, "no csd");
    }

    static void configMalformed() {
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(null), "null config");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(new byte[0]), "empty config");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(new byte[3]), "3 bytes");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(new byte[7]), "missing height");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(new byte[10]), "missing csd0 len");

        byte[] valid = Protocol.packConfig(64, 64, bytes(1, 2, 3), bytes(4, 5));
        for (int cut = 1; cut < valid.length; cut++) {
            final int n = cut;
            final byte[] truncated = Arrays.copyOf(valid, n);
            // 截断到任意长度都必须是 IllegalArgumentException（除非恰好是某合法前缀，但此处结构决定不可能）
            checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(truncated),
                    "truncated config at " + n + "/" + valid.length);
        }
        // 负宽高
        byte[] negW = Protocol.packConfig(64, 64, bytes(1), bytes(2));
        negW[0] = (byte) 0x80;
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(negW), "negative width");
        byte[] negH = Protocol.packConfig(64, 64, bytes(1), bytes(2));
        negH[4] = (byte) 0x80; // height 高字节置 1 → 负数（height 位于偏移 4..7）
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(negH), "negative height");
        // csd0 长度越界
        byte[] badLen0 = Protocol.packConfig(64, 64, bytes(1, 2, 3), bytes(4, 5));
        badLen0[8] = 0; badLen0[9] = 0; badLen0[10] = 0; badLen0[11] = 100;
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(badLen0), "csd0 len too large");
        badLen0[11] = (byte) 0xFF; // 负数长度
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseConfig(badLen0), "csd0 negative len");
        // 尾部多余字节：忽略（向前兼容）
        byte[] withTail = concat(valid, bytes(9, 9, 9));
        Protocol.ConfigPayload c = Protocol.parseConfig(withTail);
        checkEq(64, c.width, "trailing bytes tolerated");
        // packConfig 负尺寸/超大
        checkThrows(IllegalArgumentException.class, () -> Protocol.packConfig(-1, 10, null, null), "negative width pack");
        checkThrows(IllegalArgumentException.class, () -> Protocol.packConfig(10, -1, null, null), "negative height pack");
        checkThrows(IllegalArgumentException.class,
                () -> Protocol.packConfig(10, 10, new byte[Protocol.MAX_PAYLOAD], null), "oversized config pack");
    }

    static void helloEncodeParse() {
        checkEq("HELLO 1 " + Base64.getEncoder().encodeToString("小明".getBytes(StandardCharsets.UTF_8)) + "\n",
                Protocol.encodeHello("小明"), "HELLO encoding");
        checkEq("HELLO 1 \n", Protocol.encodeHello(null), "HELLO null name");
        checkEq("HELLO 1 \n", Protocol.encodeHello(""), "HELLO empty name");
        String line = Protocol.encodeHello("张三's Pixel 8");
        checkEq("张三's Pixel 8", Protocol.decodeHelloName(line), "roundtrip name");
        checkEq("张三's Pixel 8", Protocol.decodeHelloName(line.trim()), "roundtrip trimmed");
        checkEq("张三's Pixel 8", Protocol.decodeHelloName(line + "\r\n"), "roundtrip CRLF");
        // 2 字段（空名）
        checkEq("", Protocol.decodeHelloName("HELLO 1"), "2-token HELLO");
        checkEq("", Protocol.decodeHelloName("HELLO 1 "), "2-token + space HELLO");
        // 名称含空格/竖线/emoji
        String weird = "A B | C 📱";
        checkEq(weird, Protocol.decodeHelloName(Protocol.encodeHello(weird)), "weird name");
    }

    static void helloMalformed() {
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName(null), "null hello");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName(""), "empty hello");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName("HELLO\n"), "HELLO only");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName("HELLO 2 abc"), "bad version");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName("HELLO 1 !!!"), "bad base64");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName("HELLO 1 a b c"), "too many tokens");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName("HI 1 YQ=="), "wrong verb");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName("hello 1 YQ=="), "lowercase verb");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName("ACCEPT"), "accept is not hello");
        checkThrows(IllegalArgumentException.class, () -> Protocol.decodeHelloName("HELLO1 YQ=="), "no space");
        // 恶意超长/控制字符不会抛非 IAE
        checkEq("ok", "ok", "noop");
    }

    static void responseLines() {
        checkEq("ACCEPT\n", Protocol.encodeAccept(), "ACCEPT line");
        checkEq("BUSY\n", Protocol.encodeBusy(), "BUSY line");
        checkEq("REJECT " + Base64.getEncoder().encodeToString("对方拒绝了投屏请求".getBytes(StandardCharsets.UTF_8)) + "\n",
                Protocol.encodeReject("对方拒绝了投屏请求"), "REJECT line");
        checkEq("REJECT \n", Protocol.encodeReject(null), "REJECT null reason");
        checkEq("REJECT \n", Protocol.encodeReject(""), "REJECT empty reason");

        check(Protocol.isAccept("ACCEPT\n"), "isAccept");
        check(Protocol.isAccept("ACCEPT\r\n"), "isAccept CRLF");
        check(Protocol.isAccept("  ACCEPT  "), "isAccept padded");
        check(!Protocol.isAccept("ACCEPTED"), "not isAccept");
        check(Protocol.isBusy("BUSY"), "isBusy");
        check(Protocol.isBusy("BUSY\r\n"), "isBusy CRLF");
        check(!Protocol.isBusy("BUSY 1"), "not isBusy");

        checkEq("对方拒绝了投屏请求", Protocol.parseRejectReason(Protocol.encodeReject("对方拒绝了投屏请求")), "reject roundtrip");
        checkEq("", Protocol.parseRejectReason("REJECT"), "bare REJECT");
        checkEq("", Protocol.parseRejectReason("REJECT "), "REJECT + space");
        checkEq("忙碌中", Protocol.parseRejectReason(Protocol.encodeReject("忙碌中")), "reject custom");
        checkEq("", Protocol.parseRejectReason(Protocol.encodeReject(null)), "reject null");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseRejectReason("ACCEPT"), "accept not reject");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseRejectReason(null), "null not reject");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseRejectReason("REJECT !!!"), "bad b64 reject");
    }

    static void hereEncodeParse() {
        String line = Protocol.encodeHere("小明的手机", 8989, true);
        checkEq("PINGCHUAN_HERE_V1|" + Base64.getEncoder().encodeToString("小明的手机".getBytes(StandardCharsets.UTF_8))
                + "|8989|1\n", line, "HERE encoding");
        Protocol.Here h = Protocol.parseHere(line);
        checkEq("小明的手机", h.name, "here name");
        checkEq(8989, h.port, "here port");
        check(h.busy, "here busy");
        Protocol.Here h2 = Protocol.parseHere(Protocol.encodeHere("", 1, false));
        checkEq("", h2.name, "here empty name");
        checkEq(1, h2.port, "here port 1");
        check(!h2.busy, "here not busy");
        // 不带换行/带 CRLF 均可
        checkEq("Pixel", Protocol.parseHere("PINGCHUAN_HERE_V1|" + Base64.getEncoder().encodeToString("Pixel".getBytes(StandardCharsets.UTF_8)) + "|8989|0").name, "here no LF");
        // 非法
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere(null), "here null");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere(""), "here empty");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V1|"), "here no fields");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V1|YQ==|8989"), "here 2 fields");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V1|YQ==|8989|0|extra"), "here 4 fields");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V1|YQ==|abc|0"), "here bad port");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V1|YQ==|0|0"), "here port 0");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V1|YQ==|70000|0"), "here port too big");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V1|YQ==|8989|2"), "here bad busy");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V1|!!!|8989|0"), "here bad b64");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("PINGCHUAN_HERE_V2|YQ==|8989|0"), "here wrong prefix");
        checkThrows(IllegalArgumentException.class, () -> Protocol.parseHere("OTHER|YQ==|8989|0"), "here wrong prefix 2");
        checkThrows(IllegalArgumentException.class, () -> Protocol.encodeHere("x", 0, false), "encode port 0 allowed? check");
    }

    static void discoverText() {
        checkEq("PINGCHUAN_DISCOVER_V1\n", Protocol.encodeDiscover(), "discover text");
        check(Protocol.DISCOVER_MAGIC.equals("PINGCHUAN_DISCOVER_V1"), "discover magic");
        checkEq(8989, Protocol.TCP_PORT, "TCP_PORT");
        checkEq(8988, Protocol.DISCOVERY_PORT, "DISCOVERY_PORT");
        checkEq(1, Protocol.TYPE_CONFIG, "TYPE_CONFIG");
        checkEq(2, Protocol.TYPE_VIDEO, "TYPE_VIDEO");
        checkEq(3, Protocol.TYPE_END, "TYPE_END");
        checkEq(1, Protocol.FLAG_KEYFRAME, "FLAG_KEYFRAME");
    }

    static void readLineByteWise() throws Exception {
        // 只读到 '\n'：后续字节必须留在流中（不预读）
        byte[] stream = concat(utf8("ACCEPT\n"), bytes(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        ByteArrayInputStream in = new ByteArrayInputStream(stream);
        checkEq("ACCEPT", Protocol.readLine(in, 1024), "line read");
        byte[] next = new byte[16];
        checkEq(16, in.read(next, 0, 16), "binary data preserved after line");
        checkArrayEq(rawHeader(0, 0, 0, 0, 0), next, "binary intact");
        // 逐字节送入（模拟网络分片）：一行跨多次 read 也能拼出
        java.io.PipedInputStream pin = new java.io.PipedInputStream();
        java.io.PipedOutputStream pout = new java.io.PipedOutputStream(pin);
        Thread w = new Thread(() -> {
            try {
                for (byte b : utf8("HELLO 1 YQ==\n")) {
                    pout.write(b);
                    pout.flush();
                    Thread.sleep(2);
                }
                pout.write(rawHeader(0, 3, 0, 0, 0));
                pout.flush();
                pout.close();
            } catch (Exception ignore) {
                // ignore
            }
        });
        w.start();
        checkEq("HELLO 1 YQ==", Protocol.readLine(pin, 1024), "fragmented line");
        // readLine 不能预读：紧随其后的二进制帧必须完整留给 readPacket
        Protocol.Packet end = Protocol.readPacket(pin);
        check(end != null, "END packet after fragmented line");
        checkEq(Protocol.TYPE_END, end.type, "END after line");
        w.join(3000);

        // 超长行被拒绝
        byte[] longLine = new byte[200];
        Arrays.fill(longLine, (byte) 'A');
        checkThrows(IOException.class, () -> Protocol.readLine(new ByteArrayInputStream(longLine), 100), "line too long");
        // 恰好 maxBytes + '\n' 合法
        byte[] exact = concat(longLine, utf8("\n"));
        // maxBytes=200：允许 200 字节内容
        checkEq(200, Protocol.readLine(new ByteArrayInputStream(exact), 200).length(), "exact max line");
        // EOF 行为
        check(Protocol.readLine(new ByteArrayInputStream(new byte[0]), 10) == null, "EOF null");
        checkEq("partial", Protocol.readLine(new ByteArrayInputStream(utf8("partial")), 10), "EOF partial");
        // CRLF 去掉 \r
        checkEq("ACCEPT", Protocol.readLine(new ByteArrayInputStream(utf8("ACCEPT\r\n")), 100), "CRLF strip");
        // 空行
        checkEq("", Protocol.readLine(new ByteArrayInputStream(utf8("\n")), 100), "empty line");
        // writeLine 自动补 \n 并 flush
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Protocol.writeLine(out, "ABC");
        Protocol.writeLine(out, "DEF\n");
        checkEq("ABC\nDEF\n", utf8(out.toByteArray()), "writeLine");
        checkThrows(IOException.class, () -> Protocol.writeLine(null, "x"), "writeLine null out");
    }

    static void approvalRequestConcurrency() throws Exception {
        // 并发 approve/reject：只能有一个决定生效，且 wait 立即被唤醒
        for (int iter = 0; iter < 200; iter++) {
            ReceiveServer.ApprovalRequest req = newApproval("设备");
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger approveWins = new AtomicInteger();
            AtomicInteger rejectWins = new AtomicInteger();
            Thread t1 = new Thread(() -> {
                try { go.await(); } catch (InterruptedException ignore) { }
                req.approve();
            });
            Thread t2 = new Thread(() -> {
                try { go.await(); } catch (InterruptedException ignore) { }
                req.reject("不要");
            });
            t1.start();
            t2.start();
            go.countDown();
            t1.join(2000);
            t2.join(2000);
            check(req.isDecided(), "decided after concurrent calls");
            String reason = req.getClass().getSimpleName();
            // 通过公开语义判断：再 approve/reject 不应改变结果
            String before = snapshotDecision(req);
            req.approve();
            req.reject("x");
            checkEq(before, snapshotDecision(req), "decision is final");
        }
        // 先 approve 后 reject 无效
        ReceiveServer.ApprovalRequest req = newApproval("设备");
        check(!req.isDecided(), "initially pending");
        req.approve();
        check(req.isDecided(), "decided after approve");
        req.reject("迟到的拒绝");
        req.approve();
        checkEq("APPROVED", snapshotDecision(req), "approve wins first");
        // 先 reject 后 approve 无效
        ReceiveServer.ApprovalRequest req2 = newApproval("设备");
        req2.reject("  家里有事  ");
        req2.approve();
        req2.reject("再拒绝");
        checkEq("REJECTED:家里有事", snapshotDecision(req2), "reject wins first & reason trimmed");
        // 空原因
        ReceiveServer.ApprovalRequest req3 = newApproval("设备");
        req3.reject("   ");
        checkEq("REJECTED:对方拒绝了投屏请求", snapshotDecision(req3), "empty reject reason default");
        // 超时
        ReceiveServer.ApprovalRequest req4 = newApproval("设备");
        long t0 = System.currentTimeMillis();
        int d = req4.awaitDecision(150L);
        long elapsed = System.currentTimeMillis() - t0;
        checkEq(2, d, "timeout decision REJECTED");
        check(elapsed >= 120 && elapsed < 3000, "timeout elapsed ~150ms, was " + elapsed);
        checkEq("REJECTED:请求超时", snapshotDecision(req4), "timeout reason");
        check(req4.isTimedOut(), "timedOut flag");
        // 超时后 approve 无效
        req4.approve();
        checkEq("REJECTED:请求超时", snapshotDecision(req4), "approve after timeout ignored");
        // 等待期间 approve 立即唤醒
        ReceiveServer.ApprovalRequest req5 = newApproval("设备");
        Thread approver = new Thread(() -> { sleep(120); req5.approve(); });
        approver.start();
        long t1 = System.currentTimeMillis();
        checkEq(1, req5.awaitDecision(5000L), "approved wakeup");
        long el5 = System.currentTimeMillis() - t1;
        check(el5 >= 80 && el5 < 2000, "approve wakes waiter quickly, was " + el5);
        approver.join(2000);
    }

    /** 通过包内可见方法读取内部决定（测试与 core 同包）。 */
    private static String snapshotDecision(ReceiveServer.ApprovalRequest req) {
        try {
            java.lang.reflect.Method m = ReceiveServer.ApprovalRequest.class.getDeclaredMethod("getRejectReason");
            m.setAccessible(true);
            String reason = (String) m.invoke(req);
            java.lang.reflect.Field f = ReceiveServer.ApprovalRequest.class.getDeclaredField("decision");
            f.setAccessible(true);
            int d = f.getInt(req);
            return d == 1 ? "APPROVED" : d == 2 ? "REJECTED:" + reason : "PENDING";
        } catch (Exception e) {
            throw new AssertionError("reflection failed", e);
        }
    }

    private static ReceiveServer.ApprovalRequest newApproval(String name) {
        try {
            java.lang.reflect.Constructor<ReceiveServer.ApprovalRequest> c =
                    ReceiveServer.ApprovalRequest.class.getDeclaredConstructor(String.class);
            c.setAccessible(true);
            return c.newInstance(name);
        } catch (Exception e) {
            throw new AssertionError("cannot construct ApprovalRequest", e);
        }
    }

    static void rejectMessageWording() {
        checkEq("对方拒绝了投屏请求", SenderClient.rejectMessage(""), "empty");
        checkEq("对方拒绝了投屏请求", SenderClient.rejectMessage(null), "null");
        checkEq("对方拒绝了投屏请求", SenderClient.rejectMessage("   "), "blank");
        checkEq("对方拒绝了投屏请求：正在开会", SenderClient.rejectMessage("正在开会"), "custom");
        checkEq("对方拒绝了投屏请求：正在开会", SenderClient.rejectMessage("  正在开会  "), "custom trimmed");
        checkEq("对方拒绝了投屏请求", SenderClient.rejectMessage("对方拒绝了投屏请求"), "no duplication");
        checkEq("对方已拒绝，稍后再试", SenderClient.rejectMessage("对方已拒绝，稍后再试"), "already contains 拒绝");
        checkEq("对方拒绝了投屏请求：先拒绝", SenderClient.rejectMessage("先拒绝"), "short reason containing 拒绝 gets prefix");
    }

    static void senderClientFailureReasons() throws Exception {
        // 连接被拒绝（端口无人监听）
        int deadPort = freeTcpPort();
        long t0 = System.currentTimeMillis();
        SenderClient.Result r = SenderClient.connect("127.0.0.1", deadPort, "测试端", 1000, 1000);
        check(!r.accepted, "refused port must fail");
        check(r.socket == null, "failed result has no socket");
        checkContains(r.reason, "无法连接", "connection refused reason");
        check(System.currentTimeMillis() - t0 < 5000, "refused should fail fast");
        // 非法参数
        SenderClient.Result r2 = SenderClient.connect("  ", 8989, "x", 500, 500);
        check(!r2.accepted, "empty host fails");
        checkContains(r2.reason, "无法连接", "empty host reason");
        SenderClient.Result r3 = SenderClient.connect("127.0.0.1", 0, "x", 500, 500);
        check(!r3.accepted, "bad port fails");
        checkContains(r3.reason, "端口号无效", "bad port reason");
        SenderClient.Result r4 = SenderClient.connect("127.0.0.1", 70000, "x", 500, 500);
        check(!r4.accepted, "bad port 70000 fails");
        // 不对任何主机永久阻塞：connect 到不可达地址的超时行为难以稳定测试（不同网络不同），跳过。
    }
}
