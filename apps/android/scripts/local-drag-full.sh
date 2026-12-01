#!/bin/sh
# Run from the repository root through direnv. A fresh, disposable emulator only.
set -eu
pimg_root=$(CDPATH= cd "$(dirname "$0")/../../.." && pwd)
cd "$pimg_root"
backend=${1:?Usage: local-drag-full.sh /absolute/path/to/pimg-server /absolute/focused-candidate.apk}
candidate=${2:?Fixed focused candidate APK required}
test -f "$candidate"
test -x "$backend"
SDK=${PIMG_ANDROID_SDK:-"$HOME/Library/Android/sdk"}
test -x "$SDK/emulator/emulator"
test "$(df -Pk . | awk 'NR==2 {print $4}')" -gt 4194304 || { echo 'Need 4 GiB free'; exit 1; }
for port in 5038 5566 5567 19517 19518 19543; do
 if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then echo "Port $port is already used; refusing to touch it" >&2; exit 1; fi
done
run_id=$(date -u +%Y%m%dT%H%M%SZ)
run="$pimg_root/apps/android/.build/acceptance-$run_id"
evidence="$pimg_root/docs/evidence/android-local-drag/full-$run_id"
mkdir -p "$pimg_root/apps/android/.build"
mkdir "$run"
mkdir -p "$run/avd/Pimg_Acceptance.avd" "$run/android-user" "$run/emulator" "$evidence"
export ANDROID_AVD_HOME="$run/avd" ANDROID_USER_HOME="$run/android-user" ANDROID_EMULATOR_HOME="$run/emulator" ANDROID_ADB_SERVER_PORT=5038
adb_test(){
 if [ "${1-}:${2-}:${3-}" = shell:am:instrument ]; then
  python3 apps/android/scripts/android-instrument-bounded.py "$SDK/platform-tools/adb" "$@"
 else "$SDK/platform-tools/adb" -P 5038 -s emulator-5566 "$@"; fi
}
backend_pid= proxy_pid= delay_pid= emulator_pid= resource_pid=
cleanup(){
 if [ -n "$emulator_pid" ]; then
  python3 - "$SDK/platform-tools/adb" "$evidence" <<'PY_DIAGNOSTICS'
import pathlib,subprocess,sys
adb,evidence=sys.argv[1:]
for args,name in [(['shell','cat','/proc/meminfo'],'final-meminfo.txt'),(['shell','dumpsys','activity','processes'],'final-processes.txt'),(['logcat','-d','-t','800','-s','AndroidRuntime','ActivityTaskManager','WindowManager'],'runtime-logcat.txt'),(['exec-out','screencap','-p'],'final-screen.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/failure-before-finish.png'],'failure-before-finish.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/removal-failure.png'],'removal-failure.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/rename-failure.png'],'rename-failure.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/crop-failure.png'],'crop-failure.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/trash-failure.png'],'trash-failure.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/audio-failure.png'],'audio-failure.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/aac-failure.png'],'aac-failure.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/video-failure.png'],'video-failure.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/audio-fd.json'],'audio-fd.json'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/auto-failure.png'],'auto-failure.png'),(['exec-out','cat','/sdcard/Android/data/dev.pimg.android/files/auto-system-commands.txt'],'auto-system-commands.txt')]:
 try:
  result=subprocess.run([adb,'-P','5038','-s','emulator-5566']+args,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,timeout=5)
  if not pathlib.Path(evidence,name).exists() and result.returncode==0 and (not name.endswith(".png") or result.stdout.startswith(b"\x89PNG\r\n\x1a\n")):pathlib.Path(evidence,name).write_bytes(result.stdout)
 except subprocess.TimeoutExpired:pass
PY_DIAGNOSTICS
 fi
 for pid in "$resource_pid" "$backend_pid" "$proxy_pid" "$delay_pid" "$emulator_pid"; do
  if [ -n "$pid" ]; then kill -TERM "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
 done
 "$SDK/platform-tools/adb" -P 5038 kill-server >/dev/null 2>&1 || true
 # This directory was created with mkdir above; it contains only this run's synthetic data.
 rm -rf "$run"
}
trap cleanup EXIT INT TERM
sh apps/android/build.sh > "$evidence/build.log" 2>&1
sh apps/android/build-tests.sh > "$evidence/build-tests.log" 2>&1
python3 - "$candidate" apps/android/artifacts/Pimg-Android-test.apk "$evidence" <<'PY_CANDIDATE'
from pathlib import Path
import hashlib,json,sys,zipfile
candidate,built,evidence=map(Path,sys.argv[1:])
with zipfile.ZipFile(candidate) as fixed,zipfile.ZipFile(built) as current:
 names=[n for n in fixed.namelist() if not n.startswith('META-INF/')]
 assert set(names)=={n for n in current.namelist() if not n.startswith('META-INF/')}
 assert all(fixed.read(n)==current.read(n) for n in names), 'Production payload changed since focused acceptance'
 Path(evidence,'candidate-identity.json').write_text(json.dumps({'focused_apk':str(candidate),'sha256':hashlib.sha256(candidate.read_bytes()).hexdigest(),'production_payloads_equal':names,'install_exact_focused_apk':True},indent=2)+'\n')
PY_CANDIDATE
cp "$candidate" "$evidence/Pimg-local-drag.apk"
cp apps/android/.build/instrumentation/tests.apk "$evidence/Pimg-local-drag-tests.apk"
mkdir "$evidence/inputs"
cp -R apps/android/src apps/android/res apps/android/instrumentation apps/android/scripts apps/android/test "$evidence/inputs/"
cp apps/android/AndroidManifest.xml apps/android/build.sh apps/android/build-tests.sh "$evidence/inputs/"
(cd "$evidence" && find inputs -type f -exec shasum -a 256 {} \; | sort > INPUTS.sha256)
shasum -a 256 "$candidate" apps/android/.build/instrumentation/tests.apk > "$evidence/installed-apks.sha256"

cat > "$run/avd/Pimg_Acceptance.ini" <<CONFIG
avd.ini.encoding=UTF-8
path=$run/avd/Pimg_Acceptance.avd
target=android-34
CONFIG
cat > "$run/avd/Pimg_Acceptance.avd/config.ini" <<CONFIG
AvdId=Pimg_Acceptance
PlayStore.enabled=false
abi.type=arm64-v8a
avd.ini.encoding=UTF-8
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
cat > "$run/openssl.cnf" <<'CONFIG'
[req]
distinguished_name=dn
x509_extensions=ext
prompt=no
[dn]
CN=Pimg isolated Android acceptance
[ext]
basicConstraints=critical,CA:true
keyUsage=critical,digitalSignature,keyEncipherment,keyCertSign
subjectAltName=IP:10.0.2.2,IP:127.0.0.1
CONFIG
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -config "$run/openssl.cnf" -keyout "$run/test.key" -out "$run/test.crt" > "$evidence/certificate-generation.log" 2>&1
printf '%s\n' aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa > "$run/access-key"
chmod 600 "$run/test.key" "$run/access-key"
cat > "$run/Caddyfile" <<CONFIG
{
 admin off
 auto_https off
}
https://10.0.2.2:19543, https://127.0.0.1:19543 {
 bind 127.0.0.1
 tls $run/test.crt $run/test.key
 reverse_proxy 127.0.0.1:19518
}
CONFIG
PIMG_BIND=127.0.0.1 PIMG_PORT=19517 PIMG_LIBRARY="$run/library" PIMG_CACHE_MIB=16 PIMG_PUBLIC_ORIGINS=https://10.0.2.2:19543,https://127.0.0.1:19543 PIMG_ACCESS_KEY_FILE="$run/access-key" "$backend" > "$evidence/backend.log" 2>&1 &
backend_pid=$!
python3 apps/android/scripts/test-delay-proxy.py > "$evidence/delay-proxy.log" 2>&1 &
delay_pid=$!
XDG_DATA_HOME="$run/caddy-data" XDG_CONFIG_HOME="$run/caddy-config" caddy run --config "$run/Caddyfile" --adapter caddyfile > "$evidence/proxy.log" 2>&1 &
proxy_pid=$!
"$SDK/platform-tools/adb" -P 5038 start-server > "$evidence/adb.log" 2>&1
"$SDK/emulator/emulator" -avd Pimg_Acceptance -port 5566 -no-snapshot -no-window -no-audio -no-boot-anim -gpu swiftshader -memory 2048 -cores 2 > "$evidence/emulator.log" 2>&1 &
emulator_pid=$!
booted=false
for attempt in $(seq 1 90); do
 if [ "$(adb_test shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; then booted=true; break; fi
 kill -0 "$emulator_pid" 2>/dev/null || { echo 'Emulator exited'; exit 1; }
 sleep 2
done
$booted || { echo 'Emulator boot timed out'; exit 1; }
python3 apps/android/scripts/android-test-ready.py "$SDK/platform-tools/adb" "$evidence"
# Deterministic screenshots: these settings affect only this fresh disposable AVD.
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
 adb_test shell settings put global "$scale" 0
done
adb_test shell getprop > "$evidence/platform-properties.txt"
adb_test install -r "$candidate" > "$evidence/install.txt"
adb_test install -r apps/android/.build/instrumentation/tests.apk >> "$evidence/install.txt"
adb_test push "$run/test.crt" /data/local/tmp/pimg-test-ca.crt >> "$evidence/install.txt"
if [ "${PIMG_ANDROID_FOCUSED_VIDEO:-0}" = 1 ] || [ "${PIMG_ANDROID_VIDEO_ONLY:-0}" = 1 ]; then
 . apps/android/scripts/video-acceptance.inc.sh
 cp apps/android/artifacts/SHA256SUMS apps/android/artifacts/tool-versions.txt apps/android/artifacts/signature.txt "$evidence/"
 echo "PASS video-only wrapper. Evidence: $evidence"
 exit 0
fi
mkdir "$run/fixtures"
ffmpeg -nostdin -v error -f lavfi -i testsrc2=s=6000x4000:r=1 -frames:v 1 -update 1 "$run/fixtures/large.png"
ffmpeg -nostdin -v error -f lavfi -i sine=frequency=440:sample_rate=48000 -t 6 "$run/fixtures/tone.wav"
ffmpeg -nostdin -v error -f lavfi -i testsrc2=s=320x180:r=12 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 6 -c:v libx264 -profile:v baseline -level 3.0 -pix_fmt yuv420p -c:a aac -movflags +faststart "$run/fixtures/clip.mp4"
ffmpeg -nostdin -v error -f lavfi -i testsrc=s=40x30:r=2 -t 2 "$run/fixtures/animation.gif"
printf 'invalid image fixture' > "$run/fixtures/invalid.png"
ffmpeg -nostdin -v error -f lavfi -i testsrc2=s=4096x3072:r=1 -frames:v 1 -update 1 "$run/fixtures/common-photo.png"
adb_test push "$run/fixtures" /data/local/tmp/pimg-preview-fixtures >> "$evidence/install.txt"
adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-preview-fixtures dev.pimg.android.tests/dev.pimg.android.PreviewAcceptance > "$evidence/native-preview.txt"
adb_test exec-out cat /sdcard/Android/data/dev.pimg.android/files/released-surface-observation.json > "$evidence/released-surface-observation.json" 2>/dev/null || true
rg -q '^PASS [0-9]+ native preview assertions$' "$evidence/native-preview.txt"
if rg -q '^FAIL' "$evidence/native-preview.txt"; then exit 1; fi
adb_test pull /sdcard/Android/data/dev.pimg.android/files/image-preview.png "$evidence/image-preview.png" >> "$evidence/install.txt"
adb_test pull /sdcard/Android/data/dev.pimg.android/files/video-playing.png "$evidence/video-playing.png" >> "$evidence/install.txt"
adb_test pull /sdcard/Android/data/dev.pimg.android/files/video-background-paused.png "$evidence/video-background-paused.png" >> "$evidence/install.txt"
adb_test pull /sdcard/Android/data/dev.pimg.android/files/video-rotated-paused.png "$evidence/video-rotated-paused.png" >> "$evidence/install.txt"
adb_test shell mkdir -p /sdcard/DCIM/PimgPreviewAcceptance
adb_test push "$run/fixtures/large.png" /sdcard/DCIM/PimgPreviewAcceptance/preview-foreign.png >> "$evidence/install.txt"
adb_test shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/DCIM/PimgPreviewAcceptance/preview-foreign.png > "$evidence/media-scan.txt"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell am instrument -w -e permission prepare dev.pimg.android.tests/dev.pimg.android.PreviewAcceptance > "$evidence/permission-prepare.txt"
rg -q '^PASS permission prepare$' "$evidence/permission-prepare.txt"
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell am instrument -w -e permission denied dev.pimg.android.tests/dev.pimg.android.PreviewAcceptance > "$evidence/permission-denied.txt"
rg -q '^PASS permission denied$' "$evidence/permission-denied.txt"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
# Separate foreign album fixture: rename must not pre-populate the removal suite's source groups.
adb_test shell mkdir -p /sdcard/DCIM/PimgRenameAcceptance
adb_test push "$run/fixtures/large.png" /sdcard/DCIM/PimgRenameAcceptance/rename-foreign.png >> "$evidence/install.txt"
adb_test shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/DCIM/PimgRenameAcceptance/rename-foreign.png > "$evidence/rename-media-scan.txt"
adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-preview-fixtures dev.pimg.android.tests/dev.pimg.android.GroupRenameAcceptance > "$evidence/group-rename.txt"
rg -q '^PASS [0-9]+ local group rename assertions$' "$evidence/group-rename.txt"
if rg -q '^FAIL' "$evidence/group-rename.txt"; then exit 1; fi
for name in rename-select rename-confirm rename-complete; do
 adb_test pull "/sdcard/Android/data/dev.pimg.android/files/$name.png" "$evidence/$name.png" >> "$evidence/install.txt"
done
adb_test shell am instrument -w -e permission prepare dev.pimg.android.tests/dev.pimg.android.GroupRenameAcceptance > "$evidence/rename-permission-prepare.txt"
rg -q '^PASS rename permission prepare$' "$evidence/rename-permission-prepare.txt"
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell am instrument -w -e permission denied dev.pimg.android.tests/dev.pimg.android.GroupRenameAcceptance > "$evidence/rename-permission-denied.txt"
rg -q '^PASS rename permission denied$' "$evidence/rename-permission-denied.txt"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell am instrument -w dev.pimg.android.tests/dev.pimg.android.GroupRemovalAcceptance > "$evidence/group-removal.txt"
rg -q '^PASS [0-9]+ local group removal assertions$' "$evidence/group-removal.txt"
if rg -q '^FAIL' "$evidence/group-removal.txt"; then exit 1; fi
for name in group-memberships group-removal-confirmation group-after-removal group-source-protected; do
 adb_test pull "/sdcard/Android/data/dev.pimg.android/files/$name.png" "$evidence/$name.png" >> "$evidence/install.txt"
done
adb_test shell am instrument -w -e permission prepare dev.pimg.android.tests/dev.pimg.android.GroupRemovalAcceptance > "$evidence/removal-permission-prepare.txt"
rg -q '^PASS removal permission prepare$' "$evidence/removal-permission-prepare.txt"
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell am instrument -w -e permission denied dev.pimg.android.tests/dev.pimg.android.GroupRemovalAcceptance > "$evidence/removal-permission-denied.txt"
rg -q '^PASS removal permission denied$' "$evidence/removal-permission-denied.txt"
adb_test shell am instrument -w -e origin https://10.0.2.2:19543 -e ca /data/local/tmp/pimg-test-ca.crt -e key aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa dev.pimg.android.tests/dev.pimg.android.Acceptance > "$evidence/instrumentation.txt"
rg -q '^PASS 41 Android integration assertions$' "$evidence/instrumentation.txt"
if rg -q '^FAIL' "$evidence/instrumentation.txt"; then exit 1; fi
mkdir "$run/auto-fixtures"
for color in red blue green; do
 ffmpeg -nostdin -v error -f lavfi -i "color=c=$color:s=64x48" -frames:v 1 -update 1 "$run/auto-fixtures/auto-$color.png"
done
ffmpeg -nostdin -v error -f lavfi -i sine=frequency=517:sample_rate=48000 -t 180 "$run/auto-fixtures/auto-long.wav"
adb_test push "$run/auto-fixtures" /data/local/tmp/pimg-auto-fixtures >> "$evidence/install.txt"
adb_test shell mkdir -p /sdcard/DCIM/PimgAutoAcceptance /sdcard/Music/PimgAutoAudio
adb_test push "$run/auto-fixtures/auto-red.png" /sdcard/DCIM/PimgAutoAcceptance/auto-red.png >> "$evidence/install.txt"
adb_test push "$run/auto-fixtures/auto-long.wav" /sdcard/Music/PimgAutoAudio/auto-long.wav >> "$evidence/install.txt"
adb_test push "$run/auto-fixtures/auto-long.wav" /sdcard/DCIM/PimgAutoAcceptance/auto-hidden.wav >> "$evidence/install.txt"
for file in DCIM/PimgAutoAcceptance/auto-red.png Music/PimgAutoAudio/auto-long.wav DCIM/PimgAutoAcceptance/auto-hidden.wav; do
 adb_test shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/$file" >> "$evidence/auto-scan.txt"
done
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e origin https://10.0.2.2:19543 -e ca /data/local/tmp/pimg-test-ca.crt -e key aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa dev.pimg.android.tests/dev.pimg.android.AutoUploadAcceptance > "$evidence/auto-upload.txt"
rg -q '^PASS [0-9]+ automatic upload assertions$' "$evidence/auto-upload.txt"
if rg -q '^FAIL' "$evidence/auto-upload.txt"; then exit 1; fi
for name in auto-disabled auto-scope auto-confirm auto-enabled auto-disabled-after; do
 adb_test pull "/sdcard/Android/data/dev.pimg.android/files/$name.png" "$evidence/$name.png" >> "$evidence/install.txt"
done
adb_test shell am instrument -w -e permission prepare -e origin https://10.0.2.2:19543 -e ca /data/local/tmp/pimg-test-ca.crt -e key aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa dev.pimg.android.tests/dev.pimg.android.AutoUploadAcceptance > "$evidence/auto-permission-prepare.txt"
rg -q '^PASS auto permission prepare$' "$evidence/auto-permission-prepare.txt"
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell am instrument -w -e permission denied -e origin https://10.0.2.2:19543 -e ca /data/local/tmp/pimg-test-ca.crt -e key aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa dev.pimg.android.tests/dev.pimg.android.AutoUploadAcceptance > "$evidence/auto-permission-denied.txt"
rg -q '^PASS auto permission denied$' "$evidence/auto-permission-denied.txt"
# Switch only this run's disposable backend to a second fresh schema9 library.
kill -TERM "$backend_pid"
wait "$backend_pid" || true
backend_pid=
PIMG_BIND=127.0.0.1 PIMG_PORT=19517 PIMG_LIBRARY="$run/library-empty" PIMG_CACHE_MIB=16 PIMG_PUBLIC_ORIGINS=https://10.0.2.2:19543,https://127.0.0.1:19543 PIMG_ACCESS_KEY_FILE="$run/access-key" "$backend" > "$evidence/backend-empty.log" 2>&1 &
backend_pid=$!
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell am instrument -w -e empty_library true -e origin https://10.0.2.2:19543 -e ca /data/local/tmp/pimg-test-ca.crt -e key aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa dev.pimg.android.tests/dev.pimg.android.AutoUploadAcceptance > "$evidence/auto-empty-library.txt"
rg -q '^PASS empty library restoration$' "$evidence/auto-empty-library.txt"
# Earlier independent suites intentionally retain failed transfer receipts. All assertions/logs
# have completed; reset only this disposable AVD's test application before the crop suite.
adb_test pull /sdcard/Android/data/dev.pimg.android/files/auto-system-commands.txt "$evidence/auto-system-commands.txt" >> "$evidence/install.txt"
adb_test shell pm clear dev.pimg.android > "$evidence/crop-isolation.txt"
ffmpeg -nostdin -v error -f lavfi -i testsrc2=s=64x48:r=1 -frames:v 1 -update 1 "$run/fixtures/crop-foreign.png"
adb_test shell mkdir -p /sdcard/DCIM/PimgCropAcceptance
adb_test push "$run/fixtures/crop-foreign.png" /sdcard/DCIM/PimgCropAcceptance/crop-foreign.png >> "$evidence/install.txt"
adb_test shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/DCIM/PimgCropAcceptance/crop-foreign.png > "$evidence/crop-scan.txt"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_VISUAL_USER_SELECTED
adb_test shell pm grant dev.pimg.android android.permission.ACCESS_MEDIA_LOCATION
# ADB's FUSE insertion leaves the shell-owned synthetic row pending; its owner publishes it.
crop_row=$(adb_test shell content query --uri content://media/external_primary/images/media --projection _id:_display_name | sed -n 's/.*_id=\([0-9]*\), _display_name=crop-foreign.png.*/\1/p' | tr -d '\r')
case "$crop_row" in ''|*[!0-9]*) echo 'Synthetic crop source row is not unique'; exit 1;; esac
adb_test shell content update --uri "content://media/external_primary/images/media/$crop_row" --bind is_pending:i:0 >> "$evidence/crop-scan.txt" 2>&1
adb_test shell content query --uri "content://media/external_primary/images/media/$crop_row" --projection is_pending:_size > "$evidence/crop-published.txt"
rg -q 'is_pending=0' "$evidence/crop-published.txt"

adb_test shell content query --uri content://media/external_primary/images/media --projection _id:_display_name:is_pending:is_trashed:mime_type:_size > "$evidence/crop-provider-before.txt"
adb_test shell dumpsys package dev.pimg.android > "$evidence/crop-permissions-before.txt"
adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-preview-fixtures dev.pimg.android.tests/dev.pimg.android.CropAcceptance > "$evidence/image-crop.txt"
rg -q '^PASS [0-9]+ crop assertions$' "$evidence/image-crop.txt"
if rg -q '^FAIL' "$evidence/image-crop.txt"; then exit 1; fi
for name in crop-editor crop-save-confirm crop-save-complete crop-system-write-request crop-foreign-complete; do
 adb_test pull "/sdcard/Android/data/dev.pimg.android/files/$name.png" "$evidence/$name.png" >> "$evidence/install.txt"
done
adb_test shell am instrument -w -e permission prepare dev.pimg.android.tests/dev.pimg.android.CropAcceptance > "$evidence/crop-permission-prepare.txt"
rg -q '^PASS crop permission prepare$' "$evidence/crop-permission-prepare.txt"
adb_test shell sha256sum /sdcard/DCIM/PimgCropAcceptance/crop-foreign.png > "$evidence/crop-foreign-before-revoke.sha256"
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_VISUAL_USER_SELECTED
adb_test shell am instrument -w -e permission denied dev.pimg.android.tests/dev.pimg.android.CropAcceptance > "$evidence/crop-permission-denied.txt"
rg -q '^PASS crop permission denied$' "$evidence/crop-permission-denied.txt"
adb_test shell sha256sum /sdcard/DCIM/PimgCropAcceptance/crop-foreign.png > "$evidence/crop-foreign-after-revoke.sha256"
cmp "$evidence/crop-foreign-before-revoke.sha256" "$evidence/crop-foreign-after-revoke.sha256"

# Earlier assertions and screenshots are complete; reset only this disposable test app.
adb_test shell pm clear dev.pimg.android > "$evidence/trash-isolation.txt"

adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_IMAGES
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_VIDEO
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell pm grant dev.pimg.android android.permission.ACCESS_MEDIA_LOCATION
adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-preview-fixtures dev.pimg.android.tests/dev.pimg.android.TrashAcceptance > "$evidence/trash.txt"
rg -q '^PASS [0-9]+ trash assertions$' "$evidence/trash.txt"
if rg -q '^FAIL' "$evidence/trash.txt"; then exit 1; fi
for name in trash-list trash-export-picker trash-export-complete trash-commit-recovery trash-history; do
 adb_test pull "/sdcard/Android/data/dev.pimg.android/files/$name.png" "$evidence/$name.png" >> "$evidence/install.txt"
done
adb_test shell am instrument -w -e gps_fixture true dev.pimg.android.tests/dev.pimg.android.TrashAcceptance > "$evidence/gps-fixture.txt"
rg -q '^PASS GPS fixture$' "$evidence/gps-fixture.txt"
adb_test pull /sdcard/Android/data/dev.pimg.android/files/trash-gps.jpg "$run/trash-gps.jpg" >> "$evidence/install.txt"
adb_test shell mkdir -p /sdcard/DCIM/PimgTrashAcceptance
adb_test push "$run/trash-gps.jpg" /sdcard/DCIM/PimgTrashAcceptance/trash-gps.jpg >> "$evidence/install.txt"
gps_row=$(adb_test shell content query --uri content://media/external_primary/images/media --projection _id:_display_name | sed -n 's/.*_id=\([0-9]*\), _display_name=trash-gps.jpg.*/\1/p' | tr -d '\r')
case "$gps_row" in ''|*[!0-9]*) echo 'GPS synthetic row missing'; exit 1;; esac
adb_test shell content update --uri "content://media/external_primary/images/media/$gps_row" --bind is_pending:i:0 > "$evidence/gps-publish.txt" 2>&1
adb_test shell mkdir -p /sdcard/Music/PimgTrashAcceptance /sdcard/Movies/PimgTrashAcceptance
adb_test push "$run/fixtures/tone.wav" /sdcard/Music/PimgTrashAcceptance/trash-foreign.wav >> "$evidence/install.txt"
adb_test push "$run/fixtures/clip.mp4" /sdcard/Movies/PimgTrashAcceptance/trash-foreign.mp4 >> "$evidence/install.txt"
for kind in audio video; do
 case "$kind" in audio) name=trash-foreign.wav;; video) name=trash-foreign.mp4;; esac
 row=$(adb_test shell content query --uri "content://media/external_primary/$kind/media" --projection _id:_display_name | sed -n "s/.*_id=\\([0-9]*\\), _display_name=$name.*/\\1/p" | tr -d '\r')
 case "$row" in ''|*[!0-9]*) echo 'foreign AV synthetic row missing'; exit 1;; esac
 adb_test shell content update --uri "content://media/external_primary/$kind/media/$row" --bind is_pending:i:0 >> "$evidence/foreign-av-publish.txt" 2>&1
done
adb_test shell pm revoke dev.pimg.android android.permission.ACCESS_MEDIA_LOCATION
adb_test shell am instrument -w -e gps prepare dev.pimg.android.tests/dev.pimg.android.TrashAcceptance > "$evidence/gps-prepare.txt"
rg -q '^PASS GPS prepare$' "$evidence/gps-prepare.txt"
adb_test shell content delete --uri "content://media/external_primary/images/media/$gps_row" > "$evidence/gps-simulated-expiry.txt" 2>&1
adb_test shell am instrument -w -e gps restore -e origin https://10.0.2.2:19543 -e ca /data/local/tmp/pimg-test-ca.crt -e key aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa dev.pimg.android.tests/dev.pimg.android.TrashAcceptance > "$evidence/gps-restore.txt"
rg -q '^PASS GPS restore$' "$evidence/gps-restore.txt"
adb_test shell am instrument -w -e permission prepare dev.pimg.android.tests/dev.pimg.android.TrashAcceptance > "$evidence/trash-permission-prepare.txt"
rg -q '^PASS trash permission prepare$' "$evidence/trash-permission-prepare.txt"
adb_test shell sha256sum /sdcard/Music/PimgTrashAcceptance/trash-foreign.wav > "$evidence/trash-audio-before-revoke.sha256"
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e permission denied dev.pimg.android.tests/dev.pimg.android.TrashAcceptance > "$evidence/trash-permission-denied.txt"
rg -q '^PASS trash permission denied$' "$evidence/trash-permission-denied.txt"
adb_test shell sha256sum /sdcard/Music/PimgTrashAcceptance/trash-foreign.wav > "$evidence/trash-audio-after-revoke.sha256"
cmp "$evidence/trash-audio-before-revoke.sha256" "$evidence/trash-audio-after-revoke.sha256"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e permission recovered dev.pimg.android.tests/dev.pimg.android.TrashAcceptance > "$evidence/trash-permission-recovered.txt"
rg -q '^PASS trash permission recovered$' "$evidence/trash-permission-recovered.txt"


# All preceding evidence is saved. Isolate only the disposable AVD app for audio editing.
adb_test shell pm clear dev.pimg.android > "$evidence/audio-isolation.txt"
mkdir "$run/audio-fixtures"
ffmpeg -nostdin -v error -f lavfi -i 'aevalsrc=0.3*sin(2*PI*440*t)|0.25*sin(2*PI*880*t):s=48000:d=3' -c:a pcm_s16le "$run/audio-fixtures/stereo48.wav"
ffmpeg -nostdin -v error -f lavfi -i 'sine=frequency=660:sample_rate=44100:duration=3' -c:a flac "$run/audio-fixtures/mono44.flac"
ffmpeg -nostdin -v error -f lavfi -i 'aevalsrc=0.3*sin(2*PI*1100*t)|0.25*sin(2*PI*1320*t):s=44100:d=3' -c:a libmp3lame -b:a 192k "$run/audio-fixtures/stereo44.mp3"
ffmpeg -nostdin -v error -f lavfi -i 'sine=frequency=1540:sample_rate=48000:duration=3' -c:a aac -b:a 128k "$run/audio-fixtures/mono48.m4a"
ffmpeg -nostdin -v error -f lavfi -i 'sine=frequency=440:sample_rate=48000:duration=1' -c:a pcm_f32le "$run/audio-fixtures/float.wav"
adb_test push "$run/audio-fixtures" /data/local/tmp/pimg-audio-fixtures >> "$evidence/install.txt"
adb_test shell mkdir -p /sdcard/Music/PimgAudioAcceptance
adb_test push "$run/audio-fixtures/stereo48.wav" /sdcard/Music/PimgAudioAcceptance/audio-foreign.wav >> "$evidence/install.txt"
audio_row=$(adb_test shell content query --uri content://media/external_primary/audio/media --projection _id:_display_name | sed -n 's/.*_id=\([0-9]*\), _display_name=audio-foreign.wav.*/\1/p' | tr -d '\r')
case "$audio_row" in ''|*[!0-9]*) echo 'Synthetic audio source row missing'; exit 1;; esac
adb_test shell content update --uri "content://media/external_primary/audio/media/$audio_row" --bind is_pending:i:0 > "$evidence/audio-publish.txt" 2>&1
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-audio-fixtures dev.pimg.android.tests/dev.pimg.android.AudioAcceptance > "$evidence/audio-edit.txt"
rg -q '^PASS [0-9]+ audio edit assertions$' "$evidence/audio-edit.txt"
if rg -q '^FAIL' "$evidence/audio-edit.txt"; then exit 1; fi
for name in audio-editor audio-save-confirm audio-save-complete audio-backup-picker audio-backup-exported audio-system-write-request audio-foreign-complete; do
 adb_test pull "/sdcard/Android/data/dev.pimg.android/files/$name.png" "$evidence/$name.png" >> "$evidence/install.txt"
done
adb_test shell am instrument -w -e permission prepare dev.pimg.android.tests/dev.pimg.android.AudioAcceptance > "$evidence/audio-permission-prepare.txt"
rg -q '^PASS audio permission prepare$' "$evidence/audio-permission-prepare.txt"
adb_test shell sha256sum /sdcard/Music/PimgAudioAcceptance/audio-foreign.wav > "$evidence/audio-before-revoke.sha256"
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e permission denied dev.pimg.android.tests/dev.pimg.android.AudioAcceptance > "$evidence/audio-permission-denied.txt"
rg -q '^PASS audio permission denied$' "$evidence/audio-permission-denied.txt"
adb_test shell sha256sum /sdcard/Music/PimgAudioAcceptance/audio-foreign.wav > "$evidence/audio-after-revoke.sha256"
cmp "$evidence/audio-before-revoke.sha256" "$evidence/audio-after-revoke.sha256"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e permission recovered dev.pimg.android.tests/dev.pimg.android.AudioAcceptance > "$evidence/audio-permission-recovered.txt"
rg -q '^PASS audio permission recovered$' "$evidence/audio-permission-recovered.txt"

adb_test pull /sdcard/Android/data/dev.pimg.android/files/audio-fd.json "$evidence/audio-fd.json" >> "$evidence/install.txt"
adb_test shell pm clear dev.pimg.android > "$evidence/aac-isolation.txt"
. apps/android/scripts/compressed-acceptance.inc.sh
adb_test shell pm clear dev.pimg.android > "$evidence/video-isolation.txt"
. apps/android/scripts/video-acceptance.inc.sh
adb_test shell dumpsys jobscheduler > "$evidence/jobscheduler.txt"
cp apps/android/artifacts/SHA256SUMS apps/android/artifacts/tool-versions.txt apps/android/artifacts/signature.txt "$evidence/"
echo "PASS exact focused 0.11 candidate full regression. Evidence: $evidence"
