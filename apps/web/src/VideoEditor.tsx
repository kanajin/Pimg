import {
  CompatiblePlayback,
  useCompatiblePlayback,
} from "./CompatiblePlayback";
import { useMediaPlayer } from "./useMediaPlayer";
import { useEffect, useRef, useState, type PointerEvent } from "react";
import { api, message, thumb, type Asset, type Listing } from "./api";

type Crop = { x: number; y: number; width: number; height: number };
type Segment = {
  asset: Asset;
  key: string;
  start: string;
  end: string;
  crop: Crop;
};
const segment = (asset: Asset): Segment => ({
  asset,
  key: crypto.randomUUID(),
  start: "0",
  end: asset.duration?.toFixed(3) ?? "",
  crop: { x: 0, y: 0, width: 100, height: 100 },
});
function dimensions(asset: Asset) {
  const width = asset.width ?? 1280,
    height = asset.height ?? 720;
  const scale = Math.min(
    1,
    1920 / width,
    1920 / height,
    Math.sqrt((1920 * 1080) / (width * height)),
  );
  return {
    width: String(Math.max(32, Math.floor((width * scale) / 2) * 2)),
    height: String(Math.max(32, Math.floor((height * scale) / 2) * 2)),
  };
}
export function VideoEditor({
  asset,
  disabled,
  onChange,
}: {
  asset: Asset;
  disabled: boolean;
  onChange: (operation: object | null) => void;
}) {
  const [segments, setSegments] = useState(() => [segment(asset)]);
  const [size, setSize] = useState(() => dimensions(asset));
  const [compression, setCompression] = useState("quality");
  const [target, setTarget] = useState(
    String(Math.max(0.25, Math.min(200, Math.round(asset.size / 2097152)))),
  );
  const [query, setQuery] = useState("");
  const [choices, setChoices] = useState<Asset[]>([]);
  const [total, setTotal] = useState(0);
  const [error, setError] = useState("");
  const [preview, setPreview] = useState<Segment | null>(null);
  const playback = useCompatiblePlayback(preview?.asset);
  const { player, attachPlayer } = useMediaPlayer<HTMLVideoElement>(
    playback.source,
  );
  const anchor = useRef<{ key: string; x: number; y: number } | null>(null);
  useEffect(() => {
    setSegments([segment(asset)]);
    setSize(dimensions(asset));
    setPreview(null);
  }, [asset.id, asset.version]);
  useEffect(() => {
    setSegments((list) =>
      list.map((s) =>
        s.asset.id === asset.id &&
        s.asset.version === asset.version &&
        s.asset.thumbnail !== asset.thumbnail
          ? { ...s, asset: { ...s.asset, thumbnail: asset.thumbnail } }
          : s,
      ),
    );
  }, [asset.id, asset.version, asset.thumbnail]);
  useEffect(() => {
    const controller = new AbortController();
    const timer = setTimeout(() => {
      api<Listing>(
        `/assets?kind=video&limit=24&q=${encodeURIComponent(query)}`,
        { signal: controller.signal },
      )
        .then((list) => {
          setChoices(list.items);
          setSegments((current) =>
            current.map((s) => {
              const fresh = list.items.find(
                (a) => a.id === s.asset.id && a.version === s.asset.version,
              );
              return fresh && fresh.thumbnail !== s.asset.thumbnail
                ? { ...s, asset: { ...s.asset, thumbnail: fresh.thumbnail } }
                : s;
            }),
          );
          setTotal(list.total);
          setError("");
        })
        .catch((error) => {
          if (!controller.signal.aborted) setError(message(error));
        });
    }, 200);
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [query, asset.sha256]);
  const duration = segments.reduce(
    (sum, s) => sum + Number(s.end) - Number(s.start),
    0,
  );
  const width = Number(size.width),
    height = Number(size.height),
    targetBytes = Math.floor(Number(target) * 1048576);
  const valid =
    segments.length > 0 &&
    segments.length <= 16 &&
    duration > 0 &&
    duration <= 7200 &&
    Number.isInteger(width) &&
    Number.isInteger(height) &&
    width >= 32 &&
    height >= 32 &&
    width <= 1920 &&
    height <= 1920 &&
    width % 2 === 0 &&
    height % 2 === 0 &&
    width * height <= 1920 * 1080 &&
    (compression !== "size" ||
      (Number.isFinite(targetBytes) &&
        targetBytes >= 262144 &&
        targetBytes <= 2147483648)) &&
    segments.every(
      (s) =>
        s.start !== "" &&
        s.end !== "" &&
        Number.isFinite(Number(s.start)) &&
        Number.isFinite(Number(s.end)) &&
        Number(s.start) >= 0 &&
        Number(s.end) > Number(s.start) &&
        s.asset.duration !== null &&
        Number(s.end) <= s.asset.duration + 0.05 &&
        Object.values(s.crop).every(Number.isFinite) &&
        s.crop.x >= 0 &&
        s.crop.y >= 0 &&
        s.crop.width > 0 &&
        s.crop.height > 0 &&
        s.crop.x + s.crop.width <= 100.000001 &&
        s.crop.y + s.crop.height <= 100.000001,
    );
  useEffect(() => {
    onChange(
      valid
        ? {
            type: "video",
            settings: {
              width,
              height,
              target_bytes: compression === "size" ? targetBytes : null,
            },
            segments: segments.map((s) => ({
              clip: {
                asset_id: s.asset.id,
                version: s.asset.version,
                start: Number(s.start),
                end: Number(s.end),
              },
              crop: {
                x: s.crop.x / 100,
                y: s.crop.y / 100,
                width: s.crop.width / 100,
                height: s.crop.height / 100,
              },
            })),
          }
        : null,
    );
  }, [segments, width, height, compression, targetBytes, valid, onChange]);
  function point(event: PointerEvent<HTMLDivElement>) {
    const r = event.currentTarget.getBoundingClientRect();
    return {
      x: Math.max(0, Math.min(100, ((event.clientX - r.left) / r.width) * 100)),
      y: Math.max(0, Math.min(100, ((event.clientY - r.top) / r.height) * 100)),
    };
  }
  function move(index: number, offset: number) {
    setSegments((list) => {
      const next = [...list];
      [next[index], next[index + offset]] = [next[index + offset], next[index]];
      return next;
    });
  }
  return (
    <section className="audio-editor video-editor" aria-label="视频片段编辑">
      <p>
        按片段顺序拼接，每段可独立截取和裁剪画面。输出为 MP4（H.264 / AAC）、30
        帧/秒；裁剪后等比缩放并补黑边，不拉伸。无音轨片段补静音。
      </p>
      {segments.map((s, index) => (
        <div className="audio-segment" key={s.key}>
          <strong>
            第 {index + 1} 段 · {s.asset.name}
          </strong>
          <small>
            原始时长 {s.asset.duration?.toFixed(3) ?? "未知"} 秒 ·
            封面示意选区，整段使用同一区域
          </small>
          <div className="audio-times">
            {(["start", "end"] as const).map((key) => (
              <label key={key}>
                {key === "start" ? "开始" : "结束"}（秒）
                <input
                  aria-label={`视频第${index + 1}段${key === "start" ? "开始" : "结束"}（秒）`}
                  type="number"
                  min="0"
                  max={s.asset.duration ?? undefined}
                  step="0.001"
                  value={s[key]}
                  disabled={disabled}
                  onChange={(event) => {
                    const value = event.target.value;
                    setSegments((list) =>
                      list.map((item, i) =>
                        i === index ? { ...item, [key]: value } : item,
                      ),
                    );
                  }}
                />
              </label>
            ))}
          </div>
          {s.asset.thumbnail === "ready" && (
            <div
              className="crop-stage video-crop"
              onPointerDown={(event) => {
                if (disabled) return;
                event.preventDefault();
                anchor.current = { key: s.key, ...point(event) };
                event.currentTarget.setPointerCapture(event.pointerId);
              }}
              onPointerMove={(event) => {
                const a = anchor.current;
                if (!a || a.key !== s.key) return;
                const p = point(event);
                setSegments((list) =>
                  list.map((item) =>
                    item.key === s.key
                      ? {
                          ...item,
                          crop: {
                            x: Math.min(a.x, p.x),
                            y: Math.min(a.y, p.y),
                            width: Math.abs(a.x - p.x),
                            height: Math.abs(a.y - p.y),
                          },
                        }
                      : item,
                  ),
                );
              }}
              onPointerUp={() => {
                anchor.current = null;
              }}
              onPointerCancel={() => {
                anchor.current = null;
              }}
            >
              <img
                src={thumb(s.asset)}
                alt={`视频第${index + 1}段裁剪预览`}
                draggable={false}
              />
              <div
                className="crop-rectangle"
                style={{
                  left: `${s.crop.x}%`,
                  top: `${s.crop.y}%`,
                  width: `${s.crop.width}%`,
                  height: `${s.crop.height}%`,
                }}
              />
            </div>
          )}
          <div className="crop-fields">
            {(
              [
                ["x", "左边距"],
                ["y", "上边距"],
                ["width", "裁剪宽度"],
                ["height", "裁剪高度"],
              ] as const
            ).map(([key, label]) => (
              <label key={key}>
                {label}（%）
                <input
                  aria-label={`视频第${index + 1}段${label}（%）`}
                  type="number"
                  min="0"
                  max="100"
                  step="0.1"
                  value={
                    Number.isFinite(s.crop[key])
                      ? Number(s.crop[key].toFixed(2))
                      : ""
                  }
                  disabled={disabled}
                  onChange={(event) => {
                    const value = event.target.valueAsNumber;
                    setSegments((list) =>
                      list.map((item, i) =>
                        i === index
                          ? { ...item, crop: { ...item.crop, [key]: value } }
                          : item,
                      ),
                    );
                  }}
                />
              </label>
            ))}
          </div>
          <div className="audio-segment-actions">
            <button
              disabled={disabled || !valid}
              onClick={() => setPreview({ ...s, key: crypto.randomUUID() })}
            >
              预览第 {index + 1} 段
            </button>
            <button
              aria-label={`上移视频第${index + 1}段`}
              disabled={disabled || index === 0}
              onClick={() => move(index, -1)}
            >
              上移
            </button>
            <button
              aria-label={`下移视频第${index + 1}段`}
              disabled={disabled || index === segments.length - 1}
              onClick={() => move(index, 1)}
            >
              下移
            </button>
            <button
              aria-label={`移除视频第${index + 1}段`}
              disabled={
                disabled ||
                (s.asset.id === asset.id &&
                  segments.filter((item) => item.asset.id === asset.id)
                    .length === 1)
              }
              onClick={() =>
                setSegments((list) => list.filter((_, i) => i !== index))
              }
            >
              移除
            </button>
          </div>
        </div>
      ))}
      {preview && (
        <div>
          <p>
            原片预览：{preview.asset.name} · {preview.start}–{preview.end}{" "}
            秒（未应用裁剪）
          </p>
          <video
            key={preview.key}
            ref={attachPlayer}
            controls
            preload="metadata"
            onLoadedMetadata={() => {
              const element = player.current;
              if (!element) return;
              setError("");
              element.currentTime = Number(preview.start);
              void element.play().catch(() => {
                if (player.current === element)
                  setError("请点击播放开始预览。");
              });
            }}
            onTimeUpdate={() => {
              if (
                player.current &&
                player.current.currentTime >= Number(preview.end)
              )
                player.current.pause();
            }}
            onError={() =>
              setError("浏览器无法播放此原始编码；服务端仍可尝试处理。")
            }
          />
          <CompatiblePlayback playback={playback} />
        </div>
      )}
      <div className="audio-times">
        <label>
          输出宽度（像素）
          <input
            type="number"
            min="32"
            max="1920"
            step="2"
            value={size.width}
            disabled={disabled}
            onChange={(e) => setSize((s) => ({ ...s, width: e.target.value }))}
          />
        </label>
        <label>
          输出高度（像素）
          <input
            type="number"
            min="32"
            max="1920"
            step="2"
            value={size.height}
            disabled={disabled}
            onChange={(e) => setSize((s) => ({ ...s, height: e.target.value }))}
          />
        </label>
      </div>
      <label>
        压缩方式
        <select
          aria-label="视频压缩方式"
          disabled={disabled}
          value={compression}
          onChange={(e) => setCompression(e.target.value)}
        >
          <option value="quality">质量优先（体积由内容决定）</option>
          <option value="size">限制目标体积（自动分配音视频码率）</option>
        </select>
      </label>
      {compression === "size" && (
        <label>
          目标体积（MiB）
          <input
            aria-label="视频目标体积（MiB）"
            type="number"
            min="0.25"
            max="2048"
            step="0.25"
            value={target}
            disabled={disabled}
            onChange={(e) => setTarget(e.target.value)}
          />
        </label>
      )}
      <p>
        目标体积是上限，不是精确大小；目标越小，画质和音质可能越低。每边 32–1920
        偶数像素、总像素不超过 1920×1080，一次最多 2 小时，需要至少 5 GiB
        暂存空间。
      </p>
      <p role="status">
        {valid
          ? `共 ${segments.length} 段，预计 ${duration.toFixed(3)} 秒`
          : "请检查时间、裁剪区域、输出尺寸或目标体积。"}
      </p>
      <label>
        添加视频片段
        <input
          aria-label="搜索拼接视频"
          placeholder="搜索视频名称或标签"
          disabled={disabled}
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
      </label>
      <div className="audio-choices">
        {choices.map((choice) => (
          <button
            key={choice.id}
            disabled={disabled || segments.length >= 16 || !choice.duration}
            onClick={() => setSegments((list) => [...list, segment(choice)])}
          >
            添加 {choice.name}
            <small>{choice.duration?.toFixed(2) ?? "未知"} 秒</small>
          </button>
        ))}
      </div>
      {total > choices.length && (
        <p>显示前 {choices.length} 个候选，请搜索缩小范围。</p>
      )}
      {error && (
        <p className="form-error" role="alert">
          {error}
        </p>
      )}
    </section>
  );
}
