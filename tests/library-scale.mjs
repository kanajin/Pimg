// Isolated query/browser baseline, not an import-throughput or real-media benchmark.
import assert from "node:assert/strict";
import { spawn, execFile } from "node:child_process";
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
const executable = resolve(
  process.argv[2] ?? "result-server-organization/bin/pimg-server",
);
const reportPath = resolve(process.argv[3] ?? ".cache/library-scale.json");
const executablePath = await realpath(executable);
const webDirectory = process.argv[4]
  ? await realpath(resolve(process.argv[4]))
  : null;
const diagnostics = process.env.PIMG_SCALE_DIAGNOSTICS === "1";
const pages = diagnostics ? 120 : 20;
const naturalOnly = process.env.PIMG_SCALE_NO_GC === "1";
const largeThumbnail = process.env.PIMG_SCALE_LARGE_THUMB === "1";
const root = await mkdtemp(join(tmpdir(), "pimg-scale-"));
const library = join(root, "library");
const reservation = createServer();
let child, closed, browserServer, browser, cdp;
let logs = "",
  failure;
const report = {
  date: new Date().toISOString(),
  platform: platform(),
  arch: arch(),
  executable: executablePath,
  webDirectory,
  diagnostics,
  naturalOnly,
  largeThumbnail,
  scope:
    "10000 offline-seeded logical assets, each with independent real PNG and cached JPEG; one repeated synthetic image; 20 groups and 40 tags",
  limits:
    "Local HTTP timings include response parsing, not server-only timing. Warm OS caches. No import throughput, NAS, Windows WebView2, varied codecs or long-term stability claim. RSS sums can double-count shared pages.",
  queries: [],
  browserSamples: [],
};
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
let base, port;
async function api(path, options = {}) {
  const response = await fetch(base + path, {
    ...options,
    signal: AbortSignal.timeout(15000),
  });
  if (!response.ok)
    throw Error(`${path}: ${response.status} ${await response.text()}`);
  return response.json();
}
async function start() {
  const env = {
    ...process.env,
    PIMG_LIBRARY: library,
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
  closed = new Promise((resolve) => {
    child.once("error", (error) => {
      logs += error.message;
    });
    child.once("close", resolve);
  });
  for (const stream of [child.stdout, child.stderr])
    stream.on("data", (data) => {
      logs = (logs + data).slice(-16000);
    });
  for (let i = 0; i < 100; i++) {
    if (child.exitCode !== null || !child.pid)
      throw Error(`Server failed: ${logs}`);
    try {
      await api("/api/health");
      return;
    } catch {}
    await delay(100);
  }
  throw Error(`Startup timeout: ${logs}`);
}
async function stop() {
  if (!child) return;
  const current = child;
  current.kill("SIGTERM");
  const timer = setTimeout(() => current.kill("SIGKILL"), 5000);
  await closed;
  clearTimeout(timer);
  child = undefined;
}
async function sample(name, page) {
  const { stdout } = await exec("ps", ["-axo", "pid=,ppid=,rss="]);
  const rows = stdout
    .trim()
    .split("\n")
    .map((line) => line.trim().split(/\s+/).map(Number));
  const pids = new Set([browserServer.process().pid]);
  let count;
  do {
    count = pids.size;
    for (const [pid, parent] of rows) if (pids.has(parent)) pids.add(pid);
  } while (pids.size !== count);
  const memory = diagnostics
    ? {
        heap: await cdp.send("Runtime.getHeapUsage"),
        dom: await cdp.send("Memory.getDOMCounters"),
      }
    : {};
  const rss = rows
    .filter(([pid]) => pids.has(pid))
    .reduce((sum, row) => sum + row[2], 0);
  assert.ok(
    rss < 1200 * 1024,
    "Stop own measurement above1200MiB browser-tree RSS",
  );
  report.browserSamples.push({
    name,
    ...memory,
    serverRssKiB: rows.find(([pid]) => pid === child.pid)?.[2] ?? 0,
    browserTreeRssKiB: rows
      .filter(([pid]) => pids.has(pid))
      .reduce((sum, row) => sum + row[2], 0),
    renderedTiles: await page
      .getByRole("button", { name: /^查看 scale-/ })
      .count(),
  });
}
try {
  await new Promise((resolve, reject) => {
    reservation.once("error", reject);
    reservation.listen(0, "127.0.0.1", resolve);
  });
  port = reservation.address().port;
  await new Promise((resolve) => reservation.close(resolve));
  base = `http://127.0.0.1:${port}`;
  await start();
  const seedPath = largeThumbnail
    ? join(root, "large-seed.png")
    : new URL("../crates/server/tests/fixtures/sample.png", import.meta.url);
  if (largeThumbnail)
    await exec("ffmpeg", [
      "-nostdin",
      "-v",
      "error",
      "-f",
      "lavfi",
      "-i",
      "testsrc=size=1440x960:rate=1",
      "-frames:v",
      "1",
      "-threads",
      "1",
      seedPath,
    ]);
  const form = new FormData();
  form.append(
    "file",
    new Blob([await readFile(seedPath)], { type: "image/png" }),
    "scale-seed.png",
  );
  const imported = await api("/api/import", {
    method: "POST",
    headers: { "x-pimg-request": "1" },
    body: form,
  });
  const seed = imported.asset;
  assert.ok(seed?.id, JSON.stringify(imported));
  for (let i = 0; i < 200; i++) {
    const asset = await api(`/api/assets/${seed.id}`);
    if (asset.thumbnail === "ready") break;
    assert.notEqual(asset.thumbnail, "failed");
    assert.ok(i < 199, "Seed thumbnail timeout");
    await delay(100);
  }
  await stop();
  // Copy the validated seed only while the service is stopped. The benchmark owns this new temporary library.
  const { stdout: seeded } = await exec(
    "python3",
    [
      "-c",
      String.raw`
import pathlib, sqlite3, json, uuid, sys
root=pathlib.Path(sys.argv[1])
assert root.parent.name.startswith('pimg-scale-') and root.name=='library'
db=sqlite3.connect(root/'.pimg/library.sqlite')
db.row_factory=sqlite3.Row
a=db.execute('SELECT * FROM assets').fetchall()
assert len(a)==1 and a[0]['name']=='scale-seed.png'
seed=dict(a[0]); thumb=dict(db.execute('SELECT * FROM thumbnail_cache').fetchone())
original=(root/seed['path']).read_bytes(); jpeg=(root/thumb['path']).read_bytes()
assert seed['ready']==1 and seed['thumbnail']=='ready'
groups=[]
for i in range(20):
    gid=str(uuid.uuid4()); name=f'Scale-{i:02}'
    (root/name).mkdir()
    db.execute('INSERT INTO groups VALUES (?,?,?,?)',(gid,name,name.lower(),name))
    groups.append((gid,name))
for i in range(1,10000):
    item=dict(seed); aid=str(uuid.uuid4()); gid,directory=groups[i%20]
    name=f'scale-{i:05}.png'; path=f'{directory}/{name}'
    (root/path).write_bytes(original)
    item.update(id=aid,name=name,path=path,group_id=gid,tags=json.dumps([f'tag-{i%40:02}']))
    columns=','.join(item); placeholders=','.join('?' for _ in item)
    db.execute(f'INSERT INTO assets ({columns}) VALUES ({placeholders})',tuple(item.values()))
    db.execute('INSERT INTO asset_locations VALUES (?,?,?)',(aid,gid,path))
    cached=thumb['path'].replace(seed['id'],aid)
    (root/cached).write_bytes(jpeg)
    db.execute('INSERT INTO thumbnail_cache(asset_id,path,bytes) VALUES (?,?,?)',(aid,cached,len(jpeg)))
assert db.execute('PRAGMA foreign_key_check').fetchall()==[]
assert db.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
db.commit(); db.close()
print(json.dumps({'assets':10000,'groups':groups,'originalBytes':len(original)*10000,'thumbnailBytes':len(jpeg)*10000}))
`,
      library,
    ],
    { maxBuffer: 1024 * 1024 },
  );
  report.fixtures = JSON.parse(seeded);
  await start();
  assert.equal((await api("/api/library")).total, 10000);
  const queries = [
    ["first-page", "/api/assets?limit=72", 10000],
    ["last-page", "/api/assets?limit=72&offset=9936", 10000],
    [
      "group",
      `/api/assets?group=${report.fixtures.groups[1][0]}&limit=72`,
      500,
    ],
    ["tag", "/api/assets?tag=tag-01&limit=72", 250],
    ["search", "/api/assets?q=scale-099&limit=72", 100],
    ["unorganized", "/api/assets?view=unorganized&limit=72", 1],
    ["summary", "/api/library", 10000],
  ];
  for (const [name, path, total] of queries) {
    const samples = [];
    for (let i = 0; i < 40; i++) {
      const began = performance.now();
      const value = await api(path);
      samples.push(performance.now() - began);
      assert.equal(value.total, total, name);
      if (value.items) assert.ok(value.items.length <= 72);
    }
    samples.sort((a, b) => a - b);
    report.queries.push({
      name,
      samples: samples.length,
      medianMs: samples[19],
      p95Ms: samples[37],
      maxMs: samples[39],
    });
  }
  browserServer = await chromium.launchServer({ headless: true });
  browser = await chromium.connect(browserServer.wsEndpoint());
  const page = await browser.newPage({
    viewport: { width: 1440, height: 900 },
  });
  if (diagnostics) cdp = await page.context().newCDPSession(page);
  const errors = [],
    originals = [],
    sizes = [];
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("request", (request) => {
    if (new URL(request.url()).pathname.endsWith("/original"))
      originals.push(request.url());
  });
  await sample("blank", page);
  await page.goto(base);
  await expect(page.locator(".result-count")).toHaveText("10000 个素材");
  await expect(page.locator(".pagination")).toContainText("1 / 139");
  for (let i = 0; i < pages; i++) {
    await expect(page.locator(".gallery-section")).toHaveAttribute(
      "aria-busy",
      "false",
    );
    await page.locator(".gallery-scroll").evaluate((element) => {
      element.scrollTop = element.scrollHeight;
    });
    // Compare actual visible decodes, not merely mounted or still-loading placeholders.
    await page.waitForFunction(
      () => {
        const root = document.querySelector(".gallery-scroll");
        if (!root) return false;
        const viewport = root.getBoundingClientRect();
        const visible = [...root.querySelectorAll(".asset-artwork")].filter(
          (el) => {
            const r = el.getBoundingClientRect();
            return (
              r.bottom > viewport.top &&
              r.top < viewport.bottom &&
              r.right > viewport.left &&
              r.left < viewport.right
            );
          },
        );
        return (
          visible.length > 0 &&
          visible.every((el) => {
            const image = el.querySelector("img");
            const canvas = el.querySelector("canvas");
            return image
              ? image.complete && image.naturalWidth > 0
              : canvas?.dataset.artworkState === "ready";
          })
        );
      },
      null,
      { timeout: 30000 },
    );
    await delay(80);
    const tiles = await page
      .getByRole("button", { name: /^查看 scale-/ })
      .count();
    assert.ok(tiles > 0 && tiles < 72, `Virtualized tile count: ${tiles}`);
    sizes.push(tiles);
    if (i % 5 === 0 || i === pages - 1) await sample(`page-${i + 1}`, page);
    if (i < pages - 1) {
      await page.getByRole("button", { name: "下一页", exact: true }).click();
      await expect(page.locator(".pagination")).toContainText(`${i + 2} / 139`);
    }
  }
  assert.deepEqual(errors, []);
  assert.equal(originals.length, 0, "Grid browsing must not request originals");
  report.browser = {
    pages,
    maxRenderedTiles: Math.max(...sizes),
    originalRequests: 0,
    pageErrors: errors,
    visibleThumbnailsDecodedBeforeEachSample: true,
  };
  if (diagnostics) {
    // Diagnostic only: distinguish retained app references from collectible objects.
    // Neither idle waiting nor forced GC constitutes a production memory guarantee.
    await delay(10000);
    await sample("after-10s-natural-idle", page);
    if (!naturalOnly) {
      await cdp.send("HeapProfiler.collectGarbage");
      await sample("after-diagnostic-gc", page);
    }
    report.gcScope = naturalOnly
      ? "No forced GC; natural idle only"
      : "Forced GC is test-only, after all natural browsing samples; not an app fix or a delivery memory gate";
  }
  report.passed = true;
} catch (error) {
  failure = error;
  report.passed = false;
  report.error = String(error);
} finally {
  await browser?.close();
  await browserServer?.close();
  await stop();
  await rm(root, { recursive: true, force: true });
  report.temporaryLibraryRemoved = true;
  await mkdir(resolve(reportPath, ".."), { recursive: true });
  await writeFile(reportPath, JSON.stringify(report, null, 2) + "\n");
}
if (failure) throw failure;
console.log(
  `PASS: 10000-asset query and ${pages}-page browser baseline; ${reportPath}`,
);
