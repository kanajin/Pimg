if [ ! -d "$run/audio-fixtures" ]; then
mkdir "$run/audio-fixtures"
ffmpeg -nostdin -v error -f lavfi -i 'aevalsrc=0.3*sin(2*PI*440*t)|0.25*sin(2*PI*880*t):s=48000:d=3' -c:a pcm_s16le "$run/audio-fixtures/stereo48.wav"
ffmpeg -nostdin -v error -f lavfi -i 'sine=frequency=660:sample_rate=44100:duration=3' -c:a flac "$run/audio-fixtures/mono44.flac"
ffmpeg -nostdin -v error -f lavfi -i 'aevalsrc=0.3*sin(2*PI*1100*t)|0.25*sin(2*PI*1320*t):s=44100:d=3' -c:a libmp3lame -b:a 192k "$run/audio-fixtures/stereo44.mp3"
ffmpeg -nostdin -v error -f lavfi -i 'sine=frequency=1540:sample_rate=48000:duration=3' -c:a aac -b:a 128k "$run/audio-fixtures/mono48.m4a"
ffmpeg -nostdin -v error -f lavfi -i 'sine=frequency=440:sample_rate=48000:duration=1' -c:a pcm_f32le "$run/audio-fixtures/float.wav"
fi
adb_test push "$run/audio-fixtures" /data/local/tmp/pimg-audio-fixtures >> "$evidence/install.txt"
adb_test shell mkdir -p /sdcard/Music/PimgAudioAcceptance
adb_test push "$run/audio-fixtures/mono48.m4a" /sdcard/Music/PimgAudioAcceptance/aac-foreign.m4a >> "$evidence/install.txt"
audio_row=$(adb_test shell content query --uri content://media/external_primary/audio/media --projection _id:_display_name | sed -n 's/.*_id=\([0-9]*\), _display_name=aac-foreign.m4a.*/\1/p' | tr -d '\r')
case "$audio_row" in ''|*[!0-9]*) echo 'Synthetic audio source row missing'; exit 1;; esac
adb_test shell content update --uri "content://media/external_primary/audio/media/$audio_row" --bind is_pending:i:0 > "$evidence/audio-publish.txt" 2>&1
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e fixtures /data/local/tmp/pimg-audio-fixtures dev.pimg.android.tests/dev.pimg.android.AudioEncodingAcceptance > "$evidence/compressed-audio.txt"
rg -q '^PASS [0-9]+ compressed audio assertions$' "$evidence/compressed-audio.txt"
if rg -q '^FAIL' "$evidence/compressed-audio.txt"; then exit 1; fi
for name in aac-editor aac-limits aac-confirm aac-complete aac-system-consent aac-foreign-complete; do
 adb_test pull "/sdcard/Android/data/dev.pimg.android/files/$name.png" "$evidence/$name.png" >> "$evidence/install.txt"
done
for name in aac-input.wav aac-probe.m4a aac-probe.json aac-android-decoded.wav aac-source-android.wav aac-resources.json; do
 adb_test pull "/sdcard/Android/data/dev.pimg.android/files/$name" "$evidence/$name" >> "$evidence/install.txt"
done
ffmpeg -nostdin -v error -i "$evidence/aac-probe.m4a" -c:a pcm_s16le "$evidence/aac-independent-decoded.wav"
cp "$run/audio-fixtures/mono48.m4a" "$evidence/aac-source.m4a"
ffmpeg -nostdin -v error -i "$evidence/aac-source.m4a" -ac 2 -ar 48000 -c:a pcm_s16le "$evidence/aac-source-independent.wav"
python apps/android/scripts/check-aac-content.py "$evidence" > "$evidence/aac-content-check.txt"
adb_test shell am instrument -w -e permission prepare dev.pimg.android.tests/dev.pimg.android.AudioEncodingAcceptance > "$evidence/aac-permission-prepare.txt"
rg -q '^PASS AAC permission prepare$' "$evidence/aac-permission-prepare.txt"
adb_test shell sha256sum /sdcard/Music/PimgAudioAcceptance/aac-foreign.m4a > "$evidence/aac-before-revoke.sha256"
adb_test shell pm revoke dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e permission denied dev.pimg.android.tests/dev.pimg.android.AudioEncodingAcceptance > "$evidence/aac-permission-denied.txt"
rg -q '^PASS AAC permission denied$' "$evidence/aac-permission-denied.txt"
adb_test shell sha256sum /sdcard/Music/PimgAudioAcceptance/aac-foreign.m4a > "$evidence/aac-after-revoke.sha256"
cmp "$evidence/aac-before-revoke.sha256" "$evidence/aac-after-revoke.sha256"
adb_test shell pm grant dev.pimg.android android.permission.READ_MEDIA_AUDIO
adb_test shell am instrument -w -e permission recovered dev.pimg.android.tests/dev.pimg.android.AudioEncodingAcceptance > "$evidence/aac-permission-recovered.txt"
rg -q '^PASS AAC permission recovered$' "$evidence/aac-permission-recovered.txt"
