param(
    [Parameter(Mandatory = $true)]
    [string]$InputCsv,

    [string]$OutputCsv
)

$ErrorActionPreference = 'Stop'

function Get-JsonKeys {
    param(
        [Parameter(Mandatory = $true)]
        [object[]]$Rows,
        [Parameter(Mandatory = $true)]
        [string]$JsonColumnName
    )

    $keys = New-Object System.Collections.Generic.HashSet[string]

    foreach ($row in $Rows) {
        $json = $row.$JsonColumnName
        if ([string]::IsNullOrWhiteSpace($json)) { continue }

        try {
            $obj = $json | ConvertFrom-Json -ErrorAction Stop
        }
        catch {
            continue
        }

        if ($null -eq $obj) { continue }

        foreach ($p in ($obj | Get-Member -MemberType NoteProperty)) {
            [void]$keys.Add($p.Name)
        }
    }

    return $keys
}

function Get-JsonFlatMap {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Json
    )

    $result = @{}
    if ([string]::IsNullOrWhiteSpace($Json)) { return $result }

    try {
        $obj = $Json | ConvertFrom-Json -ErrorAction Stop
    }
    catch {
        return $result
    }

    if ($null -eq $obj) { return $result }

    foreach ($p in ($obj | Get-Member -MemberType NoteProperty)) {
        $name = $p.Name
        $value = $obj.$name

        # Flatten only scalar-ish values; keep complex objects/arrays as compact JSON.
        if ($value -is [System.Collections.IDictionary] -or $value -is [System.Collections.IEnumerable] -and -not ($value -is [string])) {
            try {
                $result[$name] = ($value | ConvertTo-Json -Compress -Depth 10)
            }
            catch {
                $result[$name] = [string]$value
            }
        }
        else {
            $result[$name] = if ($null -eq $value) { '' } else { [string]$value }
        }
    }

    return $result
}

function Prefix-ColumnName {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Name
    )

    if ($Name -in @('Timestamp','RecordNumber','FrameCount')) { return $Name }

    if ($Name -like 'HMD_*') { return 'Quest_' + $Name }
    if ($Name -like 'LeftHand_*') { return 'Quest_' + $Name }
    if ($Name -like 'RightHand_*') { return 'Quest_' + $Name }

    if ($Name -match '^(HeartRate|RR_Interval|PP_Interval|HRV|PPG0|PPG1|PPG2|PPG3|PolarValid|PolarLatency|PolarPacketCounter|PolarRawLen|PolarHrSource|PolarRawBase64|PolarTimestampMs|PolarJson)$') {
        return 'Polar_' + $Name
    }

    if ($Name -match '^(GSR_|PPG_Raw|PPG_AC|Pressure|Temperature|Accel_|ShimmerValid|ShimmerLatency|ShimmerPacketCounter|ShimmerRawLen|ShimmerRawBase64|ShimmerTimestampMs|ShimmerJson)') {
        return 'Shimmer_' + $Name
    }

    return $Name
}

if (-not (Test-Path -LiteralPath $InputCsv)) {
    throw "Input CSV not found: $InputCsv"
}

if ([string]::IsNullOrWhiteSpace($OutputCsv)) {
    $dir = Split-Path -Parent $InputCsv
    $base = [System.IO.Path]::GetFileNameWithoutExtension($InputCsv)
    $OutputCsv = Join-Path $dir ($base + '.expanded.csv')
}

$rows = Import-Csv -LiteralPath $InputCsv
if ($rows.Count -eq 0) {
    throw 'CSV has no rows.'
}

# Discover JSON keys (union across file) so output columns are stable.
$polarJsonKeys = Get-JsonKeys -Rows $rows -JsonColumnName 'PolarJson'
$shimmerJsonKeys = Get-JsonKeys -Rows $rows -JsonColumnName 'ShimmerJson'

$polarJsonKeyList = $polarJsonKeys.ToArray() | Sort-Object
$shimmerJsonKeyList = $shimmerJsonKeys.ToArray() | Sort-Object

# Build output column order: meta -> quest -> polar -> shimmer.
$inputColumns = @($rows[0].PSObject.Properties.Name)

$metaCols = @('Timestamp','RecordNumber','FrameCount')
$questCols = $inputColumns | Where-Object { $_ -like 'HMD_*' -or $_ -like 'LeftHand_*' -or $_ -like 'RightHand_*' }

$polarCols = @(
    'HeartRate','RR_Interval','PP_Interval','HRV','PPG0','PPG1','PPG2','PPG3',
    'PolarValid','PolarLatency',
    'PolarPacketCounter','PolarRawLen','PolarHrSource','PolarRawBase64',
    'PolarTimestampMs'
)

$shimmerCols = @(
    'GSR_Raw','GSR_Resistance','GSR_Conductance','GSR_BiasVoltage','GSR_BiasCurrent',
    'PPG_Raw','PPG_AC','Pressure','Temperature','Accel_X','Accel_Y','Accel_Z',
    'ShimmerValid','ShimmerLatency',
    'ShimmerPacketCounter','ShimmerRawLen','ShimmerRawBase64',
    'ShimmerTimestampMs'
)

$presentPolarCols = $polarCols | Where-Object { $_ -in $inputColumns }
$presentShimmerCols = $shimmerCols | Where-Object { $_ -in $inputColumns }

# Add any other columns we don't recognize (but keep them), excluding the JSON blobs.
$known = New-Object System.Collections.Generic.HashSet[string]
foreach ($c in ($metaCols + $questCols + $polarCols + $shimmerCols + @('PolarJson','ShimmerJson'))) { [void]$known.Add($c) }
$otherCols = $inputColumns | Where-Object { -not $known.Contains($_) }

$outColOrder = @()
$outColOrder += $metaCols
$outColOrder += ($questCols | ForEach-Object { Prefix-ColumnName $_ })
$outColOrder += ($presentPolarCols | ForEach-Object { Prefix-ColumnName $_ })
$outColOrder += ($polarJsonKeyList | ForEach-Object { 'PolarJson_' + $_ })
$outColOrder += ($presentShimmerCols | ForEach-Object { Prefix-ColumnName $_ })
$outColOrder += ($shimmerJsonKeyList | ForEach-Object { 'ShimmerJson_' + $_ })
$outColOrder += ($otherCols | ForEach-Object { Prefix-ColumnName $_ })

# Emit transformed rows.
$outRows = foreach ($row in $rows) {
    $polarMap = Get-JsonFlatMap -Json $row.PolarJson
    $shimmerMap = Get-JsonFlatMap -Json $row.ShimmerJson

    $o = [ordered]@{}

    foreach ($c in $metaCols) {
        $o[$c] = $row.$c
    }

    foreach ($c in $questCols) {
        $o[(Prefix-ColumnName $c)] = $row.$c
    }

    foreach ($c in $presentPolarCols) {
        $o[(Prefix-ColumnName $c)] = $row.$c
    }

    foreach ($k in $polarJsonKeyList) {
        $o['PolarJson_' + $k] = if ($polarMap.ContainsKey($k)) { $polarMap[$k] } else { '' }
    }

    foreach ($c in $presentShimmerCols) {
        $o[(Prefix-ColumnName $c)] = $row.$c
    }

    foreach ($k in $shimmerJsonKeyList) {
        $o['ShimmerJson_' + $k] = if ($shimmerMap.ContainsKey($k)) { $shimmerMap[$k] } else { '' }
    }

    foreach ($c in $otherCols) {
        $o[(Prefix-ColumnName $c)] = $row.$c
    }

    [pscustomobject]$o
}

$outRows | Select-Object $outColOrder | Export-Csv -LiteralPath $OutputCsv -NoTypeInformation -Encoding UTF8
Write-Host "Wrote: $OutputCsv" -ForegroundColor Green
Write-Host ("Rows: {0} | PolarJson keys: {1} | ShimmerJson keys: {2}" -f $rows.Count, $polarJsonKeyList.Count, $shimmerJsonKeyList.Count) -ForegroundColor Cyan
