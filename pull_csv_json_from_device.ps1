param(
    [Parameter(Mandatory = $true)]
    [string]$AdbDir,

    [Parameter(Mandatory = $true)]
    [string]$Dest,

    [string]$Root = "/sdcard",

    # Fast path: known Unity app storage location
    [string]$Package = "com.gistimpact.hysimjung",

    # ADB on Windows can intermittently fail when writing directly to non-ASCII paths.
    # Pull into an ASCII staging folder first, then copy into $Dest.
    [string]$Stage = "C:\\quest_pull_stage",

    [switch]$IncludeDownload,
    [switch]$IncludeDocuments,

    [switch]$CsvOnly,

    # Use bounded `find` under $Root instead of listing known directories.
    [switch]$UseFind
)

$ErrorActionPreference = "Stop"

if (!(Test-Path $AdbDir)) {
    throw "ADB dir not found: $AdbDir"
}

if (!(Test-Path $Dest)) {
    New-Item -ItemType Directory -Path $Dest -Force | Out-Null
}

if (!(Test-Path $Stage)) {
    New-Item -ItemType Directory -Path $Stage -Force | Out-Null
}

$adb = Join-Path $AdbDir "adb.exe"
if (!(Test-Path $adb)) {
    throw "adb.exe not found in: $AdbDir"
}

Write-Host "[1/4] Checking connected devices..." -ForegroundColor Cyan
$devicesRaw = & $adb devices -l
$deviceLine = ($devicesRaw -split "`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -match "^\S+\s+device\b" } | Select-Object -First 1)
if ([string]::IsNullOrWhiteSpace($deviceLine)) {
    $devicesRaw | Out-String | Write-Host
    throw "No adb device found in 'device' state. Make sure the Quest is connected and authorized."
}
$deviceId = ($deviceLine -split "\s+")[0]
Write-Host "Using device: $deviceId" -ForegroundColor Green

if ($CsvOnly) {
    $extPattern = '(?i)\.csv$'
    $extLabel = '.csv'
}
else {
    $extPattern = '(?i)\.(csv|json)$'
    $extLabel = '.csv/.json'
}

$filesList = @()

if ($UseFind) {
    Write-Host "[2/4] Finding $extLabel under $Root (bounded)..." -ForegroundColor Cyan

    # Keep the search bounded. Unity's persistentDataPath can contain large folders (e.g., il2cpp)
    # that we don't want to traverse when we only care about csv/json logs.
    $maxDepth = 3

    # Avoid complex quoting/parentheses by running separate find commands.
    # Use double-quotes around patterns to prevent device-shell glob expansion.
    if ($CsvOnly) {
        $cmd = "find $Root -maxdepth $maxDepth -type f -iname `"*.csv`" 2>/dev/null"
    }
    else {
        $cmd = "find $Root -maxdepth $maxDepth -type f -iname `"*.csv`" 2>/dev/null; find $Root -maxdepth $maxDepth -type f -iname `"*.json`" 2>/dev/null"
    }

    $files = & $adb -s $deviceId shell sh -c $cmd
    # 필터: 빈 문자열/비정상 경로 제거 (슬래시로 시작하는 정상 경로만)
    $filesList = ($files -split "`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -and $_ -match '^/' } | Sort-Object -Unique)
}
else {
    Write-Host "[2/4] Listing known app directories for $extLabel ..." -ForegroundColor Cyan
    $dirs = @("/sdcard/Android/data/$Package/files")
    if ($IncludeDownload) { $dirs += "/sdcard/Download" }
    if ($IncludeDocuments) { $dirs += "/sdcard/Documents" }

    foreach ($dir in $dirs) {
        $names = (& $adb -s $deviceId shell ls -1 $dir 2>$null)
        $namesList = ($names -split "`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ -ne "" })
        foreach ($n in $namesList) {
            if ($n -match $extPattern) {
                $filesList += "$dir/$n"
            }
        }
    }

    $filesList = $filesList | Sort-Object -Unique
}

Write-Host ("Found {0} files" -f $filesList.Count) -ForegroundColor Green
if ($filesList.Count -eq 0) {
    if ($UseFind) {
        throw "No $extLabel files found under $Root"
    }
    throw "No $extLabel files found in known directories. (Try -UseFind or add -IncludeDownload/-IncludeDocuments)"
}

Write-Host "[3/4] Pulling files to staging (preserving paths)..." -ForegroundColor Cyan
$pulled = 0
$failed = 0

foreach ($remote in $filesList) {
    # Always preserve full device-relative path under the staging root.
    $rel = $remote.TrimStart("/")
    $localPath = Join-Path $Stage ($rel -replace "/", "\\")
    $localDir = Split-Path -Parent $localPath
    if (!(Test-Path $localDir)) {
        New-Item -ItemType Directory -Path $localDir -Force | Out-Null
    }

    # Windows PowerShell treats native stderr as a non-terminating error record.
    # Since this script uses $ErrorActionPreference='Stop', temporarily override it
    # around adb calls so progress output can't terminate the script.
    $prevEap = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        & $adb -s $deviceId pull $remote $localPath 1>$null 2>$null
    }
    finally {
        $ErrorActionPreference = $prevEap
    }
    if ($LASTEXITCODE -eq 0) {
        $pulled++
    }
    else {
        $failed++
        Write-Warning "Failed: $remote -> $localPath"
    }
}

Write-Host "[4/4] Done" -ForegroundColor Cyan
Write-Host "Pulled: $pulled" -ForegroundColor Green
Write-Host "Failed: $failed" -ForegroundColor Yellow

Write-Host "Copying staging -> destination..." -ForegroundColor Cyan
$rc = Start-Process -FilePath "robocopy.exe" -ArgumentList @(
    $Stage,
    $Dest,
    "/E",
    "/XO",
    # Don't hang on locked files (Quest logs are often open in Excel while pulling).
    "/R:0",
    "/W:0",
    "/NFL",
    "/NDL",
    "/NJH",
    "/NJS"
) -NoNewWindow -Wait -PassThru

Write-Host "Robocopy exit code: $($rc.ExitCode)" -ForegroundColor Green
Write-Host "Staging: $Stage" -ForegroundColor Green
Write-Host "Destination: $Dest" -ForegroundColor Green
