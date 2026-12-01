import { test, expect, type ElementHandle } from "@playwright/test";
import { deflateSync } from "node:zlib";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";

// Synthetic fixtures only; no personal media enters tests or screenshots.
function png(seed: number) {
  function chunk(type: string, content: Buffer) {
    const payload = Buffer.concat([Buffer.from(type), content]);
    let crc = 0xffffffff;
    for (const byte of payload) {
      crc ^= byte;
      for (let i = 0; i < 8; i++)
        crc = (crc >>> 1) ^ (crc & 1 ? 0xedb88320 : 0);
    }
    const length = Buffer.alloc(4);
    length.writeUInt32BE(content.length);
    const check = Buffer.alloc(4);
    check.writeUInt32BE((crc ^ 0xffffffff) >>> 0);
    return Buffer.concat([length, payload, check]);
  }
  const width = 320,
    height = 240;
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header[8] = 8;
  header[9] = 2;
  const pixels = Buffer.alloc((width * 3 + 1) * height);
  for (let y = 0; y < height; y++)
    for (let x = 0; x < width; x++) {
      const offset = y * (width * 3 + 1) + x * 3 + 1;
      pixels[offset] = (70 + x / 3 + seed * 37) % 255;
      pixels[offset + 1] = (100 + y / 2 + seed * 19) % 255;
      pixels[offset + 2] = (170 + x / 6 - y / 5 + seed * 29) % 255;
    }
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    chunk("IHDR", header),
    chunk("IDAT", deflateSync(pixels)),
    chunk("IEND", Buffer.alloc(0)),
  ]);
}

test("import, thumbnail, group, tags, duplicate, preview and reload", async ({
  page,
}, info) => {
  const errors: string[] = [];
  page.on("pageerror", (error) => errors.push(error.message));
  await page.goto("/");
  await expect(
    page.getByRole("heading", { name: "从第一份灵感开始" }),
  ).toBeVisible();
  await page.screenshot({ path: info.outputPath("empty-library.png") });
  await page.getByRole("button", { name: "新建分组", exact: true }).click();
  await page.getByLabel("分组名称").fill("旅行测试");
  await page.getByRole("button", { name: "创建分组", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "旅行测试", exact: true }),
  ).toBeVisible();
  await page.getByLabel("选择导入文件").setInputFiles(
    Array.from({ length: 9 }, (_, i) => ({
      name: `色彩样本-${i + 1}.png`,
      mimeType: "image/png",
      buffer: png(i),
    })),
  );
  await expect(page.locator(".transfer-row.success")).toHaveCount(9, {
    timeout: 30_000,
  });
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  const tile = page.getByRole("button", {
    name: "查看 色彩样本-1.png",
    exact: true,
  });
  await expect(
    tile.locator('canvas[data-artwork-state="ready"], img'),
  ).toBeVisible({ timeout: 30_000 });
  await tile.click();
  await page.getByLabel("标签", { exact: true }).fill("海边，夏天");
  const dialogs: string[] = [];
  page.on("dialog", async (dialog) => {
    dialogs.push(dialog.message());
    await dialog.dismiss();
  });
  await page
    .getByRole("button", { name: "查看 色彩样本-2.png", exact: true })
    .click();
  await expect(page.locator(".inspector h2")).toHaveText("色彩样本-2.png");
  await tile.click();
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "海边，夏天",
  );
  expect(dialogs).toEqual([]);
  await expect(page.locator(".file-facts")).toContainText("320 × 240");
  await expect(
    page.getByRole("button", { name: "已保存", exact: true }),
  ).toBeDisabled();
  await page.getByRole("checkbox", { name: "旅行测试", exact: true }).uncheck();
  await page.getByRole("button", { name: "保存更改", exact: true }).click();
  await expect(page.locator(".file-facts")).toContainText(
    "未分组/色彩样本-1.png",
  );
  await page.getByRole("button", { name: /^全部素材/ }).click();
  await page.getByLabel("搜索素材").fill("海边");
  await expect(page.locator(".asset-card")).toHaveCount(1);
  await page.reload();
  await page
    .getByRole("button", { name: "查看 色彩样本-1.png", exact: true })
    .click();
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "海边，夏天",
  );
  await page.getByRole("button", { name: "打开预览", exact: true }).click();
  await expect(
    page.locator(
      '.preview-stage :is(canvas[data-artwork-state="ready"], img):visible',
    ),
  ).toBeVisible();
  await page.getByRole("button", { name: "加载原图", exact: true }).click();
  await expect(page.locator(".preview-stage img")).toHaveAttribute(
    "src",
    /\/original\?content=[a-f0-9]{64}$/,
  );
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await page.getByLabel("选择导入文件").setInputFiles({
    name: "改过名.png",
    mimeType: "image/png",
    buffer: png(0),
  });
  await expect(page.locator(".transfer-row.duplicate")).toContainText(
    "未分组/色彩样本-1.png",
  );
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  await page
    .getByRole("button", { name: "查看 色彩样本-1.png", exact: true })
    .click();
  await expect(
    page.locator('.asset-artwork :is(canvas[data-artwork-state="ready"], img)'),
  ).toHaveCount(9, {
    timeout: 30_000,
  });
  await page.locator(".inspector").evaluate((element) => {
    element.scrollTop = 0;
  });
  await page.screenshot({ path: info.outputPath("library-desktop.png") });
  expect(errors).toEqual([]);
});

test("rejected media explains the error and the next valid import still works", async ({
  page,
}, info) => {
  await page.goto("/");
  const before = await (await page.request.get("/api/assets")).json();
  await page.getByLabel("选择导入文件").setInputFiles([
    {
      name: "伪装图片.jpg",
      mimeType: "image/jpeg",
      buffer: Buffer.from("<svg><script/></svg>"),
    },
    { name: "正常检查.png", mimeType: "image/png", buffer: png(20) },
  ]);
  await expect(page.locator(".transfer-row.error")).toContainText(
    "文件内容与扩展名不符",
  );
  await expect(page.locator(".transfer-row.success")).toHaveCount(1);
  const after = await (await page.request.get("/api/assets")).json();
  expect(after.total).toBe(before.total + 1);
  await page.screenshot({ path: info.outputPath("media-validation.png") });
});

test("audio/video playback and narrow layout", async ({ page }, info) => {
  const video = info.outputPath("sample.mp4");
  const audio = info.outputPath("sample.wav");
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "testsrc=size=320x180:rate=10",
    "-t",
    "1",
    "-c:v",
    "libx264",
    "-pix_fmt",
    "yuv420p",
    "-movflags",
    "+faststart",
    video,
  ]);
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "sine=frequency=440:duration=1",
    audio,
  ]);
  await page.goto("/");
  await page.getByLabel("选择导入文件").setInputFiles([
    {
      name: "测试短片.mp4",
      mimeType: "video/mp4",
      buffer: readFileSync(video),
    },
    {
      name: "测试音频.wav",
      mimeType: "audio/wav",
      buffer: readFileSync(audio),
    },
  ]);
  await expect(page.locator(".transfer-row.success")).toHaveCount(2);
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  const videoTile = page.getByRole("button", {
    name: "查看 测试短片.mp4",
    exact: true,
  });
  await expect(
    videoTile.locator('canvas[data-artwork-state="ready"], img'),
  ).toBeVisible({ timeout: 30_000 });
  await videoTile.dblclick();
  await expect
    .poll(() =>
      page.locator("video").evaluate((el: HTMLVideoElement) => el.readyState),
    )
    .toBeGreaterThanOrEqual(1);
  await page.locator("video").evaluate((el: HTMLVideoElement) => {
    el.muted = true;
    return el.play();
  });
  await expect
    .poll(() =>
      page.locator("video").evaluate((el: HTMLVideoElement) => el.currentTime),
    )
    .toBeGreaterThan(0);
  await page.keyboard.press("Escape");
  await page
    .getByRole("button", { name: "查看 测试音频.wav", exact: true })
    .dblclick();
  await expect
    .poll(() =>
      page.locator("audio").evaluate((el: HTMLAudioElement) => el.readyState),
    )
    .toBeGreaterThanOrEqual(1);
  await page.keyboard.press("Escape");
  await page.getByRole("button", { name: "关闭详情", exact: true }).click();
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(
    page.getByRole("button", { name: "导入素材", exact: true }),
  ).toBeVisible();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await page.screenshot({ path: info.outputPath("library-mobile.png") });
});

test("multiple physical groups share one asset and preserve the last copy", async ({
  page,
}, info) => {
  await page.goto("/");
  const before = await (await page.request.get("/api/assets")).json();
  await page.getByRole("button", { name: "新建分组", exact: true }).click();
  await page.getByLabel("分组名称").fill("多组收藏");
  await page.getByRole("button", { name: "创建分组", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "多组收藏", exact: true }),
  ).toBeVisible();
  await page.getByRole("button", { name: /^全部素材/ }).click();
  await page
    .getByRole("button", { name: "查看 色彩样本-1.png", exact: true })
    .click();
  for (const name of ["旅行测试", "多组收藏"]) {
    await page.getByRole("checkbox", { name, exact: true }).check();
  }
  await page.getByRole("button", { name: "保存更改", exact: true }).click();
  await expect(page.locator(".file-facts")).toContainText(
    "旅行测试/色彩样本-1.png",
  );
  await expect(page.locator(".file-facts")).toContainText(
    "多组收藏/色彩样本-1.png",
  );
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "海边，夏天",
  );
  const after = await (await page.request.get("/api/assets")).json();
  expect(after.total).toBe(before.total);
  await page.reload();
  await page
    .getByRole("button", { name: "查看 色彩样本-1.png", exact: true })
    .click();
  await expect(
    page.getByRole("checkbox", { name: "多组收藏", exact: true }),
  ).toBeChecked();
  await expect(
    page.getByRole("checkbox", { name: "旅行测试", exact: true }),
  ).toBeChecked();
  await page.screenshot({ path: info.outputPath("multiple-groups.png") });
  await page.getByRole("checkbox", { name: "旅行测试", exact: true }).uncheck();
  await page.getByRole("button", { name: "保存更改", exact: true }).click();
  await expect(page.locator(".file-facts")).not.toContainText("旅行测试/");
  await expect(page.locator(".file-facts")).toContainText(
    "多组收藏/色彩样本-1.png",
  );
  await page.getByRole("checkbox", { name: "多组收藏", exact: true }).uncheck();
  await page.getByRole("button", { name: "保存更改", exact: true }).click();
  await expect(page.locator(".file-facts")).toContainText(
    "未分组/色彩样本-1.png",
  );
  await page.getByRole("button", { name: "打开预览", exact: true }).click();
  await page.getByRole("button", { name: "加载原图", exact: true }).click();
  await expect
    .poll(() =>
      page
        .locator(".preview-stage img")
        .evaluate((el: HTMLImageElement) => el.naturalWidth),
    )
    .toBe(320);
});

test("network interruption survives reload and resumes from the acknowledged chunk", async ({
  page,
}, info) => {
  const chunkSize = 4 * 1024 * 1024;
  const payload = Buffer.concat([png(30), Buffer.alloc(chunkSize + 257, 41)]);
  const file = { name: "断线续传.png", mimeType: "image/png", buffer: payload };
  await page.goto("/");
  const before = await (await page.request.get("/api/assets")).json();
  await page.route("**/api/uploads/*?offset=*", async (route) => {
    if (Number(new URL(route.request().url()).searchParams.get("offset")) > 0)
      await route.abort("connectionfailed");
    else await route.continue();
  });
  await page.getByLabel("选择导入文件").setInputFiles(file);
  await expect(page.locator(".transfer-row.error")).toContainText(
    "上传进度保留",
  );
  const tasks = await (await page.request.get("/api/uploads")).json();
  const task = tasks.find((item: { name: string }) => item.name === file.name);
  expect(task.offset).toBe(chunkSize);
  await page.reload();
  await page.getByRole("button", { name: /^传输/ }).click();
  await expect(
    page.getByRole("button", { name: `继续上传 ${file.name}`, exact: true }),
  ).toBeVisible();
  await page.screenshot({ path: info.outputPath("resume-after-reload.png") });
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
  await page
    .getByRole("button", { name: `继续上传 ${file.name}`, exact: true })
    .click();
  await (await choosing).setFiles(file);
  await expect(page.locator(".transfer-row.success")).toContainText(file.name);
  expect(offsets).toEqual([chunkSize]);
  const after = await (await page.request.get("/api/assets")).json();
  expect(after.total).toBe(before.total + 1);
  const asset = after.items.find(
    (item: { name: string }) => item.name === file.name,
  );
  const original = await page.request.get(`/api/assets/${asset.id}/original`);
  expect(await original.body()).toEqual(payload);
});

test("lost completion response reuses its receipt instead of publishing twice", async ({
  page,
}) => {
  const file = {
    name: "完成确认丢失.png",
    mimeType: "image/png",
    buffer: png(31),
  };
  await page.goto("/");
  const before = await (await page.request.get("/api/assets")).json();
  await page.route("**/api/uploads/*/complete", async (route) => {
    await route.fetch(); // The service commits, but the browser never receives the response.
    await route.abort("connectionfailed");
  });
  await page.getByLabel("选择导入文件").setInputFiles(file);
  await expect(page.locator(".transfer-row.error")).toContainText(file.name);
  await page.unroute("**/api/uploads/*/complete");
  await page.reload();
  let chunks = 0;
  page.on("request", (request) => {
    if (request.method() === "PUT") chunks++;
  });
  await page.getByLabel("选择导入文件").setInputFiles(file);
  await expect(page.locator(".transfer-row.success")).toContainText(file.name);
  expect(chunks).toBe(0);
  const after = await (await page.request.get("/api/assets")).json();
  expect(after.total).toBe(before.total + 1);
});

test("pause and cancel discard only unfinished upload data", async ({
  page,
}) => {
  const file = {
    name: "暂停并取消.png",
    mimeType: "image/png",
    buffer: Buffer.concat([png(32), Buffer.alloc(4 * 1024 * 1024, 42)]),
  };
  let intercepted = false;
  let release: () => void = () => {};
  await page.goto("/");
  const before = await (await page.request.get("/api/assets")).json();
  await page.route("**/api/uploads/*?offset=*", async (route) => {
    if (Number(new URL(route.request().url()).searchParams.get("offset")) > 0) {
      intercepted = true;
      await new Promise<void>((resolve) => {
        release = resolve;
      });
      await route.abort().catch(() => {});
    } else await route.continue();
  });
  await page.getByLabel("选择导入文件").setInputFiles(file);
  await expect.poll(() => intercepted).toBe(true);
  await page.getByRole("button", { name: "暂停当前上传", exact: true }).click();
  release();
  await expect(page.locator(".transfer-row.error")).toContainText("已暂停");
  await page
    .getByRole("button", { name: `取消上传 ${file.name}`, exact: true })
    .click();
  await expect(
    page.getByRole("button", { name: `继续上传 ${file.name}`, exact: true }),
  ).toHaveCount(0);
  const pending = await (await page.request.get("/api/uploads")).json();
  expect(
    pending.some((task: { name: string }) => task.name === file.name),
  ).toBe(false);
  expect((await (await page.request.get("/api/assets")).json()).total).toBe(
    before.total,
  );
});

test("selection autosaves groups and tags, coalesces fast navigation, and retains failed edits", async ({
  page,
}) => {
  await page.goto("/");
  const dialogs: string[] = [];
  page.on("dialog", async (dialog) => {
    dialogs.push(dialog.message());
    await dialog.dismiss();
  });
  const tile = (number: number) =>
    page.getByRole("button", {
      name: `查看 色彩样本-${number}.png`,
      exact: true,
    });
  await tile(2).click();
  await page.getByRole("checkbox", { name: "多组收藏", exact: true }).check();
  await page.getByLabel("标签", { exact: true }).fill("切换自动保存");
  let saves = 0;
  let release: () => void = () => {};
  await page.route("**/api/assets/*", async (route) => {
    if (route.request().method() !== "PATCH") {
      await route.continue();
      return;
    }
    saves++;
    await new Promise<void>((resolve) => {
      release = resolve;
    });
    await route.continue();
  });
  await tile(3).click();
  await expect.poll(() => saves).toBe(1);
  await tile(4).click();
  await expect(page.getByLabel("标签", { exact: true })).toBeDisabled();
  release();
  await expect(page.locator(".inspector h2")).toHaveText("色彩样本-4.png");
  expect(saves).toBe(1);
  await page.unroute("**/api/assets/*");
  await tile(2).click();
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "切换自动保存",
  );
  await expect(
    page.getByRole("checkbox", { name: "多组收藏", exact: true }),
  ).toBeChecked();
  await page.reload();
  await tile(2).click();
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "切换自动保存",
  );
  await page.getByLabel("标签", { exact: true }).fill("失败也不能丢失");
  await page.route("**/api/assets/*", async (route) => {
    if (route.request().method() === "PATCH")
      await route.fulfill({ status: 409, json: { error: "测试版本冲突" } });
    else await route.continue();
  });
  await tile(3).click();
  await expect(page.locator(".form-error")).toContainText("修改已保留");
  await expect(page.locator(".inspector h2")).toHaveText("色彩样本-2.png");
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "失败也不能丢失",
  );
  await page.unroute("**/api/assets/*");
  await tile(3).click();
  await expect(page.locator(".inspector h2")).toHaveText("色彩样本-3.png");
  await tile(2).click();
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "失败也不能丢失",
  );
  // Double-clicking the edited asset must keep the newly saved version in its inspector.
  await page.getByLabel("标签", { exact: true }).fill("预览前也保存");
  await tile(2).dblclick();
  await expect(page.getByRole("dialog")).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "预览前也保存",
  );
  await page.getByLabel("标签", { exact: true }).fill("关闭详情保存");
  await page.getByRole("button", { name: "关闭详情", exact: true }).click();
  await expect(page.locator(".inspector h2")).toHaveText("细节，让素材更好找");
  await tile(2).click();
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "关闭详情保存",
  );
  expect(dialogs).toEqual([]);
});

test("multi-select drag adds a group to every selected asset without moving originals", async ({
  page,
}, info) => {
  await page.goto("/");
  await page.getByRole("button", { name: "新建分组", exact: true }).click();
  await page.getByLabel("分组名称").fill("批量收藏");
  await page.getByRole("button", { name: "创建分组", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "批量收藏", exact: true }),
  ).toBeVisible();
  await page.getByRole("button", { name: /^全部素材/ }).click();
  const before = await (await page.request.get("/api/assets")).json();
  const names = ["色彩样本-3.png", "色彩样本-4.png"];
  const oldAssets = before.items.filter((asset: { name: string }) =>
    names.includes(asset.name),
  );
  for (const name of names)
    await page
      .getByRole("checkbox", { name: `选择 ${name}`, exact: true })
      .check();
  await expect(
    page.getByRole("heading", { name: "已选择 2 个素材", exact: true }),
  ).toBeVisible();
  const target = page.getByRole("button", { name: /^批量收藏/ });
  await page
    .getByRole("button", { name: "查看 色彩样本-3.png", exact: true })
    .dragTo(target);
  await expect(page.locator(".batch-notice")).toContainText("新增 2 项");
  const after = await (await page.request.get("/api/assets")).json();
  const library = await (await page.request.get("/api/library")).json();
  const group = library.groups.find(
    (g: { name: string }) => g.name === "批量收藏",
  );
  expect(after.total).toBe(before.total);
  for (const old of oldAssets) {
    const asset = after.items.find(
      (item: { id: string }) => item.id === old.id,
    );
    expect(asset.group_ids).toEqual(
      expect.arrayContaining([...old.group_ids, group.id]),
    );
    expect(asset.tags).toEqual(old.tags);
    expect(asset.locations).toEqual(expect.arrayContaining(old.locations));
  }
  await page
    .getByRole("button", { name: "查看 色彩样本-3.png", exact: true })
    .dragTo(target);
  await expect(page.locator(".batch-notice")).toContainText(
    "新增 0 项，已在分组 2 项",
  );
  const replay = await (await page.request.get("/api/assets")).json();
  for (const old of oldAssets)
    expect(
      replay.items.find((a: { id: string }) => a.id === old.id).version,
    ).toBe(after.items.find((a: { id: string }) => a.id === old.id).version);
  await page.screenshot({ path: info.outputPath("batch-classification.png") });
  await page.getByRole("button", { name: "清除选择", exact: true }).click();
  await page
    .getByRole("button", { name: "查看 色彩样本-5.png", exact: true })
    .click();
  await page.getByLabel("标签", { exact: true }).fill("拖动前自动保存");
  await page
    .getByRole("button", { name: "查看 色彩样本-5.png", exact: true })
    .dragTo(target);
  await expect(page.locator(".batch-notice")).toContainText("新增 1 项");
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "拖动前自动保存",
  );
  const saved = await (await page.request.get("/api/assets")).json();
  expect(
    saved.items.find((a: { name: string }) => a.name === "色彩样本-5.png").tags,
  ).toEqual(["拖动前自动保存"]);
  await page
    .getByRole("button", { name: "查看 色彩样本-8.png", exact: true })
    .dragTo(target);
  await expect(page.locator(".inspector h2")).toHaveText("色彩样本-8.png");
  await expect(
    page.getByRole("checkbox", { name: "选择 色彩样本-8.png", exact: true }),
  ).toBeChecked();
  await expect(
    page.getByRole("checkbox", { name: "选择 色彩样本-5.png", exact: true }),
  ).not.toBeChecked();
});

test("modifier selection, range selection and the accessible group action", async ({
  page,
}) => {
  await page.goto("/");
  const cards = page.locator(".asset-card .asset-open");
  await cards.nth(0).click();
  await cards.nth(2).click({ modifiers: ["ControlOrMeta"] });
  await expect(page.locator(".batch-toolbar")).toContainText("已选择 2 项");
  await page.getByRole("button", { name: "清除选择", exact: true }).click();
  await cards.nth(0).click();
  await cards.nth(2).click({ modifiers: ["Shift"] });
  await expect(page.locator(".batch-toolbar")).toContainText("已选择 3 项");
  await page.getByRole("button", { name: "全选本页", exact: true }).click();
  const list = await (await page.request.get("/api/assets")).json();
  await expect(page.locator(".batch-toolbar")).toContainText(
    `已选择 ${list.items.length} 项`,
  );
  await page.getByRole("button", { name: "清除选择", exact: true }).click();
  await page
    .getByRole("checkbox", { name: "选择 色彩样本-6.png", exact: true })
    .check();
  await page
    .getByRole("checkbox", { name: "选择 色彩样本-7.png", exact: true })
    .check();
  await page.getByLabel("批量目标分组").selectOption({ label: "批量收藏" });
  await page.getByRole("button", { name: "添加到分组", exact: true }).click();
  await expect(page.locator(".batch-notice")).toContainText("新增 2 项");
});

test("trash autosaves changes, removes every copy, and restores a selection", async ({
  page,
}, info) => {
  const imported = await page.request.post("/api/import", {
    headers: { "x-pimg-request": "1" },
    multipart: {
      file: { name: "回收站样本.png", mimeType: "image/png", buffer: png(76) },
    },
  });
  expect(imported.ok()).toBeTruthy();
  const asset = (await imported.json()).asset;
  await page.goto("/");
  await page
    .getByRole("button", { name: "查看 回收站样本.png", exact: true })
    .click();
  const inspector = page.getByRole("complementary", { name: "素材详情" });
  await inspector.getByLabel("标签", { exact: true }).fill("还原后保留");
  await inspector.locator('input[name="groups"]').nth(0).check();
  await inspector.locator('input[name="groups"]').nth(1).check();
  await page.getByRole("button", { name: "移入回收站", exact: true }).click();
  await page
    .getByRole("button", { name: "确认移入回收站", exact: true })
    .click();
  await expect(
    page.getByRole("status").filter({ hasText: "已移入回收站 1 个素材" }),
  ).toBeVisible();
  await expect(
    page.getByRole("button", { name: "查看 回收站样本.png", exact: true }),
  ).toHaveCount(0);
  expect((await page.request.get(`/api/assets/${asset.id}`)).status()).toBe(
    404,
  );
  await page.getByRole("button", { name: /^回收站/ }).click();
  await page
    .getByRole("button", { name: "查看 回收站样本.png", exact: true })
    .click();
  await expect(inspector.getByText("标签：还原后保留")).toBeVisible();
  await expect(inspector.getByText(/2 份原件/)).toBeVisible();
  await page.screenshot({ path: info.outputPath("trash-restore.png") });
  await page.getByRole("button", { name: "还原所选", exact: true }).click();
  await page.getByRole("button", { name: "确认还原", exact: true }).click();
  await expect(
    page.getByRole("status").filter({ hasText: "已还原 1 个素材" }),
  ).toBeVisible();
  await expect(
    page.getByRole("heading", { name: "回收站为空", exact: true }),
  ).toBeVisible();
  await page.getByRole("button", { name: /^全部素材/ }).click();
  await page
    .getByRole("button", { name: "查看 回收站样本.png", exact: true })
    .click();
  await expect(inspector.getByLabel("标签", { exact: true })).toHaveValue(
    "还原后保留",
  );
  const restored = await (
    await page.request.get(`/api/assets/${asset.id}`)
  ).json();
  expect(restored.group_ids).toHaveLength(2);
  expect(restored.locations).toHaveLength(2);
  expect(restored.deleted_at).toBeNull();
});

test("image crop saves new grouped asset, replaces copies and restores old content", async ({
  page,
}, info) => {
  const imported = await page.request.post("/api/import", {
    headers: { "x-pimg-request": "1" },
    multipart: {
      file: { name: "裁剪测试.png", mimeType: "image/png", buffer: png(81) },
    },
  });
  const source = (await imported.json()).asset;
  await page.goto("/");
  await page
    .getByRole("button", { name: "查看 裁剪测试.png", exact: true })
    .click();
  const inspector = page.getByRole("complementary", { name: "素材详情" });
  await inspector.getByLabel("标签", { exact: true }).fill("编辑继承");
  await inspector.locator('input[name="groups"]').nth(0).check();
  await inspector.locator('input[name="groups"]').nth(1).check();
  await page.getByRole("button", { name: "裁剪与版本", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "编辑素材", exact: true });
  await expect(dialog.getByAltText("裁剪预览")).toBeVisible();
  const bounds = (await dialog.locator(".crop-stage").boundingBox())!;
  await page.mouse.move(
    bounds.x + bounds.width * 0.1,
    bounds.y + bounds.height * 0.1,
  );
  await page.mouse.down();
  await page.mouse.move(
    bounds.x + bounds.width * 0.6,
    bounds.y + bounds.height * 0.6,
  );
  await page.mouse.up();
  expect(
    Number(await dialog.getByLabel("左边距（%）").inputValue()),
  ).toBeCloseTo(10, 0);
  await page.screenshot({ path: info.outputPath("crop-selection.png") });
  await dialog.getByLabel("左边距（%）").fill("0");
  await dialog.getByLabel("上边距（%）").fill("0");
  await dialog.getByLabel("宽度（%）").fill("50");
  await dialog.getByLabel("高度（%）").fill("50");
  await dialog.getByRole("button", { name: "提交裁剪", exact: true }).click();
  await expect(
    dialog.locator(".edit-job").filter({ hasText: "已完成" }),
  ).toHaveCount(1);
  const list = await (await page.request.get("/api/assets?q=裁剪测试")).json();
  expect(list.total).toBe(2);
  const saved = list.items.find((a: { id: string }) => a.id !== source.id);
  expect(saved.width).toBe(160);
  expect(saved.height).toBe(120);
  expect(saved.tags).toEqual(["编辑继承"]);
  expect(saved.locations).toHaveLength(2);
  await dialog.getByLabel("编辑保存方式").selectOption("replace");
  await dialog
    .getByLabel("允许更新当前素材的全部副本，并保留可恢复旧版")
    .check();
  await dialog.getByRole("button", { name: "提交裁剪", exact: true }).click();
  await expect(
    dialog.getByRole("button", { name: "恢复此版", exact: true }),
  ).toHaveCount(1);
  const replaced = await (
    await page.request.get(`/api/assets/${source.id}`)
  ).json();
  expect(replaced.width).toBe(160);
  expect(replaced.locations).toHaveLength(2);
  expect(replaced.sha256).not.toBe(source.sha256);
  await page.screenshot({ path: info.outputPath("image-crop-version.png") });
  await dialog
    .getByLabel("允许更新当前素材的全部副本，并保留可恢复旧版")
    .check();
  await dialog.getByRole("button", { name: "恢复此版", exact: true }).click();
  await expect(
    dialog.getByRole("button", { name: "恢复此版", exact: true }),
  ).toHaveCount(2);
  const restored = await (
    await page.request.get(`/api/assets/${source.id}`)
  ).json();
  expect(restored.sha256).toBe(source.sha256);
  expect(restored.width).toBe(320);
  expect(restored.tags).toEqual(["编辑继承"]);
  await dialog.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  await page.reload();
  await page.getByRole("button", { name: "编辑任务", exact: true }).click();
  await expect(
    page
      .getByRole("dialog", { name: "编辑任务", exact: true })
      .locator(".edit-job")
      .filter({ hasText: "已完成" }),
  ).toHaveCount(3);
});

test("audio segments reorder, audition, join, play and replace safely", async ({
  page,
}, info) => {
  const first = info.outputPath("edit-a.wav");
  const second = info.outputPath("edit-b.flac");
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "sine=frequency=440:duration=2:sample_rate=44100",
    first,
  ]);
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "sine=frequency=880:duration=2:sample_rate=32000",
    "-ac",
    "2",
    second,
  ]);
  const importAudio = async (name: string, path: string) =>
    (
      await (
        await page.request.post("/api/import", {
          headers: { "x-pimg-request": "1" },
          multipart: {
            file: {
              name,
              mimeType: "application/octet-stream",
              buffer: readFileSync(path),
            },
          },
        })
      ).json()
    ).asset;
  const source = await importAudio("音频剪辑-A.wav", first);
  await importAudio("音频剪辑-B.flac", second);
  await page.goto("/");
  await page
    .getByRole("button", { name: "查看 音频剪辑-A.wav", exact: true })
    .click();
  const inspector = page.getByRole("complementary", { name: "素材详情" });
  await inspector.getByLabel("标签", { exact: true }).fill("音频编辑");
  await inspector.locator('input[name="groups"]').nth(0).check();
  await inspector.locator('input[name="groups"]').nth(1).check();
  await inspector
    .getByRole("button", { name: "截取与拼接", exact: true })
    .click();
  const dialog = page.getByRole("dialog", { name: "编辑素材", exact: true });
  await dialog.getByLabel("第1段开始（秒）").fill("0.2");
  await dialog.getByLabel("第1段结束（秒）").fill("0.7");
  await dialog.getByLabel("搜索拼接音频").fill("音频剪辑-B");
  await dialog.getByRole("button", { name: /^添加 音频剪辑-B.flac/ }).click();
  await dialog.getByLabel("第2段开始（秒）").fill("0.3");
  await dialog.getByLabel("第2段结束（秒）").fill("1.05");
  await dialog.getByRole("button", { name: "上移第2段", exact: true }).click();
  await expect(dialog.locator(".audio-segment").first()).toContainText(
    "音频剪辑-B.flac",
  );
  await expect(
    dialog.getByText("共 2 段，预计 1.250 秒", { exact: true }),
  ).toBeVisible();
  await dialog
    .getByRole("button", { name: "试听第 1 段", exact: true })
    .click();
  await expect
    .poll(() =>
      dialog.locator("audio").evaluate((a: HTMLAudioElement) => a.readyState),
    )
    .toBeGreaterThanOrEqual(2);
  await dialog.locator("audio").evaluate((a: HTMLAudioElement) => a.pause());
  await page.screenshot({ path: info.outputPath("audio-segments.png") });
  await dialog
    .getByRole("button", { name: "提交音频编辑", exact: true })
    .click();
  await expect(
    dialog
      .getByRole("status")
      .filter({ hasText: "编辑已完成：音频剪辑-A.flac" }),
  ).toBeVisible();
  const listing = await (
    await page.request.get("/api/assets?kind=audio&q=音频剪辑-A")
  ).json();
  const joined = listing.items.find((a: { id: string }) => a.id !== source.id);
  expect(joined.duration).toBeCloseTo(1.25, 2);
  expect(joined.tags).toEqual(["音频编辑"]);
  expect(joined.locations).toHaveLength(2);
  await dialog.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  await page
    .getByRole("button", { name: "查看 音频剪辑-A.flac", exact: true })
    .dblclick();
  await expect
    .poll(() =>
      page.locator("audio").evaluate((a: HTMLAudioElement) => a.readyState),
    )
    .toBeGreaterThanOrEqual(2);
  await page.locator("audio").evaluate((a: HTMLAudioElement) => a.play());
  await expect
    .poll(() =>
      page.locator("audio").evaluate((a: HTMLAudioElement) => a.currentTime),
    )
    .toBeGreaterThan(0.1);
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  await page
    .getByRole("button", { name: "查看 音频剪辑-A.wav", exact: true })
    .click();
  await inspector
    .getByRole("button", { name: "截取与拼接", exact: true })
    .click();
  await dialog.getByLabel("第1段开始（秒）").fill("0.3");
  await dialog.getByLabel("第1段结束（秒）").fill("0.7");
  await dialog.getByLabel("音频输出格式").selectOption("wav");
  await dialog.getByLabel("编辑保存方式").selectOption("replace");
  await dialog
    .getByLabel("允许更新当前素材的全部副本，并保留可恢复旧版")
    .check();
  await dialog
    .getByRole("button", { name: "提交音频编辑", exact: true })
    .click();
  await expect(
    dialog.getByRole("button", { name: "恢复此版", exact: true }),
  ).toHaveCount(1);
  const replaced = await (
    await page.request.get(`/api/assets/${source.id}`)
  ).json();
  expect(replaced.duration).toBeCloseTo(0.4, 2);
  expect(replaced.locations).toHaveLength(2);
});

test("video crop, timeline reorder, target size, playback and overwrite", async ({
  page,
}, info) => {
  const groups = ["视频专项-A", "视频专项-B"];
  for (const name of groups) {
    const created = await page.request.post("/api/groups", {
      headers: { "x-pimg-request": "1" },
      data: { name },
    });
    expect(created.ok()).toBeTruthy();
  }
  const first = info.outputPath("video-edit-a.mp4"),
    second = info.outputPath("video-edit-b.mp4");
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "testsrc2=size=320x180:rate=30",
    "-f",
    "lavfi",
    "-i",
    "sine=frequency=440:duration=2",
    "-t",
    "2",
    "-c:v",
    "libx264",
    "-pix_fmt",
    "yuv420p",
    "-threads",
    "1",
    "-c:a",
    "aac",
    first,
  ]);
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "color=green:size=180x320:rate=20",
    "-t",
    "2",
    "-c:v",
    "libx264",
    "-pix_fmt",
    "yuv420p",
    "-threads",
    "1",
    second,
  ]);
  const importVideo = async (name: string, path: string) =>
    (
      await (
        await page.request.post("/api/import", {
          headers: { "x-pimg-request": "1" },
          multipart: {
            file: { name, mimeType: "video/mp4", buffer: readFileSync(path) },
          },
        })
      ).json()
    ).asset;
  const source = await importVideo("视频剪辑-A.mp4", first);
  await importVideo("视频剪辑-B.mp4", second);
  await page.goto("/");
  const tile = page.getByRole("button", {
    name: "查看 视频剪辑-A.mp4",
    exact: true,
  });
  await expect(
    tile.locator('canvas[data-artwork-state="ready"], img'),
  ).toBeVisible();
  await tile.click();
  const inspector = page.getByRole("complementary", { name: "素材详情" });
  await inspector.getByLabel("标签", { exact: true }).fill("视频编辑");
  for (const name of groups)
    await inspector.getByLabel(name, { exact: true }).check();
  await inspector
    .getByRole("button", { name: "裁剪、拼接与压缩", exact: true })
    .click();
  const dialog = page.getByRole("dialog", { name: "编辑素材", exact: true });
  await dialog.getByLabel("视频第1段开始（秒）").fill("0.2");
  await dialog.getByLabel("视频第1段结束（秒）").fill("1.2");
  await dialog.getByLabel("视频第1段裁剪宽度（%）").fill("50");
  await dialog.getByLabel("视频第1段左边距（%）").fill("25");
  await dialog.getByLabel("搜索拼接视频").fill("视频剪辑-B");
  await dialog.getByRole("button", { name: /^添加 视频剪辑-B.mp4/ }).click();
  await dialog.getByLabel("视频第2段开始（秒）").fill("0.3");
  await dialog.getByLabel("视频第2段结束（秒）").fill("1.3");
  await dialog
    .getByRole("button", { name: "上移视频第2段", exact: true })
    .click();
  await expect(dialog.locator(".audio-segment").first()).toContainText(
    "视频剪辑-B.mp4",
  );
  await dialog.getByLabel("输出宽度（像素）").fill("160");
  await dialog.getByLabel("输出高度（像素）").fill("90");
  await dialog.getByLabel("视频压缩方式").selectOption("size");
  await dialog.getByLabel("视频目标体积（MiB）").fill("0.25");
  await dialog
    .getByRole("button", { name: "提交视频编辑", exact: true })
    .click();
  await expect(
    dialog
      .getByRole("status")
      .filter({ hasText: "编辑已完成：视频剪辑-A.mp4" }),
  ).toBeVisible({ timeout: 30_000 });
  const listing = await (
    await page.request.get("/api/assets?kind=video&q=视频剪辑-A")
  ).json();
  const saved = listing.items.find((a: { id: string }) => a.id !== source.id);
  expect(saved.size).toBeLessThanOrEqual(262144);
  expect(saved.width).toBe(160);
  expect(saved.height).toBe(90);
  expect(saved.duration).toBeCloseTo(2, 0);
  expect(saved.tags).toEqual(["视频编辑"]);
  expect(saved.locations).toHaveLength(2);
  await dialog.getByLabel("编辑保存方式").selectOption("replace");
  await dialog
    .getByLabel("允许更新当前素材的全部副本，并保留可恢复旧版")
    .check();
  await dialog
    .getByRole("button", { name: "提交视频编辑", exact: true })
    .click();
  await expect(
    dialog.getByRole("button", { name: "恢复此版", exact: true }),
  ).toHaveCount(1, { timeout: 30_000 });
  await page.screenshot({ path: info.outputPath("video-edit-result.png") });
  await dialog.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  await inspector
    .getByRole("button", { name: "打开预览", exact: true })
    .click();
  await expect
    .poll(() =>
      page.locator("video").evaluate((v: HTMLVideoElement) => v.readyState),
    )
    .toBeGreaterThanOrEqual(2);
  await page.locator("video").evaluate((v: HTMLVideoElement) => v.play());
  await expect
    .poll(() =>
      page.locator("video").evaluate((v: HTMLVideoElement) => v.currentTime),
    )
    .toBeGreaterThan(0.1);
  expect(
    await page
      .locator("video")
      .evaluate((v: HTMLVideoElement) => [v.videoWidth, v.videoHeight]),
  ).toEqual([160, 90]);
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  await inspector
    .getByRole("button", { name: "裁剪、拼接与压缩", exact: true })
    .click();
  await expect(dialog.locator(".audio-segment")).toHaveCount(1);
  await dialog.getByLabel("视频第1段开始（秒）").fill("0.25");
  await dialog.getByLabel("视频第1段结束（秒）").fill("1.25");
  await dialog.getByLabel("视频压缩方式").selectOption("size");
  await dialog.getByLabel("视频目标体积（MiB）").fill("0.25");
  await dialog.getByLabel("编辑保存方式").selectOption("new");
  await dialog
    .getByRole("button", { name: "提交视频编辑", exact: true })
    .click();
  await expect(
    dialog
      .getByRole("status")
      .filter({ hasText: "编辑已完成：视频剪辑-A.mp4" }),
  ).toBeVisible({ timeout: 30_000 });
  const directListing = await (
    await page.request.get("/api/assets?kind=video&q=视频剪辑-A")
  ).json();
  const direct = directListing.items.find(
    (a: { id: string }) => a.id !== source.id && a.id !== saved.id,
  );
  expect(direct).toBeTruthy();
  expect(direct.duration).toBeCloseTo(1, 1);
  expect(direct.size).toBeLessThanOrEqual(262144);
  expect(direct.locations).toHaveLength(2);
  expect(direct.tags).toEqual(["视频编辑"]);
  await page.screenshot({ path: info.outputPath("video-single-result.png") });
});

test("two clients preserve stale drafts and never overwrite newer groups or tags", async ({
  page,
  browser,
  baseURL,
}) => {
  const headers = { "x-pimg-request": "1" };
  const groups = [];
  for (const name of ["客户端甲分组", "客户端乙分组"]) {
    const response = await page.request.post("/api/groups", {
      headers,
      data: { name },
    });
    expect(response.ok()).toBeTruthy();
    groups.push(await response.json());
  }
  const imported = await page.request.post("/api/import", {
    headers,
    multipart: {
      file: {
        name: "双客户端冲突.png",
        mimeType: "image/png",
        buffer: png(250),
      },
    },
  });
  expect(imported.ok()).toBeTruthy();
  const asset = (await imported.json()).asset;
  const otherContext = await browser.newContext({ baseURL });
  try {
    const other = await otherContext.newPage();
    for (const client of [page, other]) {
      await client.goto("/");
      await client
        .getByRole("button", { name: "查看 双客户端冲突.png", exact: true })
        .click();
    }
    await page.getByLabel("标签", { exact: true }).fill("甲已保存");
    await page
      .getByRole("checkbox", { name: "客户端甲分组", exact: true })
      .check();
    await other.getByLabel("标签", { exact: true }).fill("乙未保存草稿");
    await other
      .getByRole("checkbox", { name: "客户端乙分组", exact: true })
      .check();
    await page.getByRole("button", { name: "保存更改", exact: true }).click();
    await expect(
      page.getByRole("button", { name: "已保存", exact: true }),
    ).toBeVisible();
    const conflict = other.waitForResponse(
      (response) =>
        response.request().method() === "PATCH" &&
        response.url().endsWith(`/api/assets/${asset.id}`),
    );
    await other.getByRole("button", { name: "关闭详情", exact: true }).click();
    expect((await conflict).status()).toBe(409);
    await expect(other.locator(".form-error")).toContainText("修改已保留");
    await expect(other.getByLabel("标签", { exact: true })).toHaveValue(
      "乙未保存草稿",
    );
    await expect(
      other.getByRole("checkbox", { name: "客户端乙分组", exact: true }),
    ).toBeChecked();
    let saved = await (
      await page.request.get(`/api/assets/${asset.id}`)
    ).json();
    expect(saved.tags).toEqual(["甲已保存"]);
    expect(saved.group_ids).toEqual([groups[0].id]);
    expect(saved.version).toBe(asset.version + 1);
    await other
      .getByRole("button", { name: "放弃修改并重新载入", exact: true })
      .click();
    await expect(other.getByLabel("标签", { exact: true })).toHaveValue(
      "甲已保存",
    );
    await expect(
      other.getByRole("checkbox", { name: "客户端甲分组", exact: true }),
    ).toBeChecked();
    await expect(
      other.getByRole("checkbox", { name: "客户端乙分组", exact: true }),
    ).not.toBeChecked();
    await other.getByLabel("标签", { exact: true }).fill("甲已保存，乙补充");
    await other
      .getByRole("checkbox", { name: "客户端乙分组", exact: true })
      .check();
    await other.getByRole("button", { name: "关闭详情", exact: true }).click();
    await expect(
      other.getByRole("heading", { name: "细节，让素材更好找", exact: true }),
    ).toBeVisible();
    saved = await (await page.request.get(`/api/assets/${asset.id}`)).json();
    expect(saved.tags).toEqual(["甲已保存", "乙补充"]);
    expect(saved.group_ids.sort()).toEqual(
      groups.map((group) => group.id).sort(),
    );
    expect(saved.locations).toHaveLength(2);
    expect(saved.version).toBe(asset.version + 2);
  } finally {
    await otherContext.close();
  }
});

test("bounded image preview retries busy media work without loading the original", async ({
  page,
}) => {
  const filename = "bounded-preview-retry.png";
  await page.goto("/");
  await page
    .locator('input[type="file"]')
    .setInputFiles({ name: filename, mimeType: "image/png", buffer: png(902) });
  await expect(page.getByRole("dialog", { name: "导入记录" })).toContainText(
    "已导入",
  );
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  await page.getByLabel("搜索素材").fill(filename);
  let id = "";
  await expect
    .poll(async () => {
      const listing = await (
        await page.request.get(`/api/assets?q=${filename}`)
      ).json();
      id = listing.items[0]?.id ?? "";
      return listing.items[0]?.thumbnail;
    })
    .toBe("ready");
  let originals = 0;
  page.on("request", (request) => {
    if (request.url().includes(`/api/assets/${id}/original`)) originals++;
  });
  await page.route(
    `**/api/assets/${id}/preview?**`,
    (route) =>
      route.fulfill({
        status: 429,
        contentType: "application/json",
        body: JSON.stringify({ error: "媒体处理忙" }),
      }),
    { times: 1 },
  );
  await page
    .getByRole("button", { name: `查看 ${filename}`, exact: true })
    .dblclick();
  await page.getByRole("button", { name: "重试清晰预览", exact: true }).click();
  await expect(page.locator(".preview-footer")).toContainText(
    "清晰预览 · 最长边 2048 px",
  );
  const image = page.locator(".preview-stage img:visible");
  await expect(image).toHaveAttribute("src", /\/preview\?content=/);
  expect(
    await image.evaluate((node) => (node as HTMLImageElement).naturalWidth),
  ).toBe(320);
  expect(originals).toBe(0);
  await page.getByRole("button", { name: "加载原图", exact: true }).click();
  await expect(page.locator(".preview-stage img")).toHaveAttribute(
    "src",
    /\/original\?content=/,
  );
  await expect.poll(() => originals).toBe(1);
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog")).toHaveCount(0);
});

test("initial and unchanged search must not reset pagination", async ({
  page,
}) => {
  // Keep the debounce clock deterministic; fixture routing isolates navigation from media work.
  await page.clock.install({ time: new Date("2026-11-10T00:00:00Z") });
  await page.clock.pauseAt(new Date("2026-11-10T00:00:01Z"));
  await page.route(/\/api\/assets\?/, async (route) => {
    const params = new URL(route.request().url()).searchParams;
    const offset = Number(params.get("offset") ?? 0);
    await route.fulfill({
      json: {
        total: 144,
        limit: 72,
        offset,
        items: Array.from({ length: 72 }, (_, index) => ({
          id: `pagination-${offset + index}`,
          name: `page-${offset + index}.wav`,
          path: `未分组/page-${offset + index}.wav`,
          group_ids: [],
          locations: [],
          sha256: "0".repeat(64),
          size: 44,
          kind: "audio",
          mime: "audio/wav",
          tags: [],
          version: 0,
          thumbnail: "unavailable",
          deleted_at: null,
          created_at: "2026-11-10T00:00:00Z",
          media_format: "wav",
          width: null,
          height: null,
          duration: 1,
          probe_status: "ready",
          media_error: null,
        })),
      },
    });
  });
  await page.goto("/");
  await expect(page.locator(".pagination")).toContainText("1 / 2");
  await page.getByRole("button", { name: "下一页", exact: true }).click();
  await expect(page.locator(".pagination")).toContainText("2 / 2");
  await page.clock.runFor(300);
  await expect(page.locator(".pagination")).toContainText("2 / 2");
  await page.getByLabel("搜索素材").fill("   ");
  await page.clock.runFor(300);
  await expect(page.locator(".pagination")).toContainText("2 / 2");
  await page.getByLabel("搜索素材").fill("page");
  await page.clock.runFor(300);
  await expect(page.locator(".pagination")).toContainText("1 / 2");
  await page.getByRole("button", { name: "下一页", exact: true }).click();
  await expect(page.locator(".pagination")).toContainText("2 / 2");
  await page.getByLabel("搜索素材").fill(" page ");
  await page.clock.runFor(300);
  await expect(page.locator(".pagination")).toContainText("2 / 2");
});

test("organization views distinguish missing both from missing either", async ({
  page,
}) => {
  const headers = { "x-pimg-request": "1" };
  const groupResponse = await page.request.post("/api/groups", {
    headers,
    data: { name: "筛选验收分组" },
  });
  expect(groupResponse.ok()).toBeTruthy();
  const group = await groupResponse.json();
  for (let index = 0; index < 4; index++) {
    const response = await page.request.post("/api/import", {
      headers,
      multipart: {
        file: {
          name: `筛选验收-${index}.png`,
          mimeType: "image/png",
          buffer: png(220 + index),
        },
      },
    });
    expect(response.ok()).toBeTruthy();
    const { asset } = await response.json();
    const saved = await page.request.patch(`/api/assets/${asset.id}`, {
      headers,
      data: {
        version: asset.version,
        group_ids: index % 2 ? [group.id] : [],
        tags: index >= 2 ? ["已标记"] : [],
      },
    });
    expect(saved.ok()).toBeTruthy();
  }
  await page.goto("/");
  await page.getByLabel("搜索素材").fill("筛选验收-");
  await expect(page.locator(".result-count")).toHaveText("4 个素材");
  await page.getByRole("button", { name: /^待整理/ }).click();
  await expect(page.locator(".result-count")).toHaveText("3 个素材");
  await page.getByRole("button", { name: /^两者皆缺/ }).click();
  await expect(page.locator(".result-count")).toHaveText("1 个素材");
  await page
    .getByRole("button", { name: "查看 筛选验收-0.png", exact: true })
    .click();
  await page.getByLabel("标签", { exact: true }).fill("开始整理");
  await page.getByRole("button", { name: /^待整理/ }).click();
  await expect(page.locator(".result-count")).toHaveText("3 个素材");
  await page.getByRole("button", { name: /^两者皆缺/ }).click();
  await expect(page.locator(".result-count")).toHaveText("0 个素材");
  await expect(
    page.getByRole("heading", { name: "两者皆缺", exact: true }),
  ).toBeVisible();
});

test("closing media previews and replacing editor players releases resources", async ({
  page,
}, info) => {
  const audio = info.outputPath("release.wav");
  const video = info.outputPath("release.mp4");
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "sine=frequency=330:duration=20",
    audio,
  ]);
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "testsrc=size=160x90:rate=10",
    "-t",
    "20",
    "-c:v",
    "libx264",
    "-pix_fmt",
    "yuv420p",
    "-movflags",
    "+faststart",
    video,
  ]);
  const errors: string[] = [];
  page.on("pageerror", (error) => errors.push(error.message));
  await page.goto("/");
  await page.getByLabel("选择导入文件").setInputFiles([audio, video]);
  await expect(page.locator(".transfer-row.success")).toHaveCount(2);
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();

  async function playing(kind: string) {
    const handle = (await page
      .locator(kind)
      .elementHandle()) as ElementHandle<HTMLMediaElement>;
    expect(handle).not.toBeNull();
    await handle.evaluate(async (element) => {
      element.muted = true;
      await element.play();
    });
    await expect
      .poll(() => handle.evaluate((element) => element.currentTime))
      .toBeGreaterThan(0);
    return handle;
  }
  async function released(handle: ElementHandle<HTMLMediaElement>) {
    // Retain the detached element to verify explicit teardown, not garbage collection.
    await expect
      .poll(() =>
        handle.evaluate((element) => ({
          paused: element.paused,
          ready: element.readyState,
          network: element.networkState,
          buffered: element.buffered.length,
          connected: element.isConnected,
          source: element.getAttribute("src"),
        })),
      )
      .toEqual({
        paused: true,
        ready: 0,
        network: 0,
        buffered: 0,
        connected: false,
        source: null,
      });
    await handle.dispose();
  }
  for (const [kind, name, editor, audition, end] of [
    ["audio", "release.wav", "截取与拼接", "试听第 1 段", "第1段结束（秒）"],
    [
      "video",
      "release.mp4",
      "裁剪、拼接与压缩",
      "预览第 1 段",
      "视频第1段结束（秒）",
    ],
  ]) {
    const tile = page.getByRole("button", {
      name: `查看 ${name}`,
      exact: true,
    });
    for (const escape of [true, false]) {
      await tile.dblclick();
      const handle = await playing(kind);
      if (escape) await page.keyboard.press("Escape");
      else
        await page
          .getByRole("button", { name: "关闭弹窗", exact: true })
          .click();
      await expect(page.getByRole("dialog")).toHaveCount(0);
      await released(handle);
    }
    await page.getByRole("button", { name: editor, exact: true }).click();
    const dialog = page.getByRole("dialog", { name: "编辑素材", exact: true });
    await dialog.getByRole("button", { name: audition, exact: true }).click();
    const first = await playing(kind);
    const time = await first.evaluate((element) => element.currentTime);
    await dialog.getByLabel(end, { exact: true }).fill("18");
    // Editing form state must not reset a player that is still in use.
    await expect
      .poll(() => first.evaluate((element) => element.currentTime))
      .toBeGreaterThan(time);
    expect(await first.evaluate((element) => element.paused)).toBe(false);
    await dialog.getByRole("button", { name: audition, exact: true }).click();
    const second = await playing(kind);
    await released(first);
    await dialog.getByRole("button", { name: "关闭弹窗", exact: true }).click();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await released(second);
  }
  expect(errors).toEqual([]);
});

test("explicit compatible playback converts unsupported video and audio without changing originals", async ({
  page,
}, info) => {
  const video = info.outputPath("compatibility.avi");
  const audio = info.outputPath("compatibility.wav");
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "testsrc=size=320x180:rate=10",
    "-t",
    "2",
    "-c:v",
    "ffv1",
    video,
  ]);
  execFileSync("ffmpeg", [
    "-nostdin",
    "-v",
    "error",
    "-f",
    "lavfi",
    "-i",
    "sine=frequency=550:duration=2",
    "-c:a",
    "adpcm_ima_wav",
    audio,
  ]);
  await page.goto("/");
  await page.getByLabel("选择导入文件").setInputFiles([video, audio]);
  await expect(page.locator(".transfer-row.success")).toHaveCount(2);
  await page.getByRole("button", { name: "关闭弹窗", exact: true }).click();
  for (const [kind, name, path, editor, audition] of [
    ["video", "compatibility.avi", video, "裁剪、拼接与压缩", "预览第 1 段"],
    ["audio", "compatibility.wav", audio, "截取与拼接", "试听第 1 段"],
  ]) {
    const listing = await (
      await page.request.get(`/api/assets?q=${name}`)
    ).json();
    const asset = listing.items[0];
    const endpoint = `/api/assets/${asset.id}/playback?content=${asset.sha256}`;
    const tile = page.getByRole("button", {
      name: `查看 ${name}`,
      exact: true,
    });
    await tile.dblclick();
    await expect(
      page.getByRole("button", { name: "生成兼容播放", exact: true }),
    ).toBeVisible();
    expect((await (await page.request.get(endpoint)).json()).state).toBe(
      "missing",
    );
    await expect
      .poll(
        async () => {
          const [response] = await Promise.all([
            page.waitForResponse(
              (r) =>
                r.url().endsWith(endpoint) && r.request().method() === "POST",
            ),
            page
              .getByRole("button", { name: "生成兼容播放", exact: true })
              .click(),
          ]);
          if (response.status() === 429) {
            await expect(page.getByRole("alert")).toContainText("媒体处理忙");
            return false;
          }
          expect(response.ok()).toBe(true);
          return true;
        },
        { timeout: 10000, intervals: [250, 500, 1000] },
      )
      .toBe(true);
    await expect(
      page.getByRole("button", { name: "播放原件", exact: true }),
    ).toBeVisible({ timeout: 30000 });
    const media = page.locator(kind);
    await expect(media).toHaveAttribute("src", /\/playback\/file\?content=/);
    await media.evaluate(async (element: HTMLMediaElement) => {
      element.muted = true;
      await element.play();
    });
    await expect
      .poll(() =>
        media.evaluate((element: HTMLMediaElement) => element.currentTime),
      )
      .toBeGreaterThan(0);
    await page.screenshot({ path: info.outputPath(`compatible-${kind}.png`) });
    const compatible = await (await page.request.get(endpoint)).json();
    const range = await page.request.get(compatible.url, {
      headers: { Range: "bytes=0-15" },
    });
    expect(range.status()).toBe(206);
    expect((await range.body()).length).toBe(16);
    await page.getByRole("button", { name: "播放原件", exact: true }).click();
    await expect(
      page.getByRole("button", { name: "使用兼容版本", exact: true }),
    ).toBeVisible();
    await page
      .getByRole("button", { name: "使用兼容版本", exact: true })
      .click();
    await expect(media).toHaveAttribute("src", /\/playback\/file\?content=/);
    await page.keyboard.press("Escape");
    await page.getByRole("button", { name: editor, exact: true }).click();
    const dialog = page.getByRole("dialog", { name: "编辑素材", exact: true });
    await dialog.getByRole("button", { name: audition, exact: true }).click();
    await dialog
      .getByRole("button", { name: "使用兼容版本", exact: true })
      .click();
    await expect(dialog.locator(kind)).toHaveAttribute(
      "src",
      /\/playback\/file\?content=/,
    );
    await expect
      .poll(() =>
        dialog
          .locator(kind)
          .evaluate((element: HTMLMediaElement) => element.currentTime),
      )
      .toBeGreaterThan(0);
    await dialog.getByRole("button", { name: "关闭弹窗", exact: true }).click();
    const after = (
      await (await page.request.get(`/api/assets?q=${name}`)).json()
    ).items;
    expect(after).toHaveLength(1);
    expect(after[0].sha256).toBe(asset.sha256);
    expect(after[0].version).toBe(asset.version);
    const original = await page.request.get(
      `/api/assets/${asset.id}/original?content=${asset.sha256}`,
    );
    expect(await original.body()).toEqual(readFileSync(path));
  }
});

test("batch tags autosave drafts, append and remove only named tags, and keep busy dialogs open", async ({
  page,
}, info) => {
  const headers = { "x-pimg-request": "1" };
  const groupA = await (
    await page.request.post("/api/groups", {
      headers,
      data: { name: "批量标签-A" },
    })
  ).json();
  const groupB = await (
    await page.request.post("/api/groups", {
      headers,
      data: { name: "批量标签-B" },
    })
  ).json();
  const assets = [];
  for (const [index, tags, groups] of [
    [0, ["独有A"], [groupA.id, groupB.id]],
    [1, ["独有B"], [groupB.id]],
  ] as const) {
    const imported = await (
      await page.request.post("/api/import", {
        headers,
        multipart: {
          file: {
            name: `批量标签-${index}.png`,
            mimeType: "image/png",
            buffer: png(210 + index),
          },
        },
      })
    ).json();
    const updated = await (
      await page.request.patch(`/api/assets/${imported.asset.id}`, {
        headers,
        data: { version: imported.asset.version, tags, group_ids: groups },
      })
    ).json();
    assets.push(updated);
  }
  await page.goto("/");
  await page
    .getByRole("button", { name: "查看 批量标签-0.png", exact: true })
    .click();
  await page.getByLabel("标签", { exact: true }).fill("独有A，先保存的草稿");
  await page.getByRole("button", { name: "批量标签", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "批量标签", exact: true });
  await expect(dialog).toBeVisible();
  expect(
    (await (await page.request.get(`/api/assets/${assets[0].id}`)).json()).tags,
  ).toEqual(["独有A", "先保存的草稿"]);
  await page.keyboard.press("Escape");
  await page
    .getByRole("checkbox", { name: "选择 批量标签-1.png", exact: true })
    .check();
  await page.getByRole("button", { name: "批量标签", exact: true }).click();
  await dialog.getByLabel("要处理的标签").fill("共享，新增,共享");
  await page.screenshot({ path: info.outputPath("batch-tags.png") });
  let release!: () => void;
  let started!: () => void;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  const requested = new Promise<void>((resolve) => {
    started = resolve;
  });
  await page.route("**/api/assets/tags", async (route) => {
    started();
    await gate;
    await route.continue();
  });
  await dialog.getByRole("button", { name: "确认追加", exact: true }).click();
  await requested;
  try {
    await page.keyboard.press("Escape");
    await expect(dialog).toBeVisible();
    await expect(
      dialog.getByRole("button", { name: "正在处理标签…", exact: true }),
    ).toBeDisabled();
  } finally {
    release();
  }
  await expect(dialog).toHaveCount(0);
  await page.unroute("**/api/assets/tags");
  await expect(page.locator(".batch-notice")).toContainText(
    "更新 2 项，无需修改 0 项",
  );
  const current = await Promise.all(
    assets.map(async (a) =>
      (await page.request.get(`/api/assets/${a.id}`)).json(),
    ),
  );
  expect(current[0].tags).toEqual(["独有A", "先保存的草稿", "共享", "新增"]);
  expect(current[1].tags).toEqual(["独有B", "共享", "新增"]);
  for (let i = 0; i < assets.length; i++) {
    expect(current[i].group_ids).toEqual(assets[i].group_ids);
    expect(current[i].locations).toEqual(assets[i].locations);
    expect(current[i].sha256).toBe(assets[i].sha256);
  }
  await page.getByRole("button", { name: "批量标签", exact: true }).click();
  await expect(dialog.getByLabel("要处理的标签")).toHaveValue(
    "共享，新增,共享",
  );
  await dialog.getByRole("button", { name: "确认追加", exact: true }).click();
  await expect(page.locator(".batch-notice")).toContainText(
    "更新 0 项，无需修改 2 项",
  );
  await page.getByRole("button", { name: "批量标签", exact: true }).click();
  await dialog.getByLabel("标签操作").selectOption("remove");
  await dialog.getByLabel("要处理的标签").fill("共享");
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(dialog).toBeVisible();
  expect(
    await dialog.evaluate(
      (element) => element.scrollWidth <= element.clientWidth,
    ),
  ).toBe(true);
  await page.screenshot({ path: info.outputPath("batch-tags-narrow.png") });
  await dialog.getByRole("button", { name: "确认移除", exact: true }).click();
  await expect(dialog).toHaveCount(0);
  const after = await Promise.all(
    assets.map(async (a) =>
      (await page.request.get(`/api/assets/${a.id}`)).json(),
    ),
  );
  expect(after[0].tags).toEqual(["独有A", "先保存的草稿", "新增"]);
  expect(after[1].tags).toEqual(["独有B", "新增"]);
  for (let i = 0; i < assets.length; i++)
    expect(after[i].version).toBe(current[i].version + 1);
});

test("batch tags retain failed drafts and report partial concurrent changes", async ({
  page,
}) => {
  const headers = { "x-pimg-request": "1" };
  const assets = [];
  for (let i = 0; i < 2; i++)
    assets.push(
      (
        await (
          await page.request.post("/api/import", {
            headers,
            multipart: {
              file: {
                name: `标签冲突-${i}.png`,
                mimeType: "image/png",
                buffer: png(230 + i),
              },
            },
          })
        ).json()
      ).asset,
    );
  await page.goto("/");
  await page
    .getByRole("button", { name: "查看 标签冲突-0.png", exact: true })
    .click();
  await page.getByLabel("标签", { exact: true }).fill("不能丢的草稿");
  await page.route(`**/api/assets/${assets[0].id}`, async (route) => {
    if (route.request().method() === "PATCH")
      await route.fulfill({ status: 409, json: { error: "模拟保存冲突" } });
    else await route.continue();
  });
  await page.getByRole("button", { name: "批量标签", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "批量标签", exact: true });
  await expect(dialog).toHaveCount(0);
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "不能丢的草稿",
  );
  await page.unroute(`**/api/assets/${assets[0].id}`);
  await page.getByRole("button", { name: "批量标签", exact: true }).click();
  await dialog.getByLabel("要处理的标签").fill("丢回执标签");
  await page.route("**/api/assets/tags", async (route) => {
    const response = await route.fetch();
    expect(response.ok()).toBe(true);
    await route.fulfill({ status: 502, json: { error: "模拟完成回执丢失" } });
  });
  await dialog.getByRole("button", { name: "确认追加", exact: true }).click();
  await expect(dialog.getByRole("alert")).toContainText("输入已保留");
  await expect(dialog.getByLabel("要处理的标签")).toHaveValue("丢回执标签");
  await page.unroute("**/api/assets/tags");
  const applied = await (
    await page.request.get(`/api/assets/${assets[0].id}`)
  ).json();
  expect(applied.tags).toEqual(["不能丢的草稿", "丢回执标签"]);
  await dialog.getByRole("button", { name: "确认追加", exact: true }).click();
  await expect(dialog).toHaveCount(0);
  await expect(page.locator(".batch-notice")).toContainText(
    "更新 0 项，无需修改 1 项",
  );
  expect(
    (await (await page.request.get(`/api/assets/${assets[0].id}`)).json())
      .version,
  ).toBe(applied.version);
  await page
    .getByRole("checkbox", { name: "选择 标签冲突-1.png", exact: true })
    .check();
  await page.getByRole("button", { name: "批量标签", exact: true }).click();
  await dialog.getByLabel("要处理的标签").fill("批量新标签");
  const other = await page.request.patch(`/api/assets/${assets[1].id}`, {
    headers,
    data: {
      version: assets[1].version,
      group_ids: [],
      tags: ["其他设备刚保存"],
    },
  });
  expect(other.ok()).toBe(true);
  await dialog.getByRole("button", { name: "确认追加", exact: true }).click();
  await expect(dialog).toHaveCount(0);
  await expect(page.locator(".batch-notice")).toContainText(
    "更新 1 项，无需修改 0 项，失败 1 项",
  );
  await expect(page.locator(".batch-notice")).toContainText(
    "标签冲突-1.png：素材已被修改",
  );
  await expect(page.locator(".batch-toolbar")).toContainText("已选择 1 项");
  expect(
    (await (await page.request.get(`/api/assets/${assets[1].id}`)).json()).tags,
  ).toEqual(["其他设备刚保存"]);
  await expect(
    page.getByRole("button", { name: "刷新素材", exact: true }).locator("svg"),
  ).not.toHaveClass(/spin/);
  await page.getByRole("button", { name: "批量标签", exact: true }).click();
  await expect(dialog.getByLabel("要处理的标签")).toHaveValue("批量新标签");
  await dialog.getByRole("button", { name: "确认追加", exact: true }).click();
  await expect(dialog).toHaveCount(0);
  expect(
    (await (await page.request.get(`/api/assets/${assets[1].id}`)).json()).tags,
  ).toEqual(["其他设备刚保存", "批量新标签"]);
});

test("group rename saves drafts and survives conflicts and lost acknowledgments", async ({
  page,
}) => {
  const headers = { "x-pimg-request": "1" };
  const group = await (
    await page.request.post("/api/groups", {
      headers,
      data: { name: "改名测试" },
    })
  ).json();
  const asset = (
    await (
      await page.request.post(`/api/import?group=${group.id}`, {
        headers,
        multipart: {
          file: {
            name: "改名原件.png",
            mimeType: "image/png",
            buffer: png(240),
          },
        },
      })
    ).json()
  ).asset;
  await page.goto("/");
  await page
    .locator(".sidebar")
    .getByRole("button", { name: /改名测试/ })
    .click();
  await page
    .getByRole("button", { name: "查看 改名原件.png", exact: true })
    .click();
  await page.getByLabel("标签", { exact: true }).fill("改名前自动保存");
  await page.route(`**/api/assets/${asset.id}`, async (route) => {
    if (route.request().method() === "PATCH")
      await route.fulfill({ status: 409, json: { error: "模拟保存冲突" } });
    else await route.continue();
  });
  await page.getByRole("button", { name: "分组改名", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "分组改名", exact: true });
  await expect(dialog).toHaveCount(0);
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "改名前自动保存",
  );
  await page.unroute(`**/api/assets/${asset.id}`);
  await page.getByRole("button", { name: "分组改名", exact: true }).click();
  await expect(dialog).toBeVisible();
  await expect(dialog.getByLabel("分组名称")).toHaveValue("改名测试");
  expect(
    (await (await page.request.get(`/api/assets/${asset.id}`)).json()).tags,
  ).toEqual(["改名前自动保存"]);
  await page.request.post("/api/groups", {
    headers,
    data: { name: "已占用名称" },
  });
  await dialog.getByLabel("分组名称").fill("已占用名称");
  await dialog.getByRole("button", { name: "保存名称", exact: true }).click();
  await expect(dialog.getByRole("alert")).toContainText("此分组已存在");
  await expect(dialog.getByLabel("分组名称")).toHaveValue("已占用名称");
  await dialog.getByLabel("分组名称").fill("改名完成");
  let release!: () => void;
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route(`**/api/groups/${group.id}`, async (route) => {
    await held;
    const response = await route.fetch();
    expect(response.ok()).toBe(true);
    await route.fulfill({
      status: 502,
      json: { error: "模拟改名回执丢失，请重试" },
    });
  });
  await dialog.getByRole("button", { name: "保存名称", exact: true }).click();
  await expect(
    dialog.getByRole("button", { name: "正在改名…" }),
  ).toBeDisabled();
  await page.keyboard.press("Escape");
  await expect(dialog).toBeVisible();
  release();
  await expect(dialog.getByRole("alert")).toContainText("回执丢失");
  await expect(dialog.getByLabel("分组名称")).toHaveValue("改名完成");
  const after = await (
    await page.request.get(`/api/assets/${asset.id}`)
  ).json();
  expect(after.path).toBe("改名完成/改名原件.png");
  expect(after.tags).toEqual(["改名前自动保存"]);
  expect(after.version).toBe(asset.version + 1);
  await page.unroute(`**/api/groups/${group.id}`);
  await dialog.getByRole("button", { name: "保存名称", exact: true }).click();
  await expect(dialog).toHaveCount(0);
  await expect(
    page.getByRole("heading", { name: "改名完成", exact: true }),
  ).toBeVisible();
  await expect(
    page.locator(".sidebar").getByRole("button", { name: /改名测试/ }),
  ).toHaveCount(0);
  await page.reload();
  await page
    .locator(".sidebar")
    .getByRole("button", { name: /改名完成/ })
    .click();
  await page
    .getByRole("button", { name: "查看 改名原件.png", exact: true })
    .click();
  await expect(page.locator(".inspector")).toContainText(
    "改名完成/改名原件.png",
  );
  expect(
    await (await page.request.get(`/api/assets/${asset.id}/original`)).body(),
  ).toEqual(png(240));
  await page.getByRole("button", { name: "关闭详情", exact: true }).click();
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "分组改名", exact: true }).click();
  await expect(dialog).toBeVisible();
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await page.screenshot({ path: "docs/evidence/group-names-narrow.png" });
  await page.setViewportSize({ width: 1440, height: 960 });
  await page.screenshot({ path: "docs/evidence/group-names.png" });
  await dialog.getByRole("button", { name: "取消", exact: true }).click();
  await expect(dialog).toHaveCount(0);
});

test("deleting a group preserves assets and retries after pending uploads or lost acknowledgment", async ({
  page,
}) => {
  const headers = { "x-pimg-request": "1" };
  const a = await (
    await page.request.post("/api/groups", {
      headers,
      data: { name: "删除测试A" },
    })
  ).json();
  const b = await (
    await page.request.post("/api/groups", {
      headers,
      data: { name: "删除测试B" },
    })
  ).json();
  const assets = [];
  for (let i = 0; i < 2; i++) {
    const asset = (
      await (
        await page.request.post(`/api/import?group=${a.id}`, {
          headers,
          multipart: {
            file: {
              name: `删除分组保留-${i}.png`,
              mimeType: "image/png",
              buffer: png(242 + i),
            },
          },
        })
      ).json()
    ).asset;
    assets.push(
      await (
        await page.request.patch(`/api/assets/${asset.id}`, {
          headers,
          data: {
            version: asset.version,
            group_ids: i ? [a.id, b.id] : [a.id],
            tags: ["保留标签"],
          },
        })
      ).json(),
    );
  }
  await page.goto("/");
  await page
    .locator(".sidebar")
    .getByRole("button", { name: /删除测试A/ })
    .click();
  await page
    .getByRole("button", { name: "查看 删除分组保留-0.png", exact: true })
    .click();
  await page.getByLabel("标签", { exact: true }).fill("删除前草稿");
  await page.route(`**/api/assets/${assets[0].id}`, async (route) => {
    if (route.request().method() === "PATCH")
      await route.fulfill({ status: 409, json: { error: "模拟保存冲突" } });
    else await route.continue();
  });
  await page.getByRole("button", { name: "删除分组", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "删除分组", exact: true });
  await expect(dialog).toHaveCount(0);
  await expect(page.getByLabel("标签", { exact: true })).toHaveValue(
    "删除前草稿",
  );
  await page.unroute(`**/api/assets/${assets[0].id}`);
  await page.getByRole("button", { name: "删除分组", exact: true }).click();
  await expect(dialog).toContainText("最后一个分组被删除时");
  expect(
    (await (await page.request.get(`/api/assets/${assets[0].id}`)).json()).tags,
  ).toEqual(["删除前草稿"]);
  await dialog.getByRole("button", { name: "取消", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "删除测试A", exact: true }),
  ).toBeVisible();
  await page.getByRole("button", { name: "删除分组", exact: true }).click();
  await page.setViewportSize({ width: 390, height: 844 });
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await page.screenshot({ path: "docs/evidence/group-deletion-narrow.png" });
  await page.setViewportSize({ width: 1440, height: 960 });
  await page.screenshot({ path: "docs/evidence/group-deletion.png" });
  const upload = await (
    await page.request.post("/api/uploads", {
      headers,
      data: {
        client_key: crypto.randomUUID(),
        name: "pending.png",
        size: 4,
        group_id: a.id,
        hashes: ["0".repeat(64)],
      },
    })
  ).json();
  expect(upload.id).toBeTruthy();
  await dialog
    .getByRole("button", { name: "删除分组，保留素材", exact: true })
    .click();
  await expect(dialog.getByRole("alert")).toContainText("未完成上传");
  expect(
    (await page.request.delete(`/api/uploads/${upload.id}`, { headers })).ok(),
  ).toBe(true);
  let release!: () => void;
  const held = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route(`**/api/groups/${a.id}`, async (route) => {
    await held;
    const response = await route.fetch();
    expect(response.ok()).toBe(true);
    await route.fulfill({ status: 502, json: { error: "模拟删除回执丢失" } });
  });
  await dialog
    .getByRole("button", { name: "删除分组，保留素材", exact: true })
    .click();
  await expect(
    dialog.getByRole("button", { name: "正在删除分组…", exact: true }),
  ).toBeDisabled();
  await page.keyboard.press("Escape");
  await expect(dialog).toBeVisible();
  release();
  await expect(dialog.getByRole("alert")).toContainText("回执丢失");
  const summary = await (await page.request.get("/api/library")).json();
  expect(summary.groups.some((g: { id: string }) => g.id === a.id)).toBe(false);
  await page.unroute(`**/api/groups/${a.id}`);
  await dialog
    .getByRole("button", { name: "删除分组，保留素材", exact: true })
    .click();
  await expect(dialog).toHaveCount(0);
  await expect(
    page.getByRole("heading", { name: "全部素材", exact: true }),
  ).toBeVisible();
  for (let i = 0; i < assets.length; i++) {
    const current = await (
      await page.request.get(`/api/assets/${assets[i].id}`)
    ).json();
    expect(current.group_ids).toEqual(i ? [b.id] : []);
    expect(current.tags).toEqual(i ? ["保留标签"] : ["删除前草稿"]);
    expect(current.locations).toHaveLength(1);
    expect(current.path.startsWith(i ? "删除测试B/" : "未分组/")).toBe(true);
    expect(
      await (
        await page.request.get(`/api/assets/${current.id}/original`)
      ).body(),
    ).toEqual(png(242 + i));
  }
  await page.reload();
  await expect(
    page.locator(".sidebar").getByRole("button", { name: /删除测试A/ }),
  ).toHaveCount(0);
  await expect(
    page.getByRole("button", { name: "查看 删除分组保留-0.png", exact: true }),
  ).toBeVisible();
  await expect(
    page.getByRole("button", { name: "查看 删除分组保留-1.png", exact: true }),
  ).toBeVisible();
});

test("permanent deletion confirms a fixed snapshot, preserves changed entries and survives lost acknowledgments", async ({
  page,
}) => {
  const headers = { "x-pimg-request": "1" };
  const assets = [];
  for (let i = 0; i < 3; i++) {
    const response = await page.request.post("/api/import", {
      headers,
      multipart: {
        file: {
          name: `清理快照-${i}.png`,
          mimeType: "image/png",
          buffer: png(245 + i),
        },
      },
    });
    expect(response.ok()).toBe(true);
    assets.push((await response.json()).asset);
  }
  async function trash(index: number) {
    const asset = assets[index];
    const response = await page.request.post("/api/trash", {
      headers,
      data: { assets: [{ id: asset.id, version: asset.version }] },
    });
    expect(response.ok()).toBe(true);
    expect((await response.json()).items[0].status).toBe("done");
  }
  await trash(0);
  await trash(1);
  await page.goto("/");
  await page.getByRole("button", { name: /^回收站/ }).click();
  await page
    .getByRole("checkbox", { name: "选择 清理快照-0.png", exact: true })
    .check();
  await page.getByRole("button", { name: "永久删除所选", exact: true }).click();
  const dialog = page.getByRole("dialog", {
    name: "永久删除素材",
    exact: true,
  });
  await expect(dialog).toContainText("本次清单：1 个素材");
  await expect(
    dialog.getByRole("button", { name: "确认永久删除", exact: true }),
  ).toBeDisabled();
  await dialog.getByLabel("输入“永久删除”确认").fill("删除");
  await expect(
    dialog.getByRole("button", { name: "确认永久删除", exact: true }),
  ).toBeDisabled();
  await dialog.getByRole("button", { name: "取消", exact: true }).click();
  await expect(dialog).toHaveCount(0);
  const before = await (
    await page.request.get("/api/assets?view=trash&limit=120")
  ).json();
  expect(before.items.some((a: { id: string }) => a.id === assets[0].id)).toBe(
    true,
  );
  await page
    .getByRole("button", { name: "清空整个回收站", exact: true })
    .click();
  await expect(dialog).toContainText(`本次清单：${before.total} 个素材`);
  await page.setViewportSize({ width: 390, height: 844 });
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await page.screenshot({ path: "docs/evidence/trash-purge-narrow.png" });
  await page.setViewportSize({ width: 1440, height: 960 });
  await page.screenshot({ path: "docs/evidence/trash-purge.png" });
  const restored = before.items.find(
    (a: { id: string }) => a.id === assets[1].id,
  );
  expect(
    (
      await page.request.post("/api/trash/restore", {
        headers,
        data: { assets: [{ id: restored.id, version: restored.version }] },
      })
    ).ok(),
  ).toBe(true);
  // A new trash entry after the preview must never join an already confirmed snapshot.
  await trash(2);
  let batchId = "";
  await page.route("**/api/trash/purges/*", async (route) => {
    if (route.request().method() !== "POST") return route.continue();
    const response = await route.fetch();
    expect(response.status()).toBe(202);
    batchId = (await response.json()).id;
    await route.fulfill({ status: 502, json: { error: "模拟确认回执丢失" } });
  });
  await dialog.getByLabel("输入“永久删除”确认").fill("永久删除");
  await dialog
    .getByRole("button", { name: "确认永久删除", exact: true })
    .click();
  await expect(dialog.getByRole("status")).toContainText("清理结束", {
    timeout: 20000,
  });
  expect(batchId).toBeTruthy();
  await page.unroute("**/api/trash/purges/*");
  const result = await (
    await page.request.get(`/api/trash/purges/${batchId}`)
  ).json();
  expect(result.deleted).toBe(before.total - 1);
  expect(result.failed).toBe(1);
  await expect(dialog).toContainText("素材已还原或被修改");
  expect((await page.request.get(`/api/assets/${assets[0].id}`)).status()).toBe(
    404,
  );
  expect((await page.request.get(`/api/assets/${assets[1].id}`)).ok()).toBe(
    true,
  );
  const after = await (
    await page.request.get("/api/assets?view=trash&limit=120")
  ).json();
  expect(after.items.map((a: { id: string }) => a.id)).toEqual([assets[2].id]);
  await dialog.getByRole("button", { name: "关闭", exact: true }).click();
  await page.reload();
  await page.getByRole("button", { name: /^回收站/ }).click();
  await page.getByRole("button", { name: "清理记录", exact: true }).click();
  const history = page.getByRole("dialog", { name: "清理记录", exact: true });
  await history
    .getByRole("button", {
      name: new RegExp(`已删除 ${before.total - 1}/${before.total}`),
    })
    .click();
  await expect(dialog.getByRole("status")).toContainText("清理结束");
  await dialog.getByRole("button", { name: "关闭", exact: true }).click();
  await expect(
    page.getByRole("button", { name: "查看 清理快照-2.png", exact: true }),
  ).toBeVisible();
});

test("thumbnail canvases bound requests, cancel queued work and release decoded bitmaps", async ({
  page,
}) => {
  const headers = { "x-pimg-request": "1" };
  for (let i = 0; i < 6; i++) {
    const response = await page.request.post("/api/import", {
      headers,
      multipart: {
        file: {
          name: `位图释放-${i}.png`,
          mimeType: "image/png",
          buffer: png(90 + i),
        },
      },
    });
    expect(response.ok()).toBe(true);
  }
  await expect
    .poll(async () => {
      const listing = await (
        await page.request.get("/api/assets?limit=120")
      ).json();
      const items = listing.items.filter(
        (a: { name: string; thumbnail: string }) =>
          a.name.startsWith("位图释放-"),
      );
      return (
        items.length === 6 &&
        items.every((a: { thumbnail: string }) => a.thumbnail === "ready")
      );
    })
    .toBe(true);
  await page.addInitScript(() => {
    const stats = {
      created: 0,
      closed: 0,
      active: 0,
      maximum: 0,
      fetching: 0,
      maxFetching: 0,
    };
    const fetchThumbnail = window.fetch.bind(window);
    window.fetch = async (input, options) => {
      if (typeof input !== "string" || !input.includes("/thumbnail?"))
        return fetchThumbnail(input, options);
      stats.fetching++;
      stats.maxFetching = Math.max(stats.maxFetching, stats.fetching);
      try {
        return await fetchThumbnail(input, options);
      } finally {
        stats.fetching--;
      }
    };
    Object.assign(window, { bitmapStats: stats });
    const decode = window.createImageBitmap.bind(window);
    window.createImageBitmap = async (
      ...args: Parameters<typeof createImageBitmap>
    ) => {
      stats.active++;
      stats.maximum = Math.max(stats.maximum, stats.active);
      try {
        const bitmap: ImageBitmap = await Reflect.apply(decode, window, args);
        stats.created++;
        return bitmap;
      } finally {
        stats.active--;
      }
    };
    const close = ImageBitmap.prototype.close;
    const closed = new WeakSet<ImageBitmap>();
    ImageBitmap.prototype.close = function () {
      if (!closed.has(this)) {
        stats.closed++;
        closed.add(this);
      }
      return close.call(this);
    };
  });
  let release!: () => void;
  const gate = new Promise<void>((resolve) => {
    release = resolve;
  });
  let requests = 0;
  await page.route("**/thumbnail?**", async (route) => {
    requests++;
    await gate;
    await route.continue().catch(() => {});
  });
  try {
    await page.goto("/");
    await expect.poll(() => requests).toBeGreaterThanOrEqual(2);
    const pending = await page
      .locator(".asset-artwork canvas")
      .elementHandles();
    expect(pending.length).toBeGreaterThan(2);
    await page.getByLabel("搜索素材").fill("没有此位图素材");
    await expect(page.locator(".asset-artwork canvas")).toHaveCount(0);
    await expect
      .poll(() =>
        page.evaluate(
          () =>
            (window as unknown as { bitmapStats: { fetching: number } })
              .bitmapStats.fetching,
        ),
      )
      .toBe(0);
    expect(
      await page.evaluate(
        () =>
          (window as unknown as { bitmapStats: { maxFetching: number } })
            .bitmapStats.maxFetching,
      ),
    ).toBeLessThanOrEqual(2);
    for (const handle of pending) {
      expect(
        await handle.evaluate((el: HTMLCanvasElement) => [el.width, el.height]),
      ).toEqual([0, 0]);
      await handle.dispose();
    }
  } finally {
    release();
    await page.unroute("**/thumbnail?**");
  }
  await page.getByLabel("搜索素材").fill("位图释放-");
  const ready = page.locator(
    '.asset-artwork canvas[data-artwork-state="ready"]',
  );
  await expect(ready).toHaveCount(6);
  await expect
    .poll(() =>
      page.evaluate(() => {
        const s = (
          window as unknown as {
            bitmapStats: { created: number; closed: number; active: number };
          }
        ).bitmapStats;
        return s.created >= 6 && s.closed === s.created && s.active === 0;
      }),
    )
    .toBe(true);
  expect(
    await page.evaluate(
      () =>
        (window as unknown as { bitmapStats: { maximum: number } }).bitmapStats
          .maximum,
    ),
  ).toBeLessThanOrEqual(2);
  const released = await ready.elementHandles();
  expect(
    await ready.first().evaluate((el: HTMLCanvasElement) => {
      const data = el
        .getContext("2d")!
        .getImageData(0, 0, el.width, el.height).data;
      return [...data].some((value, index) => index % 4 === 3 && value !== 0);
    }),
  ).toBe(true);
  await page.screenshot({ path: "docs/evidence/thumbnail-bitmap-desktop.png" });
  await page.setViewportSize({ width: 390, height: 844 });
  expect(
    await page.evaluate(
      () => document.documentElement.scrollWidth <= innerWidth,
    ),
  ).toBe(true);
  await expect
    .poll(() =>
      page.locator(".asset-artwork canvas").evaluateAll((nodes) => {
        const visible = nodes.filter((node) => {
          const r = node.closest(".asset-artwork")!.getBoundingClientRect();
          return r.bottom > 0 && r.top < innerHeight;
        });
        return (
          visible.length > 0 &&
          visible.every(
            (node) =>
              (node as HTMLCanvasElement).dataset.artworkState === "ready",
          )
        );
      }),
    )
    .toBe(true);
  await page.screenshot({ path: "docs/evidence/thumbnail-bitmap-narrow.png" });
  await page.getByLabel("搜索素材").fill("没有此位图素材");
  await expect(page.locator(".asset-artwork canvas")).toHaveCount(0);
  for (const handle of released) {
    expect(
      await handle.evaluate((el: HTMLCanvasElement) => [el.width, el.height]),
    ).toEqual([0, 0]);
    await handle.dispose();
  }
});

test("thumbnail view falls back to native images without bitmap support", async ({
  page,
}) => {
  const response = await page.request.post("/api/import", {
    headers: { "x-pimg-request": "1" },
    multipart: {
      file: { name: "位图兼容.png", mimeType: "image/png", buffer: png(96) },
    },
  });
  expect(response.ok()).toBe(true);
  await page.addInitScript(() => {
    Object.defineProperty(window, "createImageBitmap", {
      configurable: true,
      value: undefined,
    });
  });
  await page.goto("/");
  await page.getByLabel("搜索素材").fill("位图兼容.png");
  const tile = page.getByRole("button", {
    name: "查看 位图兼容.png",
    exact: true,
  });
  await expect(tile.locator("img")).toBeVisible();
  await expect
    .poll(() =>
      tile
        .locator("img")
        .evaluate(
          (img: HTMLImageElement) => img.complete && img.naturalWidth > 0,
        ),
    )
    .toBe(true);
  await expect(tile.locator("canvas")).toHaveCount(0);
  await tile.dblclick();
  await expect(
    page.getByRole("dialog", { name: "位图兼容.png", exact: true }),
  ).toBeVisible();
});

test("thumbnail bodies over the byte limit are canceled before decoding", async ({
  page,
}) => {
  const ids: string[] = [];
  for (let i = 0; i < 2; i++) {
    const response = await page.request.post("/api/import", {
      headers: { "x-pimg-request": "1" },
      multipart: {
        file: {
          name: `位图超限-${i}.png`,
          mimeType: "image/png",
          buffer: png(97 + i),
        },
      },
    });
    expect(response.ok()).toBe(true);
    ids.push((await response.json()).asset.id);
  }
  await page.addInitScript(
    ({ ids }) => {
      const state = { canceled: [] as string[], decoded: 0 };
      Object.assign(window, { oversizedThumbnails: state });
      const request = window.fetch.bind(window);
      window.fetch = async (input, options) => {
        const url =
          typeof input === "string"
            ? input
            : input instanceof Request
              ? input.url
              : input.href;
        const index = ids.findIndex((id) =>
          url.includes(`/assets/${id}/thumbnail`),
        );
        if (index === -1) return request(input, options);
        return new Response(
          new ReadableStream({
            start(controller) {
              controller.enqueue(new Uint8Array(index === 0 ? 1024 * 1024 : 1));
              if (index === 0) controller.enqueue(new Uint8Array(1));
            },
            cancel() {
              state.canceled.push(ids[index]);
            },
          }),
          {
            headers:
              index === 0
                ? { "content-type": "image/jpeg; x-fixture=oversized" }
                : {
                    "content-type": "image/jpeg; x-fixture=oversized",
                    "content-length": String(2 * 1024 * 1024),
                  },
          },
        );
      };
      const decode = window.createImageBitmap.bind(window);
      window.createImageBitmap = (
        ...args: Parameters<typeof createImageBitmap>
      ) => {
        if (
          args[0] instanceof Blob &&
          args[0].type.includes("x-fixture=oversized")
        )
          state.decoded++;
        return Reflect.apply(decode, window, args);
      };
    },
    { ids },
  );
  await page.goto("/");
  await page.getByLabel("搜索素材").fill("位图超限-");
  for (let i = 0; i < 2; i++)
    await expect(
      page
        .getByRole("button", { name: `查看 位图超限-${i}.png`, exact: true })
        .locator(".artwork-placeholder"),
    ).toBeVisible();
  await expect
    .poll(() =>
      page.evaluate(
        () =>
          (window as unknown as { oversizedThumbnails: { canceled: string[] } })
            .oversizedThumbnails.canceled.length,
      ),
    )
    .toBeGreaterThanOrEqual(2);
  expect(
    await page.evaluate(
      () =>
        (window as unknown as { oversizedThumbnails: { decoded: number } })
          .oversizedThumbnails.decoded,
    ),
  ).toBe(0);
});
