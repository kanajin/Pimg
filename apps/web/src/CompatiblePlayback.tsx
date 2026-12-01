import { useEffect, useState } from "react";
import { api, message, original, type Asset } from "./api";

type Status = {
  state: "missing" | "running" | "ready" | "failed" | "canceled";
  job?: string;
  url?: string;
  error?: string;
};

export function useCompatiblePlayback(asset?: Asset) {
  const endpoint =
    asset && asset.kind !== "image"
      ? `/assets/${asset.id}/playback?content=${asset.sha256}`
      : "";
  const [result, setResult] = useState<{ endpoint: string; status: Status }>();
  const [selected, setSelected] = useState("");
  const [refresh, setRefresh] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const status = result?.endpoint === endpoint ? result.status : undefined;
  useEffect(() => {
    if (!endpoint) return;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    setError("");
    async function poll() {
      try {
        const status = await api<Status>(endpoint, {
          signal: controller.signal,
        });
        if (controller.signal.aborted) return;
        setResult({ endpoint, status });
        if (status.state === "running") timer = setTimeout(poll, 1000);
      } catch (error) {
        if (!controller.signal.aborted) setError(message(error));
      }
    }
    void poll();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [endpoint, refresh]);
  useEffect(() => {
    if (!endpoint) return;
    const restored = () => setRefresh((value) => value + 1);
    window.addEventListener("pimg-session-restored", restored);
    return () => window.removeEventListener("pimg-session-restored", restored);
  }, [endpoint]);
  const compatible =
    !!endpoint &&
    selected === endpoint &&
    status?.state === "ready" &&
    !!status.url;
  async function generate() {
    if (!endpoint || busy) return;
    setBusy(true);
    setError("");
    try {
      const status = await api<Status>(endpoint, { method: "POST" });
      setSelected(endpoint);
      setResult({ endpoint, status });
      setRefresh((value) => value + 1);
    } catch (error) {
      setError(message(error));
    } finally {
      setBusy(false);
    }
  }
  async function cancel() {
    if (!status?.job || busy) return;
    setBusy(true);
    setError("");
    try {
      const next = await api<Status>(
        `${endpoint}&job=${encodeURIComponent(status.job)}`,
        { method: "DELETE" },
      );
      setResult({ endpoint, status: next });
      setRefresh((value) => value + 1);
    } catch (error) {
      setError(message(error));
    } finally {
      setBusy(false);
    }
  }
  return {
    source: asset ? (compatible ? status.url! : original(asset)) : undefined,
    enabled: !!endpoint,
    compatible,
    status,
    busy,
    error,
    generate,
    cancel,
    original: () => setSelected(""),
  };
}

export function CompatiblePlayback({
  playback,
}: {
  playback: ReturnType<typeof useCompatiblePlayback>;
}) {
  if (!playback.enabled) return null;
  return (
    <div className="compatible-playback">
      {playback.status?.state === "running" ? (
        <>
          <p role="status">正在生成兼容播放，可关闭窗口稍后回来；原件保留。</p>
          <button
            className="quiet-button"
            disabled={playback.busy}
            onClick={() => void playback.cancel()}
          >
            取消生成
          </button>
        </>
      ) : (
        <>
          <button
            className="quiet-button"
            disabled={playback.busy}
            onClick={() =>
              void (playback.compatible
                ? playback.original()
                : playback.generate())
            }
          >
            {playback.compatible
              ? "播放原件"
              : playback.busy
                ? "正在请求…"
                : playback.status?.state === "ready"
                  ? "使用兼容版本"
                  : "生成兼容播放"}
          </button>
          <p>
            {playback.compatible
              ? "正在播放兼容副本；下载和编辑仍使用原件。"
              : "原件无法播放时可生成有损兼容副本；视频最高 720p，最长 2 小时，占用缓存与服务端处理时间。"}
          </p>
        </>
      )}
      {(playback.error || playback.status?.error) && (
        <p role="alert">{playback.error || playback.status?.error}</p>
      )}
    </div>
  );
}
