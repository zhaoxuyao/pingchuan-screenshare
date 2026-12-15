# QA 计划（QA_PLAN）

> 项目：屏传（PingChuan）Android 局域网投屏 ｜ 编写：qa-review ｜ 日期：2026-12-15
> 配套文档：`docs/CONTRACT.md`（需求与协议）、`docs/APPROACHES.md`（方案调研）、`docs/TEST_REPORT.md`（最终验证记录）。

## 1. 目标与范围

验证 `dist/PingChuan-1.0.0.apk` 及其源码满足 CONTRACT.md：

- 一个 APK 同时支持发送端与接收端，Android 8.0+（minSdk 26）/ target 34 / compile 35；
- 局域网直连（TCP 8989、UDP 8988 发现 + 手动 IP 兜底），无账号、无服务器、无第三方依赖；
- 发送端 MediaProjection + MediaCodec H.264 → 自定义帧协议 → 接收端硬解显示；
- 接收端批准/拒绝、BUSY，严格握手与超时；
- 基本健壮性：断开重连、旋转、切后台、锁屏、拒权、错误 IP 等。

**不在本次范围**：公网/跨网络/NAT 穿透、音频、远程控制、多客户端、加密/防攻击审计、性能基准（除非有设备可测）。

## 2. 测试环境与现实约束（诚实声明）

| 环境 | 状态 | 能测什么 |
|---|---|---|
| Windows 构建机（本机） | 可用；`D:\AndroidDev` 下 JDK、Android SDK（build-tools 35.0.0、platforms/android-35、platform-tools） | 构建、静态/打包检查（aapt2/apksigner/zipalign/unzip）、主机侧协议单测、源码审查 |
| 安卓模拟器 | 启动时未知；若 `D:\AndroidDev\sdk\emulator` 可用且有系统镜像才尝试；否则记为未执行 | 安装/启动/UI 冒烟；**不能**代表真实硬编码器/相机/网络行为；两台模拟器做收发无法代表真机延迟 |
| 真实安卓设备（手机/平板） | **当前没有**。无真机则真机矩阵全部为 PENDING，不得写成 PASS | 端到端投屏、真实延迟、不同 ROM 编码器兼容性、Wi-Fi/热点/AP 隔离、锁屏、旋转等 |
| 手机热点/AP 隔离环境 | 无真机无法测 | — |

**结论口径：** 本报告能把"APK 结构完整、签名有效、Manifest 合规、协议单测通过、静态代码无明显缺陷"测实；**所有端到端观看体验必须由真机验证，否则如实标 PENDING**。

### 2.1 环境自检命令（实际执行时记录输出）

```powershell
$env:ANDROID_HOME = 'D:\AndroidDev\sdk'
$sdk = 'D:\AndroidDev\sdk'; $bt = Join-Path $sdk 'build-tools\35.0.0'
Get-ChildItem $bt, (Join-Path $sdk 'platform-tools'), (Join-Path $sdk 'platforms') -ErrorAction SilentlyContinue | Select-Object FullName
& "$bt\aapt2.exe" version
& "$bt\apksigner.bat" --version
& (Join-Path $sdk 'platform-tools\adb.exe') version
# 模拟器是否存在（无则跳过）
Test-Path (Join-Path $sdk 'emulator\emulator.exe')
```

## 3. 测试分级与用例

编号规则：`S-` 静态/打包，`H-` 主机侧协议/单测，`R-` 源码审查，`E-` 模拟器，`D-` 真机手动。状态：PASS / FAIL / PENDING / N/A（附证据）。

### 3.1 L0 主机侧协议与单元测试（本机可执行）

入口：`scripts/test-core.ps1`（存在则运行）或 `tests/` 下的测试程序；记录命令与完整输出。

| ID | 用例 | 期望 |
|---|---|---|
| H-01 | 帧头编解码：大端 int32 长度 + 类型 + flags + 保留 + int64 pts | 往返一致；边界值（0、8MiB、超限）行为符合 CONTRACT §5.3 |
| H-02 | 握手行：HELLO 1 base64(UTF-8) / ACCEPT / REJECT base64 / BUSY | 逐字节读取（不依赖 BufferedReader 预读）、含中文设备名、超长行/非法 base64 被拒绝且不崩溃 |
| H-03 | 握手超时：30s 审批、12s 发送端读响应 | 超时得到 REJECT 语义并关闭 socket，无泄漏 |
| H-04 | 帧长度边界：0、等于上限、超上限 | 接收端拒绝非法长度而不是 OOM/卡死 |
| H-05 | CONFIG 打包/解析：w,h,csd0,csd1 长度与内容 | 往返一致；缺 csd 时的处理符合协议 |
| H-06 | 连续两个 CONFIG（分辨率互换）+ VIDEO（模拟旋转） | 解析器正确产出两条 CONFIG 并接受后续 VIDEO |
| H-07 | UDP 发现报文解析：magic/版本/端口/设备名；畸形包 | 非法包被忽略；不因单播/广播混杂崩溃 |
| H-08 | 拒绝/忙/超时流程（如可主机模拟） | 发送端得到明确原因 |
| H-09 | 单客户端限制（若 core 层可测） | 第二连接被拒绝或关闭，不破坏第一路 |

### 3.2 L1 静态与打包检查（APK 出包后必做）

工具路径：`D:\AndroidDev\sdk\build-tools\35.0.0\`（aapt2.exe、apksigner.bat、zipalign.exe）、`platform-tools\adb.exe`。命令以实际产物为准，记录完整输出。

| ID | 检查 | 命令/方法 | 通过标准 |
|---|---|---|---|
| S-01 | APK 存在与大小 | `Get-Item dist\PingChuan-1.0.0.apk` | 存在；大小合理（预期数 MB 内；无第三方大库） |
| S-02 | 包名/版本/SDK | `aapt2 dump badging <apk>` | package=com.pingchuan.screenshare、versionName 1.0.0（或与构建一致）、sdkVersion 26、targetSdkVersion 34 |
| S-03 | 权限清单 | `aapt2 dump permissions <apk>` + badging uses-permission | 仅 CONTRACT 允许项：INTERNET、ACCESS_NETWORK_STATE、ACCESS_WIFI_STATE、CHANGE_WIFI_MULTICAST_STATE（如用于发现）、FOREGROUND_SERVICE、FOREGROUND_SERVICE_MEDIA_PROJECTION、POST_NOTIFICATIONS（13+ 通知）、WAKE_LOCK（如有）；**不得**有 READ/WRITE_EXTERNAL_STORAGE、RECORD_AUDIO、CAMERA、QUERY_ALL_PACKAGES、ACCESS_FINE_LOCATION 等无关/危险权限（若 Manifest 合并引入则 FAIL） |
| S-04 | 组件与 exported | `aapt2 dump xmltree <apk> --file AndroidManifest.xml` | 入口 Activity 存在且 exported；Service 带 `foregroundServiceType="mediaProjection"`（target 34 必需）；接收端 Activity（如独立）存在；非必要组件不导出（exported=false 或未声明 intent-filter 隐式导出）；`android:configChanges` 含 orientation/screenSize 等按 CONTRACT 6.4 |
| S-05 | 签名有效 | `apksigner verify --verbose --print-certs <apk>` | Verified: true；v1/v2/v3 scheme 至少 v2；证书为项目 keystore；无 "DOES NOT VERIFY" |
| S-06 | 对齐 | `zipalign -c -v 4 <apk>` | 输出 Verification succesful / 退出码 0 |
| S-07 | 包内容 | `unzip -l` / `[IO.Compression.ZipFile]` 列表 | 含 classes.dex、resources.arsc、AndroidManifest.xml、res/、META-INF/；无意外大文件/调试残留/测试资源；dex 数量符合预期（无多 dex 亦可） |
| S-08 | Dex 可解析/无缺失类 | `dexdump` 或 `aapt2 dump badging` 的 launchable-activity + 源文件类清单比对 | 主要 Activity/Service/类都打进 dex；无 `*.java` 残留 |
| S-09 | 签名前后一致性 | `apksigner verify` + `aapt2 dump badging` 对同一 final APK | 一致；zipalign 在签名后未被破坏（若 build 顺序错会 FAIL） |
| S-10 | 资源完整性 | `aapt2 dump resources <apk>` | 字符串/布局/图标可解析；无缺失资源引用 |
| S-11 | 构建脚本质量审查 | 阅读 `scripts/build-apk.ps1` | 路径可配、失败即停（`$ErrorActionPreference='Stop'`/检查 `$LASTEXITCODE`）、不会用过期中间产物冒充新包、keystore 密码不硬编码明文泄露（若硬编码记为风险） |

### 3.3 L2 源码审查（静态，不执行）

重点：线程/锁、资源释放、协议边界、解码器配置、生命周期、权限与导出。

| ID | 关注点 | 期望 |
|---|---|---|
| R-01 | 发送端线程模型 | 编码循环在独立线程；UI 回调切主线程；主线程不做阻塞 I/O |
| R-02 | 发送端资源释放 | 出错/停止/旋转时 MediaCodec、Surface、VirtualDisplay、Socket、MediaProjection.Callback 均正确释放/注销；无重复释放/泄漏；不 ANR |
| R-03 | **Android 14+ 旋转** | 同一个 MediaProjection 只 `createVirtualDisplay()` 一次；旋转用 `VirtualDisplay.resize()/setSurface()` 或重新授权；**不得**对同一实例二次 create（会 SecurityException，见 §6） |
| R-04 | 编码器配置 | 输出格式变化时只发一次 CONFIG；csd-0/csd-1 正确处理（含 csd-0 同时含 SPS+PPS 的情况）；编码器不支持显式码率模式时有回退；丢帧/延迟策略不累积 |
| R-05 | 帧写入原子性 | 写帧加锁；写失败转 RemoteEnded；不会写出半帧后继续正常帧 |
| R-06 | 接收端解码 | 从 CONFIG 构造 MediaFormat；`csd-0`/`csd-1` 缺省处理；`releaseOutputBuffer(index,true)` 渲染；`INFO_OUTPUT_FORMAT_CHANGED`/`INFO_TRY_AGAIN_LATER` 处理；EOS/断流处理；Surface 销毁后不触碰 codec |
| R-07 | 接收端网络 | 连接线程不阻塞 UI；握手严格逐字节、行长度上限、UTF-8 解码失败处理；批准前不启动解码器；拒绝/忙/超时发送 REJECT/BUSY 后关闭；单客户端；广播接收线程不泄漏 |
| R-08 | 发现 | UDP 广播发送/接收线程关闭；socket 超时；多播锁（如需）；异常不导致主线程崩溃；广播风暴限频；接收端在后台/前台正确注册注销 |
| R-09 | 权限与崩溃 | 权限拒绝（录屏取消）不崩溃；Android 13+ 通知权限缺失不阻塞前台服务；`MediaProjection` 返回 null/Intent 为 null 处理；API 26-33 兼容（无高版本 API 未保护调用，如 `registerReceiver` flags、`MediaProjection` 新 API） |
| R-10 | 安全 | 协议长度/字符串解析有上限；不信任对端宽度/高度（拒绝明显异常值避免解码器 OOM）；不导出内部组件；不把 keystore 密码/敏感路径打进日志 |
| R-11 | 生命周期 | 旋转/configChanges 不重建不丢会话，或按 CONTRACT 处理；切后台持续投屏（前台服务，通知存在）；锁屏/被系统停止（onStop）有正确结束提示；返回键/结束按钮行为一致 |
| R-12 | 资源与 ANR | 无主线程睡等/无无限循环占 CPU；接收端 SurfaceView 尺寸变化处理；无未捕获 UI 线程异常 |

### 3.4 L3 模拟器冒烟（仅当模拟器可用）

| ID | 步骤 | 期望 |
|---|---|---|
| E-01 | 创建/启动 AVD（API 34 优先，x86_64），`adb install -r dist\PingChuan-1.0.0.apk` | INSTALL SUCCESS |
| E-02 | `adb shell am start -n com.pingchuan.screenshare/.MainActivity`（以 badging 的 launchable activity 为准） | 应用启动不崩溃；`adb logcat -s AndroidRuntime:E` 无 FATAL |
| E-03 | 截图/UI 树检查首屏 | 两条主角色入口（发送/接收）可见、无溢出/空白 |
| E-04 | 触发录屏授权后取消 | 应用提示未授权、不崩溃 |
| E-05 | 两台模拟器（若可同时运行）互发 | 记录结果；模拟器结果不能替代真机 |
| E-06 | `adb logcat` 检查自定义 TAG 无未处理异常 / StrictMode | 无 FATAL/ANR |

### 3.5 L4 真机手动矩阵（当前无设备 → 全部 PENDING）

前置：两台安卓设备（建议一台手机 + 一台平板，Android 版本尽量覆盖 8/10/13/14/15），装同一 APK，连同一 Wi-Fi（路由器 2.4G 与 5G 各测一次），关闭移动数据便于判定走局域网。

#### 3.5.1 基本流程

| ID | 场景 | 步骤 | 通过标准 |
|---|---|---|---|
| D-01 | 手机→平板 首次投屏 | 平板开接收端 → 手机开发送端，自动发现设备 → 选择 → 平板弹批准 → 点允许 → 手机授权录屏 | 3–5 秒内平板出现画面；画面比例正确、不拉伸；持续 ≥60 秒无卡死/闪退 |
| D-02 | 平板→手机（反向） | 互换角色重复 D-01 | 同上（验证单 APK 双角色） |
| D-03 | 手动输入 IP | 关闭自动发现或等不到时，在发送端输入平板 IP 连接 | 能连上；错误 IP 有明确失败提示且不崩溃 |
| D-04 | 拒绝批准 | 平板收到请求点"拒绝" | 手机提示被拒绝；平板回到可接收状态；两端均可立即再次发起 |
| D-05 | 忙线 | 平板正在接收/发送时，第二台设备发起连接 | 返回 BUSY；发起端有明确提示；不影响已进行会话 |
| D-06 | 发送端主动结束 | 投屏中点"停止" | 平板退出播放并回到待机；发送端回主界面；无残留通知/前台服务 |
| D-07 | 接收端断开 | 平板点返回/断开 | 手机检测到断开并提示"对方已断开"；编码器与录屏服务停止 |

#### 3.5.2 网络与边界

| ID | 场景 | 步骤 | 通过标准 |
|---|---|---|---|
| D-10 | 同一路由器 2.4GHz | 两设备连同一 2.4G SSID | 能发现并投屏；记录主观延迟（<300ms 可接受，和网络有关） |
| D-11 | 同一路由器 5GHz | 同上 5G SSID | 同上；画质/延迟通常更好 |
| D-12 | 混合频段 | 一个 2.4G、一个 5G（同路由器不同 SSID） | 视路由器是否互通；互通则正常，不互通手动 IP 应失败并给出提示 |
| D-13 | 手机热点 | 手机开热点，平板连手机热点，手机作发送端 | 自动发现或手动 IP 可连上；投屏成功（注意部分机型热点下广播受限，必须验证手动 IP 兜底） |
| D-14 | 热点反向 | 平板开热点，手机连热点，平板作发送端 | 同上 |
| D-15 | AP 隔离/访客 Wi-Fi | 连接启用 AP 隔离的访客网络 | **预期连不上**；两端应有明确超时/失败提示（而非无限转圈或崩溃）——记录为"预期限制" |
| D-16 | 错误 IP / 不存在的主机 | 输入 `192.168.1.254` 等 | 数秒内失败并提示；不崩溃；可重试 |
| D-17 | 对端端口未监听 | 输入对端 IP 但接收端未开启 | 连接被拒并提示；不崩溃 |
| D-18 | 网络中断 | 投屏中关闭 Wi-Fi 或断开热点 | 手机提示连接中断并停止采集；恢复后重新发起可成功 |
| D-19 | 投屏中路由器重启/换网 | 切换 Wi-Fi | 会话按 D-18 结束；不卡死、不 ANR |
| D-20 | 多台候选设备 | 局域网内 3 台设备都开接收端 | 发送端列表显示 3 台且名称/IP 正确可区分；选择正确目标 |

#### 3.5.3 系统与生命周期

| ID | 场景 | 步骤 | 通过标准 |
|---|---|---|---|
| D-30 | 发送端旋转 | 投屏中在手机/平板发送端旋转屏幕（自动旋转开启） | Android 8–13：重建编码器/虚拟显示成功，画面方向正确、接收端自动适配（见 §6 平台限制）；Android 14+：走 resize/setSurface 路径成功恢复，无崩溃；若失败则必须在 TEST_REPORT 记为已知限制/缺陷 |
| D-31 | 接收端旋转 | 平板在接收中旋转 | 画面随方向正确旋转/铺满，不黑屏、不拉伸；接收 Activity 不重建导致断开（按 CONTRACT configChanges） |
| D-32 | 发送端切后台 | 投屏中按 Home / 打开别的应用 | 投屏继续（前台服务通知可见）；切回后状态正确 |
| D-33 | 发送端锁屏 | 投屏中锁屏 | Android 14/15：预期系统自动停止投屏并清除状态栏芯片，应用给出正确结束提示（预期行为）；Android 8–13：行为按系统，记录结果 |
| D-34 | 接收端切后台/锁屏 | 平板投屏中按 Home 或锁屏 | 会话行为记录（若设计为断开则提示，不得崩溃/泄漏） |
| D-35 | 拒绝录屏授权 | 手机点开始后，在系统录屏弹窗点"取消"/"拒绝" | 提示未授权，回到主界面，不崩溃、不残留前台服务 |
| D-36 | 通知权限拒绝（Android 13+） | 首次运行拒绝通知权限后再投屏 | 前台服务仍可运行（通知被隐藏），投屏正常；如需权限有合理引导，不崩溃 |
| D-37 | 屏幕超时/省电模式 | 发送端屏幕自动熄灭 | 记录是否停止；不得 ANR |
| D-38 | 连续多轮会话 | 连续开始/停止 10 次以上 | 无崩溃、无内存/连接泄漏、每次都能连上 |
| D-39 | 来电/系统弹窗打断 | 投屏中来电或系统权限弹窗 | 画面能恢复或会话正常结束并提示，不崩溃 |
| D-40 | 横竖屏切换后重连 | 旋转后停止再重新共享 | 新会话按当前方向正确显示 |

#### 3.5.4 画质与性能（主观，真机）

| ID | 项目 | 方法 | 记录 |
|---|---|---|---|
| D-50 | 主观延迟 | 发送端显示秒表/点击反馈，平板对照 | 目测/录像估算（口径写明） |
| D-51 | 帧率/Bitrate | 发送端状态文本（若 UI 提供） | 记录 fps/码率/分辨率 |
| D-52 | 文字清晰度 | 显示小字号文档 | 是否可读；分辨率自适应表现 |
| D-53 | 发热/耗电 | 连续 5 分钟 | 主观记录（不设硬指标） |
| D-54 | 多机型兼容 | 至少 2 种品牌/芯片 | 是否出现编码器失败、绿屏、花屏；失败记缺陷 |

### 3.6 Android 14/15 平台限制专项（必须写进报告）

- **每次开始共享都要用户同意**：应用无法绕过；测试 D-01/D-35 按"每次弹窗"预期验收。
- **同一个 MediaProjection 只能 createVirtualDisplay 一次**：旋转必须用 `VirtualDisplay.resize()/setSurface()`；静态审查项 R-03 + 真机 D-30。
- **Android 15 QPR1+ 锁屏自动停止投屏 + 状态栏提示**：D-33 按"系统会停止"预期，不应记为应用缺陷，但应用要优雅收尾（停止编码、提示用户）。
- **target 34 前台服务类型**：`FOREGROUND_SERVICE_MEDIA_PROJECTION` 权限 + Service `foregroundServiceType="mediaProjection"`；缺失会在 startForeground 时抛 `SecurityException`/`MissingForegroundServiceTypeException`（S-03/S-04/R-09 覆盖）。
- **Android 13+ POST_NOTIFICATIONS**：不授予也能跑前台服务，但通知不显示；不得因未授权而崩溃或拒绝启动服务（R-09/D-36）。

## 4. 执行流程与产出

1. **现在**：完成本计划 + 源码/静态审查（随文件落盘持续进行，问题即时 `send_message` 给 lead 及责任人）。
2. **APK 出包后**（lead 通知）：依次执行 S-01…S-11 → 重跑 `scripts/test-core.ps1`（如已具备）→ 记录输出到 `docs/TEST_REPORT.md`。
3. **若模拟器可用**：执行 E-01…E-06；不可用则在报告中写"未执行 + 原因"。
4. **真机**：本机无设备，D-* 全部 PENDING，并在报告给出可直接照做的测试步骤（本计划 §3.5）。
5. 任何阻断级问题（安装失败、崩溃、权限缺失、协议不兼容、安全/数据风险、与 CONTRACT 冲突）**立即报告 lead**，不等报告写完。

## 5. 通过/失败判定

- **PASS**：有可复现命令、完整输出与预期一致。
- **FAIL**：实测与预期不符（附命令、输出、复现步骤、相关文件:行号）。
- **PENDING**：因环境（无真机/模拟器/无设备）未能执行；**不得**用"应该没问题"替代。
- **N/A**：不适用（说明原因）。
- 报告结尾必须给出：`PASS/FAIL/PENDING` 清单、阻塞项、已知限制、未验证项与真机操作步骤。

## 6. 已知限制与风险清单（随审查更新）

1. **仅局域网**：无 NAT 穿透；AP 隔离/访客网络下不可用（预期）。
2. **TCP 队头阻塞**：弱网/丢包时画面卡顿后追帧，优于 UDP 的"花屏"，但不如 WebRTC 自适应。
3. **仅视频**：无音频、无远程控制。
4. **明文传输**：无 TLS/认证；"批准"只防误连。隐私表述应为"不出局域网"。
5. **Android 14+**：每次录屏需用户同意；同一 MediaProjection 只能创建一次 VirtualDisplay（旋转需 resize/setSurface，已作为 R-03/D-30 检查项）；Android 15 QPR1+ 锁屏自动停止。
6. **编码器差异**：H.264 Baseline 兼容性最好，但各厂商码控/分辨率/关键帧行为不同；无真机无法确认。
7. **无真机测试**：所有端到端体验结论待补。
8. **`targetSdk 34` + 无 AndroidX**：`registerReceiver` 在 target 33+ 注册非系统广播需带 `RECEIVER_EXPORTED/NOT_EXPORTED` 标志（Android 14 行为变更）；审查 R-09 关注。
9. **发现依赖 UDP 广播**：部分路由器/热点屏蔽广播；手动 IP 是兜底，需真机验证 D-13/D-14。
