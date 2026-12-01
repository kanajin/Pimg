import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "./tests/desktop",
  workers: 1,
  use: {
    baseURL: "http://127.0.0.1:4322",
    viewport: { width: 820, height: 620 },
    trace: "retain-on-failure",
  },
  webServer: {
    command: "node tests/desktop/server.mjs",
    url: "http://127.0.0.1:4322",
    reuseExistingServer: false,
  },
});
