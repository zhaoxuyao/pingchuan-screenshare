# PingChuan · 屏传

**Real-time screen mirroring between a phone and a tablet over your local network.** One APK is both the sender and the receiver: the phone can cast to the tablet, and the tablet can cast to the phone. No account, no server, and the video never leaves your LAN.

English | [简体中文](README.zh-CN.md)

- **Download:** [dist/PingChuan-1.0.2.apk](dist/PingChuan-1.0.2.apk) (Android 8.0 / API 26+, 150 KB; self-signed, for sideload testing) — **fixes the crash when opening "Receive Screen" and the black receiver screen**; use this version. Verified end-to-end on two Android 14 emulators with both casting directions; **not yet tested on physical devices** — see `docs/TEST_REPORT.md` §9.
- **App name:** 屏传 (PingChuan) · **Package:** `com.pingchuan.screenshare` · **Version:** 1.0.2 (versionCode 3)
- **UI language:** Simplified Chinese

## How to use (two steps)

Connect both devices to the same Wi‑Fi (or turn on a hotspot on one and join it with the other).

1. **Receiver:** open PingChuan → **"接收画面"** (Receive Screen). The page shows "本机地址" (this device's address), e.g. `192.168.1.20:8989`. Keep the page in the foreground.
2. **Sender:** open PingChuan → **"发送画面"** (Send Screen) → tap the other device under "发现的设备" (discovered devices), or enter the address above under "手动连接" (manual connect) → tap **"允许"** (Allow) on the receiver → allow screen recording in the system dialog → live mirroring starts.

During sharing, the sender may switch to the background (the notification has a "停止共享" / Stop Sharing button), but keep the sender's screen on. To end, the sender taps "停止共享" or the receiver taps "结束接收" (End Receiving) / Back; both sides get an end notice.

> For reverse casting (tablet → phone), simply swap the roles — it is the same APK. Both devices can open "接收画面" at the same time; whoever initiates becomes the sender.

## Features

- **Bidirectional:** A→B and B→A with a single dual-role APK.
- **Auto-discovery:** UDP broadcast lists receivers on the same subnet; if discovery fails, enter `IP` or `IP:port` manually.
- **Receiver approval:** every request must be allowed on the receiver; requests are auto-rejected after 30 seconds. While a session is active, a second connection is explicitly rejected (the peer sees "正在投屏" / already sharing).
- **Hardware codecs:** H.264 via MediaCodec, long edge ≤ 1280 px, ~30 fps, keyframe every second, and the sender requests a sync frame once per second. Bitrate is chosen automatically from resolution, 3.5–8 Mbps (VBR). The receiver does not feed P-frames until the first keyframe is ready, preventing the decoder input buffers from filling up and causing a black screen.
- **Rotation-aware:** when the sender rotates between portrait and landscape, it rebuilds the encoder and tells the receiver to reconfigure the decoder without ending the session.
- **Continues in the background:** `mediaProjection` foreground service with a "停止共享" action in the notification.
- **Plain LAN direct connection:** no account, no cloud, no analytics, no third-party SDK; no storage, camera, microphone, or location permissions.

## Changelog

### 1.0.2 (2026-12-15)

- **Fixed the crash when opening "Receive Screen"** (reported by a user): on Android 11+, `enterImmersive()` was called before `setContentView()`, so the framework's `PhoneWindow.getInsetsController()` threw a `NullPointerException` because the DecorView was still null, crashing `ReceiveActivity` at startup. Now `setContentView()` runs first, and `getWindowInsetsController()` has a null fallback.
- **Fixed the black receiver screen** (found during emulator testing): P-frames were fed to the decoder before the first keyframe was available, filling the input buffers and causing every later keyframe to be dropped (`drop keyframe: decoder input buffer busy`), so the receiver stayed black. The receiver now drops non-key frames until the first keyframe is queued, keeps the latest keyframe and feeds it from the decoding thread, and the sender requests a sync frame once per second.
- **Fixed the missing port number:** the "端口" (port) label on the receive page now shows the actual port (e.g. "端口 8989").
- **Verified on two Android 14 (API 34) emulators:** two-way casting (roles swapped) and allow / reject / 30-second timeout / stop sharing / end receiving all behaved correctly, with no receiver crash and no dropped-keyframe logs. Screenshots in `dist/screenshots/`: [`receive-v102.png`](dist/screenshots/receive-v102.png), [`receive-v102-later.png`](dist/screenshots/receive-v102-later.png) (receiver showing the sender's screen and updating), [`receive-reverse-v102.png`](dist/screenshots/receive-reverse-v102.png) (reverse casting).

### 1.0.0 (2026-12-15)

- First sideloadable version: one dual-role APK, UDP auto-discovery plus manual IP, receiver approval (30-second timeout), H.264 hardware codecs, rotation handling, and background sharing via a foreground service.

## "Is there a better way to do this?"

Conclusion: **for the requirement of two Android devices on the same Wi‑Fi, free, no account, one APK, this purpose-built single APK is the best fit.** No existing product satisfies all four at once:

| Option | Why it is not better here |
|---|---|
| AirDroid Cast / ApowerMirror etc. | AirDroid Cast's LAN/remote and advanced features need a paid account; ApowerMirror's free sessions last about 10 minutes; both rely on accounts/cloud services |
| ToDesk / Sunlogin (向日葵) | Remote control + account + server; a different direction from direct LAN casting |
| scrcpy / ScrcpyForAndroid / Deskreen | scrcpy's receiver must be a computer; ScrcpyForAndroid needs ADB and is not a finished product; Deskreen's sender must be a computer and its receiver is a browser |
| Miracast / Google Cast | Mostly one-way to TVs/receiver devices, unsuitable for phone ⇄ tablet casting |
| KDE Connect / LocalSend | Files, notifications, and remote control — not screen video |
| WebRTC (e.g. stream-webrtc-android) | The better choice for cross-network/weak networks/audio/remote control (adaptive bitrate, ICE/STUN/TURN), but a larger app, requires a signaling server, and TURN relays across NAT — overkill for pure LAN mirroring |

When to switch: cross-network or weak-network stability → WebRTC; viewing on a computer → scrcpy/Deskreen; casting to a TV → system casting; zero-install receiver → a web approach (but Android browsers cannot capture the screen, so the sender still needs a native app). Full comparison, references, and limitations: [docs/APPROACHES.md](docs/APPROACHES.md) (Chinese).

## Build it yourself

Requirements: JDK 17 + Android SDK (`platforms/android-35`, `build-tools/35.0.0`). No Gradle, no AndroidX, no network dependencies.

```powershell
# Windows PowerShell 5.1 or PowerShell 7
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1
# Optional: -VersionName 1.0.2 -VersionCode 3 -JdkRoot <jdk> -SdkRoot <sdk>
```

The output is `dist\PingChuan-1.0.2.apk` (debug-grade signature, **for local sideload testing only**; use your own key and keep it safe for proper distribution). The repository **does not commit signing keys**: the first build generates a test key at `keystore/pingchuan.jks` (or pass `-Keystore`). A self-built APK is therefore signed differently from the committed `dist/PingChuan-1.0.2.apk` and cannot install as an upgrade over it; uninstall the old app first or sign with the same key.

> The Windows build of `aapt2` does not support directory paths containing non-ASCII characters. When the project lives under such a path, the script stages `app/src/main` into a pure-ASCII temp directory (`%TEMP%\pingchuan-build-stage`; override with `-StageRoot <ascii path>` or the `PINGCHUAN_BUILD_STAGE` environment variable) and writes the final APK back to `dist\`.

Build steps: `aapt2 compile` resources → `aapt2 link` (generates `R.java` and the base APK) → `javac` (Java 8 bytecode) → `d8` (dex) → package APK → `zipalign` → `apksigner sign/verify`. See `scripts/build-apk.ps1`.

Host-side protocol tests: `powershell -NoProfile -ExecutionPolicy Bypass -File tests\run-core-tests.ps1` (plain JVM, no device needed).

## Project layout

```
app/src/main/
  AndroidManifest.xml
  java/com/pingchuan/screenshare/
    core/      protocol, UDP discovery, TCP server & sender handshake, H.264 decoder (pure Java + MediaCodec)
    capture/   screen capture / encoding / sending engine
    service/   screen-recording foreground service
    util/      device name, LAN addresses, address parsing
    ui/        Home / Send / Receive screens
  res/         layouts, themes, colors, strings (Chinese), icons
docs/          approach comparison, architecture, contract, QA plan, test report, user guide
scripts/       one-step build script
tests/         host-side core tests
keystore/      test signing key (auto-generated on build, not committed)
dist/          APK output (includes the built PingChuan-1.0.2.apk and verification screenshots)
```

## Docs

Detailed documentation is in Chinese (same as the app UI):

- [docs/APPROACHES.md](docs/APPROACHES.md): implementation options, survey of existing apps, when to switch to WebRTC
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): architecture, sequence diagrams, thread model, protocol summary, system limitations
- [docs/CONTRACT.md](docs/CONTRACT.md): module interfaces and field-by-field protocol definition
- [docs/QA_PLAN.md](docs/QA_PLAN.md), [docs/TEST_REPORT.md](docs/TEST_REPORT.md): test cases, executed/pending items and evidence
- [docs/USER_GUIDE.md](docs/USER_GUIDE.md): installation, permissions, step-by-step scenarios, troubleshooting

## Known limitations (to be honest)

- Video only, **no audio**; view-only, no touch or keyboard control back to the sender.
- LAN direct only: both devices must be on the same Wi‑Fi/hotspot or routable to each other; it cannot connect when the router has "AP isolation" enabled; no cross-network/NAT traversal.
- **Unencrypted transport:** security relies on LAN isolation plus manual approval on the receiver. Use it only on trusted networks, and do not send passwords or other sensitive content.
- TCP-based: may stutter on weak or lossy networks, with no FEC or adaptive bitrate; Android 14/15 screen-capture consent and lock-screen limits are controlled by the system.
- **Not tested on real phones/tablets:** the dev environment had no physical devices. 1.0.2 was verified on two Android 14 emulators for two-way casting, allow/reject/timeout/stop, etc.; real hardware codecs, vendor ROMs, Wi‑Fi hotspot/AP isolation, rotation/background/lock-screen behavior still need to be checked after installing, using the on-device checklist in [docs/USER_GUIDE.md](docs/USER_GUIDE.md). `docs/TEST_REPORT.md` clearly separates "verified" from "pending on real devices".
- Test signing is suitable for sideloading only; distributing via app stores requires your own signing key and compliance with each store's policies.
