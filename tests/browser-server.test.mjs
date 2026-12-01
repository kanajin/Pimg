import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { existsSync } from "node:fs";
import { setTimeout as delay } from "node:timers/promises";
import test from "node:test";

function start(overrides = {}, args = []) {
  const child = spawn(process.execPath, ["tests/browser/server.mjs", ...args], {
    env: { ...process.env, ...overrides },
    stdio: ["ignore", "pipe", "pipe"],
  });
  let output = "";
  child.stdout.on("data", (chunk) => {
    output += chunk;
  });
  child.stderr.on("data", (chunk) => {
    output += chunk;
  });
  const closed = new Promise((resolve) => child.on("close", resolve));
  return { child, closed, output: () => output };
}
function checkRemoved(output) {
  const path = output.match(/PIMG_TEST_DIRECTORY=([^\r\n]+)/)?.[1];
  assert.ok(path, output);
  assert.equal(existsSync(path), false, `Test directory leaked: ${path}`);
}

test(
  "local test service cleans its synthetic library after SIGTERM",
  { timeout: 20000 },
  async () => {
    const run = start({
      PIMG_PUBLIC_ORIGINS: "https://invalid.example",
      PIMG_ACCESS_KEY_FILE: "/must-not-read-parent-credentials",
    });
    try {
      let ready = false;
      for (let i = 0; i < 100; i++) {
        const response = await fetch("http://127.0.0.1:4318/api/health").catch(
          () => null,
        );
        if (response?.ok) {
          ready = true;
          break;
        }
        if (run.child.exitCode !== null) break;
        await delay(100);
      }
      assert.ok(ready, run.output());
    } finally {
      run.child.kill("SIGTERM");
      assert.equal(await run.closed, 0, run.output());
      checkRemoved(run.output());
    }
  },
);

test(
  "test service startup errors also remove the temporary directory",
  { timeout: 10000 },
  async () => {
    for (const [env, args] of [
      [{ PIMG_TEST_SERVER: "/missing-pimg-test-binary" }, []],
      [{ PATH: "/missing-test-tools" }, ["--authenticated"]],
    ]) {
      const run = start(env, args);
      assert.notEqual(await run.closed, 0);
      checkRemoved(run.output());
    }
  },
);
