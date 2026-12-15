# 实现方案调研（APPROACHES）

> 回答用户的问题："如果有更好的实现方式请告诉我"。
> 编写：qa-review ｜ 日期：2026-12-15 ｜ 状态：调研结论，**第三方产品数据来自公开资料，未在本机安装实测**；所有延迟/画质均为公开描述或口径不一，仅供参考。
> 文中链接均为可核实的来源（官方页面优先）。

## 0. 一句话结论

**如果目标就是"两台安卓设备（手机 ↔ 平板）在同一 Wi-Fi 下互相投屏，要一个免费、无账号、无广告的 APK"——我们正在做的自研 APK 是最贴合的选择，而且单 APK 双角色比"发送端/接收端两个 APK"更好用。** 现成的成品 App 里没有同时满足"局域网直连 + 手机与平板互为收发 + 免费无账号 + 无广告"的：AirDroid Cast、ApowerMirror、ToDesk、向日葵都带账号/付费/远程的取向；scrcpy 只面向电脑接收；Miracast/Google Cast 只能单向投到电视/盒子；Deskreen 的接收端是浏览器、发送端是电脑。

**什么时候"更好的方式"是别的方案：**

| 你的真实需求 | 更合适的方案 | 原因 |
|---|---|---|
| 同 Wi-Fi、两台安卓、免费无账号、视频投屏 | **保持现在的自研 APK** | 完全对口，可控、无广告、不过服务器 |
| 要跨网络（4G/5G、不同 Wi-Fi）、弱网、低延迟抗丢包 | **WebRTC 方案**（或 RustDesk 这类带中继的远程工具） | TCP 直连只适合稳定局域网；WebRTC 有拥塞控制、自适应码率、STUN/TURN 穿透 |
| 偶尔用、愿意装大厂 App、能接受账号/广告/付费 | AirDroid Cast / ApowerMirror 等现成投屏 App | 零开发，但免费版有功能/时长/远程限制，隐私上数据可能经厂商网络 |
| 接收端是电脑（不是平板） | scrcpy（或 Deskreen） | 成熟、免费、低延迟；scrcpy 需开 USB 调试或 ADB，不是"纯无线开箱即用" |
| 接收端是电视 / Chromecast / 电视盒子 | Miracast 或 Google Cast 内置投屏 | 系统级、无需装接收端；但单向、只到电视类设备 |
| 只传文件不投屏 | LocalSend / KDE Connect | 免费、离线、无账号；不是实时画面 |

---

## 1. 我们正在做的方案：自研单 APK（推荐，当前场景）

### 1.1 是什么

一个 APK 同时包含"发送端"和"接收端"两种角色：

- **发送端**：`MediaProjection` 申请录屏授权 → 创建虚拟屏 → `MediaCodec` 硬编码 H.264 → 按自定义协议（长度 + 类型 + PTS 帧头）通过 **TCP 8989** 发给对方。
- **接收端**：`ServerSocket` 监听 → `MediaCodec` 硬解 → `SurfaceView` 显示；接收前弹出**批准/拒绝**对话框。
- **发现**：UDP 8988 广播发现 + 手动输入 IP 兜底。
- **范围**：仅视频、仅局域网、无账号、无服务器、无第三方库、纯 Java（Android 原生 API）。

### 1.2 优点（对用户的实际意义）

- **免费、无广告、无账号**，流量不出局域网（不经过任何云服务器）。
- **低延迟**：同 Wi-Fi 下硬编硬解 + 局域网直连，体感延迟通常在几十毫秒到一两百毫秒量级（取决于路由器和编码器，需真机实测——目前本项目**尚未做真机测试**，见第 8 节）。
- **一个 APK 两种角色**，谁发送谁接收都行，两台设备装同一个包。
- 体积小、依赖少、代码可控，出问题能自己改。

### 1.3 缺点与局限（必须诚实告诉用户）

- **只局域网**：跨路由器/跨网络/NAT 后面连不上；AP 隔离（访客 Wi-Fi）下也连不上。
- **TCP 的队头阻塞**：Wi-Fi 丢包时，TCP 重传会卡住后面的帧，画面出现"顿一下再追帧"；同网段好 Wi-Fi 问题不大，弱网比 WebRTC 差。
- **仅视频**：v1 不带音频，也不能在平板上反向控制手机。
- **编码器兼容性**：H.264 Baseline 是 Android 强制支持能力（见 [Android 支持的媒体格式](https://developer.android.com/media/platform/supported-formats)），兼容性最好；但不同厂商硬编码器的码率/码控/分辨率行为有差异，个别机型要实测。
- **无加密/无认证**：TCP 传输是明文 H.264；接收端"批准"只是防误连，不是身份认证。隐私卖点只能表述为"不出局域网"，不能说"加密传输"。（同 Wi-Fi 下 WPA2/WPA3 保护链路，但同一网络里的设备理论上能做 ARP 欺骗等。）
- **Android 14/15 的系统限制**：每次开始共享都要用户点一次录屏授权；Android 14+ 同一个 MediaProjection 只能创建一次 VirtualDisplay（旋转必须用 `resize/setSurface`，不能在原投影上重建）；Android 15 QPR1+ 锁屏会自动停止投屏并在状态栏显示提示。见 [MediaProjection 指南](https://developer.android.com/media/grow/media-projection) 与 [Android 14 行为变更](https://developer.android.com/about/versions/14/behavior-changes-14)。
- **尚无真机测试**：目前只有构建与静态/主机侧验证，真机可用性、实际延迟、稳定性均"待验证"。

### 1.4 什么时候它不是最佳

- 需要把画面发到**外网/异地**或**弱网**环境 → 见第 2 节 WebRTC。
- 需要**接收端是电脑或电视** → 见第 3 节的 scrcpy / Miracast。
- 需要**音频**或**远程控制** → 当前版本不具备。

---

## 2. WebRTC 路线（同一场景下的"升级版"）

### 2.1 是什么

用 WebRTC 协议栈替代"MediaCodec 裸流 + TCP"：H.264/VP8 硬件编解码 + RTP/RTCP + ICE/STUN/TURN + 拥塞控制，Android 端可基于现成库（如 GetStream 维护的 [stream-webrtc-android](https://github.com/GetStream/webrtc-android)，预编译 libwebrtc，API 21+）接入，不需要自己实现传输层。

### 2.2 优势

- **弱网/丢包表现好得多**：WebRTC 使用 Google Congestion Control（GCC）做带宽估计与自适应码率（参考 [arXiv:2201.07738](https://arxiv.org/html/2201.07738v1)），丢包时降码率/抗丢包而不是像 TCP 那样全部等重传。
- **NAT 穿透**：ICE + STUN/TURN（[RFC 8445](https://www.rfc-editor.org/info/rfc8445/)）。同一局域网时直接 P2P，跨网络时由 TURN 中继——这是"有服务器"的方案。
- **协议成熟**：回声消除/抖动缓冲/音视频同步都是现成的，将来要加音频、远程控制基础更好。
- **生态**：可以和网页端（浏览器作为接收端）互通。

### 2.3 代价

- **APK 明显变大**：libwebrtc 原生库多 ABI，包体通常从几 MB 涨到十几到几十 MB（具体需实测）；对"发给别人装"的场景反而更麻烦。
- **信令复杂**：需要交换 SDP/ICE candidate。纯局域网要么自己用 TCP/UDP 做信令（等于又写一套），要么引入信令服务器（又回到账号/服务器）。
- **TURN 服务器成本与运维**：跨网络时必须有公网中继，不再是"零服务器"。
- **集成与调试风险高**：版本、ABI、权限、编解码协商、表面渲染的坑较多；对本项目当前"无第三方依赖"的约束是根本性改变。
- **Android 上同样的录屏授权/前台服务限制依然存在**，并没有绕过 MediaProjection。

### 2.4 什么时候值得

需要**跨网络/远程**、**弱网可用**、**带音频**、或**未来要兼容浏览器端**时值得投入；仅仅"同 Wi-Fi 视频投屏"则属于过度设计。折中路线：先保留现有协议，把 UDP 发现与 TCP 传输设计成可替换模块，v2 再评估 WebRTC。

---

## 3. 现成应用调研

> 说明：下表的"能否手机↔平板"指官方定位与公开功能描述。**均未在本机安装实测**；收费与限额信息以官方页面为准（部分来自第三方页面，已标注）。

| 方案 | 定位 | 手机→平板 / 平板→手机 | 局域网直连 / 是否需账号 | 费用 | 延迟与画质（公开口径） | 结论 |
|---|---|---|---|---|---|---|
| **自研 PingChuan APK** | 安卓设备间局域网投屏 | 双向（单 APK 双角色） | 直连、无账号、无服务器 | 免费 | 硬编硬解；**待真机实测** | 当前场景最优 |
| **scrcpy** | 安卓 → 电脑 镜像/控制 | 否（官方无安卓端）；安卓→安卓需第三方 ScrcpyForAndroid + ADB | 局域网/ USB 均可，无需账号 | 免费开源 | 官方称 35–70ms（[README](https://github.com/Genymobile/scrcpy)） | 接收端是电脑时最佳；不是平板方案 |
| **RustDesk** | 跨平台远程桌面 | 双向（Android 可被控也可控制） | 默认需 ID/中继服务器；可自建 hbbs/hbbr；直连 IP 模式存在但非开箱即用 | 免费开源，自建有服务器成本 | 取决于网络和编码；远程桌面取向 | 跨网络/远程控制强，但重、需服务器、非纯投屏 |
| **AirDroid Cast** | 投屏到电脑/手机/电视/浏览器 | 支持多端互投，含接收端 | 同 Wi-Fi 可用；远程需付费；**免费账号不支持远程网络** | 免费版基础投屏，完整触控/多设备付费 | 未找到统一官方延迟数字 | 免费版受限、账号制、隐私经厂商网络 |
| **ApowerMirror（傲软投屏）** | 手机投电脑/平板 | 支持"手机投平板、平板投手机" | 同 Wi-Fi / 远程均可，需装 App | 免费用户单次约 10 分钟，无限时/完整功能需付费 | 未找到官方统一延迟数字 | 功能对口但免费受限、付费、账号 |
| **ToDesk** | 远程控制/协作 | 远程控制取向 | 需账号，远程经厂商服务器 | 免费档 + 付费档（第三方页面称免费约 80 小时/月，以官网为准） | 远程桌面延迟随网络 | 远程控制不是"局域网投屏" |
| **向日葵（Oray）** | 远程控制 | 远程控制取向 | 需账号 | 免费档功能/速度有限，以官网为准 | 远程桌面延迟随网络 | 同上 |
| **Deskreen** | 电脑投到任意带浏览器的设备 | 否：**发送端只能是电脑**，接收端是浏览器 | 局域网、无账号、可离线 | 开源免费，另有 Pro | 未找到官方统一延迟数字 | 接收端不用装 App 是亮点，但不覆盖"手机→平板" |
| **Miracast** | Wi-Fi 联盟标准，屏幕镜像到显示设备 | 单向投到电视/显示器/Windows PC；**Android 原生支持自 Android 6.0 起被移除**，看厂商是否保留 | Wi-Fi Direct，不需要路由器/账号 | 免费（系统内置） | 系统级硬编，通常低延迟 | 接收端须是 Miracast 认证设备；安卓平板作接收端不可靠 |
| **Google Cast** | 谷歌投屏协议 | 单向投到 Chromecast/Android TV/内置 Cast 的电视 | 需同一网络 + Cast 接收设备；无需账号即可镜像 | 免费（需硬件） | 镜像延迟通常高于 Miracast | 不是手机↔平板方案 |
| **KDE Connect** | 手机与电脑互联工具 | 否：文件、通知同步、遥控、虚拟触控板等，**无实时屏幕共享** | 局域网、配对即可、无账号 | 免费开源 | — | 功能不匹配 |
| **LocalSend** | 局域网文件互传（类 AirDrop） | 否：只传文件/文本，不投屏 | 局域网、离线、无账号、HTTPS 加密 | 免费开源 | — | 功能不匹配 |

**逐项要点：**

- **scrcpy**：官方（[README](https://github.com/Genymobile/scrcpy)）明确面向"用电脑键鼠控制安卓"，支持 USB 或 TCP/IP，要求目标机开启 USB 调试（OTG 模式除外），无账号、无广告、不出网。官方**没有 Android 接收端**；第三方 [ScrcpyForAndroid](https://github.com/zwc456baby/ScrcpyForAndroid) 是把 scrcpy 服务端 + adb 移植到安卓，目标机仍要开启"网络 ADB / 无线调试"并在弹窗里允许调试——对普通用户来说门槛高、稳定性靠 adb，**不算"手机→平板"的成品方案**。
- **RustDesk**：官方文档（[Android 客户端](https://rustdesk.com/docs/en/client/android/)、[自建服务器](https://rustdesk.com/docs/en/self-host/)）说明安卓可作被控端/控制端；被控端每次要授权录屏并开启无障碍服务才能接收输入；锁屏时无法被控；官方博客（[remote control on Android/iOS](https://rustdesk.com/blog/rustdesk-remote-control-android-ios)）说明尚未上架 Google Play（经 GitHub/F-Droid 分发）。局域网直连需要配置 ID/中继服务器指向（[讨论](https://github.com/rustdesk/rustdesk/discussions/5054)），不是装完即用。**定位是远程桌面而非纯投屏**——如果用户想要"局域网、免服务器、只投屏"，它太重了。
- **AirDroid Cast**：官网（[airdroid.com/cast](https://www.airdroid.com/cast/)）支持 Android/iOS/Windows/macOS/Web/Android TV 间投屏，有网页接收端；但**免费账号不支持远程网络**（远程投屏需付费），高级触控/多设备也要付费，需账号登录（免费仅 1 台设备在线）。属于"大厂方案"，能力全但免费版受限且数据路径依赖厂商网络。
- **ApowerMirror**：官网手机投屏页（[apowersoft.com/phone-mirror](https://www.apowersoft.com/phone-mirror)）明确写有"Mirror phone to tablet and stream tablet to phone"，功能上最接近；但免费用户单次约 10 分钟、无限时/全功能需付费（[会员页](https://www.apowersoft.com/apowermirror-membership)）。**如果用户只求"能用、懒得自己维护"，这是最值得试的现成 App**，但账号/付费/广告式引导是代价。
- **ToDesk / 向日葵**：远程控制工具，走账号 + 厂商服务器；局域网/远程都能用，但本质是"远程桌面"，投屏只是其中一种画面来源，且免费版有限制（具体额度以官网为准）。若用户要的是"手机↔平板互投"，它们的使用路径（账号、被控端授权、远程 ID）反而比自研 App 长。
- **Deskreen**：官网（[deskreen.com](https://deskreen.com/)）是电脑端（Windows/Linux/macOS）软件，**接收端是任意带浏览器的设备、无需装 App**，局域网内可离线使用、开源、支持整屏/单窗口/多观众；但**发送端只能是电脑**，不覆盖"手机→平板"。
- **Miracast / Google Cast**：都是"投到大屏"的单向方案，不是手机↔平板互投。Miracast 自 Android 6.0 起 Google 原生支持被移除（[维基](https://en.wikipedia.org/wiki/Miracast)、[Google Cast 维基](https://en.wikipedia.org/wiki/Google_Cast)），各厂商是否保留、是否互为接收端都不保证。
- **KDE Connect / LocalSend**：都是局域网协作/传文件好工具，但**没有实时屏幕共享**（[KDE Connect 功能](https://kdeconnect.kde.org/)、[LocalSend](https://localsend.org/)），不满足需求。

---

## 4. 其他技术路线

| 路线 | 思路 | 优点 | 缺点 | 适用性 |
|---|---|---|---|---|
| **WebView + WebRTC 网页** | 发送端/接收端用浏览器打开网页完成投屏；接收端可不装 APK | 接收端零安装；跨平台；有现成 WebRTC | **安卓浏览器不支持 `getDisplayMedia` 屏幕捕获**（[Chromium issue 40418135](https://issues.chromium.org/40418135)、[StackOverflow](https://stackoverflow.com/questions/59633978/getdisplaymedia-not-working-correctly-on-android-device)），发送端仍需原生 App；还需要信令/WebRTC 库或浏览器原生；延迟与表现依赖浏览器 | 适合"接收端是电脑/浏览器"；作为发送端不可行 |
| **ADB / scrcpy over Wi-Fi** | 平板开无线调试/网络 ADB，用 scrcpy 或 adb 命令投屏 | 成熟、低延迟、免费 | **必须有 PC/ADB 环境**（或第三方 App 内置 adb）；每次连接要授权调试；不是独立 APK 方案；普通用户门槛高 | 仅作为调试/开发用途 |
| **MediaProjection + 原始 RGBA/MJPEG over WebSocket** | 抓屏后直接发位图或 JPEG | 实现最简单、接收端用任何图片解码即可 | **带宽大**（1080p30 MJPEG 通常几十到上百 Mbps）、CPU/发热高、延迟大；WebSocket 仍走 TCP | 只适合低分辨率/低帧率演示，不如 H.264 硬编 |
| **RTSP/RTP** | 发送端当 RTSP 服务器，接收端用播放器/自研拉流 | 标准化、可对接播放器 | 安卓没有现成 RTSP 客户端要自己写或引依赖；RTSP 信令 + RTP 包封装复杂；UDP RTP 在 Wi-Fi 下本身不保证可靠 | 适合对标准协议有要求的场景，当前不必 |
| **WebRTC DataChannel** | 用数据通道传递画面 | 可靠/不可靠通道可配 | 仍需自己编码打包，DataChannel 只是传输，解决不了编解码；相比 RTP 无特别优势 | 无必要 |
| **蓝牙** | 蓝牙传输视频 | 无需 Wi-Fi | 带宽太低（几 Mbps 甚至更低），不适合视频 | 不适用 |
| **USB 直连** | USB 数据线投屏/ADB 转发 | 稳定、低延迟 | 不是无线，违背"无线投屏"目标 | 可选补充 |

---

## 5. 推荐矩阵（怎么选）

**决策顺序：**

1. **两台设备是否都是安卓、只需局域网、要免费且无账号？**
   - 是 → **自研 APK（本方案）**，保持单 APK 双角色。
   - 否 → 继续。
2. **接收端是不是电脑/浏览器？**
   - 是 → scrcpy（电脑接收、需 ADB）或 Deskreen（电脑发送、浏览器接收）；不需要自研 App。
3. **接收端是不是电视/盒子？**
   - 是 → 用系统内置的 Miracast / Google Cast（厂商保留情况不同）。
4. **是否需要跨网络、弱网、远程控制或带音频？**
   - 是 → WebRTC 自研（或 RustDesk 这类成熟远程工具）；预算和复杂度要按第 2 节评估。
5. **是否接受账号/付费/广告，只要"能用就行"？**
   - 是 → 先试 AirDroid Cast / ApowerMirror 免费版；注意免费限制和隐私路径。

**场景对照：**

| 场景 | 推荐 | 次选 | 不推荐 |
|---|---|---|---|
| 家里/会议室：手机投平板，同一 Wi-Fi | **本 APK** | ApowerMirror 付费版 | WebRTC（过度设计） |
| 手机热点给平板（无路由器） | **本 APK**（手机开热点、平板连上后手动 IP/自动发现） | — | 依赖路由器的方案 |
| 访客 Wi-Fi / AP 隔离 | 都连不了；**改连同一热点或直连** | — | 任何局域网方案 |
| 平板投手机（反向） | **本 APK**（单 APK 双角色） | ApowerMirror | scrcpy |
| 投到电脑 | scrcpy | Deskreen（只显示不控制） | 本 APK |
| 投到电视 | Miracast / Google Cast | HDMI 投屏器 | 本 APK |
| 异地/跨网络 | WebRTC 自研或 RustDesk/ToDesk/向日葵 | — | 本 APK |
| 只传文件 | LocalSend | KDE Connect | 本 APK |
| 无网环境（完全离线局域网） | **本 APK** | LocalSend（仅文件） | 依赖云服务的 App |

---

## 6. 关于"一个 APK 还是两个 APK"

用户需求是"APK"（单数），我们的设计是**一个 APK 同时具备发送端和接收端**，比分成"发送端 APK + 接收端 APK"更好，理由：

1. **装一次、两边通用**：两台设备装同一个包，谁投谁收都行，不用事先决定哪台装哪个包。
2. **不会版本错配**：协议解析/修复只要两端同一版本，减少"发了新包接收端没更新"的兼容问题。
3. **分享简单**：只传一个文件，不用解释两个安装包的区别。
4. **代码复用与测试统一**：协议、发现、布局共用一套代码。

代价：包略大（多一个角色的界面/代码，但都是纯 Java、无库，影响很小）；权限清单同时列出两种角色所需权限（网络、前台服务、录屏相关），用户看到的权限与"两者都支持"一致，不算多余。**结论：单 APK 双角色是更好的工程设计，建议保持。**

---

## 7. 对本方案后续演进的建议（按性价比排序）

1. **保底可靠性**：自动发现失败时的手动 IP 已是兜底，建议再补"扫码/输入 6 位配对码"（v2）。
2. **清晰标注局限**：在 UI/README 里写明"仅局域网、仅视频、明文传输、每次需授权录屏"。
3. **自适应码率**（按发送缓冲/带宽反馈降码率）比直接换 WebRTC 便宜得多，能缓解 TCP 拥塞后的卡顿。
4. **音频**：Android 10+ 可用 `AudioPlaybackCapture` 采集应用内音频（需应用允许），是 v2 的合理增量。
5. **Android 14+ 旋转**：用 `VirtualDisplay.resize()/setSurface()` 而不是重建（见 QA 报告中的发现）。
6. **加密**：如需"同一网络也不被窃听"，可在 TCP 上加 TLS（自签证书需处理信任）或至少明确张贴"明文"说明；注意这会增加复杂度。
7. **远程控制/跨网络**：需求明确后再上 WebRTC，不建议现在为"可能以后要"而引入。

---

## 8. 参考资料

- scrcpy 官方仓库与 README：https://github.com/Genymobile/scrcpy
- ScrcpyForAndroid（第三方安卓端口）：https://github.com/zwc456baby/ScrcpyForAndroid
- RustDesk Android 客户端文档：https://rustdesk.com/docs/en/client/android/
- RustDesk 自建服务器（hbbs/hbbr）：https://rustdesk.com/docs/en/self-host/
- RustDesk 博客（Android/iOS 远程控制说明）：https://rustdesk.com/blog/rustdesk-remote-control-android-ios
- RustDesk 直连模式讨论：https://github.com/rustdesk/rustdesk/discussions/5054
- Deskreen 官网：https://deskreen.com/
- AirDroid Cast 官网：https://www.airdroid.com/cast/
- ApowerMirror 手机投屏：https://www.apowersoft.com/phone-mirror ｜ 会员说明：https://www.apowersoft.com/apowermirror-membership
- ToDesk 微软商店页：https://apps.microsoft.com/detail/xpdlt6q62bfqkz
- 向日葵资讯页（第三方对比，仅供参考）：https://sunlogin.oray.com/news/55044.html
- KDE Connect：https://kdeconnect.kde.org/
- LocalSend：https://localsend.org/
- Miracast（维基）：https://en.wikipedia.org/wiki/Miracast
- Google Cast（维基）：https://en.wikipedia.org/wiki/Google_Cast
- GetStream webrtc-android：https://github.com/GetStream/webrtc-android
- WebRTC 拥塞控制（GCC）论文：https://arxiv.org/html/2201.07738v1
- ICE 规范 RFC 8445：https://www.rfc-editor.org/info/rfc8445/
- 浏览器屏幕捕获在安卓不可用：https://issues.chromium.org/40418135 ｜ https://stackoverflow.com/questions/59633978/getdisplaymedia-not-working-correctly-on-android-device
- Android 支持的媒体格式（H.264）：https://developer.android.com/media/platform/supported-formats
- MediaProjection 指南：https://developer.android.com/media/grow/media-projection
- Android 14 行为变更（MediaProjection 每次同意/单次 createVirtualDisplay）：https://developer.android.com/about/versions/14/behavior-changes-14
- Android 14 复用 MediaProjection Intent 报错实例：https://stackoverflow.com/questions/76804553/reusing-media-projection-intent-on-android-14

---

## 9. 局限声明

- 以上第三方产品信息来自官方站点、文档与公开讨论，**未在本机逐个安装实测**；价格/免费额度/功能可能随版本变化，请以官方页面为准。
- 本项目自身**尚未进行真机测试**（当前构建机无安卓设备），延迟、画质、稳定性、兼容性数据均待 QA 真机阶段补充；详见 `docs/TEST_REPORT.md`。
