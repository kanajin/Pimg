// Synthetic, isolated workload. RSS samples are observations, not hard peak limits.
import assert from "node:assert/strict";
import { spawn, execFile } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import {
  mkdtemp,
  open,
  stat,
  realpath,
  writeFile,
  mkdir,
  rm,
} from "node:fs/promises";
import { tmpdir, platform, arch } from "node:os";
import { join, resolve } from "node:path";
import { createServer } from "node:net";
import { promisify } from "node:util";
import { chromium } from "@playwright/test";

const exec = promisify(execFile);
const MiB = 1024 * 1024;
const chunkSize = 4 * MiB;
const executable = resolve(process.argv[2] ?? "result-server/bin/pimg-server");
const reportPath = resolve(process.argv[3] ?? ".cache/resource-smoke.json");
const root = await mkdtemp(join(tmpdir(), "pimg-resource-"));
const reservation = createServer();
await new Promise((resolve) => reservation.listen(0, "127.0.0.1", resolve));
const port = reservation.address().port;
await new Promise((resolve) => reservation.close(resolve));
const base = `http://127.0.0.1:${port}`;
const report = {
  date: new Date().toISOString(),
  platform: platform(),
  arch: arch(),
  executable: await realpath(executable),
  sampleIntervalMs: 100,
  phases: [],
};
let child, stopped, browserServer, browser, browserPid, sampling, phase;
let logs = "",
  failure;
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function sample(current = phase) {
  const serverPid = child?.pid,
    currentBrowserPid = browserPid;
  if (!current) return;
  const { stdout } = await exec("ps", ["-axo", "pid=,ppid=,rss="], {
    maxBuffer: 4 * MiB,
  });
  const rows = stdout
    .trim()
    .split("\n")
    .map((line) => line.trim().split(/\s+/).map(Number));
  function tree(pid) {
    const ids = new Set([pid]);
    let count;
    do {
      count = ids.size;
      for (const [id, parent] of rows) if (ids.has(parent)) ids.add(id);
    } while (ids.size !== count);
    return rows
      .filter(([id]) => ids.has(id))
      .reduce((total, row) => total + row[2], 0);
  }
  const server = rows.find(([pid]) => pid === serverPid)?.[2] ?? 0;
  current.samples++;
  current.serverPeakKiB = Math.max(current.serverPeakKiB, server);
  current.mediaChildrenPeakKiB = Math.max(
    current.mediaChildrenPeakKiB,
    tree(serverPid) - server,
  );
  current.browserTreePeakKiB = Math.max(
    current.browserTreePeakKiB,
    tree(currentBrowserPid),
  );
  current.serverLastKiB = server;
  current.mediaChildrenLastKiB = tree(serverPid) - server;
  current.browserTreeLastKiB = tree(currentBrowserPid);
}
async function measure(name, action) {
  phase = {
    name,
    samples: 0,
    serverPeakKiB: 0,
    mediaChildrenPeakKiB: 0,
    browserTreePeakKiB: 0,
  };
  report.phases.push(phase);
  const started = performance.now();
  await sample();
  try {
    return await action();
  } finally {
    const completed = phase;
    phase = undefined;
    if (sampling) await sampling;
    await sample(completed);
    completed.elapsedMs = Math.round(performance.now() - started);
    console.log(JSON.stringify(completed));
  }
}
async function request(path, method = "GET", body) {
  const response = await fetch(base + path, {
    method,
    headers: {
      "x-pimg-request": "1",
      "content-type": Buffer.isBuffer(body)
        ? "application/octet-stream"
        : "application/json",
    },
    body:
      body === undefined
        ? undefined
        : Buffer.isBuffer(body)
          ? body
          : JSON.stringify(body),
    signal: AbortSignal.timeout(120000),
  });
  const value = await response.json();
  assert.equal(response.status, 200, JSON.stringify(value));
  return value;
}
async function start() {
  const env = {
    ...process.env,
    PIMG_LIBRARY: join(root, "library"),
    PIMG_BIND: "127.0.0.1",
    PIMG_PORT: String(port),
  };
  for (const key of [
    "PIMG_ACCESS_KEY_FILE",
    "PIMG_PUBLIC_ORIGINS",
    "PIMG_WEB_DIR",
  ])
    delete env[key];
  child = spawn(executable, [], {
    env,
    cwd: root,
    stdio: ["ignore", "pipe", "pipe"],
  });
  stopped = new Promise((resolve, reject) => {
    child.once("error", reject);
    child.once("close", resolve);
  });
  for (const stream of [child.stdout, child.stderr])
    stream.on("data", (data) => {
      logs = (logs + data).slice(-16384);
    });
  for (let i = 0; i < 200; i++) {
    if (child.exitCode !== null) throw Error(`Server exited: ${logs}`);
    try {
      await request("/api/health");
      return;
    } catch {}
    await delay(100);
  }
  throw Error(`Server startup timed out: ${logs}`);
}
async function stop() {
  if (!child) return;
  child.kill("SIGTERM");
  const timer = setTimeout(() => child.kill("SIGKILL"), 5000);
  await stopped;
  clearTimeout(timer);
}
async function* chunks(file, offset = 0) {
  const handle = await open(file, "r");
  try {
    const size = (await handle.stat()).size;
    for (let position = offset; position < size; position += chunkSize) {
      const bytes = Buffer.allocUnsafe(Math.min(chunkSize, size - position));
      let count = 0;
      while (count < bytes.length) {
        const { bytesRead } = await handle.read(
          bytes,
          count,
          bytes.length - count,
          position + count,
        );
        assert.ok(bytesRead > 0, "Unexpected fixture EOF");
        count += bytesRead;
      }
      yield bytes;
    }
  } finally {
    await handle.close();
  }
}
async function upload(file, name, restart = false) {
  const hashes = [],
    whole = createHash("sha256");
  for await (const bytes of chunks(file)) {
    hashes.push(createHash("sha256").update(bytes).digest("hex"));
    whole.update(bytes);
  }
  const manifest = {
    client_key: randomUUID(),
    name,
    size: (await stat(file)).size,
    hashes,
  };
  let task = await request("/api/uploads", "POST", manifest);
  let restarted = false,
    sent = 0;
  for await (const bytes of chunks(file)) {
    task = await request(
      `/api/uploads/${task.id}?offset=${task.offset}`,
      "PUT",
      bytes,
    );
    sent += bytes.length;
    assert.equal(task.offset, sent);
    if (restart && !restarted && sent >= 64 * MiB) {
      await stop();
      await start();
      task = await request(`/api/uploads/${task.id}`);
      assert.equal(
        task.offset,
        sent,
        "Restart must preserve the confirmed offset",
      );
      assert.equal(
        (await request("/api/uploads", "POST", manifest)).id,
        task.id,
      );
      restarted = true;
    }
  }
  const completed = await request(`/api/uploads/${task.id}/complete`, "POST");
  assert.equal(completed.state, "complete");
  assert.equal(completed.result.asset.sha256, whole.digest("hex"));
  assert.equal(sent, manifest.size);
  if (restart) assert.ok(restarted);
  return completed.result.asset;
}

try {
  const wav = join(root, "large.wav");
  const dataSize = 256 * MiB;
  const header = Buffer.alloc(44);
  header.write("RIFF");
  header.writeUInt32LE(dataSize + 36, 4);
  header.write("WAVEfmt ", 8);
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20);
  header.writeUInt16LE(2, 22);
  header.writeUInt32LE(48000, 24);
  header.writeUInt32LE(192000, 28);
  header.writeUInt16LE(4, 32);
  header.writeUInt16LE(16, 34);
  header.write("data", 36);
  header.writeUInt32LE(dataSize, 40);
  const file = await open(wav, "wx");
  try {
    await file.writeFile(header);
    const zeros = Buffer.alloc(chunkSize);
    for (let i = 0; i < dataSize; i += zeros.length)
      await file.writeFile(zeros);
  } finally {
    await file.close();
  }
  const photo = join(root, "48mp.png");
  await exec("vips", ["black", photo, "8000", "6000", "--bands", "3"]);
  report.fixtures = {
    wavBytes: (await stat(wav)).size,
    imageBytes: (await stat(photo)).size,
    imagePixels: 48000000,
  };
  await start();
  let samplingError;
  const timer = setInterval(() => {
    if (!sampling)
      sampling = sample()
        .catch((error) => {
          samplingError = error;
        })
        .finally(() => {
          sampling = undefined;
        });
  }, 100);
  try {
    await measure("idle", () => delay(1000));
    const audio = await measure("256MiB-upload-with-restart", () =>
      upload(wav, "large.wav", true),
    );
    assert.equal(audio.kind, "audio");
    await measure("256MiB-stream-download", async () => {
      const response = await fetch(`${base}/api/assets/${audio.id}/original`, {
        signal: AbortSignal.timeout(120000),
      });
      assert.equal(response.status, 200);
      const digest = createHash("sha256");
      let bytes = 0;
      for await (const chunk of response.body) {
        digest.update(chunk);
        bytes += chunk.length;
      }
      assert.equal(bytes, report.fixtures.wavBytes);
      assert.equal(digest.digest("hex"), audio.sha256);
      const range = await fetch(`${base}/api/assets/${audio.id}/original`, {
        headers: { Range: `bytes=${bytes - 1024}-` },
      });
      assert.equal(range.status, 206);
      assert.equal((await range.arrayBuffer()).byteLength, 1024);
    });
    const image = await measure("48MP-probe-thumbnail", async () => {
      let asset = await upload(photo, "48mp.png");
      for (let i = 0; i < 400; i++) {
        asset = await request(`/api/assets/${asset.id}`);
        if (asset.thumbnail === "ready") return asset;
        assert.notEqual(asset.thumbnail, "failed", JSON.stringify(asset));
        await delay(100);
      }
      throw Error("Thumbnail timeout");
    });
    assert.equal(image.width, 8000);
    assert.equal(image.height, 6000);
    browserServer = await chromium.launchServer({ headless: true });
    browserPid = browserServer.process().pid;
    browser = await chromium.connect(browserServer.wsEndpoint());
    const page = await browser.newPage();
    await measure("browser-blank-baseline", () => delay(1000));
    const cdp = await page.context().newCDPSession(page);
    await cdp.send("Network.enable");
    await cdp.send("Network.emulateNetworkConditions", {
      offline: false,
      latency: 100,
      downloadThroughput: 128 * 1024,
      uploadThroughput: 128 * 1024,
    });
    const originals = [];
    page.on("request", (request) => {
      if (request.url().includes("/original")) originals.push(request.url());
    });
    await measure("browser-slow-link-bounded-preview", async () => {
      await page.goto(base);
      await page
        .getByRole("button", { name: "查看 48mp.png", exact: true })
        .dblclick();
      await page
        .getByRole("button", { name: "加载原图", exact: true })
        .waitFor();
      const preview = page.locator(`img[src*="${image.id}/preview"]`);
      await preview.evaluate((image) => image.decode());
      report.preview = await preview.evaluate((image) => ({
        width: image.naturalWidth,
        height: image.naturalHeight,
      }));
      assert.deepEqual(report.preview, { width: 2048, height: 1536 });
      await delay(1000);
      assert.equal(
        originals.length,
        0,
        "Preview must not fetch originals automatically",
      );
    });
    await measure("browser-after-closing-bounded-preview", async () => {
      await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
      assert.equal(await page.locator('img[src*="/preview?"]').count(), 0);
      await delay(2000);
    });
    await measure("browser-48MP-original", async () => {
      await page
        .getByRole("button", { name: "查看 48mp.png", exact: true })
        .dblclick();
      await page.getByRole("button", { name: "加载原图", exact: true }).click();
      await page
        .locator(`img[src*="${image.id}/original"]`)
        .evaluate((image) => image.decode());
      await delay(1000);
      assert.equal(originals.length, 1);
    });
    await measure("browser-after-closing-original", async () => {
      await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
      assert.equal(await page.locator('img[src*="/original"]').count(), 0);
      await delay(2000);
    });
    if (samplingError) throw samplingError;
    // A 256 MiB transfer must not cause the server to retain an entire file.
    for (const observation of report.phases.filter(({ name }) =>
      name.startsWith("256MiB-"),
    )) {
      assert.ok(
        observation.serverPeakKiB < 128 * 1024,
        "Server exceeded the 128 MiB streaming regression budget",
      );
    }
    assert.equal((await request("/api/assets")).total, 2);
    report.passed = true;
  } finally {
    clearInterval(timer);
    if (sampling) await sampling;
  }
} catch (error) {
  failure = error;
  report.passed = false;
  report.error = String(error);
} finally {
  await browser?.close();
  await browserServer?.close();
  await stop();
  await mkdir(resolve(reportPath, ".."), { recursive: true });
  await writeFile(reportPath, JSON.stringify(report, null, 2) + "\n");
  await rm(root, { recursive: true, force: true });
}
if (failure) throw failure;
console.log(`PASS: synthetic resource workflow; observations in ${reportPath}`);
