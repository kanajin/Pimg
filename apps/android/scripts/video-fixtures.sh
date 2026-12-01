#!/bin/sh
set -eu
out=${1:?fixture directory required}
mkdir -p "$out"
# Tiny deterministic quadrants, an independent timed marker, and nonrepeating stereo chirps.
ffmpeg -nostdin -v error -f lavfi -i "color=red:s=320x240:r=24:d=6,drawbox=x=160:y=0:w=160:h=120:color=green:t=fill,drawbox=x=0:y=120:w=160:h=120:color=blue:t=fill,drawbox=x=160:y=120:w=160:h=120:color=white:t=fill,drawbox=x=0:y=0:w=80:h=60:color=yellow:t=fill:enable='between(t,2,4)'" -f lavfi -i 'aevalsrc=0.3*sin(2*PI*(300+37*t)*t)|0.25*sin(2*PI*(850+53*t)*t):s=48000:d=6' -c:v libx264 -profile:v baseline -pix_fmt yuv420p -g 24 -c:a aac -b:a 192k -movflags +faststart "$out/quad24.mp4"
ffmpeg -nostdin -v error -f lavfi -i color=cyan:s=240x320:r=30:d=3 -f lavfi -i sine=frequency=1540:sample_rate=44100:duration=3 -c:v libx264 -profile:v baseline -pix_fmt yuv420p -g 30 -c:a aac -b:a 128k "$out/second30.mp4"
ffmpeg -nostdin -v error -i "$out/quad24.mp4" -c copy -metadata location="+12.3456+123.4567/" -metadata location-eng="+12.3456+123.4567/" "$out/gps-video.mp4"
ffmpeg -nostdin -v error -display_rotation:v:0 -90 -i "$out/quad24.mp4" -c copy "$out/rotated90.mp4"
ffmpeg -nostdin -v error -i "$out/quad24.mp4" -vf setsar=2/1 -an -c:v libx264 -profile:v baseline -pix_fmt yuv420p "$out/sar2.mp4"
ffmpeg -nostdin -v error -i "$out/quad24.mp4" -vf "select='not(between(t,1,1.5))'" -fps_mode vfr -an -c:v libx264 -profile:v baseline -pix_fmt yuv420p "$out/vfr-gap.mp4"
ffmpeg -nostdin -v error -i "$out/quad24.mp4" -vf "select='not(between(t,1,2.5))'" -fps_mode vfr -an -c:v libx264 -profile:v baseline -pix_fmt yuv420p "$out/long-gap.mp4"
ffmpeg -nostdin -v error -itsoffset 0.2 -i "$out/quad24.mp4" -map 0:v -an -c copy -copyts "$out/video-offset.mp4"
ffmpeg -nostdin -v error -i "$out/quad24.mp4" -an -c:v copy "$out/video-only.mp4"
ffmpeg -nostdin -v error -i "$out/quad24.mp4" -vn -c:a pcm_s16le "$out/source-audio.wav"
ffmpeg -nostdin -v error -i "$out/video-only.mp4" -itsoffset 0.2 -i "$out/source-audio.wav" -map 0:v -map 1:a -c:v copy -c:a aac -b:a 192k -copyts "$out/audio-offset.mp4"
ffmpeg -nostdin -v error -i "$out/video-only.mp4" -i "$out/source-audio.wav" -filter:a atrim=0:4 -map 0:v -map 1:a -c:v copy -c:a aac -b:a 192k "$out/audio-short.mp4"
ffmpeg -nostdin -v error -i "$out/quad24.mp4" -vf setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc -an -c:v libx264 -profile:v high -pix_fmt yuv420p -color_primaries bt2020 -color_trc smpte2084 -colorspace bt2020nc "$out/hdr-marked.mp4"
ffmpeg -nostdin -v error -i "$out/quad24.mp4" -an -c:v libx264 -profile:v high -pix_fmt yuv420p -color_primaries bt2020 -color_trc smpte2084 -colorspace bt2020nc "$out/matrix-only.mp4"
ffmpeg -nostdin -v error -f lavfi -i testsrc2=s=640x480:r=30:d=6 -f lavfi -i 'sine=frequency=440:sample_rate=48000:duration=6' -c:v libx264 -crf 10 -profile:v baseline -pix_fmt yuv420p -c:a aac -b:a 192k "$out/compress-noise.mp4"
for name in quad24 second30 rotated90 sar2 vfr-gap long-gap video-offset audio-offset audio-short hdr-marked matrix-only compress-noise gps-video; do
 ffprobe -v error -show_format -show_streams -of json "$out/$name.mp4" > "$out/$name-probe.json"
done
python3 - "$out" <<'PY_VALIDATE'
import json,pathlib,sys
p=pathlib.Path(sys.argv[1])
rotation=json.loads((p/'rotated90-probe.json').read_text())['streams'][0]
assert any(abs(s.get('rotation',0)+90)<0.01 for s in rotation.get('side_data_list',[])),rotation
assert json.loads((p/'sar2-probe.json').read_text())['streams'][0]['sample_aspect_ratio']=='2:1'
hdr=json.loads((p/'hdr-marked-probe.json').read_text())['streams'][0]
assert (hdr.get('color_primaries'),hdr.get('color_transfer'),hdr.get('color_space'))==('bt2020','smpte2084','bt2020nc'),hdr
assert float(json.loads((p/'audio-offset-probe.json').read_text())['streams'][1]['start_time'])>0.1
assert float(json.loads((p/'video-offset-probe.json').read_text())['streams'][0]['start_time'])>0.1
print('PASS actual fixture rotation matrix, SAR, and nonzero track starts')
PY_VALIDATE
ffmpeg -nostdin -v error -i "$out/audio-offset.mp4" -map 0:a -ac 2 -ar 48000 -c:a pcm_s16le "$out/offset-decoded.wav"
(cd "$out" && shasum -a 256 *.mp4 *.wav > SHA256SUMS)
