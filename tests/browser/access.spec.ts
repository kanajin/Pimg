import { test, expect } from "@playwright/test";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
const key = "0123456789abcdef".repeat(4);

test("HTTPS login protects media and preserves drafts across expired sessions", async ({
  page,
  context,
}, info) => {
  await page.goto("/");
  await expect(
    page.getByRole("heading", { name: "连接你的素材库" }),
  ).toBeVisible();
  expect((await page.request.get("/api/library")).status()).toBe(401);
  expect(
    (
      await page.request.get("/api/assets/private/original", {
        headers: { range: "bytes=0-9" },
      })
    ).status(),
  ).toBe(401);
  await page.getByLabel("访问密钥").fill("wrong");
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await expect(page.getByRole("alert")).toContainText("访问密钥不正确");
  await page.screenshot({ path: info.outputPath("login.png") });
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "从第一份灵感开始" }),
  ).toBeVisible();
  const cookie = (await context.cookies()).find(
    (c) => c.name === "__Host-pimg-session",
  );
  expect(cookie).toMatchObject({
    secure: true,
    httpOnly: true,
    sameSite: "Strict",
    path: "/",
  });
  expect(await page.evaluate(() => document.cookie)).not.toContain(
    "pimg-session",
  );
  expect(await page.evaluate(() => JSON.stringify(localStorage))).not.toContain(
    key,
  );
  await page
    .getByLabel("选择导入文件")
    .setInputFiles("crates/server/tests/fixtures/sample.png");
  await expect(page.locator(".transfer-row.success")).toHaveCount(1);
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  await page.reload();
  const tile = page.getByRole("button", {
    name: "查看 sample.png",
    exact: true,
  });
  await expect(
    tile.locator('canvas[data-artwork-state="ready"], img'),
  ).toBeVisible();
  const imported = (await (await page.request.get("/api/assets")).json())
    .items[0];
  const ranged = await page.request.get(`/api/assets/${imported.id}/original`, {
    headers: { range: "bytes=0-15" },
  });
  expect(ranged.status()).toBe(206);
  expect((await ranged.body()).length).toBe(16);
  const otherOrigin = await page.request.get(
    "https://127.0.0.1:4320/api/auth/session",
  );
  expect(await otherOrigin.json()).toMatchObject({
    required: true,
    authenticated: false,
  });
  await tile.click();
  // Complete the new inspector thumbnail before revoking; this case targets the save request.
  await expect(
    page.locator('.detail-artwork canvas[data-artwork-state="ready"]'),
  ).toBeVisible();
  await page.getByLabel("标签", { exact: true }).fill("失效后保留");
  // Revoke the session outside the UI while the editor has a draft.
  expect(
    (
      await page.request.delete("/api/auth/session", {
        headers: { "x-pimg-request": "1" },
      })
    ).ok(),
  ).toBeTruthy();
  await page.getByRole("button", { name: "保存更改", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "连接你的素材库" }),
  ).toBeVisible();
  await expect(
    page.getByText("重新登录后可以继续保存刚才的修改；请勿刷新此页面。"),
  ).toBeVisible();
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "失效后保留",
  );
  await page.getByRole("button", { name: "保存更改", exact: true }).click();
  await expect
    .poll(
      async () =>
        (await (await page.request.get("/api/assets")).json()).items[0].tags,
    )
    .toEqual(["失效后保留"]);
  await page.getByLabel("标签", { exact: true }).fill("退出前自动保存");
  await page.getByRole("button", { name: "退出登录", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "连接你的素材库" }),
  ).toBeVisible();
  expect((await page.request.get("/api/library")).status()).toBe(401);
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await tile.click();
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "退出前自动保存",
  );
  await expect(page.locator(".local-badge")).toHaveText("已登录");
  await expect(page.locator(".sidebar-footer")).toContainText("localhost:4320");
  await page.screenshot({ path: info.outputPath("authenticated-library.png") });
});

test("expired session preserves video edit parameters and allows resubmission", async ({
  page,
}, info) => {
  const video = info.outputPath("session-draft.mp4");
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "testsrc2=size=160x120:rate=10",
    "-t",
    "1",
    "-c:v",
    "libx264",
    "-pix_fmt",
    "yuv420p",
    "-threads",
    "1",
    video,
  ]);
  await page.goto("/");
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await expect(page.locator(".local-badge")).toHaveText("已登录");
  const imported = await page.request.post("/api/import", {
    headers: { "x-pimg-request": "1" },
    multipart: {
      file: {
        name: "session-draft.mp4",
        mimeType: "video/mp4",
        buffer: readFileSync(video),
      },
    },
  });
  expect(imported.ok()).toBeTruthy();
  const source = (await imported.json()).asset;
  await page.reload();
  await page
    .getByRole("button", { name: "查看 session-draft.mp4", exact: true })
    .click();
  await page
    .getByRole("button", { name: "裁剪、拼接与压缩", exact: true })
    .click();
  const dialog = page.getByRole("dialog", { name: "编辑素材", exact: true });
  const fields = {
    "视频第1段开始（秒）": "0.2",
    "视频第1段结束（秒）": "0.8",
    "视频第1段裁剪宽度（%）": "50",
    "视频第1段左边距（%）": "25",
    "输出宽度（像素）": "80",
    "输出高度（像素）": "60",
  };
  for (const [label, value] of Object.entries(fields)) {
    await dialog.getByLabel(label).fill(value);
  }
  expect(
    (
      await page.request.delete("/api/auth/session", {
        headers: { "x-pimg-request": "1" },
      })
    ).ok(),
  ).toBeTruthy();
  const rejected = page.waitForResponse(
    (response) =>
      response.url().endsWith("/api/edits") &&
      response.request().method() === "POST",
  );
  await dialog
    .getByRole("button", { name: "提交视频编辑", exact: true })
    .click();
  expect((await rejected).status()).toBe(401);
  await expect(
    page.getByRole("heading", { name: "连接你的素材库" }),
  ).toBeVisible();
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await expect(dialog).toBeVisible();
  for (const [label, value] of Object.entries(fields)) {
    await expect(dialog.getByLabel(label)).toHaveValue(value);
  }
  await expect(dialog.getByLabel("编辑保存方式")).toHaveValue("new");
  await dialog
    .getByRole("button", { name: "提交视频编辑", exact: true })
    .click();
  await expect(
    dialog
      .getByRole("status")
      .filter({ hasText: "编辑已完成：session-draft.mp4" }),
  ).toBeVisible({ timeout: 30_000 });
  const listing = await (
    await page.request.get("/api/assets?kind=video&q=session-draft")
  ).json();
  expect(listing.items).toHaveLength(2);
  const saved = listing.items.find(
    (asset: { id: string }) => asset.id !== source.id,
  );
  expect(saved).toMatchObject({ width: 80, height: 60 });
  expect(saved.duration).toBeCloseTo(0.6, 1);
  expect(
    (await (await page.request.get(`/api/assets/${source.id}`)).json()).sha256,
  ).toBe(source.sha256);
  await page.screenshot({
    path: info.outputPath("session-draft-restored.png"),
  });
});

test("expired upload session restores its dialog and resumes only remaining chunks", async ({
  page,
}) => {
  const chunkSize = 4 * 1024 * 1024;
  const payload = Buffer.concat([
    readFileSync("crates/server/tests/fixtures/sample.png"),
    Buffer.alloc(chunkSize + 257, 53),
  ]);
  const file = {
    name: "session-resume.png",
    mimeType: "image/png",
    buffer: payload,
  };
  await page.goto("/");
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await expect(page.locator(".local-badge")).toHaveText("已登录");
  const before = await (await page.request.get("/api/assets")).json();
  let revoked = false;
  await page.route("**/api/uploads/*?offset=*", async (route) => {
    if (
      !revoked &&
      Number(new URL(route.request().url()).searchParams.get("offset")) > 0
    ) {
      revoked = true;
      // Let the real service reject the next chunk after revoking this test session.
      expect(
        (
          await page.request.delete("/api/auth/session", {
            headers: { "x-pimg-request": "1" },
          })
        ).ok(),
      ).toBeTruthy();
    }
    await route.continue();
  });
  const rejected = page.waitForResponse(
    (response) =>
      response.request().method() === "PUT" && response.status() === 401,
  );
  await page.getByLabel("选择导入文件").setInputFiles(file);
  await rejected;
  await expect(
    page.getByRole("heading", { name: "连接你的素材库" }),
  ).toBeVisible();
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "导入记录", exact: true });
  await expect(dialog).toBeVisible();
  const tasks = await (await page.request.get("/api/uploads")).json();
  const task = tasks.find((item: { name: string }) => item.name === file.name);
  expect(task.offset).toBe(chunkSize);
  await page.unroute("**/api/uploads/*?offset=*");
  const offsets: number[] = [];
  page.on("request", (request) => {
    if (
      request.method() === "PUT" &&
      request.url().includes(`/api/uploads/${task.id}?offset=`)
    )
      offsets.push(Number(new URL(request.url()).searchParams.get("offset")));
  });
  const choosing = page.waitForEvent("filechooser");
  await dialog
    .getByRole("button", { name: `继续上传 ${file.name}`, exact: true })
    .click();
  await (await choosing).setFiles(file);
  await expect(dialog.locator(".transfer-row.success")).toContainText(
    file.name,
  );
  expect(offsets).toEqual([chunkSize]);
  const after = await (await page.request.get("/api/assets")).json();
  expect(after.total).toBe(before.total + 1);
  const asset = after.items.find(
    (item: { name: string }) => item.name === file.name,
  );
  expect(
    await (await page.request.get(`/api/assets/${asset.id}/original`)).body(),
  ).toEqual(payload);
  const remaining = await (await page.request.get("/api/uploads")).json();
  expect(remaining.some((item: { id: string }) => item.id === task.id)).toBe(
    false,
  );
});

test("expired purge confirmation requires login and a fresh explicit submission", async ({
  page,
}) => {
  await page.goto("/");
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await expect(page.locator(".local-badge")).toHaveText("已登录");
  const headers = { "x-pimg-request": "1" };
  const imported = await page.request.post("/api/import", {
    headers,
    multipart: {
      file: {
        name: "session-purge.png",
        mimeType: "image/png",
        buffer: Buffer.concat([
          readFileSync("crates/server/tests/fixtures/sample.png"),
          Buffer.from("purge-auth-fixture"),
        ]),
      },
    },
  });
  expect(imported.ok()).toBe(true);
  const asset = (await imported.json()).asset;
  const trash = await page.request.post("/api/trash", {
    headers,
    data: { assets: [{ id: asset.id, version: asset.version }] },
  });
  expect(trash.ok()).toBe(true);
  await page.reload();
  await page.getByRole("button", { name: /^回收站/ }).click();
  await page
    .getByRole("checkbox", { name: "选择 session-purge.png", exact: true })
    .check();
  await page.getByRole("button", { name: "永久删除所选", exact: true }).click();
  const dialog = page.getByRole("dialog", {
    name: "永久删除素材",
    exact: true,
  });
  await dialog.getByLabel("输入“永久删除”确认").fill("永久删除");
  expect(
    (await page.request.delete("/api/auth/session", { headers })).ok(),
  ).toBe(true);
  const rejected = page.waitForResponse(
    (r) =>
      r.request().method() === "POST" &&
      r.url().includes("/api/trash/purges/") &&
      r.status() === 401,
  );
  await dialog
    .getByRole("button", { name: "确认永久删除", exact: true })
    .click();
  await rejected;
  await expect(
    page.getByRole("heading", { name: "连接你的素材库" }),
  ).toBeVisible();
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  await expect(dialog).toBeVisible();
  await expect(dialog.getByLabel("输入“永久删除”确认")).toHaveValue("永久删除");
  await expect(dialog.getByRole("status")).toContainText(
    "尚未确认，未删除文件",
  );
  const stillTrashed = await (
    await page.request.get("/api/assets?view=trash")
  ).json();
  expect(
    stillTrashed.items.some((a: { id: string }) => a.id === asset.id),
  ).toBe(true);
  const confirmed = page.waitForResponse(
    (r) =>
      r.request().method() === "POST" &&
      r.url().includes("/api/trash/purges/") &&
      r.status() === 202,
  );
  await dialog
    .getByRole("button", { name: "确认永久删除", exact: true })
    .click();
  await confirmed;
  await expect(dialog.getByRole("status")).toContainText("已删除 1 项");
});

test("expired thumbnail session recovers the canvas after login without reloading", async ({
  page,
}) => {
  test.setTimeout(120_000);
  await page.goto("/");
  await page.getByLabel("访问密钥").fill(key);
  const login = page.waitForResponse(
    (response) =>
      response.url().endsWith("/api/auth/session") &&
      response.request().method() === "POST",
  );
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  const response = await login;
  if (response.status() === 429) {
    // The shared test server limits all logins to ten per minute; honor its real cooldown.
    expect(response.headers()["retry-after"]).toBe("60");
    await expect(page.getByRole("alert")).toContainText("登录尝试过多");
    await page.waitForTimeout(60_000);
    await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  }
  await expect(page.locator(".local-badge")).toHaveText("已登录");
  const headers = { "x-pimg-request": "1" };
  const imported = await page.request.post("/api/import", {
    headers,
    multipart: {
      file: {
        name: "session-thumbnail.png",
        mimeType: "image/png",
        buffer: Buffer.concat([
          readFileSync("crates/server/tests/fixtures/sample.png"),
          Buffer.from("thumbnail-auth-fixture"),
        ]),
      },
    },
  });
  expect(imported.ok()).toBe(true);
  const asset = (await imported.json()).asset;
  await expect
    .poll(
      async () =>
        (await (await page.request.get(`/api/assets/${asset.id}`)).json())
          .thumbnail,
    )
    .toBe("ready");
  let revoked = false;
  await page.route(`**/api/assets/${asset.id}/thumbnail?**`, async (route) => {
    if (!revoked) {
      revoked = true;
      expect(
        (await page.request.delete("/api/auth/session", { headers })).ok(),
      ).toBe(true);
    }
    await route.continue();
  });
  const rejected = page.waitForResponse(
    (response) =>
      response.url().includes(`/assets/${asset.id}/thumbnail?`) &&
      response.status() === 401,
  );
  await page.reload();
  await rejected;
  await expect(
    page.getByRole("heading", { name: "连接你的素材库" }),
  ).toBeVisible();
  await page.getByLabel("访问密钥").fill(key);
  await page.getByRole("button", { name: "登录素材库", exact: true }).click();
  const tile = page.getByRole("button", {
    name: "查看 session-thumbnail.png",
    exact: true,
  });
  await expect(
    tile.locator('canvas[data-artwork-state="ready"]'),
  ).toBeVisible();
  expect(revoked).toBe(true);
});
