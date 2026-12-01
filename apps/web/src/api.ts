export type Kind = "image" | "video" | "audio";
export type Asset = {
  id: string;
  name: string;
  path: string;
  group_ids: string[];
  locations: { group_id: string | null; path: string }[];
  sha256: string;
  size: number;
  kind: Kind;
  mime: string;
  tags: string[];
  version: number;
  thumbnail: string;
  deleted_at: string | null;
  created_at: string;
  media_format: string | null;
  width: number | null;
  height: number | null;
  duration: number | null;
  probe_status: string;
  media_error: string | null;
};
export type Group = { id: string; name: string; count: number };
export type Summary = {
  groups: Group[];
  total: number;
  ungrouped: number;
  untagged: number;
  unorganized: number;
  bytes: number;
  stored_bytes: number;
  copies: number;
  trash_count: number;
  trash_bytes: number;
  version_bytes: number;
  cache_bytes: number;
  cache_budget: number;
  tags: string[];
};
export type Listing = {
  items: Asset[];
  total: number;
  offset: number;
  limit: number;
};

export class ApiError extends Error {
  constructor(
    message: string,
    public status: number,
  ) {
    super(message);
  }
}

let sessionGeneration = 0;

export async function apiResponse(
  path: string,
  options: RequestInit = {},
): Promise<Response> {
  const generation = sessionGeneration;
  const headers = new Headers(options.headers);
  if (options.method && options.method !== "GET")
    headers.set("x-pimg-request", "1");
  if (typeof options.body === "string")
    headers.set("Content-Type", "application/json");
  const response = await fetch(`/api${path}`, { ...options, headers });
  if (!response.ok) {
    if (
      response.status === 401 &&
      path !== "/auth/session" &&
      generation === sessionGeneration
    )
      window.dispatchEvent(new Event("pimg-session-expired"));
    const payload = await response.json().catch(() => null);
    throw new ApiError(
      payload?.error ?? `请求失败（${response.status}）`,
      response.status,
    );
  }
  if (
    path === "/auth/session" &&
    ["POST", "PUT", "DELETE"].includes(options.method ?? "")
  )
    sessionGeneration++;
  return response;
}

export async function api<T>(
  path: string,
  options: RequestInit = {},
): Promise<T> {
  return (await apiResponse(path, options)).json() as Promise<T>;
}

export function bytes(size: number): string {
  if (size < 1024) return `${size} B`;
  const exponent = Math.min(Math.floor(Math.log(size) / Math.log(1024)), 3);
  return `${(size / 1024 ** exponent).toFixed(exponent === 1 ? 0 : 1)} ${["B", "KiB", "MiB", "GiB"][exponent]}`;
}

export const original = (asset: Asset) =>
  `/api/assets/${asset.id}/original?content=${asset.sha256}`;
export const thumb = (asset: Asset) =>
  `/api/assets/${asset.id}/thumbnail?content=${asset.sha256}&recipe=2`;
export const previewImage = (asset: Asset, attempt = 0) =>
  `/api/assets/${asset.id}/preview?content=${asset.sha256}&recipe=1&retry=${attempt}`;
export const mediaLabels = { image: "图片", video: "视频", audio: "音频" };
export const message = (error: unknown) =>
  error instanceof Error ? error.message : "操作失败，请重试";
