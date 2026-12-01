#!/bin/sh
# Run only after the coordinated single-VM device window has been explicitly released.
set -eu
pimg_root=$(CDPATH= cd "$(dirname "$0")/../../.." && pwd)
cd "$pimg_root"
SDK=${PIMG_ANDROID_SDK:-"$HOME/Library/Android/sdk"}
user_apk="$pimg_root/apps/android/artifacts/releases/0.10.0-video-edit/Pimg-Android-test.apk"
test "$(shasum -a 256 "$user_apk" | awk '{print $1}')" = 2d0fab26f6833218437f1a4ecc792dbe6cfc4564ce8eeea89c883e8c75d8783e
test "$(df -Pk . | awk 'NR==2 {print $4}')" -gt 4194304
for port in 5038 5566 5567; do
 if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then echo "Port $port busy; refusing to touch it"; exit 1; fi
done
id=$(date -u +%Y%m%dT%H%M%SZ)
run="$pimg_root/apps/android/.build/image-export-$id"
evidence="$pimg_root/docs/evidence/android-image-export/run-$id"
mkdir -p "$pimg_root/apps/android/.build" "$evidence"
mkdir "$run"
mkdir -p "$run/avd/Pimg_ImageExport.avd" "$run/android-user" "$run/emulator" "$run/fixtures"
export ANDROID_AVD_HOME="$run/avd" ANDROID_USER_HOME="$run/android-user" ANDROID_EMULATOR_HOME="$run/emulator" ANDROID_ADB_SERVER_PORT=5038
adb_test(){ "$SDK/platform-tools/adb" -P 5038 -s emulator-5566 "$@"; }
emulator_pid=
cleanup(){
 if [ -n "$emulator_pid" ]; then
  adb_test logcat -d -t 500 -s AndroidRuntime > "$evidence/runtime-logcat.txt" 2>/dev/null || true
  if [ ! -d "$evidence/app-files" ]; then adb_test pull /sdcard/Android/data/dev.pimg.android/files "$evidence/app-files" >> "$evidence/install.txt" 2>&1 || true; fi
  kill -TERM "$emulator_pid" 2>/dev/null || true
  wait "$emulator_pid" 2>/dev/null || true
 fi
 "$SDK/platform-tools/adb" -P 5038 kill-server >/dev/null 2>&1 || true
 rm -rf "$run"
}
trap cleanup EXIT INT TERM
sh apps/android/scripts/build-export-tests.sh > "$evidence/build-tests.log" 2>&1
shasum -a 256 "$user_apk" apps/android/.build/instrumentation/tests.apk > "$evidence/installed-apks.sha256"
cp apps/android/.build/instrumentation/tests.apk "$evidence/Pimg-image-export-tests.apk"
mkdir "$evidence/test-inputs"
cp -R apps/android/instrumentation "$evidence/test-inputs/"
cp apps/android/build-tests.sh apps/android/scripts/build-export-tests.sh apps/android/scripts/check-export-inputs.py apps/android/scripts/image-export-only.sh apps/android/scripts/image-export-fixture.sh "$evidence/test-inputs/"
(cd "$evidence" && find test-inputs -type f -exec shasum -a 256 {} \; | sort > TEST-INPUTS.sha256)
cat > "$run/avd/Pimg_ImageExport.ini" <<CONFIG
avd.ini.encoding=UTF-8
path=$run/avd/Pimg_ImageExport.avd
target=android-34
CONFIG
cat > "$run/avd/Pimg_ImageExport.avd/config.ini" <<CONFIG
AvdId=Pimg_ImageExport
PlayStore.enabled=false
abi.type=arm64-v8a
disk.dataPartition.size=2G
hw.cpu.arch=arm64
hw.cpu.ncore=2
hw.ramSize=2048
hw.lcd.density=320
hw.lcd.height=1600
hw.lcd.width=720
hw.keyboard=yes
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader
hw.audioInput=no
hw.audioOutput=no
hw.camera.back=none
hw.camera.front=none
hw.sdCard=no
image.sysdir.1=$pimg_root/apps/android/.sdk-api34/arm64-v8a/
showDeviceFrame=no
tag.id=google_apis
target=android-34
vm.heapSize=256
CONFIG
"$SDK/platform-tools/adb" -P 5038 start-server > "$evidence/adb.log" 2>&1
"$SDK/emulator/emulator" -avd Pimg_ImageExport -port 5566 -no-snapshot -no-window -no-audio -no-boot-anim -gpu swiftshader -memory 2048 -cores 2 > "$evidence/emulator.log" 2>&1 &
emulator_pid=$!
booted=false
for attempt in $(seq 1 90); do
 if [ "$(adb_test shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; then booted=true; break; fi
 kill -0 "$emulator_pid" 2>/dev/null || { echo 'Emulator exited'; exit 1; }
 sleep 2
done
$booted || { echo 'Boot timed out'; exit 1; }
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do adb_test shell settings put global "$scale" 0; done
adb_test install "$user_apk" > "$evidence/install.txt"
adb_test install apps/android/.build/instrumentation/tests.apk >> "$evidence/install.txt"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
sh apps/android/scripts/image-export-fixture.sh "$run/fixtures/export-original.jpg"
shasum -a 256 "$run/fixtures/export-original.jpg" > "$evidence/original.sha256"
adb_test push "$run/fixtures" /data/local/tmp/pimg-image-export >> "$evidence/install.txt"
adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-image-export dev.pimg.android.tests/dev.pimg.android.ImageExportAcceptance > "$evidence/image-export.txt"
adb_test pull /sdcard/Android/data/dev.pimg.android/files "$evidence/app-files" >> "$evidence/install.txt" 2>&1 || true
rg -q '^PASS [0-9]+ image SAF export assertions$' "$evidence/image-export.txt"
if rg -q '^FAIL' "$evidence/image-export.txt"; then exit 1; fi
adb_test shell test ! -e /sdcard/Download/pimg-canceled-export.jpg
adb_test pull /sdcard/Download/pimg-image-original-export.jpg "$evidence/exported-original.jpg" >> "$evidence/install.txt"
cmp "$run/fixtures/export-original.jpg" "$evidence/exported-original.jpg"
shasum -a 256 "$evidence/exported-original.jpg" > "$evidence/exported.sha256"
cp "$run/fixtures/export-original.fixture.json" "$evidence/fixture.json"
echo "PASS fixed 0.10 image SAF export; evidence: $evidence"
