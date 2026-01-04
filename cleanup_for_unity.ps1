# Unity AAR Project Cleanup Script
# 이 스크립트는 Unity AAR 플러그인에 불필요한 파일들을 정리합니다.

Write-Host "🧹 Unity AAR 프로젝트 정리 시작..." -ForegroundColor Green

# 1. IDE 및 빌드 캐시 폴더 제거
$foldersToRemove = @(".gradle", ".idea", ".vscode", "build", "app\build")
foreach ($folder in $foldersToRemove) {
    if (Test-Path $folder) {
        Remove-Item -Recurse -Force $folder
        Write-Host "✅ 제거됨: $folder"
    }
}

# 2. 백업 및 임시 파일 제거
$filesToRemove = @(
    "*_backup.java",
    "classes.txt", 
    "AndroidManifest.xml",  # 루트의 임시 매니페스트
    "build_aar.bat",
    "build_and_install.bat",
    "create_aar.ps1",       # 구버전 스크립트
    "install_and_run.bat",
    "monitor_logs.bat"
)

foreach ($pattern in $filesToRemove) {
    Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue | ForEach-Object {
        Remove-Item $_.FullName -Force
        Write-Host "✅ 제거됨: $($_.Name)"
    }
}

# 3. MainActivity.java 제거 (AAR에 불필요)
$mainActivity = "app\src\main\java\com\impact\unifiedsensorbridge\MainActivity.java"
if (Test-Path $mainActivity) {
    Remove-Item $mainActivity -Force
    Write-Host "✅ 제거됨: MainActivity.java (AAR에 불필요)"
}

# 4. 레이아웃 리소스 제거 (UI 불필요)
$layoutDir = "app\src\main\res\layout"
if (Test-Path $layoutDir) {
    Remove-Item -Recurse -Force $layoutDir
    Write-Host "✅ 제거됨: layout resources (AAR에 불필요)"
}

# 5. manual_aar의 빈 폴더 제거
$emptyDirs = @("manual_aar\libs", "manual_aar\res")
foreach ($dir in $emptyDirs) {
    if (Test-Path $dir) {
        Remove-Item -Recurse -Force $dir
        Write-Host "✅ 제거됨: $dir (빈 폴더)"
    }
}

Write-Host "`n🎯 Unity AAR 프로젝트 정리 완료!" -ForegroundColor Green
Write-Host "`n📁 최종 디렉토리 구조:"
Write-Host "UnifiedSensorBridge2/"
Write-Host "├── manual_aar/           ← Unity AAR 소스"
Write-Host "├── app/                  ← Android 라이브러리 모듈"
Write-Host "├── gradle/               ← Gradle 빌드 도구"
Write-Host "├── create_unity_aar.ps1  ← AAR 생성 스크립트"
Write-Host "├── build.gradle"
Write-Host "├── settings.gradle"
Write-Host "├── gradlew.bat"
Write-Host "└── README.md"

Write-Host "`n🚀 다음 단계:"
Write-Host "1. .\create_unity_aar.ps1 실행하여 AAR 생성"
Write-Host "2. Unity 프로젝트에 AAR 파일 복사"
Write-Host "3. Unity_Integration_Guide.md 참조하여 통합"