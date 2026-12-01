import { api, type Asset } from "./api";

const CHUNK = 4 * 1024 * 1024;
const KEY = "pimg.uploads.v1";
export type ImportResult = {
  duplicate: boolean;
  group_added?: boolean;
  asset: Asset;
};
export type UploadSession = {
  id: string;
  client_key: string;
  name: string;
  size: number;
  group_id: string | null;
  offset: number;
  state: "uploading" | "committing" | "complete";
  expires_at: number;
  result?: ImportResult;
};

async function digest(data: ArrayBuffer) {
  return Array.from(
    new Uint8Array(await crypto.subtle.digest("SHA-256", data)),
    (b) => b.toString(16).padStart(2, "0"),
  ).join("");
}

export async function uploadFile(
  file: File,
  group: string | null,
  resume: UploadSession | null,
  signal: AbortSignal,
  progress: (offset: number, phase: string) => void,
): Promise<ImportResult> {
  if (!file.size || file.size > 2 * 1024 ** 3)
    throw new Error("文件必须大于零且不超过 2 GiB");
  if (resume && (file.name !== resume.name || file.size !== resume.size))
    throw new Error("请选择该任务原来的文件，文件名和大小必须一致");
  const hashes: string[] = [];
  for (let offset = 0; offset < file.size; offset += CHUNK) {
    signal.throwIfAborted();
    progress(offset, "正在检查文件");
    hashes.push(
      await digest(await file.slice(offset, offset + CHUNK).arrayBuffer()),
    );
  }
  signal.throwIfAborted();
  const fingerprint = await digest(
    new TextEncoder().encode(
      JSON.stringify({ name: file.name, size: file.size, group, hashes }),
    ).buffer,
  );
  let saved: Record<string, string>;
  try {
    saved = JSON.parse(localStorage.getItem(KEY) ?? "{}");
  } catch {
    saved = {};
  }
  if (!saved || typeof saved !== "object" || Array.isArray(saved)) saved = {};
  const clientKey =
    resume?.client_key ?? saved[fingerprint] ?? crypto.randomUUID();
  // Store the key before sending: a lost creation response must not create another task.
  saved[fingerprint] = clientKey;
  if (!resume)
    localStorage.setItem(
      KEY,
      JSON.stringify(Object.fromEntries(Object.entries(saved).slice(-100))),
    );
  let session = await api<UploadSession>("/uploads", {
    method: "POST",
    signal,
    body: JSON.stringify({
      client_key: clientKey,
      name: file.name,
      size: file.size,
      group_id: group,
      hashes,
    }),
  });
  let failures = 0;
  while (session.state === "uploading" && session.offset < file.size) {
    signal.throwIfAborted();
    progress(session.offset, "正在上传");
    try {
      session = await api<UploadSession>(
        `/uploads/${session.id}?offset=${session.offset}`,
        {
          method: "PUT",
          body: file.slice(session.offset, session.offset + CHUNK),
          signal,
        },
      );
      failures = 0;
    } catch (error) {
      signal.throwIfAborted();
      if (++failures > 2) throw error;
      // Ask the server instead of guessing whether a lost response committed the chunk.
      session = await api<UploadSession>(`/uploads/${session.id}`, { signal });
    }
  }
  signal.throwIfAborted();
  progress(file.size, "正在校验并入库");
  if (session.state !== "complete")
    session = await api<UploadSession>(`/uploads/${session.id}/complete`, {
      method: "POST",
      signal,
    });
  if (!session.result) throw new Error("入库结果尚未就绪，请稍后继续该任务");
  // Read again so another tab's task key is not removed by a stale snapshot.
  try {
    const current = JSON.parse(localStorage.getItem(KEY) ?? "{}");
    delete current[fingerprint];
    localStorage.setItem(KEY, JSON.stringify(current));
  } catch {
    /* The durable server receipt still makes a retry safe. */
  }
  return session.result;
}
