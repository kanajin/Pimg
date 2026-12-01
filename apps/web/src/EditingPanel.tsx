import { VideoEditor } from "./VideoEditor";
import { AudioEditor } from "./AudioEditor";
import { useEffect, useRef, useState, type PointerEvent } from "react";
import { ApiError, api, bytes, message, thumb, type Asset } from "./api";

type Job = {
  id: string;
  asset_id: string;
  asset_name: string;
  state: string;
  cancel_requested: boolean;
  result: string | null;
  error: string | null;
  created_at: string;
};
type Version = {
  id: string;
  name: string;
  size: number;
  copies: number;
  created_at: string;
};
const labels: Record<string, string> = {
  queued: "等待处理",
  running: "正在处理",
  publishing: "正在保存全部副本",
  complete: "已完成",
  failed: "失败",
  canceled: "已取消",
};
const active = (job: Job) =>
  ["queued", "running", "publishing"].includes(job.state);

export function EditingPanel({
  asset,
  onCompleted,
}: {
  asset: Asset | null;
  onCompleted: (asset: Asset) => void;
}) {
  const [rect, setRect] = useState({ x: 0, y: 0, width: 100, height: 100 });
  const [videoOperation, setVideoOperation] = useState<object | null>(null);
  const [audioOperation, setAudioOperation] = useState<object | null>(null);
  const [mode, setMode] = useState("new");
  const [confirmed, setConfirmed] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [jobs, setJobs] = useState<Job[]>([]);
  const [versions, setVersions] = useState<Version[]>([]);
  const [reload, setReload] = useState(0);
  const seen = useRef(new Set<string>());
  const tracked = useRef(new Set<string>());
  const callback = useRef(onCompleted);
  callback.current = onCompleted;
  const request = useRef<{ json: string; key: string } | null>(null);
  const anchor = useRef<{ x: number; y: number } | null>(null);
  useEffect(() => {
    setRect({ x: 0, y: 0, width: 100, height: 100 });
    setConfirmed(false);
  }, [asset?.sha256]);
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    async function poll() {
      try {
        const list = await api<Job[]>("/edits", { signal: controller.signal });
        if (controller.signal.aborted) return;
        setJobs(list);
        for (const job of list) {
          if (active(job)) tracked.current.add(job.id);
          if (
            job.state === "complete" &&
            tracked.current.has(job.id) &&
            !seen.current.has(job.id) &&
            job.result
          ) {
            const receipt = JSON.parse(job.result) as Asset;
            try {
              const current = await api<Asset>(`/assets/${receipt.id}`, {
                signal: controller.signal,
              });
              if (controller.signal.aborted) return;
              seen.current.add(job.id);
              callback.current(current);
              setNotice(`编辑已完成：${current.name}`);
            } catch (error) {
              if (error instanceof ApiError && error.status === 404) {
                seen.current.add(job.id);
                setNotice(
                  "编辑已完成，素材后来被移出了当前素材库，请在回收站检查。",
                );
              } else throw error;
            }
          }
        }
        if (list.some(active)) timer = setTimeout(poll, 1000);
      } catch (error) {
        if (!controller.signal.aborted) {
          setError(message(error));
          timer = setTimeout(poll, 3000);
        }
      }
    }
    void poll();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [reload]);
  useEffect(() => {
    if (!asset) return;
    const controller = new AbortController();
    api<Version[]>(`/assets/${asset.id}/versions`, {
      signal: controller.signal,
    })
      .then(setVersions)
      .catch((error) => {
        if (!controller.signal.aborted) setError(message(error));
      });
    return () => controller.abort();
  }, [asset?.id, asset?.version, reload]);

  async function submit(operation: object, saveMode = mode) {
    if (!asset || busy) return;
    if (saveMode === "replace" && !confirmed) return;
    const payload = {
      asset_id: asset.id,
      version: asset.version,
      mode: saveMode,
      operation,
    };
    const json = JSON.stringify(payload);
    if (request.current?.json !== json)
      request.current = { json, key: crypto.randomUUID() };
    setBusy(true);
    setError("");
    try {
      const job = await api<Job>("/edits", {
        method: "POST",
        body: JSON.stringify({ ...payload, client_key: request.current.key }),
      });
      tracked.current.add(job.id);
      setNotice(
        `任务已提交：${labels[job.state]}。关闭窗口不会中断处理，可从“编辑任务”继续查看。`,
      );
      setReload((n) => n + 1);
    } catch (error) {
      setError(message(error));
    } finally {
      setBusy(false);
    }
  }
  function point(event: PointerEvent<HTMLDivElement>) {
    const bounds = event.currentTarget.getBoundingClientRect();
    return {
      x: Math.max(
        0,
        Math.min(100, ((event.clientX - bounds.left) / bounds.width) * 100),
      ),
      y: Math.max(
        0,
        Math.min(100, ((event.clientY - bounds.top) / bounds.height) * 100),
      ),
    };
  }
  const valid =
    Object.values(rect).every(Number.isFinite) &&
    rect.x >= 0 &&
    rect.y >= 0 &&
    rect.width > 0 &&
    rect.height > 0 &&
    rect.x + rect.width <= 100.000001 &&
    rect.y + rect.height <= 100.000001;
  const pendingForAsset = jobs.some(
    (job) => job.asset_id === asset?.id && active(job),
  );
  return (
    <div className="editing-panel">
      {asset && (
        <>
          <h3>{asset.name}</h3>
          {asset.kind === "image" && (
            <>
              <p>
                在预览上拖出裁剪区域，或填写百分比。按显示方向裁剪，输出静态
                PNG；动图仅保留第一帧。原件留在服务端处理。
              </p>
              {asset.thumbnail === "ready" && (
                <div
                  className="crop-stage"
                  onPointerDown={(event) => {
                    if (busy || pendingForAsset) return;
                    event.preventDefault();
                    anchor.current = point(event);
                    event.currentTarget.setPointerCapture(event.pointerId);
                  }}
                  onPointerMove={(event) => {
                    if (!anchor.current) return;
                    const p = point(event),
                      a = anchor.current;
                    setRect({
                      x: Math.min(p.x, a.x),
                      y: Math.min(p.y, a.y),
                      width: Math.abs(p.x - a.x),
                      height: Math.abs(p.y - a.y),
                    });
                  }}
                  onPointerUp={() => {
                    anchor.current = null;
                  }}
                  onPointerCancel={() => {
                    anchor.current = null;
                  }}
                >
                  <img src={thumb(asset)} alt="裁剪预览" draggable={false} />
                  <div
                    className="crop-rectangle"
                    style={{
                      left: `${rect.x}%`,
                      top: `${rect.y}%`,
                      width: `${rect.width}%`,
                      height: `${rect.height}%`,
                    }}
                  />
                </div>
              )}
              {asset.thumbnail !== "ready" && (
                <p className="subtle">
                  {["pending", "processing"].includes(asset.thumbnail)
                    ? "裁剪预览生成中，可以先填写区域比例。"
                    : "当前没有可用预览，可以填写区域比例裁剪。"}
                </p>
              )}
              <div className="crop-fields">
                {(
                  [
                    ["x", "左边距"],
                    ["y", "上边距"],
                    ["width", "宽度"],
                    ["height", "高度"],
                  ] as const
                ).map(([key, label]) => (
                  <label key={key}>
                    {label}（%）
                    <input
                      type="number"
                      min="0"
                      max="100"
                      step="0.1"
                      value={
                        Number.isFinite(rect[key])
                          ? Number(rect[key].toFixed(2))
                          : ""
                      }
                      disabled={busy || pendingForAsset}
                      onChange={(event) =>
                        setRect((r) => ({
                          ...r,
                          [key]: event.target.valueAsNumber,
                        }))
                      }
                    />
                  </label>
                ))}
              </div>
            </>
          )}
          {asset.kind === "audio" && (
            <AudioEditor
              asset={asset}
              disabled={busy || pendingForAsset}
              onChange={setAudioOperation}
            />
          )}
          {(asset.kind === "image" ||
            asset.kind === "audio" ||
            asset.kind === "video") && (
            <label className="field-label">
              保存方式
              <select
                aria-label="编辑保存方式"
                value={mode}
                disabled={busy || pendingForAsset}
                onChange={(e) => {
                  setMode(e.target.value);
                  setConfirmed(false);
                }}
              >
                <option value="new">另存为新素材（继承分组与标签）</option>
                <option value="replace">
                  覆盖当前素材（同步全部副本，保留旧版）
                </option>
              </select>
            </label>
          )}
          {asset.kind === "video" && (
            <VideoEditor
              asset={asset}
              disabled={busy || pendingForAsset}
              onChange={setVideoOperation}
            />
          )}
          <label className="edit-confirm">
            <input
              type="checkbox"
              checked={confirmed}
              onChange={(e) => setConfirmed(e.target.checked)}
            />
            允许更新当前素材的全部副本，并保留可恢复旧版
          </label>
          {asset.kind === "image" && (
            <button
              className="primary-button"
              disabled={
                busy ||
                pendingForAsset ||
                !valid ||
                (mode === "replace" && !confirmed)
              }
              onClick={() =>
                void submit({
                  type: "crop",
                  x: rect.x / 100,
                  y: rect.y / 100,
                  width: rect.width / 100,
                  height: rect.height / 100,
                })
              }
            >
              提交裁剪
            </button>
          )}
          {asset.kind === "audio" && (
            <button
              className="primary-button"
              disabled={
                busy ||
                pendingForAsset ||
                !audioOperation ||
                (mode === "replace" && !confirmed)
              }
              onClick={() => {
                if (audioOperation) void submit(audioOperation);
              }}
            >
              提交音频编辑
            </button>
          )}
          {asset.kind === "video" && (
            <button
              className="primary-button"
              disabled={
                busy ||
                pendingForAsset ||
                !videoOperation ||
                (mode === "replace" && !confirmed)
              }
              onClick={() => {
                if (videoOperation) void submit(videoOperation);
              }}
            >
              提交视频编辑
            </button>
          )}
          <h3>可恢复旧版</h3>
          <p>
            恢复旧版只替换内容，保留当前分组和标签，并为当前内容再保留一版。旧版占用空间，不自动清理。
          </p>
          {versions.length ? (
            versions.map((v) => (
              <div className="edit-job" key={v.id}>
                <span>
                  {v.name}
                  <small>
                    {new Date(v.created_at).toLocaleString("zh-CN")} ·{" "}
                    {v.copies} 份 · {bytes(v.size * v.copies)}
                  </small>
                </span>
                <button
                  disabled={busy || pendingForAsset || !confirmed}
                  onClick={() =>
                    void submit(
                      { type: "restore", version_id: v.id },
                      "replace",
                    )
                  }
                >
                  恢复此版
                </button>
              </div>
            ))
          ) : (
            <p className="subtle">尚无覆盖编辑留下的旧版。</p>
          )}
        </>
      )}
      {notice && <p role="status">{notice}</p>}
      {error && (
        <p role="alert" className="form-error">
          {error}
        </p>
      )}
      <h3>编辑任务</h3>
      <button
        className="outline-button"
        onClick={() => setReload((n) => n + 1)}
      >
        刷新任务
      </button>
      {jobs.length === 0 && <p className="subtle">暂无编辑任务。</p>}
      {jobs.map((job) => (
        <div className="edit-job" key={job.id}>
          <span>
            {job.asset_name} · {labels[job.state]}
            {job.cancel_requested && active(job)
              ? " · 已请求取消，等待处理停止"
              : ""}
            <small>
              {new Date(job.created_at).toLocaleString("zh-CN")}
              {job.error ? ` · ${job.error}` : ""}
            </small>
          </span>
          {["queued", "running"].includes(job.state) && (
            <button
              disabled={job.cancel_requested}
              onClick={() => {
                void api(`/edits/${job.id}`, { method: "DELETE" })
                  .then(() => setReload((n) => n + 1))
                  .catch((e) => setError(message(e)));
              }}
            >
              取消任务
            </button>
          )}
        </div>
      ))}
    </div>
  );
}
