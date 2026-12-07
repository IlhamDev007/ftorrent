# Ftorrent for Android

Ftorrent runs libtorrent on the Android device. The APK bundles the shared Ftorrent interface, fonts and logo. The app uses Kotlin for the torrent engine, background service and file access. A torrent's peers, trackers and direct metadata URLs can still require an internet connection.

## Build the debug APK on Windows

Install Android Studio with Android SDK Platform 36, Android SDK Build-Tools 36, Platform-Tools, and a JDK 17 or newer. Install Node.js 22 LTS with npm. Set `JAVA_HOME` to your JDK installation and `ANDROID_HOME` to your Android SDK directory. Android Studio can also create `android/local.properties` with the SDK location when you open the project.

Run from the Ftorrent repository root in PowerShell:

```powershell
npm.cmd --prefix .\frontend ci
.\android\gradlew.bat -p .\android :app:assembleDebug :app:lintDebug
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r .\android\app\build\outputs\apk\debug\app-debug.apk
& "$env:ANDROID_HOME\platform-tools\adb.exe" shell am start -n com.ftorrent.android/.MainActivity
```

The build writes `android/app/build/outputs/apk/debug/app-debug.apk`. Open the `android` directory as a standalone project in Android Studio to build and run it there. The project targets Android 16 and declares a minimum of Android 8. Use the latest Android System WebView update available for the device. The jlibtorrent Android dependency provides native libraries for ARM64, ARMv7, x86 and x86-64.

## Download and find files

1. Open Ftorrent. Paste a magnet link, pick a local `.torrent` file or enter a direct torrent URL.
2. Use **Choose folder** to pick a writable folder on the device or an inserted SD card. To use public **Downloads**, keep the default or select **Use Downloads**. Android's picker limits which roots and protected locations can be selected. On Android 8 and 9, Ftorrent requests storage permission when you start saving to public Downloads.
3. Load the torrent, choose the files you want and start downloading. On Android 13 and later, allow notifications if you want to see the foreground download notification in the notification drawer.
4. Open a completed file from Ftorrent or find it in Android's **Files** app. Ftorrent saves selected files by name in the chosen destination. Operating-system storage providers handle duplicate names.

The app checks available space for temporary torrent data and the final copies. When using the same volume for both, you may need approximately twice the selected size until saving finishes. Files above 4 GB require a destination volume that supports them, such as internal storage or a compatible SD card. FAT32 has a file size limit of 4 GiB minus 1 byte. Failed writes show an error and keep the staged data for retry.

The native engine runs in the app process independently of the screen. Active torrents have a foreground service, a CPU wake lock while work is active, and notifications with per-transfer progress and controls. Background operation is subject to Android and device policies. Android 15 and newer limit data-sync foreground-service time. On timeout, Ftorrent stops the service and checkpoints a paused transfer. Reopen Ftorrent to resume it. Ftorrent never schedules itself to restart after a force-stop.

Active transfers keep private resume information and data. On supported Android versions, reopening after an unexpected exit resumes previously active transfers and checks existing torrent pieces. Explicit pauses stay paused. If automatic recovery is unavailable, use **Resume** on the existing transfer card. Cancellation clears private staging. Completed files remain in the public or selected folder after dismissal, restart, or uninstall.

## In-app updates

Ftorrent checks silently on launch and periodically while open. It shows a prompt only when release metadata identifies a newer stable APK compatible with the device. **Later** dismisses that version across app restarts. Settings shows the installed app version.

**Update Now** downloads the published APK. Android 14 and newer use a user-initiated transfer job when Android accepts the schedule. Ftorrent verifies the SHA-256, application ID, version and signing certificate before opening Android’s confirmation screen. If a torrent is active, pause it or let it finish before tapping **Install update**. Android may ask you to allow installs from Ftorrent.

## Verify a real transfer on a test device

Use an emulator or USB-connected test device with the debug APK installed. Use a legally distributable torrent with at least one reachable seeder and an original file whose SHA-256 you can verify. The separate smoke test asks libtorrent to download that file, publishes it to Downloads, and reads it back through Android's content provider.

```powershell
.\android\gradlew.bat -p .\android :app:assembleDebugAndroidTest
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
& $adb install -r .\android\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
$source = 'https://example.com/path-to-a-legally-distributable-torrent'
$original = Get-Item .\path-to-your-original-file
$name64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($original.Name))
$sha256 = (Get-FileHash -Algorithm SHA256 $original).Hash
& $adb shell "am instrument -w -e type url -e source '$source' -e name64 '$name64' -e sha256 '$sha256' com.ftorrent.android.test/com.ftorrent.android.TorrentSmoke"
```

For a magnet link, pass `-e type magnet`. For a local `.torrent` file, use `-e type file` and pass the Base64-encoded metadata as `$source`. Use the default Downloads destination and Android 10 or newer for this test.

## Build a signed release APK

For the first Ftorrent production key on this workstation, the protected local key is
`.ftorrent-local/production-signing/ftorrent-production.p12` (alias `ftorrent`). Its password is encrypted for the current Windows account in the adjacent `password.dpapi` file. Those files are Git-ignored. From the repository root, with Node dependencies installed and `JAVA_HOME` and `ANDROID_HOME` set, run:

```powershell
.\android\ci\build-production.ps1 -Tag android-v1.1.0 -Python .\venv\Scripts\python.exe
```

This builds and verifies `android/app/build/outputs/apk/release/app-release.apk`. It also generates the versioned APK, checksum and metadata in `android/app/build/outputs/apk/release-assets/`. Use the tag that matches the version in Gradle.

The public production certificate SHA-256 fingerprint is
`5a80810705b256f8d44d61887fb975a3a5b5d5a31aad4c04f507c4e21793f5ff`.
Use this fingerprint for `ANDROID_CERT_SHA256` in the release environment and compare it when restoring a backup. Both release builds check the signer against the public pin in `android/production-cert.sha256`.

### Secure key backup and transfer

1. Before publishing, save two copies of `ftorrent-production.p12` on separate encrypted media or in approved private vaults. Verify the certificate from a restored copy with `keytool -list -v -keystore <restored-copy> -alias ftorrent` and compare its SHA-256 fingerprint with `apksigner verify --print-certs <release-apk>`.
2. Save the keystore password separately in a password manager. The DPAPI file alone cannot recover it on another Windows account or computer. On this workstation, the following copies the password without printing it. Disable clipboard history and clipboard sync first, paste the password directly into the vault, and then clear the clipboard.

   ```powershell
   $secret = Get-Content -Raw .\.ftorrent-local\production-signing\password.dpapi | ConvertTo-SecureString
   $pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
   try { Set-Clipboard -Value ([Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer)) }
   finally {
       [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer)
       $secret.Dispose()
   }
   # After saving the password in the vault
   Set-Clipboard -Value ''
   ```

3. Keep using this production key for every update to `com.ftorrent.android`. Losing the key may require users to uninstall before installing a build signed with a replacement key. Never upload the keystore, its password or a plaintext configuration to Git.

### Signing on another workstation

Restore the existing production key from backup. Create a new key only for a signing identity that has never been distributed. To create a key for a new signing identity, run:

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -v -keystore .\android\ftorrent-release.jks -storetype PKCS12 -alias ftorrent -keyalg RSA -keysize 2048 -validity 10000
```

Create a private `android/keystore.properties` file with these locally chosen values:

```properties
storeFile=ftorrent-release.jks
storePassword=your-password
keyAlias=ftorrent
keyPassword=your-password
```

Back up the signing key and keep the key and passwords private. The project ignores these files.

```powershell
npm.cmd --prefix .\frontend ci
.\android\gradlew.bat -p .\android :app:assembleRelease
& "$env:ANDROID_HOME\build-tools\36.0.0\apksigner.bat" verify --verbose .\android\app\build\outputs\apk\release\app-release.apk
```

Android Studio also offers **Build → Generate Signed Bundle / APK**.

### Moving from a debug install to production

Ftorrent's package ID is `com.ftorrent.android`. The original local APK uses an Android debug certificate. Android permits an in-place update only with an accepted signing identity. For a first production install:

1. Finish active transfers in the debug app. Confirm completed files are in Downloads or the selected device folder and copy anything important to a second location. App-private partial transfers and settings are removed when you uninstall the debug app.
2. Keep the original torrent links or metadata you may need again. The production app will need a new grant for a custom folder.
3. Uninstall the debug app and install the first production-signed APK. Use the same production signing key for subsequent releases so updates retain app settings and paused transfer data.

### GitHub Actions release authorization

In the public GitHub repository, create a protected environment named `android-release`. Restrict it to `main` and add required reviewers. Add these environment secrets:

- `ANDROID_KEYSTORE_BASE64` contains the binary production keystore encoded as Base64.
- `ANDROID_KEYSTORE_PASSWORD` is the keystore password.
- `ANDROID_KEY_ALIAS` is the release key alias.
- `ANDROID_KEY_PASSWORD` is the release key password.

Set the non-secret environment variable `ANDROID_CERT_SHA256` to the expected production certificate SHA-256 fingerprint, in hexadecimal without separators. Keep a private backup of the production key. The local signing file and generated binaries are ignored by Git.

For an intentional release, increase `versionCode` and set the matching `versionName` in `android/app/build.gradle`. Run **Actions → Android release** from the reviewed `main` commit. Use a matching tag such as `android-v1.1.0`. With **Authorize publishing** off, the workflow runs verification only. With it checked, the protected job builds and verifies the signed APK, checks the signing certificate, and publishes the APK, SHA-256 file, release metadata, and generated notes as the latest release. Keep the Android release marked latest for the in-app update check.
