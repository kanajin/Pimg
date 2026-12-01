#!/usr/bin/env python3
"""Exercise schema9 -> current with real versioned bundles and a disposable library.

The old bundle restores its own backup, then the candidate migrates that restored
copy. Rollback is another old-version restore, never a database downgrade.
"""
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import uuid
import wave
from urllib.request import Request, urlopen


old, current = [Path(p).resolve() for p in sys.argv[1:3]]
evidence = Path(sys.argv[3]).resolve()
evidence.mkdir(parents=True, exist_ok=False)
root = Path(tempfile.mkdtemp(prefix="pimg-upgrade-smoke-"))
server = None
report = {"status": "RUNNING", "old_bundle": str(old), "candidate_bundle": str(current)}


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def stop():
    global server
    if server:
        server.terminate()
        try:
            server.wait(timeout=10)
        except subprocess.TimeoutExpired:
            server.kill()
            server.wait(timeout=5)
        server = None


def request(path, method="GET", body=None):
    headers = {"x-pimg-request": "1"}
    if body is not None and not isinstance(body, bytes):
        headers["content-type"] = "application/json"
        body = json.dumps(body).encode()
    with urlopen(Request(base + path, method=method, data=body, headers=headers), timeout=60) as r:
        return json.load(r)


def start(binary, library, name):
    global server, base
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        port = s.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    env = {k: v for k, v in os.environ.items() if not k.startswith("PIMG_")}
    env.update(PATH="/usr/bin:/bin", PIMG_LIBRARY=str(library), PIMG_BIND="127.0.0.1", PIMG_PORT=str(port))
    with (evidence / (name + ".log")).open("w") as out:
        server = subprocess.Popen([str(binary)], env=env, cwd=root, stdout=out, stderr=subprocess.STDOUT)
    for _ in range(200):
        assert server.poll() is None, "Own service exited"
        try:
            request("/api/health")
            return
        except OSError:
            time.sleep(0.1)
    raise AssertionError("Service readiness timed out")


def cli(binary, name, *args, success=True):
    with (evidence / (name + ".log")).open("w") as out:
        r = subprocess.run([str(binary), *map(str, args)], stdout=out,
                           stderr=subprocess.STDOUT, timeout=120)
    assert (r.returncode == 0) == success, (name, r.returncode)


def schema(library):
    with sqlite3.connect(f"file:{library}/.pimg/library.sqlite?mode=ro", uri=True) as db:
        assert db.execute("PRAGMA quick_check").fetchall() == [("ok",)]
        assert db.execute("PRAGMA foreign_key_check").fetchall() == []
        return db.execute("SELECT max(version) FROM _sqlx_migrations WHERE success=1").fetchone()[0]


def upload(path, partial=False):
    data = path.read_bytes()
    chunk = 4 * 1024**2
    item = request("/api/uploads", "POST", {"client_key": str(uuid.uuid4()), "name": path.name,
        "size": len(data), "hashes": [hashlib.sha256(data[i:i+chunk]).hexdigest() for i in range(0, len(data), chunk)]})
    for offset in range(0, len(data), chunk):
        item = request(f'/api/uploads/{item["id"]}?offset={offset}', "PUT", data[offset:offset+chunk])
        if partial:
            return item
    return request(f'/api/uploads/{item["id"]}/complete', "POST")["result"]["asset"]


def edit(asset, operation):
    item = request("/api/edits", "POST", {"asset_id": asset["id"], "version": asset["version"],
        "mode": "replace", "client_key": str(uuid.uuid4()), "operation": operation})
    for _ in range(300):
        item = request("/api/edits/" + item["id"])
        assert item["state"] not in ["failed", "canceled"], item
        if item["state"] == "complete":
            return json.loads(item["result"])
        time.sleep(0.1)
    raise AssertionError("Edit timed out")


def copies(asset, library):
    paths = [library / loc["path"] for loc in asset["locations"]]
    assert all(sha(p) == asset["sha256"] for p in paths)
    assert len({p.stat().st_ino for p in paths}) == len(paths)


try:
    legacy, upgraded, rollback, archive = [root / n for n in ["legacy", "upgraded", "rollback", "archive"]]
    start(old, legacy, "legacy")
    assert schema(legacy) == 9
    groups = [request("/api/groups", "POST", {"name": n}) for n in ["migration-A", "migration-B", "empty-group"]]
    image = upload(Path(__file__).resolve().parents[1] / "crates/server/tests/fixtures/sample.png")
    original_hash = image["sha256"]
    image = request("/api/assets/" + image["id"], "PATCH", {"version": image["version"],
        "group_ids": [g["id"] for g in groups[:2]], "tags": ["migration-tag"]})
    image = edit(image, {"type": "crop", "x": 0, "y": 0, "width": 0.5, "height": 1})
    history = request("/api/assets/" + image["id"] + "/versions")
    for name, frames in [("trash.wav", 48000), ("paused.wav", 3 * 1024**2)]:
        with wave.open(str(root / name), "wb") as f:
            f.setparams((2, 2, 48000, 0, "NONE", "not compressed"))
            f.writeframes(b'\0\0\1\0' * frames)
    trash = upload(root / "trash.wav")
    request("/api/trash", "POST", {"assets": [{"id": trash["id"], "version": trash["version"]}]})
    trash = request("/api/assets?view=trash")["items"][0]
    pending = upload(root / "paused.wav", partial=True)
    assert pending["offset"] == 4 * 1024**2
    stop()
    cli(old, "backup-old", "--backup", legacy, archive)
    cli(old, "verify-old", "--verify-backup", archive)
    # A newer binary must not silently restore a schema it cannot validate.
    cli(current, "reject-old-backup-with-new-tool", "--verify-backup", archive, success=False)
    archive_hashes = {str(p.relative_to(archive)): sha(p) for p in archive.rglob('*') if p.is_file()}
    cli(old, "restore-for-upgrade", "--restore", archive, upgraded)
    start(current, upgraded, "candidate")
    assert schema(upgraded) == 13
    migrated = request("/api/assets/" + image["id"])
    for key in ["id", "sha256", "version", "group_ids", "tags", "locations"]:
        assert migrated[key] == image[key], key
    copies(migrated, upgraded)
    assert request("/api/assets/" + image["id"] + "/versions") == history
    assert request("/api/assets?view=trash")["items"][0]["id"] == trash["id"]
    copies(request("/api/assets?view=trash")["items"][0], upgraded)
    assert any(g["id"] == groups[2]["id"] and g["count"] == 0 for g in request("/api/library")["groups"])
    assert request("/api/uploads/" + pending["id"])["offset"] == pending["offset"]
    data = (root / "paused.wav").read_bytes()
    for offset in range(pending["offset"], len(data), 4 * 1024**2):
        request(f'/api/uploads/{pending["id"]}?offset={offset}', "PUT", data[offset:offset+4*1024**2])
    resumed = request(f'/api/uploads/{pending["id"]}/complete', "POST")["result"]["asset"]
    assert resumed["sha256"] == sha(root / "paused.wav")
    restored = edit(migrated, {"type": "restore", "version_id": history[0]["id"]})
    assert restored["sha256"] == original_hash
    copies(restored, upgraded)
    request("/api/trash/restore", "POST", {"assets": [{"id": trash["id"], "version": trash["version"]}]})
    copies(request("/api/assets/" + trash["id"]), upgraded)
    # Exercise the new physical directory operation after migrating real old data.
    request("/api/groups/" + groups[0]["id"], "PATCH", {"name": "migration-renamed", "expected_name": groups[0]["name"]})
    copies(request("/api/assets/" + image["id"]), upgraded)
    assert (upgraded / "migration-renamed").is_dir()
    stop()
    cli(current, "candidate-backup", "--backup", upgraded, root / "candidate-archive")
    cli(current, "candidate-verify", "--verify-backup", root / "candidate-archive")
    assert archive_hashes == {str(p.relative_to(archive)): sha(p) for p in archive.rglob('*') if p.is_file()}
    cli(old, "rollback-restore", "--restore", archive, rollback)
    start(old, rollback, "rollback")
    assert schema(rollback) == 9
    rolled_back = request("/api/assets/" + image["id"])
    assert rolled_back["sha256"] == image["sha256"]
    copies(rolled_back, rollback)
    assert request("/api/assets/" + image["id"] + "/versions") == history
    assert request("/api/uploads/" + pending["id"])["offset"] == pending["offset"]
    assert request("/api/assets?view=trash")["items"][0]["id"] == trash["id"]
    assert schema(legacy) == 9
    report.update(status="PASS", schemas=[9, 13, 9], old_backup_unchanged=True,
        checks=["IDs, versions, tags and group copies preserved", "empty group preserved",
                "historical version restores original bytes", "trash restored",
                "confirmed upload offset resumed with whole-file SHA", "new group rename works",
                "candidate backup verifies", "old tool rollback preserves pre-upgrade state"],
        limits="Local synthetic upgrade only; no NAS migration, no downgrade of schema13 DB; rollback restores pre-upgrade snapshot and excludes later writes.")
except BaseException as error:
    report.update(status="FAIL", error=repr(error))
    raise
finally:
    stop()
    removed = sum(p.stat().st_size for p in root.rglob('*') if p.is_file())
    shutil.rmtree(root)
    report["cleanup"] = {"temporary_libraries_removed": not root.exists(), "logical_bytes": removed}
    (evidence / "result.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report))
