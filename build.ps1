# LocalSkydive — Debug APK Build Script (Windows PowerShell)
$ErrorActionPreference = "Stop"

# Auto-detect ANDROID_HOME if not set
if (-not $env:ANDROID_HOME) {
    $sdkCandidate = Join-Path $env:LOCALAPPDATA "Android\Sdk"
    if (Test-Path $sdkCandidate) { $env:ANDROID_HOME = $sdkCandidate }
}

if (-not $env:ANDROID_HOME) {
    Write-Error "ANDROID_HOME is not set and Android SDK was not found at $env:LOCALAPPDATA\Android\Sdk"
    exit 1
}

$gradleCmd = if (Test-Path (Join-Path $PSScriptRoot "gradlew.bat")) {
    Join-Path $PSScriptRoot "gradlew.bat"
} else {
    "gradle"
}

Write-Host "Building LocalSkydive Debug APK..." -ForegroundColor Cyan
& $gradleCmd assembleDebug --no-daemon

if ($LASTEXITCODE -eq 0) {
    $apkSrc = Join-Path $PSScriptRoot "app\build\outputs\apk\debug\app-debug.apk"
    $sizeMb = [math]::Round((Get-Item $apkSrc).Length / 1MB, 2)
    Write-Host "BUILD SUCCESSFUL! APK ready at: $apkSrc ($sizeMb MB)" -ForegroundColor Green
} else {
    Write-Error "Gradle build failed with exit code $LASTEXITCODE"
    exit $LASTEXITCODE
}
