# 屏传 · PingChuan

[English](README.md) | 简体中文

**手机 ⇄ 平板 局域网实时投屏。** 一个 APK 同时是发送端和接收端：手机能把画面投到平板，平板也能把画面投到手机。不需要账号、不经过服务器、画面不出局域网。

- 安装包：[dist/PingChuan-1.0.2.apk](dist/PingChuan-1.0.2.apk)（Android 8.0 / API 26 及以上，150 KB；本机自签，仅用于侧载测试）——**修复了打开「接收画面」闪退与接收端黑屏**，请使用此版本；已在两个 Android 14 模拟器上完成双向端到端验证，**真机尚未验证**，见 `docs/TEST_REPORT.md` §9
- 应用名：屏传　包名：`com.pingchuan.screenshare`　版本：1.0.2（versionCode 3）
- 界面语言：简体中文

## 怎么用（两步）

两台设备连同一个 Wi‑Fi（或一台开热点、另一台连上）。

1. **接收方**：打开屏传 →「接收画面」，页面会显示「本机地址」（如 `192.168.1.20:8989`）。保持页面在前台。
2. **发送方**：打开屏传 →「发送画面」→ 在「发现的设备」里点对方设备（或把上面的地址填进「手动连接」）→ 在接收方弹窗点「允许」→ 发送方在系统弹窗允许录制屏幕 → 开始实时投屏。

共享期间可以切到后台（通知栏有「停止共享」按钮），但请保持发送方屏幕常亮。结束方式：发送方点「停止共享」，或接收方点「结束接收」/返回，双方都会收到结束提示。

> 反向投屏（平板 → 手机）就是把两台设备的角色对调，操作完全一样，因为只有同一个 APK。两台都打开「接收画面」也可以，谁发起谁就是发送方。

## 功能

- 双向：A→B、B→A 都可以，单 APK 双角色
- 自动发现：UDP 广播列出同网段的接收端；发现不了时可手动输入 `IP` 或 `IP:端口`
- 接收审批：收到请求后必须由接收端点「允许」，30 秒未操作自动拒绝；正在投屏时第二个连接会被明确拒绝（对方提示「正在投屏」）
- 硬件编解码：H.264（MediaCodec），长边 ≤ 1280、约 30 fps、每秒关键帧、发送端每秒主动请求同步帧；码率按分辨率自动取 3.5–8 Mbps（VBR）；接收端在首个关键帧就绪前不喂普通帧，避免解码器输入缓冲被占满导致黑屏
- 旋转自适应：发送端横竖屏切换时重建编码器并通知接收端重新配置解码器，不中断会话
- 分享后台继续：`mediaProjection` 类型前台服务 + 通知栏「停止共享」
- 明文局域网直连：无账号、无云、无统计、无第三方 SDK、不申请存储/相机/麦克风/位置权限

## 更新记录

### 1.0.2（2026-12-15）
- **修复打开「接收画面」闪退**（用户反馈）：Android 11+ 上在 `setContentView` 之前调用 `enterImmersive()`，框架内部 `PhoneWindow.getInsetsController()` 因 DecorView 为空抛 `NullPointerException`，导致 `ReceiveActivity` 启动即崩溃。现改为先 `setContentView` 再进入沉浸式，并对 `getWindowInsetsController()` 做空值兜底。
- **修复接收端黑屏**（模拟器实测发现）：解码器在首个关键帧可用前就喂入 P 帧，输入缓冲被占满，之后到达的关键帧全部被丢弃（日志 `drop keyframe: decoder input buffer busy`），接收端一直黑屏。现接收端在首个关键帧入队前丢弃普通帧、暂存最新关键帧并在解码线程补送；发送端每秒请求一次同步帧（关键帧）。
- **修复端口号不显示**：接收页「端口」标签补上实际端口（如「端口 8989」）。
- 已在两个 Android 14（API 34）模拟器上验证：双向投屏（手机⇄平板角色对调）、允许/拒绝/30 秒超时/停止共享/结束接收均正常，接收端无崩溃、无丢关键帧日志。截图见 `dist/screenshots/`：
  [`receive-v102.png`](dist/screenshots/receive-v102.png)、[`receive-v102-later.png`](dist/screenshots/receive-v102-later.png)（接收端显示发送端画面并持续更新）、[`receive-reverse-v102.png`](dist/screenshots/receive-reverse-v102.png)（反向投屏）。

### 1.0.0（2026-12-15）
- 首个可侧载版本：单 APK 双角色、UDP 自动发现 + 手动 IP、接收审批（30 秒超时）、H.264 硬件编解码、旋转自适应、前台服务后台续投。

## 「有没有更好的实现方式？」

结论：**对「两台安卓、同一 Wi‑Fi、免费无账号、一份 APK」这个需求，当前的自研单 APK 就是最贴合的方案。** 现成产品里没有同时满足这四点的：

| 方案 | 为什么不是更好 |
|---|---|
| AirDroid Cast / ApowerMirror 等 | AirDroid Cast 的局域网/远程与高级功能需付费账号；ApowerMirror 免费单次约 10 分钟；都依赖账号/云服务 |
| ToDesk / 向日葵 | 远程控制 + 账号 + 服务器，方向与「局域网直连投屏」不同 |
| scrcpy / ScrcpyForAndroid / Deskreen | scrcpy 接收端只能是电脑；ScrcpyForAndroid 需要 ADB 且非成品；Deskreen 发送端只能是电脑、接收端是浏览器 |
| Miracast / Google Cast | 只能投到电视/接收器类设备，基本单向，不适合手机⇄平板互投 |
| KDE Connect / LocalSend | 传文件/通知/遥控，不传屏幕画面 |
| WebRTC（如 stream-webrtc-android） | 跨网/弱网/音频/远端控制时才是更优解（自适应码率、ICE/STUN/TURN），但包体更大、需要信令服务器、跨网还要 TURN 中继，对纯局域网互投是过度设计 |

什么时候该换路线：需要跨网络或弱网稳定 → WebRTC 方案；需要被电脑看 → scrcpy/Deskreen；需要投到电视 → 系统投屏；需要「零安装接收端」→ 网页方案（但安卓浏览器不支持屏幕捕获，发送端仍需原生 App）。完整对比、参考链接与局限见 [docs/APPROACHES.md](docs/APPROACHES.md)。

## 自己构建

环境：JDK 17 + Android SDK（`platforms/android-35`、`build-tools/35.0.0`）。无 Gradle、无 AndroidX、无联网依赖。

```powershell
# Windows PowerShell 5.1 或 PowerShell 7 均可
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1
# 可选参数：-VersionName 1.0.2 -VersionCode 3 -JdkRoot <jdk> -SdkRoot <sdk>
```

产物在 `dist\PingChuan-1.0.2.apk`（带 debug 级签名，**仅用于本机侧载测试**；正式分发请换成自己的密钥并妥善保管）。仓库**不提交签名密钥**：首次构建时脚本会在 `keystore/pingchuan.jks` 自动生成一把测试密钥（可用 `-Keystore` 指定自己的密钥）。因此自行构建的 APK 与仓库中已提交的 `dist/PingChuan-1.0.2.apk` 签名不同，不能直接覆盖安装，需先卸载旧包或使用同一密钥。

> Windows 版 `aapt2` 不支持含中文的目录路径：当工程位于中文路径下时，脚本会自动把 `app/src/main` 暂存到纯 ASCII 临时目录（`%TEMP%\pingchuan-build-stage`，也可用 `-StageRoot <ascii路径>` 或环境变量 `PINGCHUAN_BUILD_STAGE` 指定）完成构建，最终 APK 仍写回 `dist\`。

构建步骤：`aapt2 compile` 资源 → `aapt2 link` 生成 `R.java` 与基础 APK → `javac`（Java 8 字节码）→ `d8` 生成 dex → 打入 APK → `zipalign` → `apksigner sign/verify`。详见 `scripts/build-apk.ps1`。

主机侧协议测试：`powershell -NoProfile -ExecutionPolicy Bypass -File tests\run-core-tests.ps1`（纯 JVM，不需要设备）。

## 项目结构

```
app/src/main/
  AndroidManifest.xml
  java/com/pingchuan/screenshare/
    core/      协议、UDP 发现、TCP 服务端与发送握手、H.264 解码器（纯 Java + MediaCodec）
    capture/   屏幕采集 / 编码 / 发送引擎
    service/   录屏前台守护服务
    util/      设备名、局域网地址、地址解析
    ui/        Home / Send / Receive 三个页面
  res/         布局、主题、颜色、字符串（中文）、图标
docs/          方案对比、架构、契约、QA 计划、测试报告
scripts/       一键构建脚本
tests/         主机侧核心测试
keystore/      测试签名密钥（构建时自动生成，不提交 git）
dist/          安装包输出（含已构建的 PingChuan-1.0.2.apk 与验证截图）
```

## 文档

- [docs/APPROACHES.md](docs/APPROACHES.md)：实现方式对比、现成 App 调研、何时该换 WebRTC
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)：架构、时序、线程模型、协议摘要、系统限制
- [docs/CONTRACT.md](docs/CONTRACT.md)：模块接口与协议逐字段定义
- [docs/QA_PLAN.md](docs/QA_PLAN.md)、[docs/TEST_REPORT.md](docs/TEST_REPORT.md)：测试用例、已执行/未执行项与证据
- [docs/USER_GUIDE.md](docs/USER_GUIDE.md)：安装、权限、逐场景操作、常见问题排查

## 已知限制（实话实说）

- 仅视频，**无音频**；只投屏，不支持触控/键盘反向控制。
- 仅局域网直连：两台设备要在同一 Wi‑Fi/热点，或路由可达；路由器开启「AP 隔离」时无法互连；不支持跨网络/NAT 穿透。
- 传输**未加密**：靠局域网隔离 + 接收端人工批准保证基本安全，请只在可信网络使用，不要用它传密码等敏感内容。
- 基于 TCP，弱网/丢包时可能卡顿，没有 FEC/自适应码率；Android 14/15 的录屏授权与锁屏限制由系统控制。
- **未在真实手机/平板上实测**：开发环境没有实体设备；1.0.2 已在两个 Android 14 模拟器上跑通双向投屏、允许/拒绝/超时/停止等流程，但真实硬件编解码器、厂商 ROM、Wi‑Fi 热点/AP 隔离、旋转/后台/锁屏等仍需你安装后按 [docs/USER_GUIDE.md](docs/USER_GUIDE.md) 的真机检查清单验证。`docs/TEST_REPORT.md` 如实区分「已验证」与「待真机验证」。
- 测试签名仅适合侧载；上架应用商店需自行更换签名并遵守各商店政策。
