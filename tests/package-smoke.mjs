// Run against a built service bundle, from outside the source checkout and dev PATH.
import assert from "node:assert/strict";
import { spawn, execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";
const executable = resolve(process.argv[2] ?? "result-server/bin/pimg-server");
const root = mkdtempSync(join(tmpdir(), "pimg-package-smoke-"));
const fixture = readFileSync(
  join(
    dirname(fileURLToPath(import.meta.url)),
    "../crates/server/tests/fixtures/sample.png",
  ),
);
const video = join(root, "sample.mp4");
execFileSync("ffmpeg", [
  "-nostdin",
  "-v",
  "error",
  "-f",
  "lavfi",
  "-i",
  "color=c=blue:s=96x64:r=15",
  "-t",
  "1",
  "-c:v",
  "libx264",
  "-threads",
  "1",
  "-pix_fmt",
  "yuv420p",
  video,
]);
const env = {
  ...process.env,
  PATH: "/usr/bin:/bin",
  PIMG_LIBRARY: join(root, "library"),
  PIMG_BIND: "127.0.0.1",
  PIMG_PORT: "4321",
};
for (const name of [
  "PIMG_WEB_DIR",
  "PIMG_ACCESS_KEY_FILE",
  "PIMG_PUBLIC_ORIGINS",
])
  delete env[name];
const child = spawn(executable, [], {
  cwd: root,
  env,
  stdio: ["ignore", "pipe", "pipe"],
});
let output = "";
child.stdout.on("data", (v) => (output += v));
child.stderr.on("data", (v) => (output += v));
const stopped = new Promise((resolve) => child.on("close", resolve));
const base = "http://127.0.0.1:4321";
async function until(action) {
  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    if (child.exitCode !== null) throw new Error(`Service exited: ${output}`);
    try {
      const result = await action();
      if (result) return result;
    } catch {}
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`Smoke timeout: ${output}`);
}
try {
  await until(async () => (await fetch(`${base}/api/health`)).ok);
  const html = await (await fetch(base)).text();
  assert.match(html, /<title>Pimg/);
  const script = html.match(/src="([^"]+\.js)"/)[1];
  assert.equal((await fetch(base + script)).status, 200);
  for (const [name, bytes] of [
    ["sample.png", fixture],
    ["sample.mp4", readFileSync(video)],
  ]) {
    const form = new FormData();
    form.set("file", new Blob([bytes]), name);
    const response = await fetch(`${base}/api/import`, {
      method: "POST",
      headers: { "x-pimg-request": "1" },
      body: form,
    });
    const imported = await response.json();
    assert.equal(response.status, 200, JSON.stringify(imported));
    const id = imported.asset.id;
    const tagging = await fetch(`${base}/api/assets/tags`, {
      method: "POST",
      headers: { "x-pimg-request": "1", "content-type": "application/json" },
      body: JSON.stringify({
        assets: [{ id, version: imported.asset.version }],
        action: "add",
        tags: ["包外标签验证"],
      }),
    });
    assert.equal(tagging.status, 200);
    const tagged = await tagging.json();
    assert.equal(tagged.items[0].status, "updated");
    assert.deepEqual(tagged.items[0].asset.tags, ["包外标签验证"]);
    assert.deepEqual(tagged.items[0].asset.locations, imported.asset.locations);
    assert.equal(tagged.items[0].asset.sha256, imported.asset.sha256);
    await until(async () => {
      const asset = await (await fetch(`${base}/api/assets/${id}`)).json();
      if (asset.thumbnail === "failed") throw new Error(asset.media_error);
      return asset.thumbnail === "ready";
    });
    const thumb = await fetch(`${base}/api/assets/${id}/thumbnail`);
    assert.equal(thumb.status, 200);
    assert.match(thumb.headers.get("content-type"), /image\/jpeg/);
    assert.deepEqual(
      readFileSync(join(root, "library", imported.asset.path)),
      bytes,
    );
    const range = await fetch(`${base}/api/assets/${id}/original`, {
      headers: { range: "bytes=0-15" },
    });
    assert.equal(range.status, 206);
    assert.deepEqual(
      Buffer.from(await range.arrayBuffer()),
      bytes.subarray(0, 16),
    );
    if (name === "sample.mp4") {
      const endpoint = `${base}/api/assets/${id}/playback?content=${imported.asset.sha256}`;
      await until(async () => {
        const response = await fetch(endpoint, {
          method: "POST",
          headers: { "x-pimg-request": "1" },
        });
        if (response.status === 429) return false;
        assert.ok(response.ok);
        return true;
      });
      const ready = await until(async () => {
        const state = await (await fetch(endpoint)).json();
        return state.state === "ready" && state;
      });
      const playback = await fetch(base + ready.url, {
        headers: { range: "bytes=0-15" },
      });
      assert.equal(playback.status, 206);
      assert.equal(playback.headers.get("content-type"), "video/mp4");
      assert.equal((await playback.arrayBuffer()).byteLength, 16);
      assert.deepEqual(
        readFileSync(join(root, "library", imported.asset.path)),
        bytes,
      );
    }
  }
  const headers = { "x-pimg-request": "1", "content-type": "application/json" };
  const groupResponse = await fetch(`${base}/api/groups`, {
    method: "POST",
    headers,
    body: JSON.stringify({ name: "package-before" }),
  });
  assert.ok(groupResponse.ok);
  const group = await groupResponse.json();
  const listing = await (await fetch(`${base}/api/assets`)).json();
  const added = await fetch(`${base}/api/groups/${group.id}/assets`, {
    method: "POST",
    headers,
    body: JSON.stringify({ asset_ids: listing.items.map((a) => a.id) }),
  });
  assert.ok(added.ok);
  assert.ok(
    (await added.json()).items.every((item) => item.status === "added"),
  );
  const renamed = await fetch(`${base}/api/groups/${group.id}`, {
    method: "PATCH",
    headers,
    body: JSON.stringify({
      name: "package-after",
      expected_name: "package-before",
    }),
  });
  assert.ok(renamed.ok);
  for (const asset of listing.items) {
    const current = await (
      await fetch(`${base}/api/assets/${asset.id}`)
    ).json();
    assert.deepEqual(current.tags, asset.tags);
    assert.ok(
      current.locations.some((l) => l.path === `package-after/${asset.name}`),
    );
    assert.deepEqual(
      readFileSync(join(root, "library", "package-after", asset.name)),
      Buffer.from(
        await (
          await fetch(`${base}/api/assets/${asset.id}/original`)
        ).arrayBuffer(),
      ),
    );
  }
  const removed = await fetch(`${base}/api/groups/${group.id}`, {
    method: "DELETE",
    headers,
    body: JSON.stringify({ expected_name: "package-after" }),
  });
  assert.ok(removed.ok);
  for (const asset of listing.items) {
    const current = await (
      await fetch(`${base}/api/assets/${asset.id}`)
    ).json();
    assert.deepEqual(current.group_ids, []);
    assert.deepEqual(current.tags, asset.tags);
    assert.equal(current.path, `未分组/${asset.name}`);
    assert.equal(current.sha256, asset.sha256);
    assert.deepEqual(
      readFileSync(join(root, "library", current.path)),
      Buffer.from(
        await (
          await fetch(`${base}/api/assets/${asset.id}/original`)
        ).arrayBuffer(),
      ),
    );
  }
  const finalLive = await (await fetch(`${base}/api/assets`)).json();
  const trashed = await fetch(`${base}/api/trash`, {
    method: "POST",
    headers,
    body: JSON.stringify({
      assets: finalLive.items.map(({ id, version }) => ({ id, version })),
    }),
  });
  assert.ok(trashed.ok);
  assert.ok(
    (await trashed.json()).items.every((item) => item.status === "done"),
  );
  const preview = await fetch(`${base}/api/trash/purges`, {
    method: "POST",
    headers,
    body: JSON.stringify({ all: true }),
  });
  assert.ok(preview.ok);
  const plan = await preview.json();
  assert.equal(plan.total, 2);
  assert.equal(plan.state, "preview");
  const confirmed = await fetch(`${base}/api/trash/purges/${plan.id}`, {
    method: "POST",
    headers,
    body: JSON.stringify({ confirmation: "永久删除" }),
  });
  assert.equal(confirmed.status, 202);
  const complete = await until(async () => {
    const state = await (
      await fetch(`${base}/api/trash/purges/${plan.id}`)
    ).json();
    return state.state === "done" && state;
  });
  assert.equal(complete.deleted, 2);
  assert.equal(complete.failed, 0);
  const finalSummary = await (await fetch(`${base}/api/library`)).json();
  assert.equal(finalSummary.total, 0);
  assert.equal(finalSummary.trash_count, 0);
  assert.equal(finalSummary.cache_bytes, 0);
  for (const asset of finalLive.items) {
    assert.equal(
      (await fetch(`${base}/api/assets/${asset.id}/original`)).status,
      404,
    );
  }
  console.log(
    "PASS: bundle runs outside checkout/dev PATH; static UI, batch tags, physical group rename and deletion, PNG/MP4 probe, thumbnails, originals, compatibility generation, Range and confirmed background permanent purge verified.",
  );
} finally {
  child.kill("SIGTERM");
  const timer = setTimeout(() => child.kill("SIGKILL"), 5000);
  timer.unref();
  await stopped;
  clearTimeout(timer);
  rmSync(root, { recursive: true, force: true });
}
