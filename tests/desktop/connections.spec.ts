import { test, expect } from "@playwright/test";

// This suite verifies the bundled UI against an injected native bridge.
// Native URL/storage policy is covered by Rust; WebView2 still needs Windows.
test.beforeEach(async ({ page }) => {
  await page.addInitScript(() => {
    const state = { failSave: false, failOpen: false, opens: [] as string[] };
    Object.assign(window, {
      __PIMG_TEST__: state,
      __TAURI__: {
        core: {
          invoke: async (
            command: string,
            args: { id?: string; name?: string; address?: string } = {},
          ) => {
            const entries = JSON.parse(
              localStorage.getItem("test-connections") ?? "[]",
            );
            if (command === "list_connections") return entries;
            if (command === "open_connection") {
              if (state.failOpen) throw "无法连接素材库，请检查地址和证书";
              state.opens.push(args.id!);
              return;
            }
            if (state.failSave) throw "保存连接失败，已有配置未被清空";
            let saved = entries;
            if (command === "save_connection") {
              const entry = {
                id: args.id ?? crypto.randomUUID(),
                name: args.name,
                address: new URL(args.address!).href,
              };
              saved = args.id
                ? entries.map((item: { id: string }) =>
                    item.id === args.id ? entry : item,
                  )
                : [...entries, entry];
            } else if (command === "remove_connection") {
              saved = entries.filter(
                (item: { id: string }) => item.id !== args.id,
              );
            } else {
              throw new Error(`Unexpected command: ${command}`);
            }
            localStorage.setItem("test-connections", JSON.stringify(saved));
            return saved;
          },
        },
      },
    });
  });
});

test("save, switch with autosave, reload, open failure and remove", async ({
  page,
}, info) => {
  await page.goto("/");
  await page.getByLabel("连接名称").fill("家中局域网");
  await page.getByLabel("服务地址").fill("https://nas.example:8443");
  await page.getByRole("button", { name: "保存连接", exact: true }).click();
  await expect(page.locator(".connection")).toHaveCount(1);
  await page.getByRole("button", { name: "添加", exact: true }).click();
  await page.getByLabel("连接名称").fill("Tailscale");
  await page.getByLabel("服务地址").fill("https://tail.example:8443");
  await page.getByRole("button", { name: "保存连接", exact: true }).click();
  await page.getByLabel("连接名称").fill("公司访问");
  await page.getByRole("button", { name: /家中局域网 https/ }).click();
  await expect(
    page.getByRole("button", { name: /公司访问 https/ }),
  ).toBeVisible();
  await page.reload();
  await expect(page.locator(".connection")).toHaveCount(2);
  await page.getByRole("button", { name: "打开素材库", exact: true }).click();
  await expect(page.getByRole("status")).toContainText("素材窗口已打开");
  await page.evaluate(() => {
    (window as any).__PIMG_TEST__.failOpen = true;
  });
  await page.getByRole("button", { name: "打开素材库", exact: true }).click();
  await expect(page.getByRole("alert")).toContainText("检查地址和证书");
  await expect(page.getByLabel("服务地址")).toHaveValue(
    "https://nas.example:8443/",
  );
  await page.screenshot({ path: info.outputPath("connections.png") });
  await page.getByRole("button", { name: "移除这个连接" }).click();
  await page.getByRole("button", { name: "保留", exact: true }).click();
  await expect(page.locator(".connection")).toHaveCount(2);
  await page.getByRole("button", { name: "移除这个连接" }).click();
  await page.getByRole("button", { name: "移除连接", exact: true }).click();
  await expect(page.locator(".connection")).toHaveCount(1);
  await expect(page.getByRole("status")).toContainText("NAS 素材未改变");
});

test("failed autosave retains fields and current selection", async ({
  page,
}) => {
  await page.goto("/");
  await page.getByLabel("连接名称").fill("家中");
  await page.getByLabel("服务地址").fill("https://nas.example:8443");
  await page.getByRole("button", { name: "保存连接", exact: true }).click();
  await page.getByLabel("连接名称").fill("需要保留的修改");
  await page.evaluate(() => {
    (window as any).__PIMG_TEST__.failSave = true;
  });
  await page.getByRole("button", { name: "添加", exact: true }).click();
  await expect(page.getByRole("alert")).toContainText("已有配置未被清空");
  await expect(page.getByLabel("连接名称")).toHaveValue("需要保留的修改");
  await expect(page.locator(".connection[aria-current=true]")).toContainText(
    "家中",
  );
  await page.getByRole("button", { name: "放弃未保存修改" }).click();
  await expect(page.getByLabel("连接名称")).toHaveValue("家中");
});
