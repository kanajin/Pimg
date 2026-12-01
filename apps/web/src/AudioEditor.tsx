import {
  CompatiblePlayback,
  useCompatiblePlayback,
} from "./CompatiblePlayback";
import { useMediaPlayer } from "./useMediaPlayer";
import { useEffect, useState } from "react";
import { api, message, type Asset, type Listing } from "./api";

type Segment = { asset: Asset; start: string; end: string; key: string };
const segment = (asset: Asset): Segment => ({
  asset,
  start: "0",
  end: asset.duration?.toFixed(3) ?? "",
  key: crypto.randomUUID(),
});
export function AudioEditor({
  asset,
  disabled,
  onChange,
}: {
  asset: Asset;
  disabled: boolean;
  onChange: (operation: object | null) => void;
}) {
  const [segments, setSegments] = useState<Segment[]>(() => [segment(asset)]);
  const [format, setFormat] = useState("flac");
  const [query, setQuery] = useState("");
  const [choices, setChoices] = useState<Asset[]>([]);
  const [total, setTotal] = useState(0);
  const [error, setError] = useState("");
  const [audition, setAudition] = useState<Segment | null>(null);
  const playback = useCompatiblePlayback(audition?.asset);
  const { player, attachPlayer } = useMediaPlayer<HTMLAudioElement>(
    playback.source,
  );
  useEffect(() => {
    setSegments([segment(asset)]);
    setAudition(null);
  }, [asset.id, asset.version]);
  useEffect(() => {
    const controller = new AbortController();
    const timer = setTimeout(() => {
      api<Listing>(
        `/assets?kind=audio&limit=24&q=${encodeURIComponent(query)}`,
        { signal: controller.signal },
      )
        .then((result) => {
          setChoices(result.items);
          setTotal(result.total);
          setError("");
        })
        .catch((error) => {
          if (!controller.signal.aborted) setError(message(error));
        });
    }, 200);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [query, asset.sha256]);
  const duration = segments.reduce(
    (sum, s) => sum + Number(s.end) - Number(s.start),
    0,
  );
  const valid =
    segments.length > 0 &&
    segments.length <= 16 &&
    duration > 0 &&
    duration <= 7200 &&
    segments.every(
      (s) =>
        s.start !== "" &&
        s.end !== "" &&
        Number.isFinite(Number(s.start)) &&
        Number.isFinite(Number(s.end)) &&
        Number(s.start) >= 0 &&
        Number(s.end) > Number(s.start) &&
        s.asset.duration !== null &&
        Number(s.end) <= s.asset.duration + 0.05,
    );
  useEffect(() => {
    onChange(
      valid
        ? {
            type: "audio",
            format,
            segments: segments.map((s) => ({
              asset_id: s.asset.id,
              version: s.asset.version,
              start: Number(s.start),
              end: Number(s.end),
            })),
          }
        : null,
    );
  }, [segments, format, valid, onChange]);
  function move(index: number, offset: number) {
    setSegments((list) => {
      const next = [...list];
      [next[index], next[index + offset]] = [next[index + offset], next[index]];
      return next;
    });
  }
  return (
    <section className="audio-editor" aria-label="音频片段编辑">
      <p>
        设置每段的起止秒数，按下方顺序连接。输出统一为 48 kHz、双声道、16
        位；会重新采样，不保留文件内封面和元数据。素材的分组和标签仍从当前素材继承。
      </p>
      {segments.map((s, index) => (
        <div className="audio-segment" key={s.key}>
          <strong>
            第 {index + 1} 段 · {s.asset.name}
          </strong>
          <small>原始时长 {s.asset.duration?.toFixed(3) ?? "未知"} 秒</small>
          <div className="audio-times">
            {(["start", "end"] as const).map((key) => (
              <label key={key}>
                {key === "start" ? "开始" : "结束"}（秒）
                <input
                  aria-label={`第${index + 1}段${key === "start" ? "开始" : "结束"}（秒）`}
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
          <div className="audio-segment-actions">
            <button
              disabled={disabled || !valid}
              onClick={() => {
                setAudition({ ...s, key: crypto.randomUUID() });
              }}
            >
              试听第 {index + 1} 段
            </button>
            <button
              aria-label={`上移第${index + 1}段`}
              disabled={disabled || index === 0}
              onClick={() => move(index, -1)}
            >
              上移
            </button>
            <button
              aria-label={`下移第${index + 1}段`}
              disabled={disabled || index === segments.length - 1}
              onClick={() => move(index, 1)}
            >
              下移
            </button>
            <button
              aria-label={`移除第${index + 1}段`}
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
      {audition && (
        <div>
          <p>
            试听：{audition.asset.name} · {audition.start}–{audition.end} 秒
          </p>
          <audio
            key={`${audition.key}:${audition.start}:${audition.end}`}
            ref={attachPlayer}
            controls
            preload="metadata"
            onLoadedMetadata={() => {
              const element = player.current;
              if (!element) return;
              setError("");
              element.currentTime = Number(audition.start);
              void element.play().catch(() => {
                if (player.current === element)
                  setError("浏览器未自动开始试听，请点击播放。");
              });
            }}
            onTimeUpdate={() => {
              if (
                player.current &&
                player.current.currentTime >= Number(audition.end)
              )
                player.current.pause();
            }}
            onError={() =>
              setError("浏览器无法试听此原始格式；服务端仍可尝试处理。")
            }
          />
          <CompatiblePlayback playback={playback} />
        </div>
      )}
      <label>
        输出格式
        <select
          aria-label="音频输出格式"
          disabled={disabled}
          value={format}
          onChange={(event) => setFormat(event.target.value)}
        >
          <option value="flac">FLAC（压缩保存转换后的音频）</option>
          <option value="wav">WAV（未压缩，体积较大）</option>
        </select>
      </label>
      <p role="status">
        {valid
          ? `共 ${segments.length} 段，预计 ${duration.toFixed(3)} 秒`
          : "请检查起止时间：每段必须位于原音频范围内，总时长最多 2 小时。"}
      </p>
      <label>
        添加音频片段
        <input
          aria-label="搜索拼接音频"
          placeholder="搜索音频名称或标签"
          disabled={disabled}
          value={query}
          onChange={(event) => setQuery(event.target.value)}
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
        <p>显示前 {choices.length} 个候选，请输入关键词缩小范围。</p>
      )}
      {error && (
        <p role="alert" className="form-error">
          {error}
        </p>
      )}
    </section>
  );
}
