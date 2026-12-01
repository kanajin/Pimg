#!/bin/sh
# Run only after the coordinated single-VM device window has been explicitly released.
set -eu
pimg_root=$(CDPATH= cd "$(dirname "$0")/../../.." && pwd)
cd "$pimg_root"
SDK=${PIMG_ANDROID_SDK:-"$HOME/Library/Android/sdk"}
user_apk="$pimg_root/apps/android/artifacts/Pimg-Android-test.apk"
rg -q 'android:versionName="0.11.0-local-drag"' apps/android/AndroidManifest.xml
test "$(df -Pk . | awk 'NR==2 {print $4}')" -gt 4194304
for port in 5038 5566 5567; do
 if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then echo "Port $port busy; refusing to touch it"; exit 1; fi
done
id=$(date -u +%Y%m%dT%H%M%SZ)
run="$pimg_root/apps/android/.build/local-drag-$id"
evidence="$pimg_root/docs/evidence/android-local-drag/run-$id"
mkdir -p "$pimg_root/apps/android/.build" "$evidence"
mkdir "$run"
mkdir -p "$run/avd/Pimg_Drag.avd" "$run/android-user" "$run/emulator" "$run/fixtures"
export ANDROID_AVD_HOME="$run/avd" ANDROID_USER_HOME="$run/android-user" ANDROID_EMULATOR_HOME="$run/emulator" ANDROID_ADB_SERVER_PORT=5038
adb_test(){ "$SDK/platform-tools/adb" -P 5038 -s emulator-5566 "$@"; }
emulator_pid=
cleanup(){
 if [ -n "$emulator_pid" ]; then
  adb_test logcat -d -t 500 -s AndroidRuntime > "$evidence/runtime-logcat.txt" 2>/dev/null || true
  adb_test shell cat /proc/meminfo > "$evidence/final-meminfo.txt" 2>/dev/null || true
  adb_test shell dumpsys activity processes > "$evidence/final-processes.txt" 2>/dev/null || true
  adb_test exec-out screencap -p > "$evidence/final-screen.png" 2>/dev/null || true
  if [ ! -d "$evidence/app-files" ]; then adb_test pull /sdcard/Android/data/dev.pimg.android/files "$evidence/app-files" >> "$evidence/install.txt" 2>&1 || true; fi
  kill -TERM "$emulator_pid" 2>/dev/null || true
  wait "$emulator_pid" 2>/dev/null || true
 fi
 "$SDK/platform-tools/adb" -P 5038 kill-server >/dev/null 2>&1 || true
 rm -rf "$run"
}
trap cleanup EXIT INT TERM
sh apps/android/build.sh > "$evidence/build.log" 2>&1
sh apps/android/build-tests.sh > "$evidence/build-tests.log" 2>&1
shasum -a 256 "$user_apk" apps/android/.build/instrumentation/tests.apk > "$evidence/installed-apks.sha256"
cp apps/android/.build/instrumentation/tests.apk "$evidence/Pimg-local-drag-tests.apk"
cp "$user_apk" "$evidence/Pimg-local-drag.apk"
mkdir "$evidence/test-inputs"
cp -R apps/android/instrumentation apps/android/src apps/android/res apps/android/test "$evidence/test-inputs/"
cp apps/android/AndroidManifest.xml apps/android/build.sh "$evidence/test-inputs/"
cp apps/android/build-tests.sh apps/android/scripts/check-api.py apps/android/scripts/local-drag-only.sh apps/android/scripts/image-export-fixture.sh apps/android/scripts/android-test-ready.py "$evidence/test-inputs/"
(cd "$evidence" && find test-inputs -type f -exec shasum -a 256 {} \; | sort > TEST-INPUTS.sha256)
cat > "$run/avd/Pimg_Drag.ini" <<CONFIG
avd.ini.encoding=UTF-8
path=$run/avd/Pimg_Drag.avd
target=android-34
CONFIG
cat > "$run/avd/Pimg_Drag.avd/config.ini" <<CONFIG
AvdId=Pimg_Drag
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
"$SDK/emulator/emulator" -avd Pimg_Drag -port 5566 -no-snapshot -no-window -no-audio -no-boot-anim -gpu swiftshader -memory 2048 -cores 2 > "$evidence/emulator.log" 2>&1 &
emulator_pid=$!
booted=false
for attempt in $(seq 1 90); do
 if [ "$(adb_test shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; then booted=true; break; fi
 kill -0 "$emulator_pid" 2>/dev/null || { echo 'Emulator exited'; exit 1; }
 sleep 2
done
$booted || { echo 'Boot timed out'; exit 1; }
python3 apps/android/scripts/android-test-ready.py "$SDK/platform-tools/adb" "$evidence"
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do adb_test shell settings put global "$scale" 0; done
adb_test install "$user_apk" > "$evidence/install.txt"
adb_test install apps/android/.build/instrumentation/tests.apk >> "$evidence/install.txt"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
sh apps/android/scripts/image-export-fixture.sh "$run/fixtures/export-original.jpg"
adb_test shell pm grant dev.pimg.android android.permission.POST_NOTIFICATIONS
shasum -a 256 "$run/fixtures/export-original.jpg" > "$evidence/original.sha256"
adb_test push "$run/fixtures" /data/local/tmp/pimg-local-drag >> "$evidence/install.txt"
python3 - "$SDK/platform-tools/adb" "$evidence/local-drag.txt" <<'PY_INSTRUMENT'
import subprocess, sys
with open(sys.argv[2], 'w') as output:
    try:
        result = subprocess.run([sys.argv[1], '-P', '5038', '-s', 'emulator-5566', 'shell', 'am', 'instrument', '-w', '-e', 'fixtures', '/data/local/tmp/pimg-local-drag', 'dev.pimg.android.tests/dev.pimg.android.DragAcceptance'], stdout=output, stderr=subprocess.STDOUT, timeout=180)
        sys.exit(result.returncode)
    except subprocess.TimeoutExpired:
        output.write('\nFAIL instrumentation command exceeded 180 seconds\n')
        sys.exit(124)
PY_INSTRUMENT
adb_test pull /sdcard/Android/data/dev.pimg.android/files "$evidence/app-files" >> "$evidence/install.txt" 2>&1 || true
rg -q '^PASS [0-9]+ local drag assertions$' "$evidence/local-drag.txt"
if rg -q '^FAIL' "$evidence/local-drag.txt"; then exit 1; fi
echo "PASS 0.11 local drag; evidence: $evidence"
