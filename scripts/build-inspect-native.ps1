<#
.SYNOPSIS
    使用 Android NDK 编译零注入只读透视引擎 libeta_inspect.so (arm64-v8a PIE)。
#>
param(
    [string]$NdkPath = $env:ANDROID_NDK_HOME,
    [string]$OutputDir = (Join-Path (Split-Path -Parent $PSScriptRoot) 'app\src\main\jniLibs\arm64-v8a')
)

$ErrorActionPreference = 'Stop'

if ([string]::IsNullOrWhiteSpace($NdkPath)) {
    throw '请通过 -NdkPath 参数或 ANDROID_NDK_HOME 环境变量指定 Android NDK 根目录'
}

$toolchainBin = Join-Path $NdkPath 'toolchains\llvm\prebuilt\windows-x86_64\bin'
$cc = Join-Path $toolchainBin 'aarch64-linux-android34-clang.cmd'
$strip = Join-Path $toolchainBin 'llvm-strip.exe'
$readelf = Join-Path $toolchainBin 'llvm-readelf.exe'

if (-not (Test-Path $cc)) {
    throw "未找到 NDK Clang 编译器: $cc"
}

$srcDir = Join-Path $PSScriptRoot 'native\inspect'
$srcFile = Join-Path $srcDir 'eta_inspect.c'
if (-not (Test-Path $srcFile)) {
    throw "未找到原生源码: $srcFile"
}

New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
$outBin = Join-Path $OutputDir 'libeta_inspect.so'

$cflags = @(
    '-O2',
    '-fPIE',
    '-pie',
    '-std=gnu11',
    '-D_GNU_SOURCE',
    '-Wall',
    '-Wextra',
    '-Wno-unused-parameter',
    "-I$srcDir",
    '-o', $outBin
)

Write-Host "正在编译 libeta_inspect.so (arm64-v8a PIE, API 34)..."
& $cc @cflags $srcFile
if ($LASTEXITCODE -ne 0) {
    throw "Clang 编译失败，退出码 $LASTEXITCODE"
}

Write-Host "正在 strip 调试符号..."
& $strip --strip-all $outBin
if ($LASTEXITCODE -ne 0) {
    throw "llvm-strip 失败，退出码 $LASTEXITCODE"
}

$sizeBytes = (Get-Item $outBin).Length
Write-Host ("编译成功: {0} ({1:N0} bytes / {2:N2} KB)" -f $outBin, $sizeBytes, ($sizeBytes / 1024))
& $readelf -h $outBin | Select-String -Pattern 'Class:|Type:|Machine:'
