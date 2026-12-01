#!/usr/bin/env python3
"""Opt-in large synthetic video acceptance against a built, isolated bundle.

Run with direnv exec . python3 tests/video-large.py BUNDLE REPORT_DIRECTORY.
Use --profile long for a ten-minute H264/AAC input instead of the large AVI.
Only a newly created temporary library is modified; it is removed on exit.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import signal
import socket
import subprocess
import tempfile
import threading
import time
import uuid
from urllib.error import HTTPError
from urllib.request import Request, urlopen


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("bundle", type=Path)
parser.add_argument("evidence", type=Path)
parser.add_argument("--profile", choices=["large", "long"], default="large")
args = parser.parse_args()
bundle = args.bundle.resolve()
evidence = args.evidence.resolve()
evidence.mkdir(parents=True, exist_ok=False)
assert shutil.disk_usage(evidence).free >= 12 * 1024**3, "Need 12 GiB free"
root = Path(tempfile.mkdtemp(prefix="pimg-video-large-"))
library = root / "library"
source = root / ("moving-pattern.mp4" if args.profile == "long" else "moving-pattern.avi")
target = 100_000_000
report = {"status": "RUNNING", "platform": platform.platform(),
          "profile": args.profile,
          "bundle": str(bundle), "target_bytes": target, "jobs": [],
          "scope": ("Ten-minute 1920x1080 H264/AAC moving synthetic input; full-duration recompression to <=100 decimal MB"
                    if args.profile == "long" else "Synthetic MJPEG/PCM AVI over 500 decimal MB to H264/AAC MP4; full duration; 1920x1080; real file bytes, no padding"),
          "limits": "Mac packaged backend only; not NAS, Windows GUI, quality guarantee or real-world codec matrix. RSS samples every 0.5s are observations, not peak proof."}
server = None
stop = threading.Event()
monitor = None
phase = "fixture"
start = time.monotonic()


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def command(args, name, timeout=1800):
    with (evidence / (name + ".log")).open("w") as output:
        subprocess.run(args, stdout=output, stderr=subprocess.STDOUT,
                       check=True, timeout=timeout)


def probe(path):
    return json.loads(subprocess.check_output([
        "ffprobe", "-v", "error", "-show_format", "-show_streams", "-of", "json", str(path)
    ], timeout=30))


def request(path, method="GET", body=None):
    headers = {"x-pimg-request": "1"}
    if body is not None and not isinstance(body, bytes):
        headers["content-type"] = "application/json"
        body = json.dumps(body).encode()
    try:
        with urlopen(Request(base + path, data=body, method=method, headers=headers), timeout=120) as response:
            return json.load(response)
    except HTTPError as error:
        raise AssertionError((path, error.code, error.read().decode())) from error


def observe():
    with (evidence / "rss.csv").open("w") as output:
        output.write("elapsed_s,phase,server_rss_kib,descendant_rss_kib,largest_child_rss_kib\n")
        while not stop.wait(0.5):
            try:
                rows = [tuple(map(int, row.split())) for row in subprocess.check_output(
                    ["ps", "-axo", "pid=,ppid=,rss="], text=True).splitlines()]
                ids = {server.pid}
                for _ in range(8):
                    expanded = ids | {pid for pid, parent, _ in rows if parent in ids}
                    if expanded == ids:
                        break
                    ids = expanded
                own = next((rss for pid, _, rss in rows if pid == server.pid), 0)
                children = [rss for pid, _, rss in rows if pid in ids and pid != server.pid]
                output.write(f"{time.monotonic()-start:.2f},{phase},{own},{sum(children)},{max(children, default=0)}\n")
                output.flush()
            except Exception as error:
                report.setdefault("sampling_errors", []).append(str(error))


def copies(asset, expected):
    assert len(asset["locations"]) == 2
    paths = [library / location["path"] for location in asset["locations"]]
    assert len({p.stat().st_ino for p in paths}) == 2
    assert all(sha(p) == expected for p in paths)
    assert asset["sha256"] == expected
    return paths[0]


def edit(asset, mode, operation):
    before = time.monotonic()
    job = request("/api/edits", "POST", {"client_key": str(uuid.uuid4()),
        "asset_id": asset["id"], "version": asset["version"], "mode": mode,
        "operation": operation})
    while time.monotonic() - before < 1800:
        job = request("/api/edits/" + job["id"])
        if job["state"] in ["failed", "canceled"]:
            raise AssertionError(job)
        if job["state"] == "complete":
            result = json.loads(job["result"])
            report["jobs"].append({"mode": mode, "operation": operation["type"],
                "elapsed_seconds": round(time.monotonic()-before, 2), "job": job})
            return result
        time.sleep(1)
    raise AssertionError("Video edit exceeded acceptance's 30 minute limit")


try:
    if args.profile == "long":
        ffmpeg = ["ffmpeg", "-nostdin", "-v", "warning", "-f", "lavfi", "-i",
            "testsrc2=size=1920x1080:rate=24", "-f", "lavfi", "-i",
            "sine=frequency=440:sample_rate=48000", "-t", "600", "-c:v", "libx264",
            "-preset", "ultrafast", "-crf", "23", "-maxrate", "8M", "-bufsize", "16M",
            "-pix_fmt", "yuv420p", "-threads", "1", "-filter_threads", "1",
            "-c:a", "aac", "-b:a", "128k", "-ac", "2", str(source)]
    else:
        ffmpeg = ["ffmpeg", "-nostdin", "-v", "warning", "-f", "lavfi", "-i",
            "testsrc2=size=1920x1080:rate=30,noise=alls=12:allf=t+u:all_seed=1",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
            "-t", "180", "-fs", "540000000", "-c:v", "mjpeg", "-q:v", "2",
            "-pix_fmt", "yuvj420p", "-threads", "1", "-filter_threads", "1",
            "-c:a", "pcm_s16le", "-ac", "2", str(source)]
    report["fixture_command"] = ffmpeg[:-1] + ["<temporary>/" + source.name]
    print(json.dumps({"phase":phase,"profile":args.profile}), flush=True)
    command(ffmpeg, "fixture-generation")
    size = source.stat().st_size
    if args.profile == "long":
        assert 0 < size < 2 * 1024**3, size
    else:
        assert 500_000_000 < size < 600_000_000, size
    metadata = probe(source)
    if args.profile == "long":
        assert abs(float(metadata["format"]["duration"]) - 600) < 0.1, metadata
    report["input"] = {"bytes": size, "sha256": sha(source), "probe": metadata}
    # Complete AVI frames/audio, not a sparse or padded file, must all decode.
    command(["ffmpeg", "-v", "error", "-xerror", "-threads", "1", "-i", str(source),
             "-map", "0:v:0", "-map", "0:a:0", "-f", "null", "-"], "source-decode")
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    env = {k: v for k, v in os.environ.items() if not k.startswith("PIMG_")}
    env.update(PATH="/usr/bin:/bin", PIMG_LIBRARY=str(library),
               PIMG_BIND="127.0.0.1", PIMG_PORT=str(port))
    with (evidence / "server.log").open("w") as output:
        server = subprocess.Popen([str(bundle)], env=env, cwd=root, stdout=output,
                                  stderr=subprocess.STDOUT, start_new_session=True)
    monitor = threading.Thread(target=observe, daemon=True)
    monitor.start()
    for _ in range(100):
        assert server.poll() is None, "Own service exited during startup"
        try:
            request("/api/health")
            break
        except OSError:
            time.sleep(0.1)
    else:
        raise AssertionError("Own service did not start")
    phase = "upload"
    print(json.dumps({"phase":phase,"input_bytes":size}), flush=True)
    groups = [request("/api/groups", "POST", {"name": name})["id"]
              for name in ["large-original", "large-copy"]]
    hashes = []
    with source.open("rb") as stream:
        while block := stream.read(4 * 1024**2):
            hashes.append(hashlib.sha256(block).hexdigest())
    upload = request("/api/uploads", "POST", {"client_key": str(uuid.uuid4()),
        "name": source.name, "size": size, "group_id": groups[0], "hashes": hashes})
    with source.open("rb") as stream:
        offset = 0
        while block := stream.read(4 * 1024**2):
            reply = request(f'/api/uploads/{upload["id"]}?offset={offset}', "PUT", block)
            offset += len(block)
            assert reply["offset"] == offset
    completed = request(f'/api/uploads/{upload["id"]}/complete', "POST")
    original = completed["result"]["asset"]
    original = request("/api/assets/" + original["id"], "PATCH", {
        "version": original["version"], "group_ids": groups, "tags": ["large-compression"]})
    original_hash = report["input"]["sha256"]
    copies(original, original_hash)
    # Ignore any container audio padding after the last complete video frame.
    video = next(s for s in metadata["streams"] if s["codec_type"] == "video")
    duration = min(original["duration"], float(video.get("duration", original["duration"])))
    operation = {"type": "video", "settings": {"width": 1920, "height": 1080,
        "target_bytes": target}, "segments": [{"clip": {"asset_id": original["id"],
        "version": original["version"], "start": 0, "end": duration},
        "crop": {"x": 0, "y": 0, "width": 1, "height": 1}}]}
    for mode in ["new", "replace"]:
        phase = mode
        print(json.dumps({"phase":phase,"duration_seconds":duration}), flush=True)
        result = edit(original, mode, operation)
        assert (result["id"] != original["id"]) == (mode == "new")
        assert set(result["group_ids"]) == set(groups)
        assert result["tags"] == original["tags"]
        assert 0 < result["size"] <= target
        assert abs(result["duration"] - duration) <= 0.15
        output = copies(result, result["sha256"])
        out_probe = probe(output)
        codecs = {s["codec_type"]: s["codec_name"] for s in out_probe["streams"]}
        assert codecs == {"video": "h264", "audio": "aac"}, codecs
        command(["ffmpeg", "-v", "error", "-xerror", "-threads", "1", "-i", str(output),
                 "-map", "0:v:0", "-map", "0:a:0", "-f", "null", "-"], mode + "-decode")
        digest = hashlib.sha256()
        with urlopen(base + "/api/assets/" + result["id"] + "/original", timeout=120) as response:
            while block := response.read(1024**2):
                digest.update(block)
        assert digest.hexdigest() == result["sha256"]
        report[mode] = {"bytes": result["size"], "sha256": result["sha256"],
            "duration": result["duration"], "probe": out_probe,
            "distinct_group_inodes": True, "download_hash_matches": True,
            "full_audio_video_decode": True}
        if mode == "new":
            copies(request("/api/assets/" + original["id"]), original_hash)
    phase = "restore"
    print(json.dumps({"phase":phase}), flush=True)
    versions = request("/api/assets/" + original["id"] + "/versions")
    assert len(versions) == 1
    restored = edit(result, "replace", {"type": "restore", "version_id": versions[0]["id"]})
    copies(restored, original_hash)
    assert restored["tags"] == original["tags"] and set(restored["group_ids"]) == set(groups)
    assert sha(source) == original_hash
    report.update(status="PASS", restored_original_bytes=True,
                  full_duration_seconds=duration, elapsed_seconds=round(time.monotonic()-start, 2))
except BaseException as error:
    report.update(status="FAIL", error=repr(error), phase=phase)
    raise
finally:
    stop.set()
    if monitor:
        monitor.join(timeout=5)
    if server:
        try:
            os.killpg(server.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            server.wait(timeout=10)
        except subprocess.TimeoutExpired:
            os.killpg(server.pid, signal.SIGKILL)
            server.wait(timeout=5)
    removed = sum(p.stat().st_size for p in root.rglob('*') if p.is_file())
    shutil.rmtree(root)
    report["cleanup"] = {"temporary_library_removed": not root.exists(),
        "removed_logical_bytes": removed, "server_stopped": server is None or server.poll() is not None}
    (evidence / "result.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps({k: report[k] for k in ["status", "cleanup"]}), flush=True)
