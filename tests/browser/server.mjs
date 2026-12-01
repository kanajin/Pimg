// Own the synthetic library and remove it only after every service has exited.
import { spawn, execFileSync } from "node:child_process";
import { mkdtempSync, writeFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const authenticated = process.argv.includes("--authenticated");
const root = mkdtempSync(join(tmpdir(), "pimg-browser-server-"));
console.log(`PIMG_TEST_DIRECTORY=${root}`);
const children = [];
let stopping = false;
let failed = false;
let timeout;
function stop() {
  if (stopping) return;
  stopping = true;
  for (const child of children) child.kill("SIGTERM");
  timeout = setTimeout(() => {
    for (const child of children) {
      if (child.exitCode === null && child.signalCode === null)
        child.kill("SIGKILL");
    }
  }, 5000);
  timeout.unref();
}
process.on("SIGTERM", stop);
process.on("SIGINT", stop);
try {
  const origins = "https://localhost:4320, https://127.0.0.1:4320";
  const key = join(root, "access.key");
  if (authenticated) {
    // Public synthetic credential for this temporary loopback service only.
    writeFileSync(key, "0123456789abcdef".repeat(4), { mode: 0o600 });
    execFileSync(
      "openssl",
      [
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        join(root, "tls.key"),
        "-out",
        join(root, "tls.crt"),
        "-days",
        "1",
        "-subj",
        "/CN=localhost",
        "-addext",
        "subjectAltName=DNS:localhost,IP:127.0.0.1",
      ],
      { stdio: "ignore" },
    );
  }
  const environment = {
    ...process.env,
    PIMG_LIBRARY: join(root, "library"),
    PIMG_BIND: "127.0.0.1",
    PIMG_PORT: authenticated ? "4319" : "4318",
  };
  delete environment.PIMG_PUBLIC_ORIGINS;
  delete environment.PIMG_ACCESS_KEY_FILE;
  if (authenticated) {
    environment.PIMG_PUBLIC_ORIGINS = origins;
    environment.PIMG_ACCESS_KEY_FILE = key;
  }
  children.push(
    spawn(process.env.PIMG_TEST_SERVER || "target/debug/pimg-server", [], {
      stdio: "inherit",
      env: environment,
    }),
  );
  if (authenticated) {
    children.push(
      spawn(
        "caddy",
        ["run", "--config", "deploy/Caddyfile", "--adapter", "caddyfile"],
        {
          stdio: "inherit",
          env: {
            ...process.env,
            XDG_CONFIG_HOME: join(root, "config"),
            XDG_DATA_HOME: join(root, "data"),
            PIMG_PUBLIC_ORIGINS: origins,
            PIMG_TLS_CERT: join(root, "tls.crt"),
            PIMG_TLS_KEY: join(root, "tls.key"),
            PIMG_UPSTREAM: "127.0.0.1:4319",
            PIMG_PROXY_BIND: "127.0.0.1",
          },
        },
      ),
    );
  }
  await Promise.all(
    children.map(
      (child) =>
        new Promise((resolve) => {
          child.on("error", (error) => {
            console.error(error.message);
            failed = true;
            stop();
          });
          child.on("close", () => {
            if (!stopping) {
              failed = true;
              stop();
            }
            resolve();
          });
        }),
    ),
  );
} finally {
  clearTimeout(timeout);
  rmSync(root, { recursive: true, force: true });
}
process.exitCode = failed ? 1 : 0;
