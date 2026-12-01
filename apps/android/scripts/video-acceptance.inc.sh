# Sourced only inside the disposable API34 wrapper.
sh apps/android/scripts/video-fixtures.sh "$run/video-fixtures" > "$evidence/video-fixtures.log" 2>&1
cp "$run/video-fixtures/SHA256SUMS" "$evidence/video-fixtures.sha256"
adb_test push "$run/video-fixtures" /data/local/tmp/pimg-video-fixtures >> "$evidence/install.txt"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_VIDEO
adb_test shell pm grant dev.pimg.android android.permission.ACCESS_MEDIA_LOCATION
if [ "${PIMG_ANDROID_FOCUSED_VIDEO:-0}" != 1 ]; then
 adb_test shell mkdir -p /sdcard/DCIM/PimgVideoAcceptance
 adb_test push "$run/video-fixtures/gps-video.mp4" /sdcard/DCIM/PimgVideoAcceptance/video-foreign.mp4 >> "$evidence/install.txt"
 video_row=$(adb_test shell content query --uri content://media/external_primary/video/media --projection _id:_display_name | sed -n 's/.*_id=\([0-9]*\), _display_name=video-foreign.mp4.*/\1/p' | tr -d '\r')
 case "$video_row" in ''|*[!0-9]*) echo 'Synthetic video source row missing'; exit 1;; esac
 adb_test shell content update --uri "content://media/external_primary/video/media/$video_row" --bind is_pending:i:0 > "$evidence/video-publish.txt" 2>&1
fi
focus=false
if [ "${PIMG_ANDROID_FOCUSED_VIDEO:-0}" = 1 ]; then focus=true; fi
python3 apps/android/scripts/sample-video-resources.py "$SDK/platform-tools/adb" "$evidence/video-system-baseline.jsonl" "$run/video-resource-stop" once > "$evidence/video-resource-baseline.log" 2>&1
python3 apps/android/scripts/sample-video-resources.py "$SDK/platform-tools/adb" "$evidence/video-system-resources.jsonl" "$run/video-resource-stop" > "$evidence/video-resource-sampler.log" 2>&1 &
resource_pid=$!
adb_test shell am instrument -w -e phase "${PIMG_ANDROID_VIDEO_PHASE:-all}" -e focused "$focus" -e fixtures /data/local/tmp/pimg-video-fixtures dev.pimg.android.tests/dev.pimg.android.VideoAcceptance > "$evidence/video-edit.txt"
touch "$run/video-resource-stop"
wait "$resource_pid" || true
resource_pid=
# Preserve all actual outputs, including failures; never treat an absent PNG as a screenshot.
adb_test pull /sdcard/Android/data/dev.pimg.android/files "$evidence/video-output" >> "$evidence/install.txt" 2>&1 || true
rg -q '^PASS [0-9]+ (focused video|video editing|video transaction) assertions$' "$evidence/video-edit.txt"
if rg -q '^FAIL' "$evidence/video-edit.txt"; then exit 1; fi
if [ "${PIMG_ANDROID_VIDEO_PHASE:-all}" != transactions ]; then
 python3 apps/android/scripts/check-video-content.py "$evidence/video-output" "$run/video-fixtures" > "$evidence/video-independent-content.txt"
fi
if [ "$focus" != true ]; then
 adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-video-fixtures -e permission prepare dev.pimg.android.tests/dev.pimg.android.VideoAcceptance > "$evidence/video-permission-prepare.txt"
 rg -q '^PASS video permission prepare$' "$evidence/video-permission-prepare.txt"
 adb_test shell sha256sum /sdcard/DCIM/PimgVideoAcceptance/video-foreign.mp4 > "$evidence/video-before-revoke.sha256"
 adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_VIDEO
 adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-video-fixtures -e permission denied dev.pimg.android.tests/dev.pimg.android.VideoAcceptance > "$evidence/video-permission-denied.txt"
 rg -q '^PASS video permission denied$' "$evidence/video-permission-denied.txt"
 adb_test shell sha256sum /sdcard/DCIM/PimgVideoAcceptance/video-foreign.mp4 > "$evidence/video-after-revoke.sha256"
 cmp "$evidence/video-before-revoke.sha256" "$evidence/video-after-revoke.sha256"
 adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_VIDEO
 adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-video-fixtures -e permission recovered dev.pimg.android.tests/dev.pimg.android.VideoAcceptance > "$evidence/video-permission-recovered.txt"
 rg -q '^PASS video permission recovered$' "$evidence/video-permission-recovered.txt"
fi

# Resource diagnostics have a separate log and fresh instrumentation process. Functional
# checks/permissions above must finish even when the historical FD inequality fails.
if [ "$focus" != true ] && [ "${PIMG_ANDROID_VIDEO_PHASE:-all}" = all ]; then
 adb_test shell am instrument -w -e phase resources -e fixtures /data/local/tmp/pimg-video-fixtures dev.pimg.android.tests/dev.pimg.android.VideoAcceptance > "$evidence/video-resources.txt"
 adb_test pull /sdcard/Android/data/dev.pimg.android/files "$evidence/video-resource-output" >> "$evidence/install.txt" 2>&1 || true
 rg -q '^PASS [0-9]+ video resource assertions$' "$evidence/video-resources.txt"
 if rg -q '^FAIL' "$evidence/video-resources.txt"; then exit 1; fi
fi
