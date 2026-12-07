#!/usr/bin/env bash
set -euo pipefail
work="$(mktemp -d)"
trap 'adb emu kill >/dev/null 2>&1 || true; if [[ -n "${seeder:-}" ]]; then kill "$seeder" 2>/dev/null || true; fi; rm -rf "$work"' EXIT
sudo chmod a+rw /dev/kvm
echo no | avdmanager create avd --force --name ftorrent_ci --package 'system-images;android-35;google_apis;x86_64'
emulator -avd ftorrent_ci -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader -memory 2048 >"$work/emulator.log" 2>&1 &
export ANDROID_SERIAL=emulator-5554
for attempt in $(seq 1 100); do
  if [[ "$(adb shell getprop sys.boot_completed 2>/dev/null || true)" == 1 ]]; then break; fi
  sleep 2
done
[[ "$(adb shell getprop sys.boot_completed)" == 1 ]]
adb shell input keyevent 82
adb install android/app/build/outputs/apk/debug/app-debug.apk
adb install android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm grant com.ftorrent.android android.permission.POST_NOTIFICATIONS
python android/ci/seed.py "$work" --size 8388608 --upload-rate 786432 &
seeder=$!
for attempt in $(seq 1 30); do
  if [[ -s "$work/fixture.json" ]]; then break; fi
  sleep 1
done
source_url="$(jq -r .source "$work/fixture.json")"
port="$(jq -r .port "$work/fixture.json")"
peer="$(jq -r .peer "$work/fixture.json")"
adb reverse "tcp:$port" "tcp:$port"
adb reverse "tcp:$peer" "tcp:$peer"
name64="$(printf 'selected.bin' | base64)"
sha256="$(sha256sum "$work/seed/ftorrent-smoke/selected.bin" | cut -d' ' -f1)"
run_transfer() {
  adb shell "am instrument -w -r -e mode '$1' -e type '$2' -e source '$3' -e name64 '$name64' -e sha256 '$sha256' com.ftorrent.android.test/com.ftorrent.android.TorrentSmoke" | tee "$work/results"
  grep -q 'INSTRUMENTATION_CODE: -1' "$work/results"
}
magnet="$(jq -r .magnet "$work/fixture.json")"
torrent_base64="$(base64 -w 0 "$(jq -r .torrent "$work/fixture.json")")"
run_transfer transfer magnet "$magnet"
run_transfer transfer file "$torrent_base64"
run_transfer transfer url "$source_url"
run_transfer notification url "$source_url"
run_transfer background url "$source_url"
run_transfer checkpoint url "$source_url"
adb shell am force-stop com.ftorrent.android
run_transfer recover url "$source_url"

bash android/gradlew -p android :app:assembleDebug -PftorrentTestUpgrade
apk=android/app/build/outputs/apk/debug/app-debug.apk
keytool -genkeypair -keystore "$work/wrong.jks" -alias fixture -keyalg RSA -keysize 2048 \
  -validity 2 -dname 'CN=Ftorrent Test Fixture' -storepass fixture123 -keypass fixture123
"$ANDROID_HOME/build-tools/36.0.0/apksigner" sign --ks "$work/wrong.jks" --ks-pass pass:fixture123 \
  --ks-key-alias fixture --out "$work/wrong.apk" "$apk"
adb push "$apk" /data/local/tmp/ftorrent-test-upgrade.apk
adb push "$work/wrong.apk" /data/local/tmp/ftorrent-test-wrong.apk
adb shell 'run-as com.ftorrent.android cp /data/local/tmp/ftorrent-test-upgrade.apk files/candidate.apk'
adb shell 'run-as com.ftorrent.android cp /data/local/tmp/ftorrent-test-wrong.apk files/wrong.apk'
for scenario in old draft prerelease checksum signer valid; do
  candidate=candidate.apk
  if [[ "$scenario" == signer ]]; then candidate=wrong.apk; fi
  adb shell "am instrument -w -r -e mode update -e case '$scenario' -e candidate '$candidate' com.ftorrent.android.test/com.ftorrent.android.TorrentSmoke" | tee "$work/results"
  grep -q 'INSTRUMENTATION_CODE: -1' "$work/results"
done
