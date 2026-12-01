#!/bin/sh
set -eu
destination=$1
ffmpeg -nostdin -v error -f lavfi -i testsrc2=s=160x120:r=1 -frames:v 1 -q:v 2 "$destination"
python3 - "$destination" <<'PY'
from pathlib import Path
import hashlib, json, struct, sys

path = Path(sys.argv[1])
jpeg = path.read_bytes()
assert jpeg[:2] == b'\xff\xd8'
make = b'Pimg synthetic metadata\0'
# Baseline little-endian EXIF: Make and orientation=1. No private/GPS data.
tiff = b'II' + struct.pack('<HIH', 42, 8, 2)
tiff += struct.pack('<HHII', 0x10f, 2, len(make), 38)
tiff += struct.pack('<HHIHH', 0x112, 3, 1, 1, 0)
tiff += struct.pack('<I', 0) + make
exif = b'Exif\0\0' + tiff
result = jpeg[:2] + b'\xff\xe1' + struct.pack('>H', len(exif) + 2) + exif + jpeg[2:]
path.write_bytes(result)
path.with_suffix('.fixture.json').write_text(json.dumps({
    'synthetic': True, 'width': 160, 'height': 120,
    'exif_make': make[:-1].decode(), 'orientation': 1, 'gps': False,
    'sha256': hashlib.sha256(result).hexdigest(), 'bytes': len(result)
}, indent=2) + '\n')
PY
