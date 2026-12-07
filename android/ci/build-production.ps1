[CmdletBinding()]
param([Parameter(Mandatory)][string]$Tag, [string]$Python = 'python')

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$privateSigning = Join-Path $root '.ftorrent-local/production-signing'
$keystore = Join-Path $privateSigning 'ftorrent-production.p12'
$passwordFile = Join-Path $privateSigning 'password.dpapi'
$result = Join-Path $root 'android/app/build/outputs/apk/release'
$names = 'FTORRENT_ANDROID_KEYSTORE', 'FTORRENT_ANDROID_STORE_PASSWORD',
    'FTORRENT_ANDROID_KEY_ALIAS', 'FTORRENT_ANDROID_KEY_PASSWORD'

if (!$env:JAVA_HOME -or !$env:ANDROID_HOME) { throw 'Set JAVA_HOME and ANDROID_HOME first.' }
if ($names | Where-Object { Test-Path "Env:$_" }) { throw 'Use a shell without other Android signing credentials set.' }
$tools = Join-Path $env:ANDROID_HOME 'build-tools/36.0.0'
$password = Get-Content -LiteralPath $passwordFile -Raw | ConvertTo-SecureString
$pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($password)
try {
    $env:FTORRENT_ANDROID_KEYSTORE = $keystore
    $env:FTORRENT_ANDROID_STORE_PASSWORD = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer)
    $env:FTORRENT_ANDROID_KEY_ALIAS = 'ftorrent'
    $env:FTORRENT_ANDROID_KEY_PASSWORD = $env:FTORRENT_ANDROID_STORE_PASSWORD
    & (Join-Path $root 'android/gradlew.bat') -p (Join-Path $root 'android') --no-daemon :app:assembleRelease
    if ($LASTEXITCODE -ne 0) { throw 'The production Gradle build failed.' }
} finally {
    foreach ($name in $names) { Remove-Item "Env:$name" -ErrorAction SilentlyContinue }
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer)
    $password.Dispose()
}

$apk = Join-Path $result 'app-release.apk'
$signature = & (Join-Path $env:JAVA_HOME 'bin/java.exe') --enable-native-access=ALL-UNNAMED -jar (Join-Path $tools 'lib/apksigner.jar') verify --verbose --print-certs $apk
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
$signers = @($signature | Select-String '^Signer #[0-9]+ certificate SHA-256 digest: (\S+)$')
$fingerprint = (Get-Content -LiteralPath (Join-Path $root 'android/production-cert.sha256') -Raw).Trim()
if ($signers.Count -ne 1 -or $signers[0].Matches[0].Groups[1].Value -ne $fingerprint) {
    throw 'The APK certificate does not match the production certificate recorded in the repository.'
}
$signature
& (Join-Path $tools 'zipalign.exe') -c -P 16 4 $apk
if ($LASTEXITCODE -ne 0) { throw 'APK alignment verification failed.' }
& $Python (Join-Path $PSScriptRoot 'release_assets.py') $apk (Join-Path $tools 'aapt.exe') $Tag (Join-Path $result '../release-assets')
if ($LASTEXITCODE -ne 0) { throw 'Release metadata generation failed.' }
