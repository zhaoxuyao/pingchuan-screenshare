package com.pingchuan.screenshare.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * 屏传网络协议 v1：二进制帧 + 文本行握手 + UDP 发现文本。
 *
 * <p>本类为纯 Java（不依赖 Android），主机 JVM 与 Android 均可运行。协议细节见 docs/CONTRACT.md §3。</p>
 *
 * <p>二进制帧（大端）：
 * <pre>
 *   int32  payloadLength   0..MAX_PAYLOAD，超出视为协议错误
 *   byte   type            1=CONFIG, 2=VIDEO, 3=END
 *   byte   flags           VIDEO: bit0=keyframe；CONFIG: bit0=configChanged(恒为 1)；END: 0
 *   int16  reserved        0
 *   int64  ptsUs           编码器 presentationTimeUs；CONFIG/END 为 0
 *   byte[] payload
 * </pre>
 * </p>
 *
 * <p>所有解析方法对非法输入保持健壮：二进制/配置载荷非法抛 {@link ProtocolException}（IOException 子类）
 * 或 {@link IllegalArgumentException}；文本行非法抛 {@link IllegalArgumentException}。</p>
 */
public final class Protocol {

    public static final int TCP_PORT = 8989;
    public static final int DISCOVERY_PORT = 8988;

    public static final int TYPE_CONFIG = 1, TYPE_VIDEO = 2, TYPE_END = 3;

    public static final int FLAG_KEYFRAME = 1;

    /** CONFIG 帧 flags 的 configChanged 位（契约规定恒为 1）。 */
    public static final int FLAG_CONFIG_CHANGED = 1;

    public static final int MAX_PAYLOAD = 8 * 1024 * 1024;

    /** 二进制帧头长度（字节）。 */
    public static final int HEADER_SIZE = 16;

    /** 协议版本号（HELLO / HERE 中的版本字段）。 */
    public static final int PROTOCOL_VERSION = 1;

    /** 发现请求魔数（不含换行）。 */
    public static final String DISCOVER_MAGIC = "PINGCHUAN_DISCOVER_V1";
    /** 发现回复前缀（不含换行）。 */
    public static final String HERE_PREFIX = "PINGCHUAN_HERE_V1";
    /** 握手请求前缀。 */
    public static final String HELLO_PREFIX = "HELLO";
    /** 握手接受响应。 */
    public static final String ACCEPT = "ACCEPT";
    /** 握手忙碌响应。 */
    public static final String BUSY = "BUSY";
    /** 握手拒绝响应前缀。 */
    public static final String REJECT = "REJECT";

    private static final byte[] EMPTY = new byte[0];
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private Protocol() {
    }

    // ---------------------------------------------------------------------
    // 数据模型
    // ---------------------------------------------------------------------

    /** 一帧二进制数据。payload 不为 null（空载荷为长度 0 的数组）。 */
    public static final class Packet {
        public final int type;
        public final int flags;
        public final long ptsUs;
        public final byte[] payload;

        public Packet(int type, int flags, long ptsUs, byte[] payload) {
            this.type = type;
            this.flags = flags;
            this.ptsUs = ptsUs;
            this.payload = payload == null ? EMPTY : payload;
        }

        @Override
        public String toString() {
            return "Packet{type=" + type + ", flags=" + flags + ", ptsUs=" + ptsUs
                    + ", payload=" + payload.length + "B}";
        }
    }

    /** CONFIG 载荷解析结果。csd0/csd1 永不为 null（缺失时为空数组）。 */
    public static final class ConfigPayload {
        public final int width, height;
        public final byte[] csd0, csd1;

        public ConfigPayload(int width, int height, byte[] csd0, byte[] csd1) {
            this.width = width;
            this.height = height;
            this.csd0 = csd0 == null ? EMPTY : csd0.clone();
            this.csd1 = csd1 == null ? EMPTY : csd1.clone();
        }

        @Override
        public String toString() {
            return "ConfigPayload{" + width + "x" + height + ", csd0=" + csd0.length
                    + "B, csd1=" + csd1.length + "B}";
        }
    }

    /** UDP 发现回复解析结果。 */
    public static final class Here {
        public final String name;
        public final int port;
        public final boolean busy;

        public Here(String name, int port, boolean busy) {
            this.name = name == null ? "" : name;
            this.port = port;
            this.busy = busy;
        }

        @Override
        public String toString() {
            return "Here{name='" + name + "', port=" + port + ", busy=" + busy + "}";
        }
    }

    /**
     * 协议格式错误（非法 payload 长度、未知帧类型等）。
     * 继承 IOException，便于调用方与普通网络错误统一 catch，也能被单独识别为「协议错误」。
     */
    public static final class ProtocolException extends IOException {
        private static final long serialVersionUID = 1L;

        public ProtocolException(String message) {
            super(message);
        }
    }

    // ---------------------------------------------------------------------
    // 二进制帧
    // ---------------------------------------------------------------------

    /**
     * 写出一帧：16 字节大端帧头 + payload，并 flush。
     * 不是线程安全的：调用方需保证串行写入（契约要求由发送线程串行写）。
     *
     * @throws IllegalArgumentException type 不是 CONFIG/VIDEO/END
     * @throws IOException              payload 超过 MAX_PAYLOAD 或写出失败
     */
    public static void writePacket(OutputStream out, int type, int flags, long ptsUs, byte[] payload)
            throws IOException {
        if (out == null) {
            throw new IOException("输出流为空");
        }
        if (type != TYPE_CONFIG && type != TYPE_VIDEO && type != TYPE_END) {
            throw new IllegalArgumentException("未知帧类型: " + type);
        }
        byte[] data = payload == null ? EMPTY : payload;
        if (data.length > MAX_PAYLOAD) {
            throw new IOException("payload 过大: " + data.length + " > " + MAX_PAYLOAD);
        }
        byte[] header = new byte[HEADER_SIZE];
        putInt(header, 0, data.length);
        header[4] = (byte) type;
        header[5] = (byte) flags;
        header[6] = 0;
        header[7] = 0;
        putLong(header, 8, ptsUs);
        out.write(header);
        if (data.length > 0) {
            out.write(data);
        }
        out.flush();
    }

    /**
     * 读出一帧。正常 EOF（帧边界处）返回 null；半截帧/非法长度/未知类型抛 IOException
     * （半截帧为 {@link EOFException}，协议格式错误为 {@link ProtocolException}）。
     */
    public static Packet readPacket(InputStream in) throws IOException {
        if (in == null) {
            throw new IOException("输入流为空");
        }
        byte[] header = new byte[HEADER_SIZE];
        int n = readFully(in, header, 0, HEADER_SIZE);
        if (n == 0) {
            return null; // 流在帧边界处正常结束
        }
        if (n < HEADER_SIZE) {
            throw new EOFException("数据流提前结束：帧头不完整（" + n + "/" + HEADER_SIZE + " 字节）");
        }
        int payloadLength = getInt(header, 0);
        int type = header[4] & 0xFF;
        int flags = header[5] & 0xFF;
        long ptsUs = getLong(header, 8);

        if (payloadLength < 0 || payloadLength > MAX_PAYLOAD) {
            throw new ProtocolException("非法 payload 长度: " + payloadLength
                    + "（允许 0.." + MAX_PAYLOAD + "）");
        }
        if (type != TYPE_CONFIG && type != TYPE_VIDEO && type != TYPE_END) {
            throw new ProtocolException("未知帧类型: " + type);
        }
        byte[] payload = new byte[payloadLength];
        if (payloadLength > 0) {
            int got = readFully(in, payload, 0, payloadLength);
            if (got < payloadLength) {
                throw new EOFException("数据流提前结束：payload 不完整（期望 " + payloadLength
                        + " 字节，实际 " + got + " 字节）");
            }
        }
        return new Packet(type, flags, ptsUs, payload);
    }

    // ---------------------------------------------------------------------
    // CONFIG 载荷
    // ---------------------------------------------------------------------

    /**
     * 打包 CONFIG 载荷：int32 width, int32 height, int32 csd0Len, csd0, int32 csd1Len, csd1。
     * csd0/csd1 可为 null（按空数组处理）。
     */
    public static byte[] packConfig(int width, int height, byte[] csd0, byte[] csd1) {
        byte[] c0 = csd0 == null ? EMPTY : csd0;
        byte[] c1 = csd1 == null ? EMPTY : csd1;
        if (width < 0 || height < 0) {
            throw new IllegalArgumentException("视频尺寸不能为负: " + width + "x" + height);
        }
        long total = 4L + 4 + 4 + c0.length + 4 + c1.length;
        if (total > MAX_PAYLOAD) {
            throw new IllegalArgumentException("CONFIG 载荷过大: " + total + " > " + MAX_PAYLOAD);
        }
        ByteBuffer buf = ByteBuffer.allocate((int) total); // 默认大端
        buf.putInt(width);
        buf.putInt(height);
        buf.putInt(c0.length);
        buf.put(c0);
        buf.putInt(c1.length);
        buf.put(c1);
        return buf.array();
    }

    /**
     * 解析 CONFIG 载荷。任何截断、负长度、越界长度都抛 IllegalArgumentException。
     * 末尾多余字节被忽略（向前兼容）。
     */
    public static ConfigPayload parseConfig(byte[] payload) {
        if (payload == null) {
            throw new IllegalArgumentException("CONFIG 载荷为空");
        }
        ByteBuffer buf = ByteBuffer.wrap(payload);
        if (buf.remaining() < 4) {
            throw new IllegalArgumentException("CONFIG 载荷过短：缺少 width");
        }
        int width = buf.getInt();
        if (buf.remaining() < 4) {
            throw new IllegalArgumentException("CONFIG 载荷过短：缺少 height");
        }
        int height = buf.getInt();
        if (width < 0 || height < 0) {
            throw new IllegalArgumentException("CONFIG 视频尺寸非法: " + width + "x" + height);
        }
        if (buf.remaining() < 4) {
            throw new IllegalArgumentException("CONFIG 载荷过短：缺少 csd0 长度");
        }
        int csd0Len = buf.getInt();
        if (csd0Len < 0 || csd0Len > buf.remaining()) {
            throw new IllegalArgumentException("CONFIG csd0 长度非法: " + csd0Len
                    + "（剩余 " + buf.remaining() + " 字节）");
        }
        byte[] csd0 = new byte[csd0Len];
        buf.get(csd0);
        if (buf.remaining() < 4) {
            throw new IllegalArgumentException("CONFIG 载荷过短：缺少 csd1 长度");
        }
        int csd1Len = buf.getInt();
        if (csd1Len < 0 || csd1Len > buf.remaining()) {
            throw new IllegalArgumentException("CONFIG csd1 长度非法: " + csd1Len
                    + "（剩余 " + buf.remaining() + " 字节）");
        }
        byte[] csd1 = new byte[csd1Len];
        buf.get(csd1);
        return new ConfigPayload(width, height, csd0, csd1);
    }

    // ---------------------------------------------------------------------
    // TCP 握手文本行
    // ---------------------------------------------------------------------

    /** 编码 HELLO：{@code "HELLO 1 <nameBase64>\n"}。 */
    public static String encodeHello(String deviceName) {
        return HELLO_PREFIX + " " + PROTOCOL_VERSION + " " + base64Encode(deviceName) + "\n";
    }

    /**
     * 解析 HELLO 行并返回设备名。
     * 非 HELLO、版本不支持、Base64 非法、字段数不对均抛 IllegalArgumentException。
     */
    public static String decodeHelloName(String line) {
        String s = normalizeLine(line);
        if (s == null || s.isEmpty()) {
            throw new IllegalArgumentException("握手行为空");
        }
        if (!s.startsWith(HELLO_PREFIX + " ")) {
            throw new IllegalArgumentException("不是 HELLO 握手行");
        }
        String[] parts = s.split(" ", -1);
        if (parts.length < 2 || parts.length > 3) {
            throw new IllegalArgumentException("HELLO 字段数量非法");
        }
        if (!parts[1].equals(String.valueOf(PROTOCOL_VERSION))) {
            throw new IllegalArgumentException("不支持的协议版本: " + parts[1]);
        }
        if (parts.length == 2 || parts[2].isEmpty()) {
            return ""; // 空设备名（Base64 为空串）
        }
        return base64Decode(parts[2]);
    }

    /** "ACCEPT\n" */
    public static String encodeAccept() {
        return ACCEPT + "\n";
    }

    /** "REJECT <reasonBase64>\n" */
    public static String encodeReject(String reason) {
        return REJECT + " " + base64Encode(reason) + "\n";
    }

    /** "BUSY\n" */
    public static String encodeBusy() {
        return BUSY + "\n";
    }

    /** 判断响应行是否为 ACCEPT（容忍首尾空白/CRLF）。 */
    public static boolean isAccept(String line) {
        return ACCEPT.equals(normalizeLine(line));
    }

    /** 判断响应行是否为 BUSY。 */
    public static boolean isBusy(String line) {
        return BUSY.equals(normalizeLine(line));
    }

    /**
     * 解析 REJECT 行并返回原因文本（Base64 解码后）。不是 REJECT 行或 Base64 非法抛 IllegalArgumentException。
     * "REJECT" 与 "REJECT " 均视为空原因。
     */
    public static String parseRejectReason(String line) {
        String s = normalizeLine(line);
        if (s == null) {
            throw new IllegalArgumentException("响应行为空");
        }
        if (s.equals(REJECT)) {
            return "";
        }
        if (!s.startsWith(REJECT + " ")) {
            throw new IllegalArgumentException("不是 REJECT 响应行");
        }
        String b64 = s.substring(REJECT.length() + 1).trim();
        if (b64.isEmpty()) {
            return "";
        }
        return base64Decode(b64);
    }

    // ---------------------------------------------------------------------
    // UDP 发现文本
    // ---------------------------------------------------------------------

    /** "PINGCHUAN_DISCOVER_V1\n" */
    public static String encodeDiscover() {
        return DISCOVER_MAGIC + "\n";
    }

    /** "PINGCHUAN_HERE_V1|<nameBase64>|<tcpPort>|<busy 0/1>\n" */
    public static String encodeHere(String name, int port, boolean busy) {
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("HERE 端口超出范围: " + port);
        }
        return HERE_PREFIX + "|" + base64Encode(name) + "|" + port + "|" + (busy ? "1" : "0") + "\n";
    }

    /**
     * 解析 HERE 回复行。前缀错误、字段数不为 3、Base64 非法、端口非 1..65535、busy 非 0/1
     * 均抛 IllegalArgumentException。
     */
    public static Here parseHere(String line) {
        String s = normalizeLine(line);
        if (s == null || !s.startsWith(HERE_PREFIX + "|")) {
            throw new IllegalArgumentException("不是 PINGCHUAN_HERE_V1 行");
        }
        String rest = s.substring(HERE_PREFIX.length() + 1);
        String[] parts = rest.split("\\|", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("HERE 字段数量非法: " + parts.length);
        }
        String name = parts[0].isEmpty() ? "" : base64Decode(parts[0]);
        int port;
        try {
            port = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("HERE 端口非法: " + parts[1]);
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("HERE 端口超出范围: " + port);
        }
        boolean busy;
        if ("1".equals(parts[2])) {
            busy = true;
        } else if ("0".equals(parts[2])) {
            busy = false;
        } else {
            throw new IllegalArgumentException("HERE busy 标志非法: " + parts[2]);
        }
        return new Here(name, port, busy);
    }

    // ---------------------------------------------------------------------
    // 行读写（按字节读，绝不使用 BufferedReader）
    // ---------------------------------------------------------------------

    /**
     * 从流中按字节读取一行（读到 '\n' 为止，不额外预读任何字节），UTF-8 解码并去掉行尾 '\r'。
     * 最多读取 maxBytes 个字节（不含 '\n'）；超过则抛 IOException。maxBytes <= 0 表示不限制。
     * EOF 时：尚未读到任何字节返回 null；已读到部分数据则返回这部分数据（不含换行）。
     */
    public static String readLine(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            throw new IOException("输入流为空");
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (buf.size() == 0) {
                    return null;
                }
                return stripTrailingCr(new String(buf.toByteArray(), StandardCharsets.UTF_8));
            }
            if (b == '\n') {
                return stripTrailingCr(new String(buf.toByteArray(), StandardCharsets.UTF_8));
            }
            if (maxBytes > 0 && buf.size() >= maxBytes) {
                throw new IOException("行过长：超过 " + maxBytes + " 字节");
            }
            buf.write(b);
        }
    }

    /** 以 UTF-8 写出一行并 flush；若 line 未以 '\n' 结尾则自动补 '\n'。 */
    public static void writeLine(OutputStream out, String line) throws IOException {
        if (out == null) {
            throw new IOException("输出流为空");
        }
        if (line == null) {
            throw new IOException("行内容为空");
        }
        String s = line.endsWith("\n") ? line : line + "\n";
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    // ---------------------------------------------------------------------
    // 内部工具
    // ---------------------------------------------------------------------

    private static String base64Encode(String s) {
        String v = s == null ? "" : s;
        return Base64.getEncoder().encodeToString(v.getBytes(StandardCharsets.UTF_8));
    }

    private static String base64Decode(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        try {
            byte[] raw = Base64.getDecoder().decode(s);
            return new String(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Base64 内容非法");
        }
    }

    /** 去掉首尾空白与行结束符（容忍 CRLF）；null 返回 null。 */
    private static String normalizeLine(String line) {
        if (line == null) {
            return null;
        }
        int start = 0;
        int end = line.length();
        while (start < end) {
            char c = line.charAt(start);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                start++;
            } else {
                break;
            }
        }
        while (end > start) {
            char c = line.charAt(end - 1);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                end--;
            } else {
                break;
            }
        }
        return line.substring(start, end);
    }

    private static String stripTrailingCr(String s) {
        if (s.endsWith("\r")) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    /** 循环读满 len 字节，返回实际读到的字节数（仅在 EOF 时小于 len）。 */
    private static int readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n < 0) {
                break;
            }
            if (n == 0) {
                // 某些流可能返回 0；避免忙等，改用单字节读
                int b = in.read();
                if (b < 0) {
                    break;
                }
                buf[off + total] = (byte) b;
                total++;
                continue;
            }
            total += n;
        }
        return total;
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putLong(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }

    private static int getInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static long getLong(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 56)
                | ((long) (b[off + 1] & 0xFF) << 48)
                | ((long) (b[off + 2] & 0xFF) << 40)
                | ((long) (b[off + 3] & 0xFF) << 32)
                | ((long) (b[off + 4] & 0xFF) << 24)
                | ((long) (b[off + 5] & 0xFF) << 16)
                | ((long) (b[off + 6] & 0xFF) << 8)
                | ((long) (b[off + 7] & 0xFF));
    }

    /** 十六进制调试字符串（日志用）。 */
    public static String toHex(byte[] data, int maxBytes) {
        if (data == null) {
            return "null";
        }
        int n = Math.min(data.length, Math.max(0, maxBytes));
        StringBuilder sb = new StringBuilder(n * 3);
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            int v = data[i] & 0xFF;
            sb.append(HEX[v >>> 4]).append(HEX[v & 0x0F]);
        }
        if (data.length > n) {
            sb.append(" ...(").append(data.length).append("B)");
        }
        return sb.toString();
    }
}
