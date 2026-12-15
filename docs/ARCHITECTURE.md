# 屏传（PingChuan）技术架构

> 一个 APK，两台安卓设备，同一 Wi-Fi 下互相实时投屏：手机 → 平板、平板 → 手机都行。

## 1. 总体结构

```
┌────────────────────────── 发送端（SendActivity） ──────────────────────────┐
│  SenderDiscovery（UDP 8988 广播发现）   SenderClient（TCP 8989 握手）        │
│        │                                       │ ACCEPT 后把 socket 交给引擎  │
│        ▼                                       ▼                             │
│  ScreenCaptureEngine：MediaProjection → VirtualDisplay → MediaCodec(H.264)  │
│        │  每帧：CONFIG / VIDEO 二进制帧，写 TCP socket                       │
│  ProjectionGuardService：mediaProjection 类型前台服务（Android 14+ 必需）    │
└──────────────────────────────────────────────────────────────────────────────┘
                                     │  TCP 8989（局域网直连）
                                     ▼
┌────────────────────────── 接收端（ReceiveActivity） ───────────────────────┐
│  ReceiveServer：ServerSocket(8989) 接一个连接 → HELLO → 回调 onApprovalRequest│
│        │ ACCEPT 后开始读二进制帧                                              │
│        ▼                                                                     │
│  VideoDecoder：MediaCodec 硬解（SurfaceView 的 Surface）                      │
│        │ 首帧/尺寸变化 → CONFIG 解析 → 重建解码器；VIDEO → 喂帧 → 渲染         │
│  ReceiverDiscovery：UDP 8988 应答发现，广播本机名/端口/是否忙碌               │
└──────────────────────────────────────────────────────────────────────────────┘
```

代码分层（`app/src/main/java/com/pingchuan/screenshare/`）：

| 包 | 职责 | 依赖 |
|---|---|---|
| `core` | 协议编解码、UDP 发现、TCP 服务端（握手/审批/收帧）、发送端握手、接收端解码器、模型 | 纯 Java；`VideoDecoder` 依赖 Android MediaCodec |
| `capture` | 发送端采集/编码/发送引擎 | Android MediaProjection + MediaCodec + core.Protocol |
| `service` | 录屏期间的前台守护服务与「停止共享」通知 | Android framework |
| `util` | 设备名、局域网 IPv4、输入 host/port 规范化 | Android framework |
| `ui` | Home / Send / Receive 三个 Activity、适配器、自定义 View | Android framework（无 AndroidX） |
| `res` | 主题、颜色、字符串（中文）、布局、矢量图标、启动图标 | — |

## 2. 关键设计决策

1. **一个 APK 双角色**：同一安装包既可发送也可接收，装一次即可双向互投。相比发/收两个 APK：不会版本错配、分享只传一个文件、协议/解码/发现代码完全复用；代价只是包体略大、权限清单同时声明两种角色所需权限。
2. **不引入 Gradle / AndroidX / Kotlin**：仅用 Android SDK 自带 framework API，用 `aapt2 + javac + d8 + zipalign + apksigner` 直接构建，环境依赖最小、离线可复现、APK 体积小。
3. **H.264 硬件编解码 + 局域网 TCP**：发送端用 `MediaProjection` 做屏幕镜像，`MediaCodec` 输入 Surface 做硬件 H.264 编码（长边 ≤ 1280、30 fps、1 秒一个关键帧、码率 3.5–8 Mbps 自适应）；视频帧直接走 TCP，接收端用 `MediaCodec` 硬解渲染到 `SurfaceView`。无账号、无云端、无服务器、不出局域网。
4. **先审批再推流**：接收端收到连接后弹出「设备 X 请求投屏」的允许/拒绝；30 秒未操作自动拒绝。避免同 Wi-Fi 下被陌生设备静默投屏。
5. **发现 + 手动 IP 双通道**：UDP 8988 广播发现同网段接收端；同时支持手输 `IP` 或 `IP:端口`（跨网段/路由器隔离广播/热点等场景）。
6. **前台服务**：Android 10+ 录屏必须有 `mediaProjection` 类型前台服务；Android 14+ 还要求**先获得用户录屏授权，再启动该前台服务，然后才能 `getMediaProjection()/createVirtualDisplay()`**。前台服务通知带「停止共享」按钮，离开 App 后共享继续。
7. **旋转处理（Android 14+ 约束）**：同一个 MediaProjection 实例只能创建一次虚拟显示；发送端旋转时**复用** VirtualDisplay：`setSurface(null)` → 释放旧编码器 → 新建编码器 → `resize(新宽高)` + `setSurface(新 Surface)` → 发新 CONFIG；接收端在同一 TCP 连接内重建解码器。
8. **单向、单会话**：同一时刻只支持一台发送端投到一台接收端；第二个连接会得到 `BUSY`。不支持触控/反向控制、音频、跨网络。

## 3. 时序

```
发送端                                          接收端
  │ 点击设备 / 连接                                   │
  ├─ TCP connect(host, 8989) ───────────────────────►│ （只接受一个连接）
  ├─ "HELLO 1 <base64 设备名>\n" ──────────────────►│ 
  │                                                   ├─ onApprovalRequest(设备名)
  │                                                   ├─ UI 允许 → 回 "ACCEPT\n" / 拒绝 → "REJECT <原因>\n"
  ├─ 收到 ACCEPT                                      │
  ├─ 申请录屏授权（系统弹窗）                           │
  ├─ RESULT_OK → 启动前台服务并等待就绪 → getMediaProjection │
  ├─ engine.start(): 虚拟显示 + H.264 编码            │
  ├─ CONFIG(宽,高,SPS,PPS) ─────────────────────────►├─ 建解码器
  ├─ VIDEO(keyframe / 普通帧, pts) ──────────────────►├─ 喂解码器 → SurfaceView
  │   … 每秒统计帧数/码率 …                            │
  ├─ 旋转：重建编码器 → 新 CONFIG ───────────────────►├─ 重建解码器，继续渲染
  ├─ 用户停止：END → 关闭 socket                       ├─ onDisconnected("对方已结束投屏")
  │   或对端断开：socket EOF                            │
  │                                                   ▲ 另一侧：接收端停止 → close() → 发送端 onStopped
```

## 4. 线程模型

- **发送端**：
  - 主线程：UI、系统录屏授权回调、`ProjectionGuardService.awaitForeground` 不可放主线程（应放后台线程，服务 `onStartCommand` 也在主线程）。
  - 连接线程：`SenderClient.connect()` 阻塞握手（连接超时 8s、等待允许读超时 12s）。
  - 采集线程（`pingchuan-capture`）：`dequeueOutputBuffer` 循环、写 socket、每 10ms 检查停止/每 600ms 检查旋转；回调 `onStarted/onStats/onError/onStopped` 都在此线程，UI 自行 `post` 到主线程。
  - 写 socket 由采集线程串行进行（`writeLock` 保护），`END` 也在收尾时由采集线程写出；`stop()` 最多等 300ms 后强制关 socket。
- **接收端**：`ReceiveServer` 的 accept/读帧线程 + `VideoDecoder` 的独立 drain 线程；`onApprovalRequest` 在主线程或服务线程？见 `docs/CONTRACT.md` §4/§5（UI 回调统一 post 主线程）。解码输出在独立线程渲染，避免输入/输出互锁。
- **前台服务**：仅负责 `startForeground` 与通知交互，不承载采集逻辑；同进程静态 `CountDownLatch` 供发送端等待 FGS 就绪。

## 5. 协议摘要

完整定义见 `docs/CONTRACT.md` 第 3 节（文本行握手 + 16 字节大端二进制帧头 + payload）。

- TCP 8989：
  - 握手：`HELLO 1 <nameBase64>\n`；响应 `ACCEPT\n` / `BUSY\n` / `REJECT <reasonBase64>\n`。
  - 帧头：`int32 payloadLength | byte type | byte flags | int16 reserved | int64 ptsUs`（16 字节，大端）。
  - `CONFIG(1)`：payload = `int32 width, int32 height, int32 csd0Len, csd0, int32 csd1Len, csd1`；`csd0/csd1` 是 Annex-B 的 SPS/PPS（含 4 字节起始码）。
  - `VIDEO(2)`：payload 为 Annex-B 的 H.264 访问单元；flags bit0=关键帧；ptsUs 为编码器时间戳。
  - `END(3)`：空 payload，发送后关闭连接。
  - 上限：payload ≤ 8 MiB；握手/发现行都有长度上限。
- UDP 8988：
  - 发现请求：`PINGCHUAN_DISCOVER_V1\n` 广播到各网卡子网广播地址。
  - 应答：`PINGCHUAN_HERE_V1|<nameBase64>|<tcpPort>|<busy 0/1>\n`，单播回请求来源。
- 编码：设备名/拒绝原因用 Base64（UTF-8），避免中文/空格/换行破坏文本行。

## 6. 权限与系统约束

| 权限 | 用途 |
|---|---|
| `INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE` | TCP/UDP 局域网通信、读取网卡地址 |
| `FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_MEDIA_PROJECTION` | Android 10+/14+ 录屏前台服务 |
| `POST_NOTIFICATIONS` | Android 13+ 前台服务通知（未授权也能运行，但通知栏可能不显示） |

- 录屏授权由系统 `MediaProjectionManager.createScreenCaptureIntent()` 弹窗，每次共享都要用户确认；Android 14+ 可能每次弹出「开始录制/共享单个应用」等系统 UI。
- Android 15 QPR1+ 锁屏时系统会停止投屏并在状态栏显示提示；发送端通过 `MediaProjection.Callback.onStop` 感知并回调 `onStopped`。
- 屏幕共享期间所有屏幕内容都会传给已批准的接收端；接收端会弹出审批，但仍请只在可信 Wi-Fi 下使用。
- 应用不申请存储/相机/麦克风/位置权限；不采集音频；不驻留后台接收（接收只在 `ReceiveActivity` 前台时监听）。

## 7. 已知限制（诚实声明）

- 仅视频，无音频；无触控/键鼠反向控制；同一时刻单向单会话。
- 仅局域网直连（同一 Wi-Fi/热点，或可路由的网段）；无 NAT 穿透/中继；路由器开启 AP 隔离时无法互连。
- 传输为明文（未加密/未认证）：依赖局域网隔离 + 接收端人工审批；不宣称「加密」。
- TCP 传输对丢包敏感（弱网下可能卡顿/延迟增大），未做拥塞控制/自适应码率；Wi-Fi 较差时体验会下降。
- 首次连接需系统录屏授权；部分厂商 ROM 的后台/前台服务策略可能影响长时间共享（需允许后台运行/关闭省电限制）。
- 未在真实手机/平板硬件上实测（本环境无实体设备；模拟器能否运行见 QA 报告）；`docs/TEST_REPORT.md` 会逐项列出已验证/未验证范围。
