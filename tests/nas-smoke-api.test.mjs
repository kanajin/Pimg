// Exercise the shipped smoke script's API section with a real packaged server.
// Docker lifecycle, TLS and backup remain separate VM/NAS acceptance gates.
import assert from "node:assert/strict";
import { spawn, execFile } from "node:child_process";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { createServer } from "node:net";
import { promisify } from "node:util";
import test from "node:test";

const exec = promisify(execFile);
const executable = resolve("result-server-organization/bin/pimg-server");
const shipped = await readFile("deploy/nas-smoke.sh", "utf8");
const start = shipped.indexOf('fixture="$base/source/');
const end = shipped.indexOf('"$docker" inspect ');
assert.ok(start > 0 && end > start);
const section = shipped.slice(start, end);

for (const extended of [false, true]) {
  test(
    `NAS smoke API section, extended=${extended}`,
    { timeout: 90000 },
    async () => {
      const root = await mkdtemp(join(tmpdir(), "pimg-nas-smoke-api-"));
      let child, stopped;
      try {
        const runtime = join(root, "runtime");
        await mkdir(runtime);
        await mkdir(join(root, "deployment"));
        await mkdir(join(root, "source/crates/server/tests/fixtures"), {
          recursive: true,
        });
        await writeFile(
          join(root, "source/crates/server/tests/fixtures/sample.png"),
          await readFile("crates/server/tests/fixtures/sample.png"),
        );
        await exec("vips", [
          "black",
          join(root, "deployment/preview-sample.png"),
          "4096",
          "2048",
        ]);
        const listener = createServer();
        await new Promise((resolve, reject) => {
          listener.once("error", reject);
          listener.listen(0, "127.0.0.1", resolve);
        });
        const port = listener.address().port;
        await new Promise((resolve) => listener.close(resolve));
        const env = {
          ...process.env,
          PIMG_BIND: "127.0.0.1",
          PIMG_PORT: String(port),
          PIMG_LIBRARY: join(runtime, "library"),
        };
        for (const key of [
          "PIMG_ACCESS_KEY_FILE",
          "PIMG_PUBLIC_ORIGINS",
          "PIMG_WEB_DIR",
        ])
          delete env[key];
        child = spawn(executable, [], { cwd: root, env, stdio: "ignore" });
        stopped = new Promise((resolve) => child.once("close", resolve));
        let spawnError;
        child.once("error", (error) => {
          spawnError = error;
        });
        const url = `http://127.0.0.1:${port}`;
        let ready = false;
        for (let attempt = 0; attempt < 100; attempt++) {
          if (spawnError) throw spawnError;
          assert.equal(
            child.exitCode,
            null,
            "packaged server exited before readiness",
          );
          try {
            ready = (
              await fetch(`${url}/api/health`, {
                signal: AbortSignal.timeout(1000),
              })
            ).ok;
          } catch {}
          if (ready) break;
          await new Promise((resolve) => setTimeout(resolve, 100));
        }
        assert.ok(ready, "packaged server became ready");
        await exec(
          "sh",
          [
            "-eu",
            "-c",
            `
base=$1
runtime=$2
url=$3
extended=$4
http() { curl --silent --show-error --max-time 15 "$@"; }
auth() { http --fail -H 'x-pimg-request: 1' "$@"; }
${section}`,
            "nas-smoke-api",
            root,
            runtime,
            url,
            String(extended),
          ],
          { timeout: 60000 },
        );
        if (extended) {
          for (const [field, expected] of [
            ["width", "2048"],
            ["height", "1024"],
          ]) {
            assert.equal(
              (
                await exec("vipsheader", [
                  "-f",
                  field,
                  join(runtime, "preview.jpg"),
                ])
              ).stdout.trim(),
              expected,
            );
          }
        }
      } finally {
        if (child && child.exitCode === null && child.signalCode === null) {
          child.kill("SIGTERM");
          const timer = setTimeout(() => child.kill("SIGKILL"), 5000);
          await stopped;
          clearTimeout(timer);
        }
        await rm(root, { recursive: true, force: true });
      }
    },
  );
}
