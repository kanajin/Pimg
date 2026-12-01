import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdtempSync, readFileSync, rmSync, readdirSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
test("NAS source snapshot includes migrations and build inputs, excludes runtime data and refuses overwrite", () => {
  const work = mkdtempSync(join(tmpdir(), "pimg-source-"));
  const output = join(work, "snapshot");
  const script = join(root, "deploy/prepare-nas-source.mjs");
  try {
    execFileSync(process.execPath, [script, output], { cwd: root });
    const manifest = readFileSync(join(output, "SOURCE-INPUTS.sha256"), "utf8");
    const rows = manifest.trimEnd().split("\n");
    for (const row of rows) {
      const [hash, path] = row.split("  ");
      assert.match(path, /^source\//);
      assert.equal(
        createHash("sha256")
          .update(readFileSync(join(output, path)))
          .digest("hex"),
        hash,
      );
      assert.doesNotMatch(
        path,
        /(?:^|\/)(?:\.env[^/]*|\.cache|\.git|node_modules|target|secrets|tls)(?:\/|$)/,
      );
      assert.doesNotMatch(path, /apps\/desktop/);
    }
    const metadata = JSON.parse(
      readFileSync(join(output, "source.json"), "utf8"),
    );
    assert.equal(metadata.files, rows.length);
    assert.deepEqual(
      metadata.migrations.map((path) => path.split("/").at(-1)),
      readdirSync(join(root, "crates/server/migrations")).sort(),
    );
    assert.ok(
      rows.some((row) => row.endsWith("source/crates/server/src/previews.rs")),
    );
    assert.ok(
      rows.some((row) => row.endsWith("source/deploy/nas-certificates.sh")),
    );
    const retry = spawnSync(process.execPath, [script, output], {
      cwd: root,
      encoding: "utf8",
    });
    assert.notEqual(retry.status, 0);
    assert.match(retry.stderr, /EEXIST/);
    assert.equal(
      readFileSync(join(output, "SOURCE-INPUTS.sha256"), "utf8"),
      manifest,
    );
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
});
