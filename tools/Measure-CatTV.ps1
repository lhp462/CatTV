# Run against a selected release build. No installation, data deletion or logcat capture.
[CmdletBinding()]
param(
  [Parameter(Mandatory)][ValidateSet('Startup','Browse','Channel','Observe')][string]$Scenario,
  [string]$Serial,
  [ValidateRange(1,100)][int]$Repeat = 5,
  [ValidateRange(1,7200)][int]$Seconds = 30,
  [ValidateRange(0,5000)][int]$BrowseDelayMs = 120,
  [switch]$LongPress
)
$ErrorActionPreference = 'Stop'
if ($LongPress -and $Scenario -ne 'Browse') { throw '-LongPress applies only to Browse.' }
$package = 'com.cattv.tv'
$deviceArgs = if ($Serial) { @('-s', $Serial) } else { @() }
function Invoke-CatTvAdb {
  $result = & adb @deviceArgs @args
  if ($LASTEXITCODE -ne 0) { throw "ADB command failed ($LASTEXITCODE)" }
  return $result
}
function Assert-CatTvForeground {
  $focus = Invoke-CatTvAdb shell dumpsys window | Select-String 'mCurrentFocus=' | Select-Object -First 1
  if (!$focus -or $focus -notmatch 'com\.cattv\.tv/') { throw 'CatTV must be in the foreground. Stopping input.' }
}
if ((Invoke-CatTvAdb get-state) -ne 'device') { throw 'Select one authorized device.' }
$version = Invoke-CatTvAdb shell dumpsys package $package | Select-String 'versionName=' | Select-Object -First 1
if (!$version) { throw 'CatTV is not installed.' }
$folder = Join-Path $PSScriptRoot "../build/benchmarks/$Scenario-$(Get-Date -Format yyyyMMdd-HHmmss-fff)"
New-Item -ItemType Directory -Path $folder -Force | Out-Null
@($version.Line.Trim(), (Invoke-CatTvAdb shell getprop ro.product.model), (Invoke-CatTvAdb shell wm size), (Invoke-CatTvAdb shell wm density)) | Set-Content (Join-Path $folder 'device.txt')
if ($Scenario -eq 'Startup') {
  $samples = for ($i = 0; $i -lt $Repeat; $i++) {
    $launch = Invoke-CatTvAdb shell am start -S -W -n "$package/cattv.android.MainActivity"
    if (($launch -join "`n") -notmatch 'TotalTime:\s*(\d+)') { throw 'No TotalTime returned.' }
    [PSCustomObject]@{ run = $i + 1; totalMs = [int]$Matches[1] }
    Start-Sleep -Seconds 3
  }
  $samples | Export-Csv (Join-Path $folder 'startup.csv') -NoTypeInformation
  $samples | Format-Table
} else {
  Assert-CatTvForeground
  Invoke-CatTvAdb shell dumpsys gfxinfo $package reset | Out-Null
  if ($Scenario -eq 'Observe') {
    Start-Sleep -Seconds $Seconds
  } else {
    $clock = [System.Diagnostics.Stopwatch]::StartNew()
    $previous = $null
    $events = foreach ($key in $(if ($Scenario -eq 'Channel') { 'KEYCODE_CHANNEL_DOWN' } else { 'KEYCODE_DPAD_DOWN'; 'KEYCODE_DPAD_UP' })) {
      for ($i = 0; $i -lt $Repeat; $i++) {
        Assert-CatTvForeground
        $sent = $clock.ElapsedMilliseconds
        if ($LongPress) {
          Invoke-CatTvAdb shell input keyevent --longpress $key | Out-Null
        } else {
          Invoke-CatTvAdb shell input keyevent $key | Out-Null
        }
        [PSCustomObject]@{
          key = $key
          longPress = $LongPress.IsPresent
          sentMs = $sent
          intervalMs = if ($null -ne $previous) { $sent - $previous } else { $null }
          commandMs = $clock.ElapsedMilliseconds - $sent
        }
        $previous = $sent
        if ($Scenario -eq 'Channel') { Start-Sleep -Seconds 6 } else { Start-Sleep -Milliseconds $BrowseDelayMs }
      }
    }
    $events | Export-Csv (Join-Path $folder 'keys.csv') -NoTypeInformation
  }
  Assert-CatTvForeground
}
$gfx = Invoke-CatTvAdb shell dumpsys gfxinfo $package framestats
$gfx | Set-Content (Join-Path $folder 'frames.txt')
Invoke-CatTvAdb shell dumpsys meminfo $package | Set-Content (Join-Path $folder 'memory.txt')
$gfx | Select-String 'Total frames rendered|Janky frames|percentile:' | Select-Object -First 10
Write-Output "Saved to $folder"
