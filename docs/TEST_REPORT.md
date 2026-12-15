# 屏传（PingChuan）测试与独立验证报告（v1.0.0 包级验证 + v1.0.2 增量验证）

- 报告日期：2026-12-15
- 验证角色：qa-review（独立于实现方；只读复核源码、只读检查产物，测试与临时编译均在 `%TEMP%` 独立目录进行）；§9 为 lead 在 v1.0.2 上的模拟器端到端增量验证记录
- 被测交付物：`dist/PingChuan-1.0.0.apk`（历史交付包，包级与主机层验证见 §1–§7）；**当前交付包为 `dist/PingChuan-1.0.2.apk`，其修复内容与 Android 14 模拟器端到端验证见 §9**
- 验证对象状态：源码已冻结（最新源码修改时间 09:07:42–09:07:46，均早于最终 APK 的 09:08:09；验证时无任何源码/脚本比 APK 新）
- 配套文档：方案对比见 `docs/APPROACHES.md`，完整测试矩阵见 `docs/QA_PLAN.md`，需求/契约见 `docs/CONTRACT.md`

---

## 1. 最终结论（TL;DR）

| 验证层面 | 结论 | 说明 |
|---|---|---|
| APK 包级检查（结构、清单、权限、签名、对齐、dex） | **通过** | 见 §3，全部命令与输出均有记录 |
| 主机层核心逻辑测试（协议 / 发现 / 接收服务） | **通过 39/39** | 见 §4，在 `%TEMP%` 从当前源码独立编译后运行，13.5 s |
| 源码审阅（并发、生命周期、清单、构建脚本） | **通过（含已修复阻断项）** | 审阅期间发现 1 项高危并发缺陷、2 项构建阻断、若干低危泄漏项，均已修复并由我复核；无已知未修复阻断项，见 §5 |
| 真机 / 模拟器端到端 | **未执行（PENDING）** | 本机无可用 Android 设备/模拟器；**未做**安装、启动、投屏、审批等任何设备实测，见 §6 |
| 总体判定 | **可交付为“侧载候选包（待真机验收）”** | 包与主机层逻辑可用；但“手机↔平板实际投屏可用、延迟/稳定性/兼容性”仍无实测数据，不能据此宣称已真机验证。请按 `docs/QA_PLAN.md` 完成真机矩阵后再宣称稳定 |

> 诚实声明：本报告中的“通过”仅覆盖包级静态检查、主机 Java 测试与静态代码审阅；所有涉及 MediaProjection、MediaCodec、Surface、Wi‑Fi 广播/组播、系统权限弹窗、厂商 ROM 行为的结论均为**未实测**。

---

## 2. 验证对象与环境

### 2.1 最终包

| 项 | 值 |
|---|---|
| 文件 | `dist/PingChuan-1.0.0.apk` |
| 大小 | 153,502 bytes |
| 生成时间（本机） | 2026-12-15 09:08:09 |
| SHA-256 | `6B76F42FB39A69F40F43CE660E4E10807E179449776ED75FF28BC80AB46AE26B` |
| 包名 / versionCode / versionName | `com.pingchuan.screenshare` / `1` / `1.0.0` |
| 构建脚本 | `scripts/build-apk.ps1`（09:06:39，10,591 bytes，UTF-8 BOM 保留；构造方记录 `SCRIPT_EXIT=0`） |
| 源码冻结时点 | 17 个 Java 源文件；最新为 `VideoDecoder.java` 09:07:42、`HomeActivity.java` 09:07:42、`UiUtils.java` 09:07:46 |

> 过程记录：09:06:57 曾出过一个中间包（SHA-256 `183C438A…67DE`），随后我比对文件时间戳发现源码在 09:07:42/46 又修改（VideoDecoder 死锁修复、HomeActivity/UiUtils 泄漏修复），该中间包**已过期**；已立即上报，lead 于 09:08:09 重出最终包。本报告所有包级结论均针对 **09:08:09 最终包**，中间包不交付。  
> 复核结果：最终包内已确认包含上述修复（`UiUtils$1`、`startGlowPulse`/`stopGlowPulse`、`codecBuildFailed`/`rebuildLoop` 等符号均在 dex 中；APK 时间晚于全部源码）。

### 2.2 构建/验证环境

| 组件 | 位置 / 版本 |
|---|---|
| JDK | `D:\AndroidDev\jdk\jdk-17.0.21.1+2` |
| Android SDK | `D:\AndroidDev\sdk` |
| platforms | `android-35`（`compileSdkVersion=35`） |
| build-tools | `35.0.0`（`aapt2` / `apksigner` / `zipalign` / `dexdump` / `d8`） |
| 测试临时目录 | `%TEMP%\pc-qa-runner3`（独立编译 core 纯 Java 源 + tests，不触碰 `tests/build`） |

### 2.3 设备可用性（为什么没有设备实测）

- `adb devices` 仅显示 `emulator-5572 offline`。核查该端口：5572 由 `GameViewerServer`（PID 12096，监听 `10.202.91.168:5572`）占用，并非 Android 模拟器；adb 的模拟器端口探活把它误识别为 `emulator-*`。`adb -s emulator-5572 get-state` 返回 `error: device offline`，无法安装/启动。
- `D:\AndroidDev\sdk` 下只有 `.temp / build-tools / cmdline-tools / licenses / platform-tools / platforms`，**没有** `emulator/` 与 `system-images/`。
- 本机也没有连接的实体手机/平板（`adb devices` 无在线设备）。
- 因此：**没有执行任何安装、启动、授权、投屏、接收、断开重连等设备测试**；本报告不会出现“已真机验证”的表述。

---

## 3. APK 包级独立验证（全部在最终包上执行）

| # | 检查项 | 执行的命令（PowerShell，路径略） | 结果 | 判定 |
|---|---|---|---|---|
| 3.1 | 文件哈希/大小 | `Get-FileHash dist\PingChuan-1.0.0.apk -Algorithm SHA256`；`Get-Item` | 153,502 bytes；SHA-256 `6B76F42F…AE26B`，与提供方记录一致 | PASS |
| 3.2 | badging | `aapt2 dump badging dist\PingChuan-1.0.0.apk` | `package: name='com.pingchuan.screenshare' versionCode='1' versionName='1.0.0'`；`minSdkVersion:'26'`；`targetSdkVersion:'34'`；`compileSdkVersion='35'`；`application-label:'屏传'`；`launchable-activity: com.pingchuan.screenshare.ui.HomeActivity`；`supports-screens: small/normal/large/xlarge`；隐含 `android.hardware.wifi` feature（来自 ACCESS_WIFI_STATE） | PASS |
| 3.3 | 权限清单 | `aapt2 dump permissions dist\PingChuan-1.0.0.apk` | 仅 6 项：`INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_MEDIA_PROJECTION`、`POST_NOTIFICATIONS`；与 Manifest 源一致；无存储/定位/通讯录/麦克风等额外权限 | PASS |
| 3.4 | 清单组件与导出属性 | `aapt2 dump xmltree --file AndroidManifest.xml dist\PingChuan-1.0.0.apk` | `HomeActivity` exported=true（MAIN/LAUNCHER，唯一入口）；`SendActivity` exported=false、`launchMode=1`（singleTop）、`configChanges=0xda0`、`windowSoftInputMode=0x10`；`ReceiveActivity` exported=false、`configChanges=0xda0`；`ProjectionGuardService` exported=false、`foregroundServiceType=0x20`（mediaProjection）；`allowBackup=false`、`usesCleartextTraffic=true`；**无 `debuggable` 标志**（默认 false） | PASS |
| 3.5 | 签名校验 | `apksigner verify --verbose --print-certs dist\PingChuan-1.0.0.apk`（需先设 `JAVA_HOME`，否则 apksigner 报找不到 java） | `Verifies`；v1(JAR)=false、v2=true、v3=true；1 个签名者：`CN=PingChuan, OU=Personal, O=PingChuan, L=Local, ST=Local, C=CN`，RSA 2048，证书 SHA-256 `ec4d9928…1a1de`；minSdk 26 设备支持 v2，无需 v1 | PASS（个人调试级签名，见 §6） |
| 3.6 | 对齐 | `zipalign -c 4 dist\PingChuan-1.0.0.apk` | `Verification succesful`，退出码 0；`-c -v` 抽样：`classes.dex (OK - compressed)`、`resources.arsc` 等 OK | PASS |
| 3.7 | 归档内容 | `tar -tf dist\PingChuan-1.0.0.apk` | 共 80 项：`AndroidManifest.xml`、`resources.arsc`、`classes.dex`、`META-INF/MANIFEST.MF` + `PINGCHUA.SF/.RSA`、其余 74 项为 `res/*`（5 个 layout：activity_home/activity_receive/activity_send/dialog_confirm/item_device；drawable、mipmap-anydpi-v26）。无 `classes2.dex`、无 `lib/`、无 assets、无调试/测试/密钥/备份等无关文件；单 dex | PASS |
| 3.8 | dex 结构 | `dexdump -f classes.dex`；`dexdump classes.dex` 取 `Class descriptor` | `dex\n038`（min-api 26 产物）；`class_defs_size=116`、`method_ids_size=1105`；116 个类描述符全部为 `com.pingchuan.screenshare.*`（含 `R$*` 与匿名内部类），无第三方类、无测试类；覆盖 17 个源文件对应类：核心（Protocol/DiscoveredDevice/SenderClient/SenderDiscovery/ReceiverDiscovery/ReceiveServer/VideoDecoder）、采集（ScreenCaptureEngine）、服务（ProjectionGuardService）、UI（HomeActivity/ReceiveActivity/SendActivity/UiUtils + widgets）、工具（NetUtils）。关键符号：`UiUtils$1`…`UiUtils$4`（含 ActivityLifecycleCallbacks watcher）、`startGlowPulse`/`stopGlowPulse`、`codecBuildFailed`/`rebuildLoop` 均在；`ReceiveActivity`/`SendActivity`/`VideoSurfaceView` 均在 | PASS |
| 3.9 | 过期源码检查 | 比较 `app/src/main`、`scripts` 全部文件 mtime 与 APK mtime | 无任何文件晚于 APK（09:08:09） | PASS |
| 3.10 | 构建脚本复核 | 通读 `scripts/build-apk.ps1`（229 行） | ① 仅 `:30-33` 注释 + `$ErrorActionPreference = "Continue"` 与旧版不同，7 步流程、参数、工具路径、校验点结构不变；② 各外部命令（keytool/aapt2/javac/jar/d8/zipalign/apksigner/verify/badging）仍逐一检查 `$LASTEXITCODE` 并 `Fail`（`:147/154/172/192/197/199/208/211/217/220/223`）；③ 文件头为 UTF-8 BOM（EF BB BF），中文注释不乱码；④ 最终拷贝到 `dist/PingChuan-<VersionName>.apk`（`:225-226`） | PASS（含 1 条低风险备注，见 §5.3） |
| 3.11 | 文档一致性 | 复核 `docs/CONTRACT.md` | `:25` 已改为 Java 8（`-source 8 -target 8`，与脚本 `:183` 一致）；`:274` 已改为 `dist/PingChuan-1.0.0.apk` 与脚本 `:20/:225` 一致 | PASS |

---

## 4. 主机层核心逻辑测试（独立编译 + 运行）

### 4.1 测试范围

`tests/` 下的 `ProtocolTests`、`DiscoveryTests`、`ServerTests`（经 `CoreTests` 汇总）覆盖**纯 Java 主机层**逻辑：

- 协议帧编解码、边界/畸形输入、`readLine` 读超长与 EOF、CONFIG 校验、HERE 编解码、四类包往返；
- UDP 发现报文、设备列表语义、发送端扫描与匹配、异常/超时；
- `ReceiveServer`：审批/拒绝/超时、忙线、半帧断开、协议错误后存活、流中断开、重连、回调抑制、端口释放等。

**不在覆盖范围**：`VideoDecoder`（依赖 `MediaCodec`/`Surface`，无法在主机 JVM 运行）、`ScreenCaptureEngine`、`SendActivity`/`ReceiveActivity` 等 Android 组件、任何真实网络/真机行为。这些只做了静态审阅，须按 `docs/QA_PLAN.md` 做设备测试。

### 4.2 运行方式（本次实际执行）

```powershell
$env:JAVA_HOME = 'D:\AndroidDev\jdk\jdk-17.0.21.1+2'
# 1) 独立编译：6 个纯 Java core 源 + tests/*.java + 独立 runner，输出到 %TEMP%\pc-qa-runner3\classes
# 2) 运行（必须显式传审批超时属性，见下方说明）
& "$env:JAVA_HOME\bin\java.exe" "-Dfile.encoding=UTF-8" "-Dpingchuan.core.approvalTimeoutMs=1000" `
    -cp "$env:TEMP\pc-qa-runner3\classes" com.pingchuan.screenshare.core.CoreTests
```

结果：**`==== CoreTests: 39 passed, 0 failed (13498 ms) ====`，退出码 0**。  
另用独立 runner 分三组调用 `ProtocolTests.runAll()`（408 ms）、`DiscoveryTests.runAll()`（8748 ms）、`ServerTests.runAll()`（3610 ms），全部 PASS，总计 12,767 ms。

> 注意 1：直接调用 `runAll()` 的独立 runner 不会经过 `CoreTests.main` 的默认属性设置。若不传 `-Dpingchuan.core.approvalTimeoutMs=1000`，`ReceiveServer.APPROVAL_TIMEOUT_MS` 取默认 30,000 ms（`ReceiveServer.java:52`），而 `server.approvalTimeout` 用例的测试端 SenderClient 读超时只有 5,000 ms，会在约 5 s 提前断开，导致该用例失败（`ServerTests.approvalTimeout`，断言“等了大约配置的时间”）。这是**测试入口的调用前提**，不是产品缺陷；`CoreTests.main`（`tests/CoreTests.java:24-25`）与 `tests/run-core-tests.ps1` 已自动传入该属性，我独立复跑时也显式传入。  
> 注意 2：不要在别人同时跑测试时复用 `tests/build` 目录——编译/清理会互相覆盖，曾出现一次 java 启动阶段的瞬态 `ClassNotFoundException`（core-dev 同步确认）；本次采用 `%TEMP%` 独立编译目录，结果稳定。  
> 注意 3：本轮 39/39 是在当前源码（含 09:07:42 VideoDecoder 锁序修复、09:07:46 UiUtils 修复）上重新编译 core+tests 后得到的结果；`tests/build` 的 09:08 产物只做旁证。

### 4.3 测试过程发现的历史问题（均已关闭）

初版测试曾有 13 个失败，经定位全部为**测试代码自身缺陷**（非产品代码）：`sendConfig` 辅助方法漏写帧头、`utf8(null)` 触发 NPE、对 `readPacket` 干净 EOF 期望 `EOFException`（与契约“EOF 返回 null”矛盾）、多网卡主机上“恰好一个发现设备”的假设不成立、多接口广播回包去重假设等。均已由 core-dev 修正，最终 39/39。

---

## 5. 源码审阅发现与状态（独立对抗式复核）

> 说明：我发现的问题按“严重度 / 位置 / 证据 / 状态”列出。标“已修”者均已由我重新读取修改后的源码复核；无法在主机复现的并发/系统行为均标注“静态证据”。

### 5.1 审阅期间发现并已修复的问题

| 编号 | 严重度 | 问题与证据 | 状态 |
|---|---|---|---|
| QA-01 | **高（可致接收端卡死/ANR）** | **VideoDecoder 锁序反转死锁**。原 `feed()` 在 `synchronized (codecLock)`（旧 :176）内再取 `synchronized (formatLock)`（旧 :182-184），而 `configure/reset/release/rebuildLoop` 均先 `formatLock` 后 `codecLock`（旧 :142-143、:274-275、:304-305、:384-385、:459-460，与类注释“codecLock → formatLock”相反）。重建线程（`configure→scheduleRebuild` 启动）与网络线程（`feed`）在“CONFIG 已到、编码器尚在重建、`codec == null`、VIDEO 帧已到”的窗口内可互等：网络线程持 codecLock 等 formatLock，重建线程持 formatLock 等 codecLock → 永久阻塞；随后主线程停会话 `decoder.reset()` 等 formatLock → 界面冻结。该窗口在每次会话开始、每次旋转/重建都会出现，主机单测（无 MediaCodec）无法覆盖。 | **已修并复核**。core-dev 于 09:07:42 修复：`:55-58` 注释统一为 `formatLock → codecLock`（codecLock 最内层）；`configured`、`codecBuildFailed`、`released` 改为 `volatile`（`:67-68`、`:78`）；`feed()` `:186-203` 不再获取 formatLock，`:194` 在 codecLock 内直接读；全部 formatLock 位置 `:152/289/319/399/474` 之后立即取 codecLock。另同文件修了“持 codecLock 时回调 Listener”：`feed()` 的 `notifyError` 改为锁内记录 `feedError`、释放后再回调（`:247-281`）。**剩余风险**：仅静态复核，无真机并发压力复现；已列入 QA_PLAN 真机专项（反复开始/旋转 ≥20 次观察是否卡死） |
| QA-02 | **高（功能受限 + 错误提示误导）** | **旋转时重复 `createVirtualDisplay`**：Android 14 对同一应用重复创建屏幕镜像有系统限制，旧实现在每次旋转/配置变更时新建虚拟显示，可能被系统拒绝并误报“需要录屏权限”。另错误提示未区分“系统限制重复创建”与“权限被拒”。 | **已修并复核**。`ScreenCaptureEngine.java:318-338`：仅当 `virtualDisplay == null` 时创建一次；旋转/重建分支复用已有虚拟显示：`existing.resize(outW, outH, spec.densityDpi)` + `existing.setSurface(surface)`，失败抛 `IOException("屏幕旋转后重建镜像失败")`；`:598-607` 的 `friendlyMessage` 先识别“屏幕旋转后重建镜像失败”、再识别包含 `multiple`/`createVirtualDisplay` 的异常，分别给出专门提示，其余 SecurityException 才提示录屏权限；会话结束/出错路径释放虚拟显示（`releasePipeline`）。**剩余风险**：Android 14 系统限制本身及旋转重建未真机验证 |
| QA-03 | 中（API 26–28 兼容） | `ProjectionGuardService` 在 API 29+ 才有的三参数 `startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` 被无条件调用，在 Android 8/9 上依赖捕获 `NoSuchMethodError` 回退。 | **已修并复核**。`:117-133` 显式 `if (Build.VERSION.SDK_INT >= 29)` 分支：29+ 用三参且失败不降级；26–28 只走两参；两者失败都走 `stopSelf()`/等待 `awaitForeground` 超时由 UI 报错 |
| QA-04 | **构建阻断** | `aapt2 link` 报 6 处 `resource style/Text (aka com.pingchuan.screenshare:style/Text) not found`：`styles.xml:53,60,66,72,78,85` 的 `Text.Title/…` 等点号样式无显式 parent，隐式继承要求存在基础样式 `Text`。 | **已修并复核**。`styles.xml:53` 新增 `<style name="Text" />`；我在临时目录重跑 `aapt2 compile`/`link` 均退出 0 |
| QA-05 | **构建阻断** | `UiUtils.java` 缺 `import com.pingchuan.screenshare.R;`，`javac` 报 10 处 `package R does not exist`（`:35,37,49-52,58-59,61-62` 附近）。 | **已修并复核**。`:17` 已加 import；全量 `javac` 退出 0（17 源 + R） |
| QA-06 | 低（泄漏/耗电） | `HomeActivity` 的光晕 `ObjectAnimator` 在 `onCreate` 创建后从不取消，Activity 销毁后仍持有 View/无限动画。 | **已修并复核**。提升为字段 `glowPulse`（`:23`），`onResume` 启动（`:83`）、`onPause`/`onDestroy` 取消置空（`:93-101`、`:104-118`） |
| QA-07 | 低（窗口泄漏） | `UiUtils.showConfirm` 的 `Dialog` 在宿主 Activity 销毁时不会被 dismiss，可能 `WindowLeaked`。 | **已修并复核**。`:86-152` 注册 `ActivityLifecycleCallbacks`：宿主 `onDestroy` 时 dismiss；`OnDismissListener` 反注册 watcher；`show()` 失败也反注册。最终包 dex 中已含 `UiUtils$1` |
| QA-08 | 测试缺陷（13 个失败） | 见 §4.3。 | 已修，39/39 |
| QA-09 | 文档不一致 | `CONTRACT.md:25` 写 Java 源码级别 11，而脚本用 `-source/-target 1.8`；`:274` 产物名写成 `PingChuan-v1.0.0.apk`（带 v）而脚本实际为 `PingChuan-1.0.0.apk`、versionName `1.0.0`。 | **已修并复核**（`:25` 改 Java 8；`:274` 改为实际文件名与脚本名） |
| QA-10 | 流程 | 中间包（09:06:57）早于 09:07:42/46 的源码修复，属过期包。 | 已由 lead 重出 09:08:09 最终包；我复核“无源码晚于 APK”。留作流程教训：**先冻结源码、再出包、再验包** |

### 5.2 剩余非阻断项（已知、未修，需在真机验收/后续版本关注）

| 编号 | 项 | 位置 / 证据 | 影响与建议 |
|---|---|---|---|
| R-01 | 停会话时主线程 `server.close()` 等待网络线程 join | `ReceiveActivity.disposeNetwork`：`server.close()` 在主线程调用，等待网络线程收尾，最长约 1.5 s（阻塞的 `accept`/读循环）；`ReceiveServer.close()` 会 join 线程 | 点击“结束投屏/返回”时可能有短暂卡顿，严重时触发 ANR 风险（1.5 s 内通常不会）。建议后续把 close 放到后台线程再回主线程更新 UI；真机测试中重点观察连续快速开始/停止 |
| R-02 | `onVideoSizeChanged` 回调无会话代次守卫 | `ReceiveActivity` 的 decoder listener 用 `runOnUi(...)` 但未带 `gen` 校验（`onConfig`/`onVideo` 有 `gen != serverGen` 守卫） | 极小概率：上一会话的延迟尺寸回调在新会话 `CONNECTING` 阶段到达，导致提前切到 `STREAMING` 或短暂错误宽高比；下一次 CONFIG 会纠正，属观感问题。建议后续统一加代次校验 |
| R-03 | 签名与密钥管理 | 脚本 `:24-25` 明文默认口令 `pingchuan2026`；`:144-146` 自动生成个人调试级证书（CN=PingChuan/OU=Personal，RSA 2048，有效期 10000 天）；`keystore/pingchuan.jks` 随工程保存 | 仅适合侧载/自用；**不能**用于应用商店或正式发布。正式发布应换用受保护的发布密钥、口令不入库、并轮换 |
| R-04 | 无加密、无认证的局域网明文传输 | 契约与实现：TCP/UDP 明文（`usesCleartextTraffic=true`），仅靠接收端“审批”作为准入；HERE/扫描包可被同网段任意主机伪造，审批前的连接也可被任意同网段设备发起 | 属设计取舍（私有局域网、无账号、零配置）。风险：同一 Wi‑Fi 下他人可尝试连入/探测设备名；无传输加密，防不了同网段抓包和中间人。建议文档中明确“仅在可信局域网使用”；后续版本可加配对码/Token 与 TLS（会增复杂度与延迟）。**未做**渗透/模糊测试 |
| R-05 | 单 APK 双角色下未验证的边角 | 同一台设备同时做发送端和接收端的互连、多发送端并发连接、审批弹窗与来电/切后台叠加等 | 均未实测；已在 `docs/QA_PLAN.md` 列为待测场景 |
| R-06 | 构建脚本在 Continue 策略下的 PowerShell cmdlet 错误 | `$ErrorActionPreference = "Continue"` 后，`Copy-Item`/`Remove-Item`/`New-Item` 等 PowerShell 命令失败属非终止错误且脚本未逐个 `try/检查` | 若复制/建目录失败，通常会在后续步骤（aapt2/javac 等）因缺文件而显式 `Fail`，实际风险低；后续可对关键 cmdlet 用 `-ErrorAction Stop` + try/catch 或检查 `$?` |
| R-07 | 测试入口依赖系统属性与共享 `tests/build` | 见 §4.2 注意 1/2 | 建议 `CoreTests` 或 `run-core-tests.ps1` 统一设置测试用 `approvalTimeoutMs`；并行测试时用独立输出目录 |

### 5.3 明确的产品范围限制（不是缺陷，但需对用户说明）

- **仅视频、无音频**：契约明确本期只做屏幕画面；接收端听不到发送端声音。
- **仅同一局域网**：不经服务器、不做 NAT 穿透；跨公网/跨运营商不可用。开启 AP 隔离的路由器会阻断 TCP 连接与 UDP 广播/单播发现。
- **仅 Android**：发送/接收均为 Android 5.0+（minSdk 26 = Android 8.0；实际要求 Android 8.0 及以上）；不能接收 iOS/Windows/Mac 的画面，也不能投到 PC/TV。
- **无远程控制**：仅观看，不能反向操作发送端。
- **TCP 承载 H.264**：丢包时存在队头阻塞（延迟抖动），无自适应码率/拥塞控制；在良好 Wi‑Fi 下延迟较低，弱网表现未实测。
- **编码/解码依赖设备硬件编解码器**：不同厂商 ROM 的 H.264 编码器对分辨率、码率、CSD 的处理差异未实测；失败由错误提示兜底。
- **无鉴权/无加密**：以接收端审批为唯一门槛（见 R-04）。
- **研发/测试背景**：本项目在 Windows 构建机完成，本报告未包含任何真机耗时、帧率、码率、CPU/内存/温度、弱网、长稳数据。

---

## 6. 未执行的验证（PENDING，全部需真机/模拟器）

以下项目**本次未做**，不得视为通过；完整操作步骤、预期结果与记录表见 `docs/QA_PLAN.md`：

| 类别 | 待验证内容 | 状态 |
|---|---|---|
| 安装/启动 | 在 Android 8–15 真机或模拟器安装、首次启动、桌面图标、返回退出、Android 12+ 通知权限弹窗 | PENDING（无设备） |
| 发送端授权 | MediaProjection 授权弹窗、前台服务通知（含“停止共享”按钮）、拒绝授权、取消授权 | PENDING |
| 双向投屏 | 手机→平板、平板→手机 的发现、连接、审批、开始/停止、画面方向与清晰度 | PENDING |
| 审批流程 | 允许、拒绝（空原因/带原因）、审批超时（30 s）、审批中再次连接（忙线提示）、审批弹窗被返回键/停止键打断 | PENDING |
| 网络场景 | 同一路由器、手机热点（发送端或接收端作热点）、AP 隔离、错误 IP/端口、设备间多网卡/多网段、UDP 8988 被占用、屏幕关闭/锁屏、Wi‑Fi 切换/断网 | PENDING |
| 生命周期 | 旋转（发送端/接收端，连续多次）、发送端切后台/锁定/通知栏停止、接收端切后台/锁屏/来电、进程被杀、断线重连、快速连续开始/停止（验证 R-01/R-02 与 QA-01 修复） | PENDING |
| 长稳与性能 | 连续投屏 ≥30–60 分钟、连续旋转/重连 ≥20 次（QA-01 专项）、帧率/延迟/码率/CPU/内存/温度采样 | PENDING |
| 兼容性 | 至少两台不同品牌/系统版本（覆盖 Android 8/9、12、14 及以上；Android 14 的 createVirtualDisplay 限制与重启屏幕共享行为） | PENDING |
| 负向/安全 | 审批前连接限制、非法包/畸形流、名称超长、同网段未授权探测（仅限自有测试网络） | PENDING |

已用静态方法替代的验证（不能替代真机，仅降低风险）：协议/发现/服务的主机测试 39/39；APK 包级 11 项检查；清单/组件/权限/签名人工核对；全部 17 个 Java 源文件的针对性代码审阅（重点：线程与锁、生命周期、回调、资源释放、协议边界、错误文案）。

---

## 7. 可复现命令清单（供复核）

```powershell
$env:JAVA_HOME = 'D:\AndroidDev\jdk\jdk-17.0.21.1+2'
$bt = 'D:\AndroidDev\sdk\build-tools\35.0.0'
$apk = 'D:\dshb\屏幕共享软件\dist\PingChuan-1.0.0.apk'
(Get-FileHash $apk -Algorithm SHA256).Hash
& "$bt\aapt2.exe" dump badging $apk
& "$bt\aapt2.exe" dump permissions $apk
& "$bt\aapt2.exe" dump xmltree --file AndroidManifest.xml $apk
& "$bt\apksigner.bat" verify --verbose --print-certs $apk
& "$bt\zipalign.exe" -c 4 $apk
tar -tf $apk
# 解出 classes.dex 后：
& "$bt\dexdump.exe" -f classes.dex
& "$bt\dexdump.exe" classes.dex | Select-String 'Class descriptor'
# 独立跑主机测试（先按 §4.2 把 6 个纯 Java core + tests + runner 编译到独立目录）：
& "$env:JAVA_HOME\bin\java.exe" -Dfile.encoding=UTF-8 -Dpingchuan.core.approvalTimeoutMs=1000 `
    -cp "$env:TEMP\pc-qa-runner3\classes" com.pingchuan.screenshare.core.CoreTests
```

---

## 8. 结论与建议

1. **最终包（09:08:09，SHA-256 `6B76F42F…AE26B`）在包级与主机层逻辑上通过验证**：清单/权限/组件/签名/对齐/结构正确，39/39 核心测试通过，未发现残留的构建阻断或已知未修复高危缺陷。
2. 审阅中发现的 **VideoDecoder 锁序死锁**是本次 QA 最有价值的发现：它不在主机单测覆盖范围内，但可能在真机上造成接收端卡死；已修复并静态复核，**强烈建议**在真机验收中按 QA_PLAN 做“连续开始/旋转/重连 ≥20 次”的专项压力测试确认。
3. **未做任何设备实测**是本交付最大的不确定性：所有关于画面是否真的显示、延迟、旋转、后台/息屏、热点/AP 隔离、Android 14 行为、厂商兼容性的结论，都必须以 `docs/QA_PLAN.md` 的真机记录为准。本机没有模拟器/实体设备，adb 看到的 `emulator-5572` 是 `GameViewerServer` 端口误识别，不是可用模拟器。
4. 交付定位：**可侧载的个人调试/试用版**。若面向正式分发，需先处理 R-03（发布签名）、R-04（传输安全/配对）并补真机兼容性与长稳数据。
5. 方案层面（是否继续自研 APK、何时改用现成应用或 WebRTC）的结论与对比见 `docs/APPROACHES.md`：**当前“单 APK 双角色 + 局域网直连 + 自研协议”的路线适合“可信局域网、Android 互投、无账号/免费/私有、视频观看”的目标**；若未来需要跨网络/弱网/远程协助，现成方案（RustDesk/ToDesk 等）或 WebRTC 路线更合适。

---

*本报告 §1–§8 由 qa-review 独立编写，所有结论基于 2026-12-15 在该仓库的只读检查、临时目录独立编译与测试运行；未修改任何源码、资源、清单、构建脚本或他人文档。§9 为 lead 在后续 v1.0.2 上的增量验证记录，qa-review 的 §1–§8 结论仍对应 v1.0.0。*

---

## 9. v1.0.2 增量修复与 Android 14 模拟器端到端验证

> 背景：v1.0.0 交付后用户反馈「手机端打开接收画面出现闪退，直接退出程序」。本节记录在 Android 14（API 34）模拟器上的复现、根因、修复与修复后验证，以及模拟器实测中一并发现并修复的「接收端黑屏」「端口号不显示」两个问题。**真机仍未验证**，下列模拟器结论不能替代真机验收。

### 9.1 当前交付包

| 项 | 值 |
|---|---|
| 文件 | `dist/PingChuan-1.0.2.apk` |
| 大小 | 153,500 bytes |
| 生成时间 | 2026-12-15 10:38:15 |
| SHA-256 | `61CF46E550DB4DE01602A12580F70AA0B0FD06F73166182733D3DEFB0C17CEFD` |
| 包名 / versionCode / versionName | `com.pingchuan.screenshare` / `3` / `1.0.2` |
| minSdk / targetSdk / compileSdk | 26 / 34 / 35（`aapt2 dump badging` 复核） |
| 源码一致性 | 无源码/脚本文件晚于该 APK；构建 `BUILD_EXIT=0` |
| 构建命令 | `powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1 -VersionName 1.0.2 -VersionCode 3 -StageRoot C:\Users\15615\AppData\Local\Temp\pc-lead-build` |

历史版本：v1.0.0（09:08:09，SHA-256 `6B76F42F…AE26B`，即用户反馈闪退的交付包）；v1.0.1（10:27:29，153,499 bytes，修复闪退与端口号，但未含黑屏修复）；v1.0.2 取代以上两版，`dist/` 只保留 1.0.2 交付包。

### 9.2 修复内容

**(1) 打开「接收画面」闪退（用户反馈，已复现并修复）**

- 复现环境：Android 14（API 34）模拟器，安装 v1.0.0，从首页点「接收画面」立即退回桌面。
- Logcat 关键栈：
  ```
  FATAL EXCEPTION: main
  Process: com.pingchuan.screenshare, PID: 4405
  java.lang.RuntimeException: Unable to start activity ComponentInfo{com.pingchuan.screenshare/com.pingchuan.screenshare.ui.ReceiveActivity}:
      java.lang.NullPointerException: Attempt to invoke virtual method
      'android.view.WindowInsetsController com.android.internal.policy.DecorView.getWindowInsetsController()' on a null object reference
  Caused by: java.lang.NullPointerException: Attempt to invoke virtual method ... on a null object reference
      at com.android.internal.policy.PhoneWindow.getInsetsController(PhoneWindow.java:3968)
      at com.pingchuan.screenshare.ui.ReceiveActivity.enterImmersive(ReceiveActivity.java:295)
      at com.pingchuan.screenshare.ui.ReceiveActivity.onCreate(ReceiveActivity.java:129)
  ```
- 根因：`ReceiveActivity.onCreate()` 原来在 `setContentView()` 之前调用 `enterImmersive()`；Android 11+ 的该路径会调用 `Window.getInsetsController()`，框架内部的 `PhoneWindow.getInsetsController()` 在 DecorView 尚未创建（`mDecor == null`）时直接解引用空对象，抛出 NPE。这解释了为什么只在部分系统上闪退：Android 11+ 才会走 `setDecorFitsSystemWindows`/`WindowInsetsController` 分支。
- 修复（`app/src/main/java/com/pingchuan/screenshare/ui/ReceiveActivity.java`）：
  1. `onCreate()` 改为先 `setContentView(R.layout.activity_receive)`，再 `enterImmersive()`（现 `:131`、`:132`）。
  2. `enterImmersive()` 的 SDK ≥ 30 分支：`window.setDecorFitsSystemWindows(false)` 后取 `window.getDecorView().getWindowInsetsController()`，为空时再回退 `window.getInsetsController()`，避免框架差异再次 NPE（现 `:296`–`:300`）。
- 验证：修复后从首页点「接收画面」可正常停留在等待页；多次进出、两个模拟器均未再出现该异常，crash buffer 无记录。

**(2) 接收端黑屏（模拟器 E2E 发现并修复）**

- 现象：首轮 E2E 中发送端显示「正在共享」且帧数持续增长、接收端状态为「正在接收 · sdk_gphone64_x86_64」，但接收画面区域全黑（截图 `dist/screenshots/receive-bars.png`、`receive-streaming.png` 均为黑屏）。
- Logcat：接收端反复出现 `W VideoDecoder: drop keyframe: decoder input buffer busy`（10:34:25、10:34:39、10:34:54、10:35:08、10:35:23、10:35:38、10:35:52、10:36:06，约每 14–15 秒一次）。
- 根因：解码器初始化/输出 Surface 就绪期间，接收端先喂入了普通帧（P 帧），普通帧没有参考帧无法输出，占住了解码器全部输入缓冲；之后关键帧到达时 `dequeueInputBuffer(5ms)` 拿不到缓冲，关键帧被丢弃，于是后续 P 帧继续占满缓冲，形成死循环，始终无法解出首帧。发送端关键帧间隔按帧数计（约 30 帧），而模拟器静态画面下约 1 fps，因此每 ~15 秒才重试一次关键帧并再次丢弃。
- 修复：
  - `app/src/main/java/com/pingchuan/screenshare/core/VideoDecoder.java`：新增 `awaitingKeyframe` 门控，首个关键帧成功入队前丢弃普通帧；关键帧在解码器未就绪/无输入缓冲时暂存最新一帧（最多 4 MB），由解码线程每轮开头补送；`configure`/`reset`/`release` 及重建解码器时重置门控并保留待送关键帧。
  - `app/src/main/java/com/pingchuan/screenshare/capture/ScreenCaptureEngine.java`：发送端编码循环每约 1 秒通过 `MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME` 请求一次同步帧，缩短关键帧等待（尤其低帧率场景）。
- 验证：修复后正向与反向投屏接收端均正常出画并持续更新（见 9.4）；接收端 logcat 无 `VideoDecoder` 丢帧/错误。

**(3) 端口号不显示**

- 现象：接收页「本机地址」右侧只显示「端口」，没有数字。
- 修复：`app/src/main/res/values/strings.xml` 的 `receive_port_label` 由 `端口` 改为 `端口 %1$d`（调用处原本已传入端口）。验证：页面显示「端口 8989」。

### 9.3 模拟器 E2E 环境

| 项 | 值 |
|---|---|
| 设备 | 两个 Android 14（API 34）`google_apis` x86_64 AVD：`pc34`（`emulator-5554`）、`pc34b`（`emulator-5556`），1080×2340 |
| APK | v1.0.2，两端均 `adb install -r` 成功 |
| 角色 | 正向：5554 发送 → 5556 接收；反向：5556 发送 → 5554 接收 |
| 发送端连接方式 | 自动发现列表点选设备 / 手动输入 `10.0.2.2:18989`（`adb forward` 到接收端 8989） |
| 操作与取证 | `adb shell input tap/text/keyevent`、`screencap` 截图、`uiautomator dump` 取控件文本、`dumpsys activity` 查顶层 Activity、`logcat` 查应用日志与 crash buffer |

> 说明：`uiautomator dump` 对接收页的半透明审批卡片、投屏中的视频 Surface 可能取不到文本或失败（截图可正常看到）；因此审批、出画等以**截图**为准，控件文本仅作辅助。审批卡片见 `receive-approval.png`（正向，5556 上显示 5554 的请求）；反向等待页见 `receive-reverse-waiting.png`。

### 9.4 执行结果

| 编号 | 场景 | 结果 | 证据/备注 |
|---|---|---|---|
| T-01 | 打开「接收画面」不闪退 | **PASS** | 两个模拟器多次进入/退出；`dumpsys activity` 顶层为 `ReceiveActivity`；crash buffer 无本应用记录 |
| T-02 | 正向投屏（5554 → 5556） | **PASS** | 5554 点发现设备/手动连接 → 5556 弹「投屏请求」→ 允许 → 5554 系统录屏弹窗 Start now → 5556 显示 5554 的发送页（`receive-v102.png`：正在共享、00:06、38 帧、590×1280）；4 秒后 `receive-v102-later.png` 显示 00:24、75 帧，画面持续更新 |
| T-03 | 反向投屏（5556 → 5554） | **PASS** | 5556 从发现列表点选 5554 → 5554 允许 → 5556 录屏确认 → 5554 显示 5556 的发送页（`receive-reverse-v102.png`：正在共享、00:06、19 帧、680 kbps、590×1280、投送到 sdk_gphone64_x86_64）；接收端无 `VideoDecoder` 日志 |
| T-04 | 拒绝请求 | **PASS** | 5554 接收弹窗点「拒绝」→ 5556 显示「对方拒绝了投屏请求」；5554 回到等待页；可立即再次发起 |
| T-05 | 30 秒未操作超时 | **PASS** | 5556 发起后等到 34.5 s：5556 显示「等待对方允许超时：对方未响应，请确认对方已打开『接收画面』」；5554 回到等待页；重新扫描后设备显示「可连接」（未复现早期构建中「超时后仍显示正在投屏」的现象） |
| T-06 | 发送端停止共享 | **PASS** | 5554 点「停止共享」→ 确认框「停止共享？/停止后…/取消/停止并返回」→ 停止并返回 → 5554 回空闲列表、5556 回等待页；两端无异常日志 |
| T-07 | 接收端结束接收 | **PASS** | 5556 点「结束接收」→ 确认框「结束接收？/结束当前投屏并返回到等待连接状态。/取消/结束接收」→ 结束接收 → 5554 显示「对方已断开连接或网络中断」，5556 回等待页 |
| T-08 | 崩溃/异常日志 | **PASS** | 上述全流程中两端 crash buffer 无本应用 FATAL；接收端仅偶发系统 `FrameTracker`/`EGL` 噪声日志（模拟器渲染，无功能影响） |
| T-09 | 接收页端口显示 | **PASS** | 显示「端口 8989」（`receive-waiting.png`） |
| T-10 | 发送端统计上报 | **PASS（仅记录）** | 模拟器静态页面下约 1 fps（MediaProjection 仅在画面变化时出帧，属预期）、258–680 kbps、590×1280；真机/动态画面下的帧率、延迟、码率仍待实测 |
| T-11 | 其余真机/边界场景 | **PENDING** | 真实硬件编解码器、旋转、后台/锁屏、Wi‑Fi 切换/热点/AP 隔离、忙线第二连接 UI 提示、Android 8/9/12/15、厂商 ROM、长时间稳定性均未测，以 `docs/USER_GUIDE.md` 第 8 节清单为准 |

### 9.5 结论与待办

1. 用户报告的「打开接收画面闪退」已在 Android 14 模拟器上**复现并修复**：根因为 Android 11+ 在 `setContentView` 前调用沉浸式 API 导致框架 NPE；1.0.2 已改为先安装内容视图并对 InsetsController 做空值兜底。
2. 模拟器 E2E 中发现的**接收端黑屏**已修复并验证（关键帧门控 + 发送端每秒请求同步帧）；**端口号不显示**已修复。
3. 1.0.2 在两个 Android 14 模拟器上跑通双向投屏、允许、拒绝、30 秒超时、停止共享、结束接收与重新发起；未发现崩溃。
4. 真机验收仍为 **PENDING**：模拟器使用软件编解码（`c2.android.avc.encoder` / `c2.goldfish.h264.decoder`）与虚拟 Wi‑Fi，不能替代真实手机/平板的硬件编解码、厂商系统限制与网络环境验证。建议先在一台手机 + 一台平板上按 `USER_GUIDE.md` 第 8 节完成 D-01～D-07、D-18、D-30、D-32、D-35 的冒烟验证。
5. 已知非阻塞小问题：手动输入 IP 连接时发送端「投送到」显示输入的 IP（如 `10.0.2.2`）而非接收端设备名；从发现列表点选时显示设备名。不影响功能。

**截图索引（`dist/screenshots/`）**：`receive-waiting.png`（1.0.2 接收等待页，端口 8989）、`receive-v102.png` / `receive-v102-later.png`（正向投屏接收端，画面更新）、`send-v102.png`（正向发送端）、`receive-reverse-v102.png`（反向投屏接收端）、`receive-approval.png`（正向审批卡片）、`receive-reverse-waiting.png`（反向等待页）。早期黑屏证据保留在 `receive-bars.png`、`receive-streaming.png`。
