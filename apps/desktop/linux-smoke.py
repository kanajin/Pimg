"""Exercise the shipped Linux binary through WebKitGTK's native WebDriver.

Run only in the isolated NixOS test VM. No NAS address or real credential is used.
"""
import base64
import array
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.request import HTTPCookieProcessor, Request, build_opener, urlopen


resource_checks = os.environ.get("PIMG_LINUX_RESOURCE_CHECK") == "1"
close_cycles = 12 if resource_checks else 3
memory_samples = []
memory_mappings = []


def sample_mappings(phase, processes):
    if os.environ.get("PIMG_LINUX_MAPPING_CHECK") != "1" or phase not in [
        "connection-window", "empty-library", "normal-after-10s-natural-idle",
    ]:
        return
    report = {"phase": phase, "monotonic_seconds": time.monotonic(), "processes": []}
    for process in processes:
        regions = []
        try:
            contents = Path(f"/proc/{process['pid']}/smaps").read_text()
            environment = dict(item.split(b"=", 1) for item in
                               Path(f"/proc/{process['pid']}/environ").read_bytes().split(b"\0")
                               if b"=" in item)
        except (FileNotFoundError, ProcessLookupError):
            continue
        for line in contents.splitlines():
            if re.match(r"^[0-9a-f]+-[0-9a-f]+ ", line):
                fields = line.split(maxsplit=5)
                regions.append({"path": fields[5] if len(fields) == 6 else "[anonymous]",
                                "permissions": fields[1], "values": {}})
            else:
                fields = line.split()
                if len(fields) == 3 and fields[2] == "kB":
                    regions[-1]["values"][fields[0].rstrip(":")] = int(fields[1])
        groups = {}
        for region in regions:
            group = groups.setdefault(region["path"], {"path": region["path"], "regions": 0,
                                                     "rss_kib": 0, "pss_kib": 0, "private_kib": 0})
            group["regions"] += 1
            group["rss_kib"] += region["values"]["Rss"]
            group["pss_kib"] += region["values"]["Pss"]
            group["private_kib"] += region["values"]["Private_Clean"] + region["values"]["Private_Dirty"]
        report["processes"].append({"pid": process["pid"], "name": process["name"],
                                    "video_environment": {key: environment[key.encode()].decode(errors="replace")
                                                          for key in ["WEBKIT_GST_DISABLE_GL_SINK", "WEBKIT_GST_CUSTOM_VIDEO_SINK",
                                                                      "WEBKIT_DISABLE_COMPOSITING_MODE"]
                                                          if key.encode() in environment},
                                    "groups": sorted(groups.values(), key=lambda g: g["pss_kib"], reverse=True),
                                    "top_regions": sorted(regions, key=lambda r: r["values"]["Pss"], reverse=True)[:20]})
    memory_mappings.append(report)
    (Path.home() / "linux-memory-mappings.json").write_text(json.dumps(memory_mappings, indent=2) + "\n")


def sample_memory(phase, require_app=True):
    if not resource_checks:
        return
    # Dedicated VM user: count the real app, WebKit helpers and their descendants,
    # including reparented WebKit processes. Exclude WebDriver/desktop/server.
    processes = {}
    for proc in Path("/proc").iterdir():
        if not proc.name.isdigit():
            continue
        try:
            status = dict(line.split(":", 1) for line in (proc / "status").read_text().splitlines())
            if int(status["Uid"].split()[0]) != os.getuid():
                continue
            try:
                executable = str((proc / "exe").resolve(strict=True))
                name = Path(executable).name
            except PermissionError:
                # Same-UID session helpers can be non-dumpable. Keep their name
                # for selection; an unreadable selected process must still fail.
                executable = None
                name = status["Name"].strip()
            processes[int(proc.name)] = {"pid": int(proc.name), "ppid": int(status["PPid"]),
                                        "executable": executable, "name": name,
                                        "thp_enabled": int(status["THP_enabled"]) if "THP_enabled" in status else None}
        except (FileNotFoundError, ProcessLookupError):
            continue
    selected = {pid for pid, row in processes.items()
                if "pimg-desktop" in row["name"] or
                (row["name"].startswith("WebKit") and row["name"] != "WebKitWebDriver")}
    for _ in range(len(processes)):
        added = {pid for pid, row in processes.items() if row["ppid"] in selected}
        if added <= selected:
            break
        selected |= added
    observed = []
    for pid in sorted(selected):
        row = processes[pid]
        try:
            values = {}
            for line in Path(f"/proc/{pid}/smaps_rollup").read_text().splitlines():
                fields = line.split()
                if len(fields) == 3 and fields[2] == "kB":
                    values[fields[0].rstrip(":")] = int(fields[1])
            row.update(rss_kib=values["Rss"], pss_kib=values["Pss"],
                       private_kib=values["Private_Clean"] + values["Private_Dirty"],
                       swap_pss_kib=values["SwapPss"],
                       pss_anon_kib=values.get("Pss_Anon"), pss_file_kib=values.get("Pss_File"),
                       pss_shmem_kib=values.get("Pss_Shmem"),
                       anon_huge_pages_kib=values.get("AnonHugePages"))
            observed.append(row)
        except (FileNotFoundError, ProcessLookupError):
            continue
    if require_app:
        assert any(row["name"] == ".pimg-desktop-wrapped" for row in observed), observed
    sample = {"phase": phase, "monotonic_seconds": time.monotonic(), "processes": observed,
              **{key: sum(row[key] for row in observed)
                 for key in ["rss_kib", "pss_kib", "private_kib", "swap_pss_kib"]}}
    memory_samples.append(sample)
    (Path.home() / "linux-memory.json").write_text(json.dumps(memory_samples, indent=2) + "\n")
    sample_mappings(phase, observed)


def check_memory_samples(samples):
    phases = {sample["phase"]: sample for sample in samples}
    for phase in ["after-quit", "normal-after-quit"]:
        assert not phases[phase]["processes"], (phase, phases[phase])
    observations = {}
    for initial, prefix, idle in [
        ("empty-library", "reopened-", "after-10s-natural-idle"),
        ("normal-library-imported", "normal-reopened-", "normal-after-10s-natural-idle"),
    ]:
        baseline = phases[initial]
        reopened = [sample for sample in samples if sample["phase"].startswith(prefix)]
        assert reopened, prefix
        web_processes = lambda sample: sum(row["name"] == "WebKitWebProcess" for row in sample["processes"])
        # Allow one cached renderer, but not one retained renderer per reopen.
        limit = web_processes(baseline) + 1
        assert all(web_processes(sample) <= limit for sample in reopened), (prefix, reopened)
        growth_kib = phases[idle]["pss_kib"] - baseline["pss_kib"]
        assert growth_kib <= 256 * 1024, (prefix, growth_kib)
        observations[prefix] = {"cycles": len(reopened), "max_web_processes": max(map(web_processes, reopened)),
                                "allowed_web_processes": limit, "idle_pss_growth_kib": growth_kib}
    return observations


def request(method, path, body=None):
    data = None if body is None else json.dumps(body).encode()
    req = Request("http://127.0.0.1:4444" + path, data=data, method=method,
                  headers={"Content-Type": "application/json"})
    try:
        with urlopen(req, timeout=30) as response:
            result = json.load(response)
    except HTTPError as error:
        raise AssertionError(error.read().decode()) from error
    value = result.get("value")
    if isinstance(value, dict) and "error" in value:
        raise AssertionError(value)
    return value


def start_session(binary):
    global session, prefix
    session = request("POST", "/session", {"capabilities": {"alwaysMatch": {
        "webkitgtk:browserOptions": {"binary": binary},
        "acceptInsecureCerts": False,
    }}})["sessionId"]
    prefix = "/session/" + session


def js(script, *args):
    return request("POST", prefix + "/execute/sync", {"script": script, "args": args})


def wait(script, *args, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if js(script, *args):
            return
        time.sleep(0.2)
    raise AssertionError("Timed out: " + script)


def element(selector):
    result = request("POST", prefix + "/element", {"using": "css selector", "value": selector})
    return prefix + "/element/" + result["element-6066-11e4-a52e-4f735466cecf"]


def click(selector):
    request("POST", element(selector) + "/click", {})


def fill(selector, value):
    ref = element(selector)
    request("POST", ref + "/clear", {})
    request("POST", ref + "/value", {"text": value})


def native_dialog(title, present=True):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        found = subprocess.run(["xdotool", "search", "--onlyvisible", "--name", title],
                               capture_output=True).returncode == 0
        if found == present:
            return
        time.sleep(0.2)
    subprocess.run(["scrot", str(Path.home() / "linux-native-timeout.png")], check=False)
    raise AssertionError("Native dialog state: " + title)


def key(value):
    subprocess.run(["xdotool", "key", "--clearmodifiers", value], check=True)


def windows(count):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        handles = request("GET", prefix + "/window/handles")
        if len(handles) == count:
            return handles
        time.sleep(0.2)
    raise AssertionError((count, handles))


def activate_library():
    identifier = subprocess.check_output([
        "xdotool", "search", "--onlyvisible", "--name", "^Linux test library.*Pimg$"
    ], text=True).strip().splitlines()[-1]
    subprocess.run(["xdotool", "windowactivate", "--sync", identifier], check=True)


def library_page():
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        for handle in windows(2):
            request("POST", prefix + "/window", {"handle": handle})
            if js("return location.origin") == "https://127.0.0.1:8443":
                return
        time.sleep(0.2)
    raise AssertionError("HTTPS library window missing")


def import_media(path, expected_count):
    # WebKit intentionally suppresses native choosers for automated pages.
    # The ordinary-start phase separately checks the real chooser.
    request("POST", element("input[type=file]") + "/value", {"text": str(path)})
    wait("return document.querySelectorAll('.asset-card').length === arguments[0]", expected_count)
    click("button[aria-label='关闭弹窗']")


def native_window(title):
    identifier = subprocess.check_output(["xdotool", "search", "--onlyvisible", "--name", title], text=True).strip().splitlines()[-1]
    geometry = subprocess.check_output(["xdotool", "getwindowgeometry", "--shell", identifier], text=True)
    return identifier, dict(line.split("=", 1) for line in geometry.splitlines())


def native_target(selector, title):
    _, geometry = native_window(title)
    point = js("const r=document.querySelector(arguments[0]).getBoundingClientRect(); return {x:r.x+r.width/2,y:r.y+r.height/2,height:innerHeight,width:innerWidth}", selector)
    assert int(geometry["WIDTH"]) == point["width"]
    return {"x": round(point["x"]), "y": round(point["y"] + int(geometry["HEIGHT"]) - point["height"]), "width": int(geometry["WIDTH"]), "height": int(geometry["HEIGHT"])}


def native_click(target, title):
    identifier, geometry = native_window(title)
    assert (int(geometry["WIDTH"]), int(geometry["HEIGHT"])) == (target["width"], target["height"]), geometry
    subprocess.run(["xdotool", "windowactivate", "--sync", identifier], check=True)
    subprocess.run(["xdotool", "mousemove", "--window", identifier, str(target["x"]), str(target["y"]), "click", "1"], check=True)


def ordinary_import(open_target, import_target):
    # Native coordinates come from observed DOM bounds plus GTK's measured menu inset.
    # This process has no WebDriver/automation; a new fixture must arrive through the chooser.
    source = Path.home() / "linux-native.png"
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "color=blue:size=40x30", "-frames:v", "1", "-threads", "1", str(source)], check=True)
    native_click(open_target, "连接素材库")
    native_dialog("^Linux test library.*Pimg$")
    time.sleep(1)
    activate_library()
    # A fresh ordinary WebKit profile may show the autofocus login field.
    # This is the synthetic test credential, not a user credential.
    subprocess.run(["xdotool", "type", "--clearmodifiers", "0123456789abcdef" * 4], check=True)
    key("Return")
    time.sleep(1)
    native_click(import_target, "^Linux test library.*Pimg$")
    native_dialog("Open|Select|打开|选择")
    subprocess.run(["scrot", str(Path.home() / "linux-file-chooser.png")], check=True)
    chooser, _ = native_window("Open|Select|打开|选择")
    subprocess.run(["xdotool", "windowactivate", "--sync", chooser], check=True)
    key("ctrl+l")
    subprocess.run(["xdotool", "type", "--clearmodifiers", str(source)], check=True)
    key("Return")
    time.sleep(0.5)
    if subprocess.run(["xdotool", "search", "--onlyvisible", "--name", "Open|Select|打开|选择"], capture_output=True).returncode == 0:
        subprocess.run(["scrot", str(Path.home() / "linux-file-selection.png")], check=True)
        key("Return")
    native_dialog("Open|Select|打开|选择", False)
    base = "https://127.0.0.1:8443"
    client = build_opener(HTTPCookieProcessor())
    headers = {"Content-Type": "application/json", "Origin": base, "x-pimg-request": "1"}
    with client.open(Request(base + "/api/auth/session", data=json.dumps({"access_key": "0123456789abcdef" * 4}).encode(), headers=headers), timeout=15) as response:
        assert response.status == 200
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        with client.open(base + "/api/assets?q=linux-native", timeout=15) as response:
            items = json.load(response)["items"]
        if items:
            assert len(items) == 1 and items[0]["sha256"] == hashlib.sha256(source.read_bytes()).hexdigest(), items
            # Backend publication precedes the final upload response and React refresh.
            time.sleep(1)
            subprocess.run(["scrot", str(Path.home() / "linux-native-imported.png")], check=True)
            return {key: items[0][key] for key in ["id", "name", "sha256", "size"]}
        time.sleep(0.2)
    raise AssertionError("Ordinary native chooser import did not publish its fixture")


def repeated_video_seek():
    """Catch completed-buffering rollback after an asynchronous native seek."""
    rows = []
    report = Path.home() / "linux-seek-repetition.json"
    for index in range(200):
        js("[...document.querySelectorAll('button')].find(b => b.textContent.trim() === '打开预览').focus()")
        key("space")
        wait("return document.querySelector('dialog video')?.readyState >= 2")
        js("""const v=document.querySelector('dialog video'); window.__seekEvents=[];
          for (const type of ['play','playing','pause','seeking','seeked','waiting','error','ended'])
            v.addEventListener(type,()=>window.__seekEvents.push({type,at:performance.now(),
              time:v.currentTime,paused:v.paused,readyState:v.readyState}));""")
        click("dialog video")
        outcome = request("POST", prefix + "/execute/async", {"script": """
          const done=arguments[arguments.length-1], v=document.querySelector('dialog video');
          v.currentTime=0; v.play().then(()=>done('playing'),e=>done(String(e)));
        """, "args": []})
        deadline = time.monotonic() + 3
        while True:
            observed = js("""const v=document.querySelector('dialog video'); return {
              time:v?.currentTime, paused:v?.paused, readyState:v?.readyState,
              media_error:v?.error?.message||null, events:window.__seekEvents};""")
            advanced = (observed.get("time") or 0) > 0.3
            failed = observed["media_error"] or any(e["type"] == "error" for e in observed["events"])
            if advanced or failed or time.monotonic() >= deadline:
                break
            time.sleep(0.1)
        row = {"iteration": index + 1, "play_result": outcome, **observed,
               "passed": outcome == "playing" and advanced and not failed}
        rows.append(row)
        report.write_text(json.dumps(rows, indent=2) + "\n")
        if not row["passed"]:
            subprocess.run(["scrot", str(Path.home() / "linux-seek-failure.png")], check=True)
            raise AssertionError(row)
        click("button[aria-label='关闭弹窗']")
        wait("return document.querySelector('dialog video') === null")
    return {"iterations": len(rows), "passed": sum(row["passed"] for row in rows)}


def seek_preserves_user_pause():
    """A buffering recovery must not override explicit pause or zero playback rate."""
    rows = []
    report = Path.home() / "linux-seek-user-pause.json"
    for mode in ["pause-before", "pause-after", "zero-before", "zero-after"]:
        for index in range(5):
            js("[...document.querySelectorAll('button')].find(b => b.textContent.trim() === '打开预览').focus()")
            key("space")
            wait("return document.querySelector('dialog video')?.readyState >= 2")
            click("dialog video")
            wait("return document.querySelector('dialog video')?.currentTime > 0.3")
            js("""const v=document.querySelector('dialog video'), mode=arguments[0];
              v.__pauseSeeked=false;
              v.addEventListener('seeked',()=>{v.__pauseSeeked=true;},{once:true});
              const stop=()=>mode.startsWith('pause') ? v.pause() : v.playbackRate=0;
              if(mode.endsWith('before')) stop();
              v.currentTime=1;
              if(mode.endsWith('after')) stop();""", mode)
            wait("const v=document.querySelector('dialog video'); return v.__pauseSeeked && !v.seeking && v.readyState >= 2 && Math.abs(v.currentTime-1)<0.08", timeout=3)
            snapshots = []
            for _ in range(6):
                snapshots.append(js("""const v=document.querySelector('dialog video'); return {
                  time:v.currentTime, paused:v.paused, rate:v.playbackRate,
                  seeking:v.seeking, media_error:v.error?.message||null};"""))
                time.sleep(0.2)
            expected = all(s["paused"] if mode.startswith("pause") else s["rate"] == 0
                           for s in snapshots)
            stable = all(abs(s["time"] - 1) < 0.08 and not s["seeking"] and not s["media_error"]
                         for s in snapshots)
            row = {"mode": mode, "iteration": index + 1, "snapshots": snapshots,
                   "stopped_as_requested": expected and stable, "resumed": False}
            rows.append(row)
            report.write_text(json.dumps(rows, indent=2) + "\n")
            assert row["stopped_as_requested"], row
            outcome = request("POST", prefix + "/execute/async", {"script": """
              const done=arguments[arguments.length-1], v=document.querySelector('dialog video');
              v.playbackRate=1; v.play().then(()=>done('playing'),e=>done(String(e)));
            """, "args": []})
            assert outcome == "playing", outcome
            wait("return document.querySelector('dialog video')?.currentTime > 1.3", timeout=3)
            row["resumed"] = True
            report.write_text(json.dumps(rows, indent=2) + "\n")
            click("button[aria-label='关闭弹窗']")
            wait("return document.querySelector('dialog video') === null")
    return {"cases": len(rows), "passed": sum(r["stopped_as_requested"] and r["resumed"] for r in rows)}


def media_checks():
    home = Path.home()
    audio = home / "linux-tone.wav"
    video = home / "linux-motion.mp4"
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                    "sine=frequency=440:sample_rate=48000:duration=2", "-f", "lavfi", "-i",
                    "sine=frequency=880:sample_rate=48000:duration=2", "-filter_complex",
                    "[0:a][1:a]concat=n=2:v=0:a=1", str(audio)], check=True)
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                    "testsrc2=size=320x180:rate=30", "-f", "lavfi", "-i",
                    "sine=frequency=660:sample_rate=48000", "-t", "4", "-vf",
                    "drawbox=x=120:y=45:w=80:h=90:color=red:t=fill:enable='lt(t,2)',drawbox=x=120:y=45:w=80:h=90:color=green:t=fill:enable='gte(t,2)'", "-c:v", "libx264",
                    "-pix_fmt", "yuv420p", "-threads", "1", "-c:a", "aac", str(video)], check=True)
    results = []
    for count, path, kind in [(2, audio, "audio"), (3, video, "video")]:
        import_media(path, count)
        click(f"button[aria-label='查看 {path.name}']")
        js("[...document.querySelectorAll('button')].find(b => b.textContent.trim() === '打开预览').focus()")
        key("space")
        wait("return document.querySelector('dialog " + kind + "')?.readyState >= 2")
        js("""const m=document.querySelector(arguments[0]); window.__pimgMediaEvents=[];
          for(const type of ['play','playing','pause','seeking','seeked','waiting','stalled','error','ended'])
            m.addEventListener(type,()=>window.__pimgMediaEvents.push({type,time:m.currentTime,
              paused:m.paused,readyState:m.readyState,at:performance.now(),
              connected:m.isConnected,error:m.error?{code:m.error.code,message:m.error.message}:null}));""", "dialog " + kind)
        # Use WebDriver's real click for the media element; then play() reports rejection.
        click("dialog " + kind)
        outcome = request("POST", prefix + "/execute/async", {"script": """
          const done = arguments[arguments.length - 1], m = document.querySelector(arguments[0]);
          m.currentTime = 0; m.play().then(() => done('playing'), e => done(String(e)));
        """, "args": ["dialog " + kind]})
        assert outcome == "playing", outcome
        wait("return document.querySelector('dialog " + kind + "')?.currentTime > 0.3")
        observed = js("const m=document.querySelector(arguments[0]); return {duration:m.duration, time:m.currentTime, width:m.videoWidth||null, mediaError:m.error?.message||null}", "dialog " + kind)
        observed["events"] = js("return window.__pimgMediaEvents")
        assert observed["mediaError"] is None and 3.8 < observed["duration"] < 4.2, observed
        if kind == "video":
            assert observed["width"] == 320, observed
            observed["decoded_color_channels"] = js("const c=document.createElement('canvas'); c.width=c.height=16; const x=c.getContext('2d'); x.drawImage(document.querySelector('dialog video'),0,0,16,16); return [...x.getImageData(0,0,16,16).data].filter((v,i)=>i%4!==3 && v>20).length")
            assert observed["decoded_color_channels"] > 100, observed
        else:
            observed["decoded_rms"] = request("POST", prefix + "/execute/async", {"script": """
              const done=arguments[arguments.length-1], c=new AudioContext(), m=document.querySelector('dialog audio');
              const s=c.createMediaElementSource(m), a=c.createAnalyser(); s.connect(a); a.connect(c.destination);
              c.resume().then(()=>setTimeout(()=>{const b=new Float32Array(a.fftSize); a.getFloatTimeDomainData(b);
                const rms=Math.sqrt(b.reduce((v,x)=>v+x*x,0)/b.length); c.close().then(()=>done(rms));},200),e=>done(String(e)));
            """, "args": []})
            assert isinstance(observed["decoded_rms"], (int, float)) and observed["decoded_rms"] > 0.005, observed
        subprocess.run(["scrot", str(home / ("linux-" + kind + "-playing.png"))], check=True)
        js("document.querySelector(arguments[0]).pause()", "dialog " + kind)
        click("button[aria-label='关闭弹窗']")
        wait("return document.querySelector('dialog audio,dialog video') === null")
        # Follow the visible product download link; require a real file and matching bytes.
        existing_files = {p for p in home.rglob('*') if p.is_file()}
        click("a.download-link")
        deadline = time.monotonic() + 20
        downloads = []
        expected_hash = hashlib.sha256(path.read_bytes()).hexdigest()
        while time.monotonic() < deadline:
            for candidate in home.rglob('*' + path.suffix):
                if candidate.is_file() and candidate not in existing_files and hashlib.sha256(candidate.read_bytes()).hexdigest() == expected_hash:
                    downloads.append(str(candidate))
            if downloads:
                break
            time.sleep(0.2)
        results.append({"kind": kind, "webdriver_import": True, "playback": observed,
                        "download_sha256": expected_hash if downloads else None,
                        "download_paths": downloads,
                        "new_files": [str(p.relative_to(home)) for p in home.rglob('*') if p.is_file() and p not in existing_files]})
        (home / "linux-media-observations.json").write_text(json.dumps(results, indent=2) + "\n")
    if os.environ.get("PIMG_LINUX_SEEK_CHECK") == "1":
        results[-1]["repeated_seek"] = repeated_video_seek()
        results[-1]["seek_user_pause"] = seek_preserves_user_pause()
    return results


def browser_api(path, method="GET", body=None):
    result = request("POST", prefix + "/execute/async", {"script": """
      const done=arguments[arguments.length-1];
      fetch('/api'+arguments[0], {method:arguments[1],headers:{'Content-Type':'application/json','x-pimg-request':'1'},
        body:arguments[2]===null ? undefined : JSON.stringify(arguments[2])})
        .then(async r=>done({status:r.status,payload:await r.json()}),e=>done({failure:String(e)}));
    """, "args": [path, method, body]})
    assert 200 <= result.get("status", 0) < 300, result
    return result["payload"]


def xpath(expression):
    result = request("POST", prefix + "/element", {"using": "xpath", "value": expression})
    return prefix + "/element/" + result["element-6066-11e4-a52e-4f735466cecf"]


def text_button(text, starts=False):
    literal = json.dumps(text, ensure_ascii=False)
    match = f"starts-with(normalize-space(.),{literal})" if starts else f"normalize-space(.)={literal}"
    request("POST", xpath("//button[" + match + "]") + "/click", {})


def edit_field(label, value, select=False):
    literal = json.dumps(label, ensure_ascii=False)
    ref = xpath(f"//*[@aria-label={literal}] | //label[normalize-space(.)={literal}]/input")
    if select:
        option = request("POST", ref + "/element", {"using": "css selector", "value": f"option[value='{value}']"})
        request("POST", prefix + "/element/" + option["element-6066-11e4-a52e-4f735466cecf"] + "/click", {})
    else:
        request("POST", ref + "/clear", {})
        request("POST", ref + "/value", {"text": value})


def until_value(read, ready):
    deadline = time.monotonic() + 60
    value = None
    while time.monotonic() < deadline:
        value = read()
        if ready(value):
            return value
        time.sleep(0.3)
    raise AssertionError(value)


def edited_file(asset):
    encoded = request("POST", prefix + "/execute/async", {"script": """
      const done=arguments[arguments.length-1];
      fetch('/api/assets/'+arguments[0]+'/original?content='+arguments[1]).then(async r=>{
        if(!r.ok) return done({status:r.status});
        const b=new Uint8Array(await r.arrayBuffer()); let text=''; for(const v of b) text+=String.fromCharCode(v);
        done({data:btoa(text)});
      },e=>done({failure:String(e)}));
    """, "args": [asset["id"], asset["sha256"]]})
    data = base64.b64decode(encoded["data"])
    assert hashlib.sha256(data).hexdigest() == asset["sha256"]
    path = Path.home() / ("edited-" + asset["id"] + Path(asset["name"]).suffix)
    path.write_bytes(data)
    subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-xerror", "-i", str(path), "-f", "null", "-"], check=True)
    return path


def editing_checks(group_ids):
    sources = browser_api("/assets")["items"]
    results = []
    for source in sorted(sources, key=lambda a: a["kind"]):
        kind = source["kind"]
        click(f"button[aria-label='查看 {source['name']}']")
        wait("return document.querySelector('.inspector-body h2')?.textContent === arguments[0] && document.querySelector('#asset-tags')?.disabled === false", source["name"])
        js("document.querySelector('#asset-tags').scrollIntoView({block:'center'})")
        click("#asset-tags")
        fill("#asset-tags", "linux-edit-" + kind)
        for gid in group_ids:
            click(f"input[name=groups][value='{gid}']")
        text_button({"image":"裁剪与版本", "audio":"截取与拼接", "video":"裁剪、拼接与压缩"}[kind])
        wait("return !!document.querySelector('dialog .edit-confirm')")
        original = browser_api("/assets/" + source["id"])
        assert set(original["group_ids"]) == set(group_ids) and original["tags"] == ["linux-edit-" + kind]
        if kind == "image":
            edit_field("宽度（%）", "50")
            edit_field("高度（%）", "50")
        else:
            prefix_label = "视频" if kind == "video" else ""
            edit_field(prefix_label + "第1段开始（秒）", "0.2")
            edit_field(prefix_label + "第1段结束（秒）", "0.7")
            edit_field("搜索拼接" + ("视频" if kind == "video" else "音频"), source["name"])
            until_value(lambda: js("return [...document.querySelectorAll('dialog button')].some(b=>b.textContent.trim().startsWith(arguments[0]))", "添加 " + source["name"]), bool)
            text_button("添加 " + source["name"], starts=True)
            edit_field(prefix_label + "第2段开始（秒）", "2")
            edit_field(prefix_label + "第2段结束（秒）", "2.75")
            click("button[aria-label='上移" + prefix_label + "第2段']")
            if kind == "video":
                for n in [1,2]:
                    edit_field(f"视频第{n}段裁剪宽度（%）", "50")
                    edit_field(f"视频第{n}段左边距（%）", "25")
                edit_field("输出宽度（像素）", "160")
                edit_field("输出高度（像素）", "90")
                edit_field("视频压缩方式", "size", True)
                edit_field("视频目标体积（MiB）", "0.25")
        submit = {"image":"提交裁剪", "audio":"提交音频编辑", "video":"提交视频编辑"}[kind]
        before = {a["id"] for a in browser_api("/assets")["items"]}
        text_button(submit)
        listing = until_value(lambda: browser_api("/assets")["items"], lambda rows: len(rows) == len(before)+1)
        saved = next(a for a in listing if a["id"] not in before)
        assert saved["tags"] == original["tags"] and set(saved["group_ids"]) == set(group_ids)
        assert browser_api("/assets/" + source["id"])["sha256"] == source["sha256"]
        wait("return [...document.querySelectorAll('dialog [role=status]')].some(e=>e.textContent.includes('编辑已完成'))")
        output = edited_file(saved)
        detail = {}
        if kind == "image":
            assert (saved["width"], saved["height"]) == (16,12)
            def pixels(path):
                return subprocess.check_output(["ffmpeg","-v","error","-i",str(path),"-frames:v","1","-f","rawvideo","-pix_fmt","rgba","-"])
            raw = pixels(Path.home()/source["name"])
            assert pixels(output) == b''.join(raw[y*32*4:y*32*4+16*4] for y in range(12))
            detail["crop_pixels_match"] = True
        else:
            assert abs(saved["duration"]-1.25)<0.06, saved
            if kind == "audio":
                samples = array.array('f', subprocess.check_output(["ffmpeg","-v","error","-i",str(output),"-ac","1","-ar","48000","-f","f32le","-"]))
                frequencies = []
                for start in [0.1,0.85]:
                    part = samples[int(start*48000):int((start+0.2)*48000)]
                    frequencies.append(sum(a<0<=b for a,b in zip(part,part[1:]))/0.2)
                assert abs(frequencies[0]-880)<10 and abs(frequencies[1]-440)<10, frequencies
                detail["ordered_hz"] = frequencies
            else:
                assert (saved["width"],saved["height"]) == (160,90) and saved["size"]<=262144
                colors=[]
                for second in [0.2,1.0]:
                    frame=subprocess.check_output(["ffmpeg","-v","error","-ss",str(second),"-i",str(output),"-frames:v","1","-f","rawvideo","-pix_fmt","rgb24","-"])
                    center=list(frame[(45*160+80)*3:(45*160+80)*3+3]); colors.append(center)
                    assert max(frame[(45*160+10)*3:(45*160+10)*3+3])<20
                assert colors[0][1]>2*max(colors[0][0],colors[0][2]) and colors[1][0]>2*max(colors[1][1],colors[1][2]), colors
                detail["ordered_center_rgb"] = colors
        edit_field("编辑保存方式", "replace", True)
        click("dialog .edit-confirm input")
        text_button(submit)
        replaced=until_value(lambda: browser_api("/assets/"+source["id"]), lambda a:a["sha256"]!=source["sha256"])
        assert replaced["id"]==source["id"] and replaced["tags"]==original["tags"] and set(replaced["group_ids"])==set(group_ids)
        wait("return [...document.querySelectorAll('dialog button')].filter(b=>b.textContent.trim()==='恢复此版').length===1")
        subprocess.run(["scrot", str(Path.home()/("linux-edit-"+kind+".png"))], check=True)
        click("dialog .edit-confirm input")
        text_button("恢复此版")
        restored=until_value(lambda:browser_api("/assets/"+source["id"]),lambda a:a["sha256"]==source["sha256"])
        assert restored["tags"]==original["tags"] and set(restored["group_ids"])==set(group_ids)
        wait("return [...document.querySelectorAll('dialog button')].filter(b=>b.textContent.trim()==='恢复此版').length===2")
        results.append({"kind":kind,"original":original,"saved":saved,"replaced":replaced,"restored":restored,"decoded_content":detail})
        (Path.home()/"linux-editing-observations.json").write_text(json.dumps(results,indent=2)+"\n")
        click("button[aria-label='关闭弹窗']")
    return results


if __name__ == "__main__":
    start_session(sys.argv[1])
    try:
        wait("return document.querySelector('#editor')?.getAttribute('aria-busy') === null && !!window.__TAURI__?.core")
        assert js("return location.protocol") == "tauri:"
        sample_memory("connection-window")
        fill("#name", "Linux test library")
        fill("#address", "http://192.0.2.1:4317")
        click("button[type=submit]")
        wait("return !document.querySelector('#error').hidden")
        assert "HTTPS" in js("return document.querySelector('#error').textContent")
        fill("#address", "https://127.0.0.1:8444")
        click("button[type=submit]")
        wait("return document.querySelectorAll('#connections button').length === 1")
        click("#open")
        wait("return !document.querySelector('#error').hidden")
        assert "证书" in js("return document.querySelector('#error').textContent")
        assert len(windows(1)) == 1
        fill("#address", "https://127.0.0.1:8443")
        click("button[type=submit]")
        wait("return document.querySelector('#status').textContent === '连接已保存'")
        config = json.loads((Path.home() / ".config/app.pimg.desktop/connections.json").read_text())
        assert config["connections"][0]["address"] == "https://127.0.0.1:8443/"
        Path.home().joinpath("linux-connections.png").write_bytes(base64.b64decode(request("GET", prefix + "/screenshot")))
        open_target = native_target("#open", "连接素材库")
        click("#open")
        wait("return document.querySelector('#status').textContent.includes('素材窗口已打开')")
        library_page()
        wait("return document.querySelector('#access-key') !== null")
        fill("#access-key", "0123456789abcdef" * 4)
        click("form .primary-button")
        wait("return document.querySelector('input[type=file]') !== null")
        sample_memory("empty-library")
        editing_groups = [browser_api("/groups", "POST", {"name": name})["id"] for name in ["Linux-edit-A", "Linux-edit-B"]]
        import_target = native_target("header .primary-button", "^Linux test library.*Pimg$")
        import_media(Path.home() / "linux-sample.png", 1)
        wait("return !!document.querySelector('.asset-card canvas[data-artwork-state=ready]') || !!document.querySelector('.asset-card img')?.naturalWidth")
        click(".asset-open")
        fill("#asset-tags", "linux-tag")
        click(".save-button")
        wait("return document.querySelector('.save-button')?.textContent === '已保存'")
        listing = request("POST", prefix + "/execute/async", {"script": """
          const done = arguments[arguments.length - 1];
          fetch('/api/assets').then(r => r.json()).then(done);
        """, "args": []})
        assert listing["items"][0]["tags"] == ["linux-tag"]
        media_results = media_checks()
        editing_results = editing_checks(editing_groups)
        sample_memory("after-media-and-editing")
        denied = request("POST", prefix + "/execute/async", {"script": """
          const done = arguments[arguments.length - 1];
          if (!window.__TAURI__?.core) return done('unavailable');
          window.__TAURI__.core.invoke('list_connections').then(
            () => done('allowed'), error => done(String(error)));
        """, "args": []})
        assert denied != "allowed", "Remote webview gained local commands"
        Path.home().joinpath("linux-library.png").write_bytes(base64.b64decode(request("GET", prefix + "/screenshot")))
        key("ctrl+w")
        native_dialog("关闭素材窗口")
        subprocess.run(["scrot", str(Path.home() / "linux-close-confirmation.png")], check=True)
        key("Escape")
        native_dialog("关闭素材窗口", False)
        assert len(request("GET", prefix + "/window/handles")) == 2
        key("ctrl+w")
        native_dialog("关闭素材窗口")
        key("Return")
        native_dialog("关闭素材窗口", False)
        handles = windows(1)
        sample_memory("closed-1")
        request("POST", prefix + "/window", {"handle": handles[0]})
        click("#open")
        wait("return document.querySelector('#status').textContent.includes('素材窗口已打开')")
        windows(2)
        library_page()
        wait("return document.querySelectorAll('.asset-card').length === 6")
        activate_library()
        sample_memory("reopened-1")
        for cycle in range(2, close_cycles + 1):
            key("ctrl+w")
            native_dialog("关闭素材窗口")
            key("Return")
            native_dialog("关闭素材窗口", False)
            home = windows(1)[0]
            sample_memory(f"closed-{cycle}")
            request("POST", prefix + "/window", {"handle": home})
            click("#open")
            wait("return document.querySelector('#status').textContent.includes('素材窗口已打开')")
            windows(2)
            library_page()
            wait("return document.querySelectorAll('.asset-card').length === 6")
            activate_library()
            sample_memory(f"reopened-{cycle}")
        if resource_checks:
            time.sleep(10)
            sample_memory("after-10s-natural-idle")
        key("ctrl+q")
        native_dialog("退出 Pimg")
        key("Escape")
        native_dialog("退出 Pimg", False)
        assert len(request("GET", prefix + "/window/handles")) == 2
        app_binary = Path(sys.argv[1]).with_name(".pimg-desktop-wrapped").resolve(strict=True)
        app_pids = []
        for proc in Path("/proc").iterdir():
            if proc.name.isdigit():
                try:
                    if (proc / "exe").resolve() == app_binary:
                        app_pids.append(proc)
                except OSError:
                    pass
        assert len(app_pids) == 1, app_pids
        key("ctrl+q")
        native_dialog("退出 Pimg")
        # GTK's stock OK/Cancel focuses Cancel first; explicitly move to OK.
        key("Tab")
        subprocess.run(["scrot", str(Path.home() / "linux-quit-confirmation.png")], check=True)
        key("Return")
        deadline = time.monotonic() + 15
        while any(p.exists() for p in app_pids) and time.monotonic() < deadline:
            time.sleep(0.2)
        remaining = {p.name: (p / "status").read_text() for p in app_pids if p.exists()}
        assert not remaining, "Confirmed quit left app running: " + json.dumps(remaining)
        if resource_checks:
            time.sleep(1)
            sample_memory("after-quit", require_app=False)
        with (Path.home() / "normal-start.log").open("w") as log:
            normal = subprocess.Popen([sys.argv[1]], stdout=log, stderr=log)
            try:
                native_dialog("连接素材库")
                time.sleep(1)
                sample_memory("normal-connection-window")
                subprocess.run(["scrot", str(Path.home() / "linux-normal-start.png")], check=True)
                assert json.loads((Path.home() / ".config/app.pimg.desktop/connections.json").read_text()) == config
                native_import_result = ordinary_import(open_target, import_target)
                sample_memory("normal-library-imported")
                if resource_checks:
                    for cycle in range(1, 7):
                        activate_library()
                        key("ctrl+w")
                        native_dialog("关闭素材窗口")
                        key("Return")
                        native_dialog("关闭素材窗口", False)
                        native_dialog("^Linux test library.*Pimg$", False)
                        time.sleep(1)
                        sample_memory(f"normal-closed-{cycle}")
                        native_click(open_target, "连接素材库")
                        native_dialog("^Linux test library.*Pimg$")
                        time.sleep(1)
                        activate_library()
                        sample_memory(f"normal-reopened-{cycle}")
                    time.sleep(10)
                    sample_memory("normal-after-10s-natural-idle")
                    subprocess.run(["scrot", str(Path.home() / "linux-normal-reopened.png")], check=True)
                key("ctrl+q")
                native_dialog("退出 Pimg")
                key("Tab")
                key("Return")
                assert normal.wait(timeout=15) == 0
                if resource_checks:
                    time.sleep(1)
                    sample_memory("normal-after-quit", require_app=False)
            finally:
                if normal.poll() is None:
                    normal.terminate()
                    normal.wait(timeout=10)
        assert all(item["download_paths"] for item in media_results), media_results
        memory_regression = check_memory_samples(memory_samples) if resource_checks else None
        result = {"native_webview": "passed", "insecure_remote_rejected": True,
                  "connection_saved": True, "library_opened": True,
                  "synthetic_file_import": True, "thumbnail_decoded": True,
                  "tags_saved_to_backend": True, "remote_native_commands_denied": True,
                  "close_cancel_confirm_reopen_cycles": close_cycles, "quit_cancel": True,
                  "untrusted_tls_rejected": True, "trusted_https_login": True,
                  "session_survives_window_reopen": True,
                  "quit_confirmed_process_exits": True, "normal_start_config_retained": True,
                  "native_file_chooser": True, "native_import_result": native_import_result,
                  "normal_reopen_resource_cycles": 6 if resource_checks else 0,
                  "memory_regression": memory_regression,
                  "media": media_results, "editing": editing_results,
                  "memory_observations": memory_samples}
        Path.home().joinpath("linux-result.json").write_text(json.dumps(result, indent=2) + "\n")
        print(json.dumps(result))
    except Exception:
        try:
            diagnostic = js("""return {url: location.href,
              title: document.querySelector('.inspector-body h2')?.textContent,
              tagDisabled: document.querySelector('#asset-tags')?.disabled,
              tagRect: document.querySelector('#asset-tags')?.getBoundingClientRect().toJSON(),
              dialogs: [...document.querySelectorAll('dialog[open]')].map(e=>e.textContent),
              tags: document.querySelector('#asset-tags')?.value,
              save: document.querySelector('.save-button')?.textContent,
              selected: document.querySelectorAll('.asset-card.is-selected').length,
              mediaEvents: window.__pimgMediaEvents,
              media: [...document.querySelectorAll('dialog audio,dialog video')].map(m=>({
                paused:m.paused,time:m.currentTime,readyState:m.readyState,networkState:m.networkState,
                ended:m.ended,error:m.error?.message||null})),
              errors: [...document.querySelectorAll('[role=alert],.form-error')].map(e => e.textContent)}""")
            Path.home().joinpath("linux-diagnostic.json").write_text(json.dumps(diagnostic, indent=2) + "\n")
        except Exception:
            pass
        subprocess.run(["scrot", str(Path.home() / "linux-failure.png")], check=False)
        raise
    finally:
        try:
            request("DELETE", prefix)
        except Exception as error:
            print("WebDriver cleanup:", str(error), file=sys.stderr)
