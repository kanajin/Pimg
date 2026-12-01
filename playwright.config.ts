import { defineConfig } from "@playwright/test";

const build = process.env.PIMG_TEST_SERVER
  ? ""
  : "cargo build --locked -p pimg-server && ";

export default defineConfig({
  testDir: "./tests/browser",
  workers: 1,
  timeout: 45_000,
  use: {
    baseURL: "http://127.0.0.1:4318",
    viewport: { width: 1440, height: 960 },
    trace: "retain-on-failure",
  },
  projects: [
    { name: "local", testMatch: "library.spec.ts" },
    {
      name: "authenticated",
      testMatch: "access.spec.ts",
      use: { baseURL: "https://localhost:4320", ignoreHTTPSErrors: true },
    },
  ],
  webServer: [
    {
      command: `${build}node tests/browser/server.mjs`,
      env: { CARGO_INCREMENTAL: "0" },
      url: "http://127.0.0.1:4318/api/health",
      reuseExistingServer: false,
      timeout: 120_000,
      gracefulShutdown: { signal: "SIGTERM", timeout: 10_000 },
    },
    {
      command: `${build}node tests/browser/server.mjs --authenticated`,
      env: { CARGO_INCREMENTAL: "0" },
      url: "https://localhost:4320/api/health",
      ignoreHTTPSErrors: true,
      reuseExistingServer: false,
      timeout: 120_000,
      gracefulShutdown: { signal: "SIGTERM", timeout: 10_000 },
    },
  ],
});
