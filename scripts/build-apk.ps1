<#
  屏传 (PingChuan) 一键构建 APK 脚本（纯 Windows PowerShell 5.1+ / PowerShell 7 均可）

  用法：
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1
    powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-apk.ps1 -VersionName 1.0.1 -VersionCode 2

  依赖（可用参数或环境变量覆盖）：
    - JDK 17          : $env:JAVA_HOME             或 D:\AndroidDev\jdk\jdk-17.0.21.1+2
    - Android SDK     : $env:ANDROID_HOME / ANDROID_SDK_ROOT 或 D:\AndroidDev\sdk
      （需要 platforms\android-35 与 build-tools\35.0.0）
  产物：dist\PingChuan-<VersionName>.apk
  注意：Windows 版 aapt2 不支持含中文的目录路径。若工程位于中文路径下，
        脚本会自动把源码暂存到纯 ASCII 临时目录（可用 -StageRoot 或环境变量
        PINGCHUAN_BUILD_STAGE 指定）构建，APK 仍输出到 dist\。
#>
param(
    [string]$SdkRoot = "",
    [string]$JdkRoot = "",
    [string]$VersionName = "1.0.0",
    [int]$VersionCode = 1,
    [string]$Keystore = "",
    [string]$KeyAlias = "pingchuan",
    [string]$StorePass = "pingchuan2026",
    [string]$KeyPass = "pingchuan2026",
    [string]$StageRoot = "",
    [switch]$SkipClean
)

# 注意：Windows PowerShell 5.1 在 Stop 策略下会把本机程序（javac/jar 等）写到 stderr 的
# 普通提示（例如「使用了已过时 API」）当作终止错误。这里用 Continue，所有外部命令的
# 失败都由紧随其后的 $LASTEXITCODE 检查 + Fail 显式处理。
$ErrorActionPreference = "Continue"
$Root = Split-Path -Parent $PSScriptRoot

function Fail([string]$msg) {
    Write-Host ""
    Write-Host "[BUILD FAILED] $msg" -ForegroundColor Red
    exit 1
}

function Step([string]$msg) {
    Write-Host ""
    Write-Host "==> $msg" -ForegroundColor Cyan
}

# ---------- 定位工具链 ----------
if (-not $JdkRoot) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { $JdkRoot = $env:JAVA_HOME }
    elseif (Test-Path "D:\AndroidDev\jdk\jdk-17.0.21.1+2\bin\javac.exe") { $JdkRoot = "D:\AndroidDev\jdk\jdk-17.0.21.1+2" }
}
if (-not $JdkRoot -or -not (Test-Path (Join-Path $JdkRoot "bin\javac.exe"))) {
    Fail "找不到 JDK 17。请安装 JDK 17 并设置 JAVA_HOME，或用 -JdkRoot 指定路径。"
}
if (-not $SdkRoot) {
    if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) { $SdkRoot = $env:ANDROID_HOME }
    elseif ($env:ANDROID_SDK_ROOT -and (Test-Path $env:ANDROID_SDK_ROOT)) { $SdkRoot = $env:ANDROID_SDK_ROOT }
    elseif (Test-Path "D:\AndroidDev\sdk") { $SdkRoot = "D:\AndroidDev\sdk" }
}
if (-not $SdkRoot -or -not (Test-Path $SdkRoot)) {
    Fail "找不到 Android SDK。请安装 Android SDK 并设置 ANDROID_HOME，或用 -SdkRoot 指定路径。"
}

$AndroidJar = Join-Path $SdkRoot "platforms\android-35\android.jar"
$BuildTools = Join-Path $SdkRoot "build-tools\35.0.0"
$aapt2 = Join-Path $BuildTools "aapt2.exe"
$d8 = Join-Path $BuildTools "d8.bat"
$zipalign = Join-Path $BuildTools "zipalign.exe"
$apksigner = Join-Path $BuildTools "apksigner.bat"
foreach ($tool in @($AndroidJar, $aapt2, $d8, $zipalign, $apksigner)) {
    if (-not (Test-Path $tool)) { Fail "缺少构建组件：$tool" }
}
$Javac = Join-Path $JdkRoot "bin\javac.exe"
$Jar = Join-Path $JdkRoot "bin\jar.exe"
$Keytool = Join-Path $JdkRoot "bin\keytool.exe"

# 子进程（d8.bat / apksigner.bat）需要能找到 java
$env:JAVA_HOME = $JdkRoot
$env:Path = (Join-Path $JdkRoot "bin") + ";" + $env:Path

if (-not $Keystore) { $Keystore = Join-Path $Root "keystore\pingchuan.jks" }

# aapt2 (Windows) 无法打开含中文的目录路径。若工程路径含非 ASCII 字符，
# 先把源码/资源暂存到纯 ASCII 路径下构建，最后再把 APK 拷回 dist\。
$SourceRoot = $Root
if ($Root -match '[^\x00-\x7F]') {
    if (-not $StageRoot) {
        $candidates = @()
        if ($env:PINGCHUAN_BUILD_STAGE) { $candidates += $env:PINGCHUAN_BUILD_STAGE }
        $candidates += (Join-Path ([System.IO.Path]::GetTempPath()) "pingchuan-build-stage")
        $candidates += (Join-Path (Split-Path -Parent $Root) "pingchuan-build-stage")
        foreach ($c in $candidates) {
            try {
                if (Test-Path $c) { Remove-Item -Recurse -Force $c -ErrorAction Stop }
                New-Item -ItemType Directory -Force -Path $c -ErrorAction Stop | Out-Null
                $probe = Join-Path $c ".write-test"
                Set-Content -Path $probe -Value "x" -ErrorAction Stop
                Remove-Item -Force $probe -ErrorAction Stop
                $StageRoot = $c
                break
            } catch { }
        }
        if (-not $StageRoot) {
            Fail "工程路径含中文，aapt2 不支持；且找不到可写的 ASCII 暂存目录。请用 -StageRoot 指定一个纯英文路径（或用环境变量 PINGCHUAN_BUILD_STAGE）。"
        }
    } else {
        if ($StageRoot -match '[^\x00-\x7F]') { Fail "-StageRoot 必须是纯 ASCII 路径（aapt2 不支持中文路径）" }
        if (Test-Path $StageRoot) { Remove-Item -Recurse -Force $StageRoot }
        New-Item -ItemType Directory -Force -Path $StageRoot | Out-Null
    }
    Write-Host "   工程路径含中文：源码暂存到 $StageRoot 构建（结果仍输出到 dist\）"
    $stageMain = Join-Path $StageRoot "app\src\main"
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $stageMain) | Out-Null
    Copy-Item -Recurse -Force (Join-Path $Root "app\src\main") $stageMain
    $SourceRoot = $StageRoot
}

$Manifest = Join-Path $SourceRoot "app\src\main\AndroidManifest.xml"
$JavaSrc = Join-Path $SourceRoot "app\src\main\java"
$ResDir = Join-Path $SourceRoot "app\src\main\res"
$AssetsDir = Join-Path $SourceRoot "app\src\main\assets"
$BuildDir = Join-Path $SourceRoot "build"
$DistDir = Join-Path $Root "dist"
$OutApk = Join-Path $BuildDir "PingChuan-$VersionName.apk"

if (-not (Test-Path $Manifest)) { Fail "缺少 $Manifest" }
if (-not (Test-Path $JavaSrc)) { Fail "缺少源码目录 $JavaSrc" }
if (-not (Test-Path $ResDir)) { Fail "缺少资源目录 $ResDir" }

Step "清理 build 目录"
if (-not $SkipClean -and (Test-Path $BuildDir)) {
    Remove-Item -Recurse -Force $BuildDir
}
$genDir = Join-Path $BuildDir "gen"
$classesDir = Join-Path $BuildDir "classes"
$dexDir = Join-Path $BuildDir "dex"
foreach ($d in @($BuildDir, $genDir, $classesDir, $dexDir, $DistDir)) {
    New-Item -ItemType Directory -Force -Path $d | Out-Null
}

Step "1/7 生成签名密钥（如不存在）"
if (-not (Test-Path $Keystore)) {
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $Keystore) | Out-Null
    & $Keytool -genkeypair -keystore $Keystore -storepass $StorePass -keypass $KeyPass `
        -alias $KeyAlias -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=PingChuan, OU=Personal, O=PingChuan, L=Local, ST=Local, C=CN" 2>&1 | Out-Host
    if ($LASTEXITCODE -ne 0) { Fail "keytool 生成密钥失败（exit $LASTEXITCODE）" }
}
Write-Host "   keystore: $Keystore"

Step "2/7 aapt2 编译资源"
$resZip = Join-Path $BuildDir "res.zip"
& $aapt2 compile --dir $ResDir -o $resZip 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "aapt2 compile 失败（exit $LASTEXITCODE）" }

Step "3/7 aapt2 链接清单与资源，生成 R.java"
$baseApk = Join-Path $BuildDir "base.apk"
$aaptArgs = @(
    "link", "-o", $baseApk,
    "-I", $AndroidJar,
    "--manifest", $Manifest,
    "--java", $genDir,
    "--min-sdk-version", "26",
    "--target-sdk-version", "34",
    "--version-code", "$VersionCode",
    "--version-name", "$VersionName",
    "--auto-add-overlay"
)
if (Test-Path $AssetsDir) { $aaptArgs += @("-A", $AssetsDir) }
$aaptArgs += $resZip
& $aapt2 @aaptArgs 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "aapt2 link 失败（exit $LASTEXITCODE）" }

Step "4/7 javac 编译 Java 源码"
$sources = @()
$sources += (Get-ChildItem -Path $JavaSrc -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$genSources = Get-ChildItem -Path $genDir -Recurse -Filter *.java -ErrorAction SilentlyContinue
if ($genSources) { $sources += ($genSources | ForEach-Object { $_.FullName }) }
if (-not $sources -or $sources.Count -eq 0) { Fail "没有找到 Java 源文件" }
Write-Host "   源文件数: $($sources.Count)"
$javacArgs = @(
    "-encoding", "UTF-8",
    "-source", "1.8", "-target", "1.8",
    "-bootclasspath", $AndroidJar,
    "-classpath", $AndroidJar,
    "-d", $classesDir,
    "-Xlint:-options",
    "-nowarn"
)
$javacArgs += $sources
& $Javac @javacArgs 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "javac 编译失败（exit $LASTEXITCODE）" }

Step "5/7 d8 转 dex"
$classesJar = Join-Path $BuildDir "classes.jar"
& $Jar cf $classesJar -C $classesDir . 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "jar 打包 classes 失败（exit $LASTEXITCODE）" }
& $d8 --release --lib $AndroidJar --min-api 26 --output $dexDir $classesJar 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "d8 失败（exit $LASTEXITCODE）" }
$dexFile = Join-Path $dexDir "classes.dex"
if (-not (Test-Path $dexFile)) { Fail "d8 未生成 classes.dex" }
Write-Host ("   classes.dex: {0:N0} bytes" -f (Get-Item $dexFile).Length)

Step "6/7 合并 dex 并 zipalign"
$unaligned = Join-Path $BuildDir "unaligned.apk"
Copy-Item -Force $baseApk $unaligned
& $Jar uf $unaligned -C $dexDir classes.dex 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "合并 classes.dex 失败（exit $LASTEXITCODE）" }
$aligned = Join-Path $BuildDir "aligned.apk"
& $zipalign -f -p 4 $unaligned $aligned 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "zipalign 失败（exit $LASTEXITCODE）" }

Step "7/7 apksigner 签名并校验"
& $apksigner sign --ks $Keystore --ks-key-alias $KeyAlias `
    --ks-pass "pass:$StorePass" --key-pass "pass:$KeyPass" `
    --out $OutApk $aligned 2>&1 | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "apksigner sign 失败（exit $LASTEXITCODE）" }

& $apksigner verify --verbose --print-certs $OutApk 2>&1 | Tee-Object -FilePath (Join-Path $BuildDir "verify.txt") | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "apksigner verify 失败（exit $LASTEXITCODE）" }

& $aapt2 dump badging $OutApk 2>&1 | Tee-Object -FilePath (Join-Path $BuildDir "badging.txt") | Out-Host
if ($LASTEXITCODE -ne 0) { Fail "aapt2 dump badging 失败（exit $LASTEXITCODE）" }

$FinalApk = Join-Path $DistDir "PingChuan-$VersionName.apk"
Copy-Item -Force $OutApk $FinalApk
$size = (Get-Item $FinalApk).Length
Write-Host ""
Write-Host ("[BUILD OK] {0}  ({1:N0} bytes / {2:N2} MB)" -f $FinalApk, $size, ($size / 1MB)) -ForegroundColor Green
