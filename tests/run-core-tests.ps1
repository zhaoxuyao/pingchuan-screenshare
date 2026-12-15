#requires -Version 5.1
<#
.SYNOPSIS
  屏传 core 主机测试运行脚本（纯 Java，无外部依赖）。

.DESCRIPTION
  1) 用 JDK 的 javac 把 app/src/main/java/com/pingchuan/screenshare/core 下的纯 Java 类
     （Protocol / DiscoveredDevice / SenderDiscovery / ReceiverDiscovery / SenderClient / ReceiveServer，
      不含 Android 专用的 VideoDecoder.java）与 tests/*.java 编译到 tests/build；
  2) 用 java 运行 com.pingchuan.screenshare.core.CoreTests：
     - 审批超时用系统属性 pingchuan.core.approvalTimeoutMs=1000 缩短为 1 秒（仅测试进程）；
     - 输出 UTF-8，避免 Windows 控制台中文乱码；
  3) 若找到 Android SDK 的 android.jar，再用它单独编译全部 core 文件（含 VideoDecoder.java），
     确认 Android 专用代码也能通过 javac（可选，-SkipAndroidCheck 可跳过）。

.PARAMETER Groups
  只运行指定测试组：protocol / discovery / server。缺省全部。

.PARAMETER SkipAndroidCheck
  跳过 android.jar 编译检查。

.EXAMPLE
  pwsh -NoProfile -File tests\run-core-tests.ps1
  powershell -NoProfile -ExecutionPolicy Bypass -File tests\run-core-tests.ps1
  pwsh -NoProfile -File tests\run-core-tests.ps1 -Groups server
#>
param(
    [string[]]$Groups = @(),
    [switch]$SkipAndroidCheck,
    [switch]$KeepBuild
)

$ErrorActionPreference = 'Stop'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false) } catch { }
try { chcp 65001 > $null } catch { }
$root = Split-Path -Parent $PSScriptRoot
$coreDir = Join-Path $root 'app\src\main\java\com\pingchuan\screenshare\core'

# ---- 定位 JDK（优先 D:\AndroidDev\jdk，其次 JAVA_HOME，最后 PATH） ----
function Find-JdkBin {
    $candidates = @()
    if (Test-Path 'D:\AndroidDev\jdk') {
        $candidates += (Get-ChildItem 'D:\AndroidDev\jdk' -Directory | Sort-Object Name -Descending | ForEach-Object { $_.FullName })
    }
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    foreach ($c in $candidates) {
        $javac = Join-Path $c 'bin\javac.exe'
        $java = Join-Path $c 'bin\java.exe'
        if ((Test-Path $javac) -and (Test-Path $java)) { return $c }
    }
    $cmd = Get-Command javac.exe -ErrorAction SilentlyContinue
    if ($cmd) { return (Split-Path -Parent (Split-Path -Parent $cmd.Source)) }
    return $null
}

$jdkHome = Find-JdkBin
if (-not $jdkHome) {
    Write-Host '[run-core-tests] 找不到 JDK（javac.exe）。请把 JDK 放到 D:\AndroidDev\jdk 或设置 JAVA_HOME。' -ForegroundColor Red
    exit 2
}
$javac = Join-Path $jdkHome 'bin\javac.exe'
$java = Join-Path $jdkHome 'bin\java.exe'
Write-Host "[run-core-tests] JDK: $jdkHome"

if (-not (Test-Path $coreDir)) {
    Write-Host "[run-core-tests] 找不到 core 目录: $coreDir" -ForegroundColor Red
    exit 2
}

$buildDir = Join-Path $PSScriptRoot 'build'
$buildAndroid = Join-Path $PSScriptRoot 'build-android'
# 只清理 tests 自己的构建目录（先确认解析后的路径在 tests 下）
foreach ($dir in @($buildDir, $buildAndroid)) {
    $full = [System.IO.Path]::GetFullPath($dir)
    if (-not $full.StartsWith([System.IO.Path]::GetFullPath($PSScriptRoot), [System.StringComparison]::OrdinalIgnoreCase)) {
        Write-Host "[run-core-tests] 拒绝清理非 tests 目录: $full" -ForegroundColor Red
        exit 2
    }
}
if (-not $KeepBuild) {
    foreach ($dir in @($buildDir, $buildAndroid)) {
        if (Test-Path $dir) { Remove-Item -LiteralPath $dir -Recurse -Force }
    }
}
New-Item -ItemType Directory -Force -Path $buildDir | Out-Null

# ---- 纯 Java core 源文件（显式列表：新增 core 文件时需同步加到此处；VideoDecoder 除外） ----
$coreNames = @(
    'Protocol.java',
    'DiscoveredDevice.java',
    'SenderDiscovery.java',
    'ReceiverDiscovery.java',
    'SenderClient.java',
    'ReceiveServer.java'
)
$coreFiles = @()
foreach ($n in $coreNames) {
    $p = Join-Path $coreDir $n
    if (-not (Test-Path $p)) {
        Write-Host "[run-core-tests] 缺少 core 源文件: $p" -ForegroundColor Red
        exit 2
    }
    $coreFiles += $p
}
$testFiles = @(Get-ChildItem -LiteralPath $PSScriptRoot -Filter '*.java' | Sort-Object Name | ForEach-Object { $_.FullName })
if ($testFiles.Count -eq 0) {
    Write-Host "[run-core-tests] tests 目录下没有 *.java" -ForegroundColor Red
    exit 2
}

Write-Host "[run-core-tests] 编译 core(纯 Java $($coreFiles.Count) 个) + tests($($testFiles.Count) 个) → $buildDir"
$compileArgs = @('-encoding', 'UTF-8', '-source', '11', '-target', '11', '-Xlint:-options', '-nowarn', '-d', $buildDir) + $coreFiles + $testFiles
& $javac @compileArgs
if ($LASTEXITCODE -ne 0) {
    Write-Host '[run-core-tests] 编译失败（core 纯 Java + tests）。' -ForegroundColor Red
    exit $LASTEXITCODE
}

# ---- 运行测试 ----
$runArgs = @(
    '-Dfile.encoding=UTF-8',
    '-Dstdout.encoding=UTF-8',
    '-Dstderr.encoding=UTF-8',
    '-Dpingchuan.core.approvalTimeoutMs=1000',
    '-cp', $buildDir,
    'com.pingchuan.screenshare.core.CoreTests'
) + $Groups
Write-Host "[run-core-tests] 运行: java $($runArgs -join ' ')"
$sw = [System.Diagnostics.Stopwatch]::StartNew()
& $java @runArgs
$testExit = $LASTEXITCODE
$sw.Stop()
Write-Host ("[run-core-tests] 测试进程退出码 {0}，耗时 {1:N1}s" -f $testExit, $sw.Elapsed.TotalSeconds)
if ($testExit -ne 0) {
    Write-Host '[run-core-tests] 测试失败。' -ForegroundColor Red
    exit $testExit
}

# ---- Android 编译检查（含 VideoDecoder.java，需要 android.jar） ----
if (-not $SkipAndroidCheck) {
    $androidJar = $null
    if (Test-Path 'D:\AndroidDev\sdk\platforms') {
        $plat = Get-ChildItem 'D:\AndroidDev\sdk\platforms' -Directory | Sort-Object Name -Descending | ForEach-Object {
            $jar = Join-Path $_.FullName 'android.jar'
            if (Test-Path $jar) { $jar }
        } | Select-Object -First 1
        if ($plat) { $androidJar = $plat }
    }
    if (-not $androidJar -and $env:ANDROID_HOME) {
        $p = Join-Path $env:ANDROID_HOME 'platforms'
        if (Test-Path $p) {
            $androidJar = Get-ChildItem $p -Directory | Sort-Object Name -Descending | ForEach-Object {
                $jar = Join-Path $_.FullName 'android.jar'
                if (Test-Path $jar) { $jar }
            } | Select-Object -First 1
        }
    }
    if ($androidJar) {
        Write-Host "[run-core-tests] Android 编译检查(含 VideoDecoder.java) ← $androidJar"
        New-Item -ItemType Directory -Force -Path $buildAndroid | Out-Null
        $allCore = @(Get-ChildItem -LiteralPath $coreDir -Filter '*.java' | Sort-Object Name | ForEach-Object { $_.FullName })
        $aArgs = @('-encoding', 'UTF-8', '-nowarn', '-cp', $androidJar, '-d', $buildAndroid) + $allCore
        & $javac @aArgs
        if ($LASTEXITCODE -ne 0) {
            Write-Host '[run-core-tests] Android 编译检查失败（core 全部文件 vs android.jar）。' -ForegroundColor Red
            exit $LASTEXITCODE
        }
        Write-Host '[run-core-tests] Android 编译检查通过。'
    } else {
        Write-Host '[run-core-tests] 未找到 android.jar，跳过 Android 编译检查（-SkipAndroidCheck 可显式跳过）。' -ForegroundColor Yellow
    }
}

Write-Host '[run-core-tests] 全部通过。' -ForegroundColor Green
exit 0
