param(
    [string]$Ndk = $env:ANDROID_NDK_HOME,
    [string]$Output = ""
)

$ErrorActionPreference = "Stop"
$root = Resolve-Path (Join-Path $PSScriptRoot "..\..")
if (-not $Output) {
    $Output = Join-Path $root "app\src\main\jniLibs\arm64-v8a\libhicreate_compat.so"
}
if (-not $Ndk) {
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else {
        Join-Path $env:LOCALAPPDATA "Android\Sdk"
    }
    $ndkRoot = Join-Path $sdk "ndk"
    $Ndk = Get-ChildItem $ndkRoot -Directory | Sort-Object Name -Descending |
        Select-Object -First 1 -ExpandProperty FullName
}
$toolchain = Join-Path $Ndk "toolchains\llvm\prebuilt\windows-x86_64"
$cc = Join-Path $toolchain "bin\aarch64-linux-android29-clang.cmd"
$sysroot = Join-Path $toolchain "sysroot\usr\include"
if (-not (Test-Path $cc)) {
    throw "Android NDK compiler not found: $cc (pass -Ndk <ndk-root>)"
}
New-Item -ItemType Directory -Force (Split-Path $Output) | Out-Null
& $cc -shared -fPIC -O2 -Wall -Wextra -Wno-unused-parameter `
    "-I$sysroot" `
    (Join-Path $PSScriptRoot "hicreate_compat.c") `
    (Join-Path $PSScriptRoot "hicreate_compat_hooks.S") `
    -llog -ldl -o $Output
if ($LASTEXITCODE -ne 0) { throw "native compatibility build failed ($LASTEXITCODE)" }
Write-Host "Built $Output"
