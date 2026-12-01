#!/usr/bin/env python3
"""Bounded cold-boot observations, not a guarantee that later process forks succeed."""
import json
from pathlib import Path
import subprocess
import sys
import time

adb, evidence = sys.argv[1:]
samples = []
stable = 0
deadline = time.monotonic() + 60


def shell(*args):
    return subprocess.check_output(
        [adb, "-P", "5038", "-s", "emulator-5566", "shell", *args],
        text=True, timeout=5, stderr=subprocess.STDOUT,
    ).strip()


while time.monotonic() < deadline:
    sample = {}
    try:
        sample["boot_completed"] = shell("getprop", "sys.boot_completed")
        sample["activity_current_user"] = shell("cmd", "activity", "get-current-user")
        mem = shell("cat", "/proc/meminfo")
        sample["mem_available_kib"] = int(next(line for line in mem.splitlines() if line.startswith("MemAvailable:")).split()[1])
        good = sample["boot_completed"] == "1" and sample["activity_current_user"] == "0" and sample["mem_available_kib"] >= 524288
        stable = stable + 1 if good else 0
    except (OSError, ValueError, StopIteration, subprocess.SubprocessError) as error:
        sample["error"] = str(error)
        stable = 0
    samples.append(sample)
    if stable >= 3:
        break
    time.sleep(2)
result = {"status": "PASS" if stable >= 3 else "FAIL", "samples": samples,
          "scope": "Three consecutive boot/activity-service responses and >=512MiB available guest memory; no guarantee against later Zygote fork failure"}
Path(evidence, "startup-readiness.json").write_text(json.dumps(result, indent=2) + "\n")
if stable < 3:
    raise SystemExit("FAIL bounded Android startup readiness observations")
