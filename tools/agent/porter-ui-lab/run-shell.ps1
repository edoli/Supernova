# Requires the unlocked fullscreen fixture. Use -Measure at Step 0 for 3 connections x 10 clicks.
# Otherwise this only checks that the tree can be read. No settings or activity changes.
param(
    [string]$Serial = $env:ANDROID_SERIAL,
    [string]$OutputDirectory = "$PSScriptRoot/../../../local/screen-lab/porter-ui-lab/$(Get-Date -Format yyyyMMdd-HHmmss)",
    [string]$Sdk = $env:ANDROID_HOME,
    [switch]$CompileOnly,
    [switch]$Measure
)
$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = "$env:LOCALAPPDATA/Android/Sdk" }
$jar = "$Sdk/platforms/android-37.0/android.jar"
$javac = if ($env:JAVA_HOME) { "$env:JAVA_HOME/bin/javac.exe" } else { 'javac.exe' }
$out = (New-Item -ItemType Directory -Path $OutputDirectory -Force).FullName
& $javac --release 8 -cp $jar -d $out "$PSScriptRoot/PorterUiLab.java"
if ($LASTEXITCODE) { throw 'javac failed' }
& "$Sdk/build-tools/37.0.0/d8.bat" --min-api 34 --lib $jar --output "$out/PorterUiLab.jar" "$out/PorterUiLab.class"
if ($LASTEXITCODE) { throw 'd8 failed' }
if ($CompileOnly) { return }

$device = @()
if ($Serial) { $device = @('-s', $Serial) }
$remote = "/data/local/tmp/supernova-ui-$([guid]::NewGuid().ToString('N')).jar"
$mode = if ($Measure) { 'measure' } else { 'probe' }
try {
    adb @device push "$out/PorterUiLab.jar" $remote
    if ($LASTEXITCODE) { throw 'adb push failed' }
    $lines = @(adb @device shell "CLASSPATH=$remote app_process /system/bin PorterUiLab $mode")
    $status = $LASTEXITCODE
    $lines | Set-Content -Encoding ascii "$out/raw.csv"
    $lines
    if ($Measure) {
        $rows = @($lines -match '^row,')
        @('batch,step,readMs,clickAckMs,polls,ok') + ($rows -replace '^row,', '') |
            Set-Content -Encoding ascii "$out/shell.csv"
        if ($rows.Count -ne 30) { throw "Incomplete run. See $out/raw.csv" }
    }
    if ($status) { throw "Probe failed. See $out/raw.csv" }
    Write-Host "Saved results in $out"
} finally {
    adb @device shell rm -f $remote
}
