param(
  [string]$Destination = "C:\Users\Impact\AndroidStudioProjects\UnifiedSensorBridge2\quest_csv\files",
  [string]$PackageName = "com.gistimpact.hysimjung",
  [string]$AdbPath = "C:\Program Files\Unity\Hub\Editor\2022.3.12f1\Editor\Data\PlaybackEngines\AndroidPlayer\SDK\platform-tools\adb.exe"
)

$ErrorActionPreference = "Stop"

# Resolve adb
$adb = $null
if (Test-Path $AdbPath) {
  $adb = $AdbPath
} elseif (Get-Command adb -ErrorAction SilentlyContinue) {
  $adb = "adb"
} else {
  throw "adb not found. Set -AdbPath or add adb to PATH. Tried: $AdbPath"
}

New-Item -ItemType Directory -Force -Path $Destination | Out-Null

& $adb start-server | Out-Null
$devices = & $adb devices
if (($devices | Select-String -Pattern "\tdevice$") -eq $null) {
  throw "No adb device in 'device' state. Connect Quest and allow USB debugging."
}

$targets = @(
  "/sdcard/Android/data/$PackageName/files",
  "/sdcard/Android/data/$PackageName/files/Logs",
  "/sdcard/Download"
)

$pulled = 0
foreach ($dir in $targets) {
  Write-Host "Scanning: $dir"
  # Use sh -c so the *.csv glob expands on-device.
  $list = & $adb shell "sh -c 'ls -1 $dir/*.csv 2>/dev/null'"
  $list = $list | ForEach-Object { $_.Trim() } | Where-Object { $_ }

  foreach ($remote in $list) {
    $rel = $remote
    if ($rel.StartsWith("/sdcard/")) { $rel = $rel.Substring(8) }

    $localPath = Join-Path $Destination ($rel -replace '/', '\\')
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $localPath) | Out-Null

    & $adb pull $remote $localPath | Out-Null
    $pulled++
  }
}

Write-Host "Done. Pulled $pulled CSV file(s) into: $Destination"

# Show newest files
Get-ChildItem -Path $Destination -Recurse -Filter *.csv |
  Sort-Object LastWriteTime -Descending |
  Select-Object -First 20 FullName,Length,LastWriteTime |
  Format-Table -AutoSize
