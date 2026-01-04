param(
    [Parameter(Mandatory = $true)]
    [string]$AdbDir,

    [string]$DestRoot = "C:\quest_pulls",

    [string]$Package = "com.gistimpact.hysimjung",

    [switch]$IncludeDownload,
    [switch]$IncludeDocuments
)

$ErrorActionPreference = 'Stop'

$adbExe = Join-Path $AdbDir 'adb.exe'
if (-not (Test-Path -LiteralPath $adbExe)) {
    throw "adb.exe not found: $adbExe"
}

if (-not (Test-Path -LiteralPath $DestRoot)) {
    New-Item -ItemType Directory -Force -Path $DestRoot | Out-Null
}

$stamp = Get-Date -Format 'yyyyMMdd_HHmmss'
$dest = Join-Path $DestRoot ("pull_" + $stamp)
New-Item -ItemType Directory -Force -Path $dest | Out-Null

$scriptPath = Join-Path $PSScriptRoot 'pull_csv_json_from_device.ps1'
if (-not (Test-Path -LiteralPath $scriptPath)) {
    throw "Missing script: $scriptPath"
}

Write-Host "Pulling Quest logs to: $dest" -ForegroundColor Green

& $scriptPath -AdbDir $AdbDir -Dest $dest -Package $Package -IncludeDownload:$IncludeDownload -IncludeDocuments:$IncludeDocuments
