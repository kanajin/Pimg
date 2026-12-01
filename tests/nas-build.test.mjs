import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import {
  mkdtemp,
  mkdir,
  readFile,
  rm,
  symlink,
  writeFile,
} from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import test from "node:test";

const checksum = (bytes, name) =>
  `${createHash("sha256").update(bytes).digest("hex")}  ${name}\n`;

test("NAS build preflight selects a verified snapshot and rejects invalid inputs without Docker", async () => {
  const root = await mkdtemp(join(tmpdir(), "pimg-nas-build-check-"));
  try {
    // Redirect only the fixed test directory. Check-only mode must not invoke Docker or require root.
    const original = await readFile("deploy/nas-build.sh", "utf8");
    assert.ok(original.includes("base=/volume1/docker/pimg-test\n"));
    const script = original.replace(
      "base=/volume1/docker/pimg-test\n",
      `base='${root.replaceAll("'", "'\\''")}'\n`,
    );
    const runner = join(root, "nas-build.sh");
    await writeFile(runner, script);
    await writeFile(
      join(root, "PIMG-TEST-DIRECTORY.txt"),
      "synthetic preflight fixture\n",
    );
    const inner = "source/deploy/build-in-container.sh";
    await mkdir(join(root, "source/deploy"), { recursive: true });
    await writeFile(join(root, inner), "old snapshot\n");
    await writeFile(
      join(root, "BUILD-INPUTS.sha256"),
      checksum(script, "nas-build.sh") + checksum("old snapshot\n", inner),
    );
    const name = "source-v9-test";
    await mkdir(join(root, name, "source/deploy"), { recursive: true });
    await writeFile(join(root, name, inner), "new snapshot\n");
    await writeFile(
      join(root, name, "SOURCE-INPUTS.sha256"),
      checksum("new snapshot\n", inner),
    );
    const check = (...args) =>
      execFileSync("sh", [runner, "--check-inputs", ...args], {
        encoding: "utf8",
        stdio: ["ignore", "pipe", "pipe"],
      });
    assert.match(check(), new RegExp("Verified build source: .*?/source\\n$"));
    assert.ok(
      check(name).endsWith(`Verified build source: ${root}/${name}/source\n`),
    );
    for (const bad of [
      "../source-v9-test",
      "source-v9-test/../source",
      "source-v9-test,readonly",
      "source-TEST",
      "missing",
    ])
      assert.throws(() => check(bad));
    assert.throws(() => check(name, "extra"));
    await writeFile(join(root, name, inner), "tampered\n");
    assert.throws(() => check(name));
    assert.match(
      check(),
      /Verified build source:/,
      "The old inputs remain usable",
    );
    await writeFile(join(root, name, inner), "new snapshot\n");
    await writeFile(join(root, name, "source/unlisted.txt"), "extra");
    assert.throws(() => check(name));
    await rm(join(root, name, "source/unlisted.txt"));
    await symlink(join(root, "source"), join(root, name, "source/extra-link"));
    assert.throws(() => check(name));
    await rm(join(root, name, "source/extra-link"));
    await symlink(join(root, name), join(root, "source-linked"));
    assert.throws(() => check("source-linked"));
    assert.equal(await readFile(join(root, inner), "utf8"), "old snapshot\n");
    assert.ok(check(name).includes("Verified build source:"));
    // A successful check must not create build runs or outputs.
    const { readdir } = await import("node:fs/promises");
    assert.equal(
      (await readdir(root)).filter((name) => name.startsWith("build-")).length,
      0,
    );
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});
