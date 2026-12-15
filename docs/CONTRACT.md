# 屏传 (PingChuan) — 团队实现契约 v1

> 本文件是并行开发的唯一接口约定。所有成员按此实现；需要改动接口时先通知 Lead 和受影响成员，并同步更新本文件。
> 项目根目录：`D:\dshb\屏幕共享软件`；Android 工程根：`D:\dshb\屏幕共享软件\app`（纯 SDK 工具链构建，不用 Gradle/AndroidX）。

## 1. 产品目标

一个 APK 同时装到手机和平板：任一设备可选「发送画面」或「接收画面」，在同一个 Wi-Fi/局域网内双向实时投屏。
- 发送端：MediaProjection 采集 → MediaCodec H.264 硬编 → TCP 发送。
- 接收端：TCP 接收 → MediaCodec H.264 硬解 → SurfaceView 等比显示。
- 接收端收到连接请求先弹「允许/拒绝」，保护隐私。
- 自动发现（UDP 广播）+ 手动输入 IP 兜底。
- 中文界面、深色现代风、无第三方依赖（仅 Android framework API，minSdk 26，targetSdk 34，compileSdk 35）。
- 视频 only（第一版不传音频）。同一时刻一个方向；两台设备互换角色即可反向投屏。

## 2. 文件所有权（写入范围，禁止越界改别人的文件）

| 成员 | 负责目录/文件 |
|---|---|
| lead | `app/src/main/AndroidManifest.xml`、`app/src/main/java/com/pingchuan/screenshare/capture/**`、`.../service/**`、`.../util/**`、`scripts/**`、`docs/CONTRACT.md`、`docs/ARCHITECTURE.md`、`README.md`、`dist/**` |
| core-dev | `app/src/main/java/com/pingchuan/screenshare/core/**`、`tests/**` |
| ui-dev | `app/src/main/java/com/pingchuan/screenshare/ui/**`、`app/src/main/res/**`、`app/src/main/assets/**`（如需） |
| qa-review | `docs/APPROACHES.md`、`docs/TEST_REPORT.md`、`docs/QA*.md`（只读其余；发现问题先报告，不直接改源码） |

所有 Java 包根：`com.pingchuan.screenshare`。不要新增 AndroidX / Kotlin / 第三方库依赖。JDK 17 编译，Java 源码/字节码级别 8（`-source 8 -target 8`，与 `scripts/build-apk.ps1` 一致；不要用 record/switch 表达式/文本块等 12+ 语法；lambda、try-with-resources 可用，`var` 不可用）。

## 3. 网络协议 v1（必须逐字节一致）

端口：TCP 服务 `8989`；UDP 发现 `8988`。

### 3.1 UDP 发现
- 发送端广播 UTF-8 文本：`PINGCHUAN_DISCOVER_V1\n`（换行可选，接收端 trim 后比较）。
- 接收端单播回复：`PINGCHUAN_HERE_V1|<nameBase64>|<tcpPort>|<busy 0/1>\n`
  - `nameBase64` = 设备名 UTF-8 的 Base64（标准 alphabet，无换行）。
  - busy=1 表示正在投屏（仍可回复，便于 UI 显示忙碌）；发送端过滤/标记忙碌设备均可。
- 接收端监听 `0.0.0.0:8988`，发送端向 `255.255.255.255`、各网卡子网广播地址、以及 `127.0.0.1` 发送（保留本机回环，便于单机/模拟器自测）。

### 3.2 TCP 握手（UTF-8 行，`\n` 结尾）
1. 发送端连接后发送：`HELLO 1 <nameBase64>\n`
2. 接收端回：`ACCEPT\n` 或 `REJECT <reasonBase64>\n` 或 `BUSY\n`。
3. 发送端收到 ACCEPT 后才申请录屏权限并发送二进制帧；收到 REJECT/BUSY 显示原因并关闭。
4. 接收端用户 30 秒未操作 → 自动拒绝（reason 可为「请求超时」）；发送端握手读超时 12 秒。
5. 连接后不再有文本行，全部为二进制帧。读取握手行必须按字节读到 `\n`，不得使用 BufferedReader 混读（避免吞掉后续二进制数据）。

### 3.3 二进制帧
每帧 16 字节大端头 + payload：
```
int32  payloadLength   // 0..8*1024*1024，超过视为协议错误
byte   type            // 1=CONFIG, 2=VIDEO, 3=END
byte   flags           // VIDEO: bit0=keyframe；CONFIG: bit0=configChanged(恒为1)；END: 0
int16  reserved        // 0
int64  ptsUs           // 编码器 presentationTimeUs；CONFIG/END 为 0
byte[] payload
```
- CONFIG payload：`int32 width, int32 height, int32 csd0Len, byte[] csd0, int32 csd1Len, byte[] csd1`（csd1 可为空）。
- VIDEO payload：编码器输出的单个 H.264 access unit 原始字节（Annex-B，MediaCodec 原样输出）。
- END：payload 空；发送后关闭 socket。
- 所有写入在发送线程串行；TCP_NODELAY=true。接收端对 payloadLength 做上限校验。

## 4. core 包 API（core-dev 实现）

### 4.1 `core.Protocol`（纯 Java）
```java
public final class Protocol {
    public static final int TCP_PORT = 8989;
    public static final int DISCOVERY_PORT = 8988;
    public static final int TYPE_CONFIG = 1, TYPE_VIDEO = 2, TYPE_END = 3;
    public static final int FLAG_KEYFRAME = 1;
    public static final int MAX_PAYLOAD = 8 * 1024 * 1024;

    public static final class Packet {
        public final int type; public final int flags; public final long ptsUs; public final byte[] payload;
        public Packet(int type, int flags, long ptsUs, byte[] payload);
    }
    public static void writePacket(OutputStream out, int type, int flags, long ptsUs, byte[] payload) throws IOException;
    public static Packet readPacket(InputStream in) throws IOException; // EOF 时返回 null；非法长度抛 IOException
    public static byte[] packConfig(int width, int height, byte[] csd0, byte[] csd1);
    public static ConfigPayload parseConfig(byte[] payload); // width,height,csd0,csd1
    public static final class ConfigPayload { public final int width, height; public final byte[] csd0, csd1; ... }

    public static String encodeHello(String deviceName);      // "HELLO 1 <b64>\n"
    public static String decodeHelloName(String line);        // 非 HELLO 抛 IllegalArgumentException
    public static String encodeAccept();                      // "ACCEPT\n"
    public static String encodeReject(String reason);         // "REJECT <b64>\n"
    public static String encodeBusy();                        // "BUSY\n"
    public static String encodeDiscover();                    // "PINGCHUAN_DISCOVER_V1\n"
    public static String encodeHere(String name, int port, boolean busy); // "PINGCHUAN_HERE_V1|...|\n"
    public static Here parseHere(String line);                // name,port,busy；非法抛 IllegalArgumentException
    public static String readLine(InputStream in, int maxBytes) throws IOException; // 读至 \n；EOF 且无数据返回 null
    public static void writeLine(OutputStream out, String line) throws IOException; // UTF-8 + flush
}
```
Base64 用 `java.util.Base64`（API 26+ 可用）。所有解析对非法输入健壮。

### 4.2 模型与发现
```java
// core.DiscoveredDevice: public final String name, host; public final int port; public final boolean busy;
//   public String toString() 便于日志；equals/hashCode 建议按 host:port。

// core.SenderDiscovery（纯 Java）
public final class SenderDiscovery {
    public SenderDiscovery(int discoveryPort, int tcpPort); // 通常 Protocol.DISCOVERY_PORT, Protocol.TCP_PORT
    public List<DiscoveredDevice> scan(int durationMs); // 阻塞；每 ~800ms 发一次广播；收集去重；不抛异常（网络异常内部吞掉，返回已发现结果）。本机回环 127.0.0.1 也要扫到。按 name 排序返回。
}

// core.ReceiverDiscovery（纯 Java，java.util.function.BooleanSupplier 可用）
public final class ReceiverDiscovery implements Closeable {
    public ReceiverDiscovery(int discoveryPort, int tcpPort, String deviceName, BooleanSupplier busySupplier);
    public void start(); // 后台线程；绑定失败不崩溃（静默/日志），不影响 TCP 接收
    @Override public void close();
}
```

### 4.3 `core.SenderClient`（纯 Java，发送端握手）
```java
public final class SenderClient {
    public static final class Result {
        public final boolean accepted;
        public final String reason;   // 失败时给用户看的中文原因；成功为 null
        public final Socket socket;   // 仅 accepted=true 时非空，已 setSoTimeout(0) + TCP_NODELAY
    }
    public static Result connect(String host, int port, String deviceName, int connectTimeoutMs, int readTimeoutMs);
    // 失败场景给友好中文：连接超时 / 被拒绝 + 原因 / 对方正在投屏 / 无法连接（IP 不通或对方未开启接收）
    // 未 accepted 时自行关闭 socket。
    public static void closeQuietly(Socket s);
}
```

### 4.4 `core.ReceiveServer`（纯 Java，接收端网络 + 握手 + 分包；不含解码）
```java
public final class ReceiveServer implements Closeable {
    public interface Callback {
        void onListening(int port);                       // 后台线程
        void onApprovalRequest(ApprovalRequest request);  // 后台线程；UI 需 post 到主线程弹窗
        void onStreamStarted(String senderName);          // 已 ACCEPT，后台线程
        void onConfig(int width, int height, byte[] csd0, byte[] csd1); // 后台线程
        void onVideo(byte[] data, boolean keyframe, long ptsUs);        // 后台线程
        void onDisconnected(String reason);               // 一次会话结束（对端关闭/断网/协议错误）；之后继续 accept 新连接
        void onError(String message);                     // 监听失败等
    }
    public static final class ApprovalRequest {
        public String getSenderName();
        public void approve();
        public void reject(String reason);
    }
    public ReceiveServer(int tcpPort, Callback callback);
    public void start();
    @Override public void close();   // 停止监听 + 关闭当前连接 + 释放等待中的审批；close 后不再回调 UI（尽力而为）
    public boolean isStreaming();    // 已 ACCEPT 且连接存活
    public String getSenderName();   // 当前/最近发送端名称，可为 null
}
```
要求：单客户端；连接期间 `isStreaming()` 为 true（供发现 busy 使用）。`onApprovalRequest` 后服务器等待用户决定（≤30s）。收到 CONFIG/VIDEO 顺序回调。EOF 或异常 → `onDisconnected(中文原因)`，然后回到 accept 循环。`close()` 不应让 UI 误弹断线提示（设置 closing 标志后不回调 onDisconnected）。`ApprovalRequest.approve/reject` 线程安全、幂等。

### 4.5 `core.VideoDecoder`（Android，MediaCodec 解码到 Surface）
```java
public final class VideoDecoder implements Closeable {
    public interface Listener {
        void onVideoSizeChanged(int width, int height); // 配置下发时立即回调；也可在输出格式变化时回调真实宽高
        void onError(String message);
    }
    public VideoDecoder(Listener listener);
    public void setSurface(Surface surface);  // 主线程调用；null 表示 surface 销毁
    public void configure(int width, int height, byte[] csd0, byte[] csd1); // 网络线程；保存并（surface 就绪时）重建解码器
    public void feed(byte[] data, boolean keyframe, long ptsUs); // 网络线程；阻塞式送入；未配置时丢弃
    public void reset();   // 断开时调用：释放当前 codec，保留 surface 与 listener；忽略后续旧数据
    public void release(); // Activity 销毁：释放 codec + surface 引用
}
```
要求：H.264 (`video/avc`)，输出到 Surface；`releaseOutputBuffer(index, true)` 渲染；有独立 drain 线程避免输入/输出互锁；容忍重配置（发送端旋转可能多次 CONFIG：先 release 旧 codec 再 configure 新）；捕获异常不崩溃，通过 onError 报告。处理 csd0 为空/仅 csd0/csd0+csd1 的情况，configure 失败可尝试仅 csd0 重试。

## 5. capture/service/util API（lead 实现）

### 5.1 `util.NetUtils`
```java
public final class NetUtils {
    public static String getDeviceName(Context ctx);        // 优先 Settings.Global.DEVICE_NAME，回退 Build.MODEL；空则 "Android 设备"
    public static List<String> getLocalIpv4Addresses();     // 非回环、站点本地 IPv4，按优先级排序（Wi-Fi 常见网段优先）
    public static List<String> getSubnetBroadcasts();       // 各 IPv4 子网广播地址，去重
    public static String getPrimaryIpv4();                  // 无则 "0.0.0.0"
    public static String normalizeHost(String input);       // trim、去 http://、去路径；只保留 host（或 IP）
    public static int parsePort(String input, int defaultPort); // 支持 "ip:port"；非法返回 default
    public static boolean isValidHost(String host);         // IPv4 或局域网主机名简单校验
}
```

### 5.2 `capture.ScreenCaptureEngine`（lead 实现）
```java
public final class ScreenCaptureEngine {
    public interface Listener {
        void onStarted(int width, int height);                    // 编码器/虚拟屏启动成功（后台线程）
        void onStats(long framesSent, long bytesSent, int fps, int width, int height); // ~1s 一次（后台线程）
        void onError(String message);                              // 编码/网络致命错误（后台线程，中文）
        void onStopped(String reason);                             // 正常停止 或 对端断开/写失败（后台线程，中文；仅回调一次）
    }
    public ScreenCaptureEngine(Context context, MediaProjection projection, Socket socket, Listener listener);
    public void start();  // 非阻塞：启动采集/编码/发送
    public void stop();   // 主动停止：发送 END、关闭 socket、release 资源、停止回调；幂等
    public boolean isRunning();
    public long getFramesSent();
}
```
行为：
- 读取当前显示尺寸（WindowManager/DisplayMetrics），长边缩放至 ≤1280（保持比例、宽高取偶数），竖屏如 576x1280，横屏 1280x576；30fps、约 6 Mbps、I 帧间隔 1s。
- MediaCodec H.264 硬编 + input surface + MediaProjection 虚拟显示；`registerCallback`（API 34 必须）；先 send CONFIG（csd-0/csd-1）再发帧；视频帧 flags 标 keyframe。
- 监听 `DisplayManager` 旋转：若旋转导致宽高变化，**复用同一个 VirtualDisplay**（Android 14+ 对同一个 MediaProjection 实例再次 `createVirtualDisplay()` 会抛 SecurityException）：`vd.setSurface(null)` → 释放旧编码器 → 新建编码器 → `vd.resize(newW,newH,dpi)` + `vd.setSurface(新 Surface)` → 发送新的 CONFIG（接收端会重配解码器）。虚拟显示一个共享会话只在开头创建一次。重建失败则通过 onError 停止，不崩溃。
- 网络写失败/对端关闭 → onStopped("对方已断开连接")（或 onError），并释放资源。
- `stop()` 后不再回调（除已在进行中的回调由 listener/UI 用标志位处理）。不持有 Activity 引用（用 `context.getApplicationContext()`）。
- 不直接操作 UI；所有回调在后台线程，由 SendActivity post 到主线程。

### 5.3 `service.ProjectionGuardService`（lead 实现）
```java
public final class ProjectionGuardService extends Service {
    public static final String ACTION_STOP_SHARE = "com.pingchuan.screenshare.ACTION_STOP_SHARE";
    public static void start(Context ctx);   // 启动前台服务（类型 mediaProjection），通知："屏传正在共享屏幕"，带「停止共享」按钮
    public static void stop(Context ctx);    // 停止前台服务
}
```
「停止共享」按钮发广播 `ACTION_STOP_SHARE`（包内）；SendActivity 动态注册接收器，收到后调用 engine.stop() + 返回/更新 UI。通知点击打开 SendActivity。API 26+ 用 NotificationChannel；API 33+ 无需通知权限也能显示 FGS 通知（但 UI 可请求 POST_NOTIFICATIONS）。

## 6. 界面与交互（ui-dev 实现）

所有界面只使用 framework（`android.app.Activity`、标准 View/XML），**不要 import androidx.***。深色现代风、中文。包名 `com.pingchuan.screenshare.ui`。

### 6.1 资源
- `res/values/strings.xml`：`app_name` = `屏传`；所有文案集中。
- `res/values/colors.xml`、`styles.xml`：主题 `Theme.PingChuan`（parent `android:Theme.Material.NoActionBar`，深色状态栏/导航栏、透明标题等；窗口背景 `#0B1020`）。`@style/Theme.PingChuan` 必须存在，供 Manifest 使用。
- 图标：`@mipmap/ic_launcher`（及 `roundIcon` 可同）；minSdk 26 可直接用 `mipmap-anydpi-v26/ic_launcher.xml`（adaptive icon：背景色/矢量前景），必须确保 aapt2 能链接。图标主题：两个屏幕 + 双向传输箭头，青绿/紫渐变，简洁高级。
- 启动图标/界面可自绘或矢量；不引入外部字体。可添加 `res/drawable` 渐变、圆角、ripple。
- 主题/风格自定，但需保证：无 ActionBar、沉浸式、状态栏图标浅色、中文不截断、小屏/平板都好看。

### 6.2 `ui.HomeActivity`（LAUNCHER）
- Logo + 名称「屏传」+ 一句 slogan（如「把画面，传到另一块屏幕」）。
- 两张主功能卡片/按钮：「发送画面」→ `SendActivity`；「接收画面」→ `ReceiveActivity`，各有图标与说明。
- 底部说明：局域网直连 · 不经过服务器 · 实时低延迟；可加一句「两台设备请连接同一 Wi-Fi」。
- 隐私/使用提示入口可选（简单说明）。

### 6.3 `ui.SendActivity`
状态机：`IDLE/SCANNING`（设备列表 + 手动输入）→ `CONNECTING` → `WAITING_APPROVAL`（连接已发，等对方允许；其实 SenderClient.connect 会阻塞直到 ACCEPT/REJECT）→ `REQUESTING_PERMISSION`（系统录屏授权）→ `SHARING`（计时、帧数、帧率、码率/状态、停止共享）→ 错误提示后可重试。
- 进入即用 `SenderDiscovery.scan(4500)` 后台扫描；展示发现的设备（名称、IP、忙碌状态），点击即连接；提供手动输入 IP/端口（默认 8989）+「连接」按钮；刷新按钮。
- 发送端必须在发送时启动 `ProjectionGuardService.start(this)`，调用 `MediaProjectionManager.createScreenCaptureIntent()`（`startActivityForResult` / `registerForActivityResult` 不便用 framework 时用前者，requestCode 自定）。`onActivityResult` RESULT_OK：
  1. `ProjectionGuardService.start(this)`；
  2. Handler 延迟约 250ms → `MediaProjection mp = ((MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE)).getMediaProjection(resultCode, data)`；
  3. `new ScreenCaptureEngine(this, mp, socket, listener).start()`；状态 SHARING。
  授权取消/失败：关闭 socket、停服务、回 IDLE 并提示。
- 等待对方允许期间显示「等待对方允许…」；连接线程用 `SenderClient.connect(host, port, NetUtils.getDeviceName(this), 8000, 12000)`。
- SHARING：显示「正在共享屏幕」、目标设备名、已共享时长、帧率/已发送帧数/码率（来自 onStats）；「停止共享」按钮调用 `engine.stop()`、关闭 socket、停服务、回 IDLE；接收端断开时 `onStopped` → 提示并回 IDLE。
- 注册 `ACTION_STOP_SHARE` 广播接收器（`registerReceiver(..., Context.RECEIVER_NOT_EXPORTED)` API 33+，低版本普通 registerReceiver），收到后停止共享。
- `onDestroy`：engine.stop()、关闭 socket、ProjectionGuardService.stop(this)、取消扫描/连接线程；防止回调泄漏（isFinishing/isDestroyed 检查 + Handler 主线程 post）。
- 发送端可以在共享时切到其他 App 展示画面（Activity 进入后台时不要停止采集/共享！只有显式停止、返回键销毁 Activity、通知栏停止或接收端断开才停止）。因此不要在 onStop 里 stop engine；onDestroy 才清理。
- 授权同意后即可离开本页展示其他应用；返回本 App 时仍能看到共享状态。
- UI 要求：设备列表优雅、空状态/扫描动画、错误提示（Toast 或内联）、手动连接不遮挡键盘（adjustResize/ScrollView）。

### 6.4 `ui.ReceiveActivity`
- 全屏深色；`SurfaceView`（自定义 `VideoSurfaceView` 等比居中，父容器匹配）负责视频；等待/未连接时显示背景图案 + 状态层。
- `onCreate`：
  - `VideoDecoder decoder = new VideoDecoder(listener)`；`VideoSurfaceHolder` 回调 `decoder.setSurface(surface)` / `setSurface(null)`；
  - `ReceiveServer server = new ReceiveServer(Protocol.TCP_PORT, callback)`；`ReceiverDiscovery discovery = new ReceiverDiscovery(Protocol.DISCOVERY_PORT, Protocol.TCP_PORT, deviceName, server::isStreaming)`；`server.start(); discovery.start();`
  - 所有 server 回调 post 到主线程；`onVideo` 回调需直接 `decoder.feed(...)`（网络线程）；`onConfig` 直接 `decoder.configure(...)`（网络线程）并 post UI 更新。
- 等待界面：显示设备名、本机 IP:端口（`NetUtils.getLocalIpv4Addresses()` + 8989；多个 IP 都显示或主 IP）、引导「在另一台设备打开屏传 → 发送画面 → 选择本机」；「重新搜索/等待连接」状态；可显示本机地址方便手动连接。
- 收到 `onApprovalRequest`：显示自定义允许弹窗（scrim + 卡片，非系统默认样式）：「『发送端名称』请求投屏」+ 允许/拒绝；允许 → `request.approve()`，状态切到「已连接，等待画面…」；拒绝 → `request.reject("对方拒绝了投屏请求")`，回等待。若正在显示其他弹窗需排队/替换。
- `onStreamStarted`：显示「已连接」状态；`onConfig` → decoder.configure + 更新视频宽高比（立即）；第一帧渲染后隐藏等待层，显示视频 + 轻量控制（顶部返回/结束按钮，几秒后自动隐藏，点画面重新显示；或常驻半透明小按钮均可）。底部可显示发送端名称、实时状态点。
- `onDisconnected(reason)`：decoder.reset()，隐藏视频层，回到等待界面并提示「连接已断开：reason」（Toast/内联），服务器继续监听。若 `onError`（监听失败）显示错误+重试/返回。
- 用户离开/结束：`server.close()`、`discovery.close()`、`decoder.release()`；`onDestroy` 做清理；Activity 使用 `configChanges` 处理旋转（Manifest 已配），Surface 尺寸变化保持画面比例。`FLAG_KEEP_SCREEN_ON`；沉浸式全屏（隐藏状态栏/导航栏，可用系统栏 insets 或 `setDecorFitsSystemWindows(false)` + 简单 padding；兼容 API 26+ 即可）。系统返回手势/返回键：结束接收回首页（可加确认，但保持简单）。
- 兼容收不到任何 UDP 广播的网络（手动 IP 兜底）；不要因发现失败而阻塞 TCP 服务。

### 6.5 Manifest 约定（lead 写）
- `<application android:theme="@style/Theme.PingChuan" android:label="@string/app_name" android:icon="@mipmap/ic_launcher" android:roundIcon="@mipmap/ic_launcher" android:allowBackup="false" android:supportsRtl="true">`
- `HomeActivity` exported=true + LAUNCHER；`SendActivity`、`ReceiveActivity` exported=false；`ReceiveActivity` 加 `android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"`。
- Service `ProjectionGuardService`（见 5.3）；权限 INTERNET/ACCESS_NETWORK_STATE/ACCESS_WIFI_STATE/FOREGROUND_SERVICE/FOREGROUND_SERVICE_MEDIA_PROJECTION/POST_NOTIFICATIONS。
- ui-dev 可以要求 UI 相关 manifest 属性，但由 lead 写入；如确需改动请在群里说，不要直接改 Manifest。

## 7. 构建与验证（lead 负责）
- 纯 SDK：`aapt2` 编译/链接资源 → `javac` + `d8` → 打包 → `zipalign` → `apksigner`；脚本 `scripts/build-apk.ps1`（`-VersionName` 默认 `1.0.0`）；产物 `dist/PingChuan-1.0.0.apk`（实际构建已对齐）。
- 签名 keystore 固定在 `keystore/pingchuan.jks`（密码等见 README）；同一签名便于覆盖升级。
- QA：主机侧协议/发现/握手测试（`tests/`，`scripts/test-core.ps1`）；APK `aapt2 dump badging`、`apksigner verify`、`zipalign -c`；静态检查（无 androidx、无权限缺失）；若环境允许尝试模拟器/真机联调，结果写 `docs/TEST_REPORT.md`。
- 目标：APK 能安装、能启动、发送端授权后能采集、接收端能发现/被连/允许/解码显示。不能实测的部分必须如实写明。

## 8. 沟通
- 开工先读本契约；接口有疑问/需要变更，立即 `send_message` 给 Lead 和对方，不要各自猜。
- 完成后向 Lead 汇报：交付文件、验证结果、未解决风险。
- 代码中文注释可适度；标识符英文；不要提交密钥到无关位置；不要动别人 scope。
