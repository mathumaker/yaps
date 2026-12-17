# Builds the PC app (YAPS.exe + its own Java runtime + yaps_native.dll), installs it to
# %LOCALAPPDATA%\Programs\YAPS and puts a "YAPS" shortcut on the desktop and in the Start menu.
#
#   powershell -ExecutionPolicy Bypass -File desktop\packaging\install-yaps.ps1
#
# Re-run after pulling new code to update the installed copy (close YAPS first).
param(
    [string]$Jdk = $(if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "C:\Program Files\Microsoft\jdk-21.0.13.102-hotspot" }),
    [string]$Target = (Join-Path $env:LOCALAPPDATA "Programs\YAPS")
)
$ErrorActionPreference = "Stop"
if (-not (Test-Path (Join-Path $Jdk "bin\java.exe"))) {
    throw "JDK 21 not found at '$Jdk'. Set JAVA_HOME or pass -Jdk <path-to-jdk-21>."
}
$resolvedTarget = [System.IO.Path]::GetFullPath($Target).TrimEnd('\')
if ((Split-Path -Leaf $resolvedTarget) -ine "YAPS") {
    throw "Refusing to mirror into '$resolvedTarget' because robocopy /MIR removes extraneous files. Pass a path ending in '\YAPS'."
}
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)

if (Get-Process -Name YAPS -ErrorAction SilentlyContinue) { throw "YAPS is running; close it and run this again." }

Push-Location $repo
try {
    $env:JAVA_HOME = $Jdk
    $env:Path = "$Jdk\bin;$env:Path"
    & .\gradlew.bat "-Dorg.gradle.java.installations.paths=$Jdk" :desktop:createDistributable --console=plain
    if ($LASTEXITCODE -ne 0) { throw "build failed" }
} finally { Pop-Location }

$built = Join-Path $repo "desktop\build\compose\binaries\main\app\YAPS"
New-Item -ItemType Directory -Force $Target | Out-Null
robocopy $built $Target /MIR /NFL /NDL /NJH /NJS /NP | Out-Null
if ($LASTEXITCODE -ge 8) { throw "copy failed (robocopy $LASTEXITCODE)" }

$exe = Join-Path $Target "YAPS.exe"
$shell = New-Object -ComObject WScript.Shell
$places = @([Environment]::GetFolderPath("Desktop"), (Join-Path ([Environment]::GetFolderPath("Programs")) ""))
foreach ($dir in $places) {
    $lnk = $shell.CreateShortcut((Join-Path $dir "YAPS.lnk"))
    $lnk.TargetPath = $exe
    $lnk.WorkingDirectory = $Target
    $lnk.IconLocation = "$exe,0"
    $lnk.Description = "YAPS: scan editing and processing on the PC"
    $lnk.Save()
}
Write-Host "Installed to $Target; shortcut 'YAPS' on the desktop and in the Start menu."
