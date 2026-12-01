#!/usr/bin/env python3
"""Execute only this dedicated emulator's instrumentation with a recorded upper bound."""
import subprocess
import sys

try:
    result = subprocess.run([sys.argv[1], "-P", "5038", "-s", "emulator-5566", *sys.argv[2:]], timeout=600)
    raise SystemExit(result.returncode)
except subprocess.TimeoutExpired:
    print("FAIL dedicated instrumentation exceeded 600 seconds", flush=True)
    raise SystemExit(124)
