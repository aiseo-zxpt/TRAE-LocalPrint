# Builds libzjs.so for the Android ABIs used by the app.
# Requires the NDK (default path below) -- no CMake / Gradle involved.
param(
    [string]$Ndk = "D:\software\AndroidSDK\ndk\26.1.10909125"
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Definition
$jni  = Join-Path $root "app\src\main\jni"
$bin  = Join-Path $Ndk "toolchains\llvm\prebuilt\windows-x86_64\bin"

$sources = @(
    (Join-Path $jni "zjs_jni.c"),
    (Join-Path $jni "jbig.c"),
    (Join-Path $jni "jbig_ar.c")
)

$targets = @(
    @{ Abi = "arm64-v8a"; Cc = "aarch64-linux-android26-clang.cmd" },
    @{ Abi = "armeabi-v7a"; Cc = "armv7a-linux-androideabi26-clang.cmd" }
)

foreach ($t in $targets) {
    $out = Join-Path $root "app\src\main\jniLibs\$($t.Abi)"
    New-Item -ItemType Directory -Force -Path $out | Out-Null
    $cc = Join-Path $bin $t.Cc
    $cargs = @(
        "-O2", "-fPIC", "-shared",
        "-ffunction-sections", "-fdata-sections",
        "-Wl,--gc-sections",
        "-Wl,-z,max-page-size=16384",
        "-I", $jni,
        "-o", (Join-Path $out "libzjs.so")
    ) + $sources
    Write-Host "==> $($t.Abi)"
    & $cc @cargs
    if ($LASTEXITCODE -ne 0) { throw "compile failed for $($t.Abi)" }
}

Get-ChildItem (Join-Path $root "app\src\main\jniLibs") -Recurse -Filter libzjs.so |
    Select-Object FullName, Length
