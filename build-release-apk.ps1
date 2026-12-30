# Builds a signed, R8-minified release APK for GMaps Nav Bridge.
# Keystore is stored privately in %USERPROFILE%\.android\gmaps-bridge-release.jks (never in git).

$ErrorActionPreference = "Stop"
$bridgeDir = $PSScriptRoot
$repoRoot = Split-Path -Parent $bridgeDir
$jbr = "C:\Program Files\Android\Android Studio\jbr"
$env:JAVA_HOME = $jbr
$keytool = Join-Path $jbr "bin\keytool.exe"
$keystorePath = Join-Path $env:USERPROFILE ".android\gmaps-bridge-release.jks"
$alias = "gmaps-bridge"

New-Item -ItemType Directory -Force -Path (Split-Path -Parent $keystorePath) | Out-Null

$secPass = Read-Host "Enter Android release keystore password (min 6 chars)" -AsSecureString
$bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secPass)
try {
    $plainPass = [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
}

if (-not (Test-Path -LiteralPath $keystorePath)) {
    Write-Host "1/3 Creating new release keystore at $keystorePath..." -ForegroundColor Cyan
    & $keytool -genkeypair -v `
        -keystore $keystorePath `
        -alias $alias `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass $plainPass -keypass $plainPass `
        -dname "CN=Peter Chen, O=GMaps Nav HUD, C=US"
} else {
    Write-Host "1/3 Using existing release keystore at $keystorePath..." -ForegroundColor Cyan
}

$env:RELEASE_STORE_FILE = $keystorePath
$env:RELEASE_STORE_PASSWORD = $plainPass
$env:RELEASE_KEY_ALIAS = $alias
$env:RELEASE_KEY_PASSWORD = $plainPass

Set-Location -LiteralPath $bridgeDir
Write-Host "2/3 Building signed release APK..." -ForegroundColor Cyan
.\gradlew.bat assembleRelease --no-daemon

$builtApk = Join-Path $bridgeDir "app\build\outputs\apk\release\app-release.apk"
$destApk = Join-Path $repoRoot "export\GMapsNavBridge-1.0.0-release.apk"
Copy-Item -LiteralPath $builtApk -Destination $destApk -Force

Write-Host "`n3/3 Done! Signed release APK saved to:" -ForegroundColor Green
Write-Host "  $destApk" -ForegroundColor Green
Write-Host "IMPORTANT: Back up $keystorePath safely for future Android Bridge updates!" -ForegroundColor Yellow
