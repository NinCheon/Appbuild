# Real Polar SDK Unity AAR Creation Script
Write-Host "🎮 Creating UnifiedSensorBridge AAR with Real Polar SDK..." -ForegroundColor Green

$basePath = Get-Location
$aarPath = Join-Path $basePath "UnifiedSensorBridge_RealSDK.aar"

# Remove existing AAR if present
if (Test-Path $aarPath) {
    Remove-Item $aarPath -Force
    Write-Host "✅ Removed existing AAR file"
}

# Create temporary directory for AAR contents
$tempDir = Join-Path $basePath "temp_aar_build"
if (Test-Path $tempDir) { Remove-Item $tempDir -Recurse -Force }
New-Item -ItemType Directory -Path $tempDir | Out-Null

# Copy AAR manifest (optimized for Unity)
$manifestSrc = Join-Path $basePath "manual_aar\AndroidManifest.xml"
$manifestDst = Join-Path $tempDir "AndroidManifest.xml"
Copy-Item $manifestSrc $manifestDst

# Copy R.txt
$rtxtSrc = Join-Path $basePath "manual_aar\R.txt"
$rtxtDst = Join-Path $tempDir "R.txt"
Copy-Item $rtxtSrc $rtxtDst

# Create minimal classes.jar (Unity compatible)

# 실제 빌드된 classes.jar 복사
$builtClassesJar = Join-Path $basePath "app\build\intermediates\aar_main_jar\release\classes.jar"
if (Test-Path $builtClassesJar) {
    Copy-Item $builtClassesJar $tempDir
    Write-Host "✅ Copied built classes.jar to temp_aar_build"
} else {
    Write-Host "❌ Built classes.jar not found. Please build the project first!" -ForegroundColor Red
}

# Copy Unity integration documentation
Copy-Item "manual_aar\Unity_Integration_Guide.md" "$tempDir\Unity_Integration_Guide.md"
Copy-Item "manual_aar\unity_integration.txt" "$tempDir\unity_integration.txt"

# Copy Java sources for reference
$srcPath = Join-Path $tempDir "src"
New-Item -ItemType Directory -Path $srcPath | Out-Null
Copy-Item -Path "manual_aar\java_sources\*" -Destination $srcPath -Recurse

Write-Host "📦 Packaging AAR file..."

# Create the AAR file (ZIP format)
try {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $compressionLevel = [System.IO.Compression.CompressionLevel]::Optimal
    [System.IO.Compression.ZipFile]::CreateFromDirectory($tempDir, $aarPath, $compressionLevel, $false)
    Write-Host "✅ AAR created successfully with System.IO.Compression"
} catch {
    # Fallback to Compress-Archive
    Compress-Archive -Path "$tempDir\*" -DestinationPath $aarPath -Force
    Write-Host "✅ AAR created with Compress-Archive fallback"
}

# Cleanup
Remove-Item $tempDir -Recurse -Force

# Show results
if (Test-Path $aarPath) {
    $fileInfo = Get-Item $aarPath
    Write-Host "🎯 Real Polar SDK AAR Creation Complete!" -ForegroundColor Green
    Write-Host "📂 File Size: $([math]::Round($fileInfo.Length/1024, 2)) KB"
    Write-Host "📁 Location: $($fileInfo.FullName)"
    Write-Host "`n🚀 Next Steps:" -ForegroundColor Yellow
    Write-Host "1. Copy to Unity: Assets/Plugins/Android/UnifiedSensorBridge_RealSDK.aar"
    Write-Host "2. Also copy Polar SDK: Assets/Plugins/Android/polar-ble-sdk-6.12.0.aar"
    Write-Host "3. Use SensorManager.cs from Unity_Integration_Guide.md"
    Write-Host "4. Set Android permissions for Bluetooth in Unity's AndroidManifest.xml"
    Write-Host "5. Initialize with Android Context: sensorBridge.Call(`"initialize`", unityActivity)"
} else {
    Write-Host "❌ ERROR: AAR file was not created successfully" -ForegroundColor Red
}