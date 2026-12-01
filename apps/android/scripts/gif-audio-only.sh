#!/bin/sh
# Run only after the coordinated single-VM device window has been explicitly released.
set -eu
pimg_root=$(CDPATH= cd "$(dirname "$0")/../../.." && pwd)
cd "$pimg_root"
SDK=${PIMG_ANDROID_SDK:-"$HOME/Library/Android/sdk"}
user_apk="$pimg_root/apps/android/artifacts/Pimg-Android-test.apk"
rg -q 'android:versionName="0.12.0-gif-audio"' apps/android/AndroidManifest.xml
test "$(df -Pk . | awk 'NR==2 {print $4}')" -gt 4194304
for port in 5038 5566 5567; do
 if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then echo "Port $port busy; refusing to touch it"; exit 1; fi
done
id=$(date -u +%Y%m%dT%H%M%SZ)
run="$pimg_root/apps/android/.build/gif-audio-$id"
evidence="$pimg_root/docs/evidence/android-gif-audio/run-$id"
mkdir -p "$pimg_root/apps/android/.build" "$evidence"
mkdir "$run"
mkdir -p "$run/avd/Pimg_GifAudio.avd" "$run/android-user" "$run/emulator" "$run/fixtures"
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
cat > "$run/avd/Pimg_GifAudio.ini" <<CONFIG
avd.ini.encoding=UTF-8
path=$run/avd/Pimg_GifAudio.avd
target=android-34
CONFIG
cat > "$run/avd/Pimg_GifAudio.avd/config.ini" <<CONFIG
AvdId=Pimg_GifAudio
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
"$SDK/emulator/emulator" -avd Pimg_GifAudio -port 5566 -no-snapshot -no-window -no-audio -no-boot-anim -gpu swiftshader -memory 2048 -cores 2 > "$evidence/emulator.log" 2>&1 &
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
ffmpeg -nostdin -v error -f lavfi -i 'aevalsrc=0.4*sin(2*PI*if(lt(t\,1)\,440\,880)*t):s=48000:d=2' -ac 2 -c:a pcm_s16le "$run/fixtures/source.wav"
ffmpeg -nostdin -v error -i "$run/fixtures/source.wav" -c:a libmp3lame -b:a 192k "$run/fixtures/source.mp3"
ffmpeg -nostdin -v error -i "$run/fixtures/source.wav" -c:a flac "$run/fixtures/source.flac"
cp "$run/fixtures/source.wav" "$run/fixtures/fake.mp3"
ffmpeg -nostdin -v error -f lavfi -i 'color=red:s=128x128:d=0.3:r=10' -f lavfi -i 'color=blue:s=128x128:d=0.3:r=10' -filter_complex '[0:v][1:v]concat=n=2:v=1:a=0' -loop 0 "$run/fixtures/animation.gif"
ffmpeg -nostdin -v error -f lavfi -i 'color=green:s=128x128' -frames:v 1 "$run/fixtures/still.png"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell pm grant dev.pimg.android android.permission.POST_NOTIFICATIONS
shasum -a 256 "$run/fixtures/"* > "$evidence/original.sha256"
adb_test push "$run/fixtures" /data/local/tmp/pimg-gif-audio >> "$evidence/install.txt"
python3 - "$SDK/platform-tools/adb" "$evidence/gif-audio.txt" <<'PY_INSTRUMENT'
import subprocess, sys
with open(sys.argv[2], 'w') as output:
    try:
        result = subprocess.run([sys.argv[1], '-P', '5038', '-s', 'emulator-5566', 'shell', 'am', 'instrument', '-w', '-e', 'fixtures', '/data/local/tmp/pimg-gif-audio', 'dev.pimg.android.tests/dev.pimg.android.GifAudioAcceptance'], stdout=output, stderr=subprocess.STDOUT, timeout=240)
        sys.exit(result.returncode)
    except subprocess.TimeoutExpired:
        output.write('\nFAIL instrumentation command exceeded 240 seconds\n')
        sys.exit(124)
PY_INSTRUMENT
adb_test pull /sdcard/Android/data/dev.pimg.android/files "$evidence/app-files" >> "$evidence/install.txt" 2>&1 || true
rg -q '^PASS [0-9]+ GIF/MP3/FLAC assertions$' "$evidence/gif-audio.txt"
if rg -q '^FAIL' "$evidence/gif-audio.txt"; then exit 1; fi
python3 apps/android/scripts/check-gif-audio-output.py "$evidence/app-files/audio-output"
echo "PASS 0.12 GIF/MP3/FLAC; evidence: $evidence"
