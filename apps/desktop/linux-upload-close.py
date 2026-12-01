"""Real WebKit/native close and quit during resumable uploads, in the test VM."""
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import time
from urllib.request import HTTPCookieProcessor, Request, build_opener


spec = importlib.util.spec_from_file_location("linux_client", sys.argv[2])
client = importlib.util.module_from_spec(spec)
spec.loader.exec_module(client)
binary = sys.argv[1]
control = Path.home() / "upload-gate"
base = "https://127.0.0.1:8443"
http = build_opener(HTTPCookieProcessor())
headers = {"Content-Type": "application/json", "Origin": base, "x-pimg-request": "1"}
with http.open(Request(base + "/api/auth/session", data=json.dumps({
    "access_key": "0123456789abcdef" * 4}).encode(), headers=headers), timeout=15) as response:
    assert response.status == 200


def api(path):
    with http.open(base + "/api" + path, timeout=15) as response:
        return json.load(response)


def poll(read, ready):
    return client.until_value(read, ready)


def screenshot(name):
    # GTK/compositor presentation can lag behind the observed DOM/dialog state.
    time.sleep(0.25)
    subprocess.run(["scrot", str(Path.home() / ("linux-upload-" + name + ".png"))], check=True)


def open_library(new_session=False):
    if new_session:
        client.start_session(binary)
        client.wait("return !!window.__TAURI__?.core && document.querySelector('#editor')?.getAttribute('aria-busy') === null && !!document.querySelector('#connections')")
        if client.js("return document.querySelectorAll('#connections button').length === 0"):
            client.fill("#name", "Linux test library")
            client.fill("#address", base)
            client.click("button[type=submit]")
            client.wait("return document.querySelector('#status').textContent === '连接已保存'")
    else:
        client.request("POST", client.prefix + "/window", {"handle": client.windows(1)[0]})
    client.wait("return !!document.querySelector('#open') && !document.querySelector('#open').disabled")
    client.click("#open")
    client.library_page()
    client.wait("return !!document.querySelector('#access-key') || !!document.querySelector('input[type=file]')")
    if client.js("return !!document.querySelector('#access-key')"):
        client.fill("#access-key", "0123456789abcdef" * 4)
        client.click("form .primary-button")
    client.wait("return !!document.querySelector('input[type=file]')")
    client.activate_library()


def begin(token, frequency):
    path = Path.home() / ("upload-" + token + ".wav")
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                    f"sine=frequency={frequency}:sample_rate=48000:duration=60",
                    "-c:a", "pcm_s16le", str(path)], check=True)
    assert 4 * 1024 * 1024 < path.stat().st_size < 8 * 1024 * 1024
    temp = control / "arm.tmp"
    temp.write_text(json.dumps({"token": token}))
    temp.replace(control / "arm.json")
    client.request("POST", client.element("input[type=file]") + "/value", {"text": str(path)})
    held = poll(lambda: control / (token + "-held.json"), lambda p: p.is_file())
    marker = json.loads(held.read_text())
    task = api("/uploads/" + marker["id"])
    assert task["state"] == "uploading" and task["offset"] == 4 * 1024 * 1024
    assert task["name"] == path.name and api("/assets?q=" + path.name)["total"] == 0
    client.wait("return !!document.querySelector('.upload-progress') || document.body.textContent.includes('正在上传')")
    return path, marker


def release(marker):
    (control / (marker["token"] + "-release")).touch()


def complete(path, marker):
    task = poll(lambda: api("/uploads/" + marker["id"]), lambda t: t["state"] == "complete")
    client.wait("return [...document.querySelectorAll('.transfer-row.success')].some(e => e.textContent.includes(arguments[0]))", path.name)
    items = api("/assets?q=" + path.name)
    assert items["total"] == 1
    asset = items["items"][0]
    expected = hashlib.sha256(path.read_bytes()).hexdigest()
    assert asset["sha256"] == expected and asset["size"] == path.stat().st_size
    assert task["result"]["asset"]["id"] == asset["id"] and not task["result"]["duplicate"]
    actual = hashlib.sha256()
    length = 0
    with http.open(base + "/api/assets/" + asset["id"] + "/original", timeout=15) as response:
        while block := response.read(64 * 1024):
            actual.update(block)
            length += len(block)
    assert actual.hexdigest() == expected and length == path.stat().st_size
    client.click("button[aria-label='关闭弹窗']")
    return {"id": asset["id"], "name": path.name, "sha256": expected, "size": length,
            "upload_id": marker["id"], "held_offset": marker["offset"]}


def native_confirm(kind, accept):
    client.activate_library()
    client.key("ctrl+w" if kind == "close" else "ctrl+q")
    title = "关闭素材窗口" if kind == "close" else "退出 Pimg"
    client.native_dialog(title)
    screenshot(kind + ("-confirm" if accept else "-cancel"))
    if accept:
        if kind == "quit":
            client.key("Tab")
        client.key("Return")
    else:
        client.key("Escape")
    client.native_dialog(title, False)


def resume(path, marker):
    task = api("/uploads/" + marker["id"])
    assert task["state"] == "uploading" and task["offset"] == marker["offset"]
    client.text_button("传输", starts=True)
    client.wait("return [...document.querySelectorAll('dialog[open] button')].some(b => b.textContent.trim() === arguments[0] && b.getClientRects().length)", "继续上传 " + path.name)
    screenshot(marker["token"] + "-pending")
    # WebKit suppresses the native chooser in automation; the button still sets
    # the real resume target, then WebDriver supplies the original file input.
    client.text_button("继续上传 " + path.name)
    client.request("POST", client.element("input[type=file]") + "/value", {"text": str(path)})
    return complete(path, marker)


def app_pids():
    expected = str(Path(binary).with_name(".pimg-desktop-wrapped"))
    result = []
    for proc in Path("/proc").iterdir():
        if proc.name.isdigit():
            try:
                if str((proc / "exe").resolve(strict=True)) == expected:
                    result.append(int(proc.name))
            except (FileNotFoundError, ProcessLookupError, PermissionError):
                continue
    return result


observations = []
try:
    before = api("/assets")
    open_library(new_session=True)
    for kind, tone in [("close", 510), ("quit", 710)]:
        path, marker = begin(kind + "-cancel", tone)
        native_confirm(kind, False)
        assert len(client.windows(2)) == 2
        release(marker)
        observations.append({"case": kind + "-cancel", "result": complete(path, marker)})

        path, marker = begin(kind + "-confirm", tone + 70)
        running = app_pids()
        assert running
        native_confirm(kind, True)
        if kind == "close":
            client.windows(1)
            assert app_pids() == running
        else:
            poll(app_pids, lambda pids: not pids)
            client.request("DELETE", client.prefix)
        release(marker)
        time.sleep(0.5)
        assert api("/assets?q=" + path.name)["total"] == 0
        open_library(new_session=kind == "quit")
        observations.append({"case": kind + "-confirm-resume", "result": resume(path, marker),
                             "quit_process_exited": kind == "quit"})

    after = api("/assets")
    assert after["total"] == before["total"] + 4
    fields = ["id", "name", "sha256", "size", "tags", "group_ids"]
    for old in before["items"]:
        current = api("/assets/" + old["id"])
        assert all(current[key] == old[key] for key in fields), old["id"]
    events = [json.loads(line) for line in (control / "events.jsonl").read_text().splitlines()]
    for row in observations:
        chunks = [e for e in events if e["event"] == "chunk" and e["id"] == row["result"]["upload_id"]]
        assert [e["offset"] for e in chunks] == [0, 4 * 1024 * 1024], chunks
        assert all(e["status"] == 200 for e in chunks)
        row["put_offsets"] = [e["offset"] for e in chunks]
    screenshot("resumed")
    native_confirm("quit", True)
    poll(app_pids, lambda pids: not pids)
    report = {"status": "PASS", "cases": observations, "new_assets": 4,
              "preexisting_assets_unchanged": len(before["items"]),
              "strict_tls": True, "final_process_exit": True,
              "limit": "Automated file input; real GTK close/quit dialogs. Not Windows, OnePlus or real NAS."}
    (Path.home() / "linux-upload-result.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report))
except Exception:
    screenshot("failure")
    (Path.home() / "linux-upload-partial.json").write_text(json.dumps(observations, indent=2) + "\n")
    raise
finally:
    try:
        client.request("DELETE", client.prefix)
    except Exception as error:
        print("Upload test WebDriver cleanup:", str(error), file=sys.stderr)
