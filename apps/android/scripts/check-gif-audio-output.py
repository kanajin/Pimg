#!/usr/bin/env python3
"""Independent FFmpeg decoding of synthetic Android output, without third-party Python modules."""
import array
import json
import math
from pathlib import Path
import subprocess
import sys
import wave

work = Path(sys.argv[1])
with wave.open(str(work / 'reference.wav')) as source:
    expected = source.readframes(source.getnframes())
report = {}
for fmt in ('flac', 'mp3'):
    decoded = subprocess.check_output(['ffmpeg', '-nostdin', '-v', 'error', '-i', str(work / ('encoded.' + fmt)),
                                       '-f', 's16le', '-acodec', 'pcm_s16le', '-'])
    assert len(decoded) == len(expected), (fmt, len(decoded), len(expected))
    entry = {'decoded_frames': len(decoded) // 4, 'bytes': (work / ('encoded.' + fmt)).stat().st_size}
    if fmt == 'flac':
        assert decoded == expected, 'FLAC is not bit-exact to the rendered PCM'
        entry['pcm_bit_exact'] = True
    else:
        a, b = array.array('h', expected), array.array('h', decoded)
        signal = sum(x*x for x in a)
        noise = sum((x-y)**2 for x, y in zip(a, b))
        snr = 10 * math.log10(signal / max(1, noise))
        assert snr > 20, ('MP3 waveform differs or timeline is displaced', snr)
        entry['ffmpeg_snr_db'] = snr
    with wave.open(str(work / ('decoded-' + fmt + '.wav'))) as source:
        android = source.readframes(source.getnframes())
    assert len(android) == len(expected), ('Android', fmt, len(android))
    if fmt == 'flac':
        assert android == expected, 'Android FLAC decode differs from rendered PCM'
        entry['android_pcm_bit_exact'] = True
    else:
        a, b = array.array('h', expected), array.array('h', android)
        snr = 10 * math.log10(sum(x*x for x in a) / max(1, sum((x-y)**2 for x,y in zip(a,b))))
        assert snr > 20, ('Android MP3 timeline/waveform differs', snr)
        entry['android_snr_db'] = snr
    report[fmt] = entry
(work / 'independent-decode.json').write_text(json.dumps(report, indent=2) + '\n')
print(json.dumps(report))
