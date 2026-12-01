// Isolated natural-RSS observations for repeated media viewing; no forced GC.
import assert from "node:assert/strict";
import { spawn, execFile } from "node:child_process";
import { createHash } from "node:crypto";
import {
  mkdtemp,
  mkdir,
  readFile,
  realpath,
  rm,
  writeFile,
} from "node:fs/promises";
import { tmpdir, platform, arch } from "node:os";
import { resolve, join } from "node:path";
import { createServer } from "node:net";
import { promisify } from "node:util";
import { chromium, expect } from "@playwright/test";

const exec = promisify(execFile);
const executable = await realpath(
  resolve(process.argv[2] ?? "result-server-trash-purge/bin/pimg-server"),
);
const reportPath = resolve(process.argv[3] ?? ".cache/media-memory.json");
const webDirectory = process.argv[4]
  ? await realpath(resolve(process.argv[4]))
  : null;
const root = await mkdtemp(join(tmpdir(), "pimg-media-memory-"));
const reservation = createServer();
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const report = {
  date: new Date().toISOString(),
  platform: platform(),
  arch: arch(),
  executable,
  webDirectory,
  scope:
    "6 synthetic H264 1280x720 24fps videos and 6 PCM WAVs, each 6 seconds; 3 rounds of native preview open/play/close; no editing or compatibility transcode",
  limits:
    "Discrete RSS observations are not peaks or private memory; process-tree sums may double-count shared pages. No forced GC, no reference to detached media retained. Mac Chromium only, not Windows/NAS or long-run acceptance.",
  fixtures: [],
  samples: [],
  errors: [],
};
let child, stopped, browserServer, browser, cdp, base, failure;
let logs = "";
async function request(path, options = {}) {
  const response = await fetch(base + path, {
    ...options,
    signal: AbortSignal.timeout(30000),
  });
  if (!response.ok)
    throw new Error(`${path}: ${response.status} ${await response.text()}`);
  return response.json();
}
async function sample(name, page) {
  const { stdout } = await exec("ps", ["-axo", "pid=,ppid=,rss="], {
    maxBuffer: 4 * 1024 * 1024,
  });
  const rows = stdout
    .trim()
    .split("\n")
    .map((line) => line.trim().split(/\s+/).map(Number));
  const ids = new Set([browserServer.process().pid]);
  let size;
  do {
    size = ids.size;
    for (const [pid, parent] of rows) if (ids.has(parent)) ids.add(pid);
  } while (ids.size !== size);
  const heap = await cdp.send("Runtime.getHeapUsage");
  const dom = await cdp.send("Memory.getDOMCounters");
  const value = {
    name,
    elapsedSeconds: Math.round(performance.now() / 1000),
    serverRssKiB: rows.find(([pid]) => pid === child.pid)?.[2] ?? 0,
    browserTreeRssKiB: rows
      .filter(([pid]) => ids.has(pid))
      .reduce((sum, row) => sum + row[2], 0),
    heap,
    dom,
    attachedMedia: await page.locator("audio,video").count(),
  };
  report.samples.push(value);
  console.log(
    JSON.stringify({
      name,
      browserMiB: Math.round(value.browserTreeRssKiB / 1024),
      heapMiB: Math.round((heap.usedSize / 1024 / 1024) * 10) / 10,
      dom,
    }),
  );
}
try {
  await new Promise((resolve, reject) => {
    reservation.once("error", reject);
    reservation.listen(0, "127.0.0.1", resolve);
  });
  const port = reservation.address().port;
  await new Promise((resolve) => reservation.close(resolve));
  base = `http://127.0.0.1:${port}`;
  const env = {
    ...process.env,
    PIMG_LIBRARY: join(root, "library"),
    PIMG_BIND: "127.0.0.1",
    PIMG_PORT: String(port),
  };
  for (const name of [
    "PIMG_ACCESS_KEY_FILE",
    "PIMG_PUBLIC_ORIGINS",
    "PIMG_WEB_DIR",
  ])
    delete env[name];
  if (webDirectory) env.PIMG_WEB_DIR = webDirectory;
  child = spawn(executable, [], {
    cwd: root,
    env,
    stdio: ["ignore", "pipe", "pipe"],
  });
  stopped = new Promise((resolve) => {
    child.once("error", (e) => {
      logs += e.message;
    });
    child.once("close", resolve);
  });
  for (const stream of [child.stdout, child.stderr])
    stream.on("data", (data) => {
      logs = (logs + data).slice(-16000);
    });
  let healthy = false;
  for (let i = 0; i < 100; i++) {
    if (child.exitCode !== null || !child.pid) throw new Error(logs);
    try {
      await request("/api/health");
      healthy = true;
      break;
    } catch {}
    await delay(100);
  }
  assert.ok(healthy, "Service startup timed out");
  for (let i = 0; i < 6; i++) {
    for (const kind of ["video", "audio"]) {
      const name = `memory-${i}.${kind === "video" ? "mp4" : "wav"}`;
      const path = join(root, name);
      const args =
        kind === "video"
          ? [
              "-f",
              "lavfi",
              "-i",
              `testsrc2=size=1280x720:rate=24:duration=6,hue=h=${i * 30}`,
              "-c:v",
              "libx264",
              "-preset",
              "ultrafast",
              "-crf",
              "30",
              "-threads",
              "1",
              "-pix_fmt",
              "yuv420p",
              "-movflags",
              "+faststart",
            ]
          : [
              "-f",
              "lavfi",
              "-i",
              `sine=frequency=${220 + i * 97}:sample_rate=48000:duration=6`,
              "-c:a",
              "pcm_s16le",
            ];
      await exec("ffmpeg", ["-nostdin", "-v", "error", ...args, path]);
      const bytes = await readFile(path);
      const hash = createHash("sha256").update(bytes).digest("hex");
      const form = new FormData();
      form.set("file", new Blob([bytes]), name);
      const imported = await request("/api/import", {
        method: "POST",
        headers: { "x-pimg-request": "1" },
        body: form,
      });
      assert.equal(imported.asset.sha256, hash);
      report.fixtures.push({
        name,
        kind,
        id: imported.asset.id,
        bytes: bytes.length,
        sha256: hash,
      });
    }
  }
  for (const item of report.fixtures.filter((f) => f.kind === "video")) {
    await expect
      .poll(async () => (await request(`/api/assets/${item.id}`)).thumbnail, {
        timeout: 30000,
      })
      .toBe("ready");
  }
  browserServer = await chromium.launchServer({ headless: true });
  browser = await chromium.connect(browserServer.wsEndpoint());
  report.browserVersion = browser.version();
  const page = await browser.newPage({
    viewport: { width: 1440, height: 960 },
  });
  page.on("pageerror", (error) => report.errors.push(error.message));
  cdp = await page.context().newCDPSession(page);
  await sample("blank", page);
  await page.goto(base);
  await expect(page.getByRole("button", { name: /^查看 memory-/ })).toHaveCount(
    12,
  );
  await delay(1000);
  await sample("library", page);
  for (let round = 1; round <= 3; round++) {
    for (let i = 0; i < report.fixtures.length; i++) {
      const item = report.fixtures[i];
      await page
        .getByRole("button", { name: `查看 ${item.name}`, exact: true })
        .dblclick();
      const dialog = page.getByRole("dialog", { name: item.name, exact: true });
      await expect(dialog).toBeVisible();
      const player = dialog.locator(item.kind);
      await player.evaluate(async (el) => {
        el.muted = true;
        await el.play();
      });
      await expect
        .poll(() => player.evaluate((el) => el.currentTime))
        .toBeGreaterThan(0.4);
      if (i % 4 === 3)
        await sample(`round-${round}-media-${i + 1}-playing`, page);
      await page.keyboard.press("Escape");
      await expect(dialog).toHaveCount(0);
      assert.equal(await page.locator("audio,video").count(), 0);
      if (i % 4 === 3)
        await sample(`round-${round}-media-${i + 1}-closed`, page);
    }
    await delay(1000);
    await sample(`round-${round}-idle-1s`, page);
  }
  await delay(10000);
  await sample("natural-idle-10s", page);
  assert.deepEqual(report.errors, []);
  report.passed = true;
} catch (error) {
  failure = error;
  report.passed = false;
  report.error = String(error);
  report.serverLog = logs;
} finally {
  await browser?.close();
  await browserServer?.close();
  if (child?.pid) {
    child.kill("SIGTERM");
    const timer = setTimeout(() => child.kill("SIGKILL"), 5000);
    timer.unref();
    await stopped;
    clearTimeout(timer);
  }
  if (reservation.listening)
    await new Promise((resolve) => reservation.close(resolve));
  await rm(root, { recursive: true, force: true });
  report.temporaryLibraryRemoved = true;
  await mkdir(resolve(reportPath, ".."), { recursive: true });
  await writeFile(reportPath, JSON.stringify(report, null, 2) + "\n");
}
if (failure) throw failure;
console.log(
  `PASS: 36 native previews opened, played and closed; ${reportPath}`,
);
