# Builds libjpeg-turbo 3.1.2 (TurboJPEG API, NASM SIMD) as a static library for yaps_native.dll.
# Output: <Deps>\libjpeg-turbo\{include,lib\libturbojpeg.a}; Gradle's buildNative picks it up from
# YAPS_TURBOJPEG_ROOT or, by default, ..\yaps-deps\libjpeg-turbo next to the repository.
#
#   powershell -ExecutionPolicy Bypass -File desktop\engine\native\build-libjpeg-turbo.ps1
#
# Needs MinGW-w64 (C:\msys64\mingw64\bin) and the Android SDK's CMake 3.22.1. Downloads are checked
# against pinned SHA-256 values (libjpeg-turbo: GitHub release digest; NASM: nasm.us publishes no
# checksum, value recorded at first download on 2026-12-11).
param(
    [string]$Deps = (Join-Path (Split-Path -Parent (Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot)))) "yaps-deps"),
    [string]$MinGW = "C:\msys64\mingw64\bin",
    [string]$CMake = "$env:LOCALAPPDATA\Android\Sdk\cmake\3.22.1\bin\cmake.exe"
)
$ErrorActionPreference = "Stop"

$ljtVersion = "3.1.2"
$ljtUrl = "https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/$ljtVersion/libjpeg-turbo-$ljtVersion.tar.gz"
$ljtSha = "8f0012234b464ce50890c490f18194f913a7b1f4e6a03d6644179fa0f867d0cf"
$nasmVersion = "2.16.03"
$nasmUrl = "https://www.nasm.us/pub/nasm/releasebuilds/$nasmVersion/win64/nasm-$nasmVersion-win64.zip"
$nasmSha = "3ee4782247bcb874378d02f7eab4e294a84d3d15f3f6ee2de2f47a46aa7226e6"

function Get-Checked([string]$url, [string]$file, [string]$sha) {
    if (-not (Test-Path $file)) { curl.exe -fsSL -o $file $url; if ($LASTEXITCODE -ne 0) { throw "download failed: $url" } }
    $h = (Get-FileHash $file -Algorithm SHA256).Hash.ToLower()
    if ($h -ne $sha) { Remove-Item $file; throw "SHA-256 mismatch for $file ($h)" }
}

New-Item -ItemType Directory -Force (Join-Path $Deps "downloads") | Out-Null
$ljtTar = Join-Path $Deps "downloads\libjpeg-turbo-$ljtVersion.tar.gz"
$nasmZip = Join-Path $Deps "downloads\nasm-$nasmVersion-win64.zip"
Get-Checked $ljtUrl $ljtTar $ljtSha
Get-Checked $nasmUrl $nasmZip $nasmSha

$src = Join-Path $Deps "libjpeg-turbo-$ljtVersion"
if (-not (Test-Path $src)) { tar -xzf $ljtTar -C $Deps; if ($LASTEXITCODE -ne 0) { throw "extract failed: $ljtTar" } }
$nasmDir = Join-Path $Deps "nasm-$nasmVersion"
if (-not (Test-Path $nasmDir)) { Expand-Archive -Force $nasmZip -DestinationPath $Deps }

$fwd = { param($p) $p -replace '\\', '/' }
$build = Join-Path $Deps "ljt-build"
$prefix = Join-Path $Deps "libjpeg-turbo"
$env:Path = "$MinGW;$nasmDir;$env:Path"
& $CMake -S (& $fwd $src) -B (& $fwd $build) -G "MinGW Makefiles" -DCMAKE_BUILD_TYPE=Release `
    -DENABLE_SHARED=OFF -DENABLE_STATIC=ON -DWITH_TURBOJPEG=ON -DCMAKE_C_COMPILER=gcc `
    "-DCMAKE_ASM_NASM_COMPILER=$(& $fwd (Join-Path $nasmDir 'nasm.exe'))" "-DCMAKE_INSTALL_PREFIX=$(& $fwd $prefix)"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $CMake --build (& $fwd $build) -j 8
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& $CMake --install (& $fwd $build)
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Write-Host "libjpeg-turbo $ljtVersion (SIMD) installed to $prefix"
