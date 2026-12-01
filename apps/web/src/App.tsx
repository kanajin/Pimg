import {
  useEffect,
  useImperativeHandle,
  useRef,
  useState,
  type FormEvent,
  type DragEvent,
  type ReactNode,
  type RefObject,
} from "react";
import { ArtworkImage } from "./ArtworkImage";
import { useVirtualizer } from "@tanstack/react-virtual";
import {
  ArrowDownToLine,
  ArrowLeft,
  ArrowRight,
  Check,
  CheckCheck,
  ChevronRight,
  CircleAlert,
  Film,
  Folder,
  FolderPlus,
  Image as ImageIcon,
  Inbox,
  LayoutGrid,
  LoaderCircle,
  Music2,
  Plus,
  RefreshCw,
  Search,
  SlidersHorizontal,
  Tag,
  Trash2,
  Upload,
  X,
} from "lucide-react";
import {
  api,
  bytes,
  mediaLabels,
  message,
  original,
  previewImage,
  thumb,
  type Asset,
  type Group,
  type Listing,
  type Summary,
} from "./api";

import { uploadFile, type UploadSession } from "./uploads";
import { EditingPanel } from "./EditingPanel";
import { useMediaPlayer } from "./useMediaPlayer";
import {
  CompatiblePlayback,
  useCompatiblePlayback,
} from "./CompatiblePlayback";

const accept =
  ".jpg,.jpeg,.png,.gif,.webp,.heic,.heif,.avif,.tif,.tiff,.mp4,.m4v,.mov,.avi,.webm,.mkv,.mp3,.flac,.wav,.m4a,.aac,.ogg";
type Location = {
  type: "view" | "group" | "tag";
  value: string;
  title: string;
};
type UploadResult = {
  name: string;
  state: "success" | "duplicate" | "error";
  note?: string;
};
const ASSET_DRAG = "application/x-pimg-assets";
type SelectionMode = "single" | "toggle" | "range";
type PurgeBatch = {
  id: string;
  state: "preview" | "running" | "done" | "blocked";
  total: number;
  deleted: number;
  failed: number;
  pending: number;
  bytes: number;
  error?: string;
  examples: { name: string; status: string; error?: string }[];
};
const home: Location = { type: "view", value: "all", title: "全部素材" };

export function App({
  onLogout,
  canChangeKey,
}: {
  onLogout?: () => Promise<void>;
  canChangeKey?: boolean;
}) {
  const [location, setLocation] = useState<Location>(home);
  const [search, setSearch] = useState("");
  const [query, setQuery] = useState("");
  const [kind, setKind] = useState("");
  const [page, setPage] = useState(0);
  const [revision, setRevision] = useState(0);
  const [summary, setSummary] = useState<Summary | null>(null);
  const [listing, setListing] = useState<Listing>({
    items: [],
    total: 0,
    limit: 72,
    offset: 0,
  });
  const snapshots = useRef(new Map<string, Asset>());
  const [trashAction, setTrashAction] = useState<{
    restore: boolean;
    assets: Asset[];
  } | null>(null);
  const inTrash = location.type === "view" && location.value === "trash";
  const [selected, setSelected] = useState<Asset | null>(null);
  const [chosen, setChosen] = useState<string[]>([]);
  const anchor = useRef<string | null>(null);
  const internalDrag = useRef<string[] | null>(null);
  const [dropGroup, setDropGroup] = useState<string | null>(null);
  const [batchTarget, setBatchTarget] = useState("");
  const [batchBusy, setBatchBusy] = useState(false);
  const batchLock = useRef(false);
  const [batchNotice, setBatchNotice] = useState("");
  const [batchErrors, setBatchErrors] = useState<string[]>([]);
  const [tagAction, setTagAction] = useState<{
    assets: Asset[];
    mode: "add" | "remove";
  } | null>(null);
  const [batchTagsText, setBatchTagsText] = useState("");
  const [tagError, setTagError] = useState("");
  const [preview, setPreview] = useState<Asset | null>(null);
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(true);
  const [editAsset, setEditAsset] = useState<Asset | null>(null);
  const [showEditor, setShowEditor] = useState(false);
  const [newGroup, setNewGroup] = useState(false);
  const [renamingGroup, setRenamingGroup] = useState<Group | null>(null);
  const [deletingGroup, setDeletingGroup] = useState<Group | null>(null);
  const [purgeBatch, setPurgeBatch] = useState<PurgeBatch | null>(null);
  const [purgeHistory, setPurgeHistory] = useState(false);
  const [upload, setUpload] = useState<{
    index: number;
    total: number;
    name: string;
    size: number;
    offset: number;
    phase: string;
  } | null>(null);
  const [results, setResults] = useState<UploadResult[]>([]);
  const [showTransfers, setShowTransfers] = useState(false);
  const [dragging, setDragging] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);
  const uploadLock = useRef(false);
  const uploadController = useRef<AbortController | null>(null);
  const resumeTarget = useRef<UploadSession | null>(null);
  const [pendingUploads, setPendingUploads] = useState<UploadSession[]>([]);
  const dragDepth = useRef(0);
  const editor = useRef<EditorHandle | null>(null);
  const navigationRequest = useRef(0);

  useEffect(() => {
    const input = fileInput.current;
    const cancel = () => {
      resumeTarget.current = null;
    };
    input?.addEventListener("cancel", cancel);
    return () => input?.removeEventListener("cancel", cancel);
  }, []);

  useEffect(() => {
    const restored = () => setRevision((v) => v + 1);
    window.addEventListener("pimg-session-restored", restored);
    return () => window.removeEventListener("pimg-session-restored", restored);
  }, []);

  async function afterSaving(action: () => void) {
    if (batchLock.current) return;
    const request = ++navigationRequest.current;
    const saved = await (editor.current?.save() ?? Promise.resolve(true));
    if (saved && request === navigationRequest.current) action();
  }

  function selectAsset(asset: Asset, mode: SelectionMode = "single") {
    if (batchLock.current) return;
    if (mode === "single" && selected?.id === asset.id && chosen.length === 1) {
      navigationRequest.current++;
      return;
    }
    void afterSaving(() => {
      let ids = [asset.id];
      if (mode === "toggle")
        ids = chosen.includes(asset.id)
          ? chosen.filter((id) => id !== asset.id)
          : [...chosen, asset.id];
      if (mode === "range") {
        const start = listing.items.findIndex(
          (item) => item.id === anchor.current,
        );
        const end = listing.items.findIndex((item) => item.id === asset.id);
        if (start >= 0 && end >= 0)
          ids = listing.items
            .slice(Math.min(start, end), Math.max(start, end) + 1)
            .map((item) => item.id);
      } else anchor.current = asset.id;
      setChosen(ids);
      setSelected(
        ids.length === 1
          ? (listing.items.find((item) => item.id === ids[0]) ?? asset)
          : null,
      );
    });
  }

  function selectPage(all: boolean) {
    void afterSaving(() => {
      setChosen(all ? listing.items.map((item) => item.id) : []);
      setSelected(null);
      anchor.current = null;
    });
  }

  async function addToGroup(group: string, ids: string[]) {
    if (batchLock.current || !ids.length || !group) return;
    batchLock.current = true;
    setBatchBusy(true);
    navigationRequest.current++;
    setBatchNotice("");
    setBatchErrors([]);
    try {
      if (!(await (editor.current?.save() ?? Promise.resolve(true)))) return;
      setChosen(ids);
      setSelected((current) =>
        ids.length === 1
          ? current?.id === ids[0]
            ? current
            : (listing.items.find((item) => item.id === ids[0]) ?? null)
          : null,
      );
      setBatchNotice(
        `正在添加 ${ids.length} 个素材到「${summary?.groups.find((item) => item.id === group)?.name ?? "目标分组"}」…`,
      );
      const result = await api<{
        items: {
          id: string;
          status: "added" | "unchanged" | "failed";
          asset?: Asset;
          error?: string;
        }[];
      }>(`/groups/${group}/assets`, {
        method: "POST",
        body: JSON.stringify({ asset_ids: ids }),
      });
      const added = result.items.filter(
        (item) => item.status === "added",
      ).length;
      const unchanged = result.items.filter(
        (item) => item.status === "unchanged",
      ).length;
      const failures = result.items.filter((item) => item.status === "failed");
      setBatchNotice(
        `归类完成：新增 ${added} 项，已在分组 ${unchanged} 项${failures.length ? `，失败 ${failures.length} 项` : ""}。原有分组和标签保留。`,
      );
      setBatchErrors(
        failures.map(
          (item) =>
            `${listing.items.find((asset) => asset.id === item.id)?.name ?? item.id}：${item.error}`,
        ),
      );
      setSelected((current) =>
        current
          ? (result.items.find((item) => item.id === current.id)?.asset ??
            current)
          : null,
      );
    } catch (error) {
      setBatchNotice(
        "未能确认批量归类结果。刷新后可重试，已添加的分组不会重复复制。",
      );
      setBatchErrors([message(error)]);
    } finally {
      batchLock.current = false;
      setBatchBusy(false);
      refresh();
    }
  }

  function prepareTags() {
    void afterSaving(() => {
      const assets = chosen
        .map((id) => snapshots.current.get(id))
        .filter((asset): asset is Asset => !!asset);
      if (assets.length) {
        setTagError("");
        setTagAction({ assets, mode: "add" });
      }
    });
  }

  async function applyTags() {
    if (!tagAction || batchLock.current) return;
    const tags = Array.from(
      new Set(
        batchTagsText
          .split(/[,，\n]/)
          .map((tag) => tag.trim())
          .filter(Boolean),
      ),
    );
    if (!tags.length) {
      setTagError("请至少输入一个标签");
      return;
    }
    batchLock.current = true;
    setBatchBusy(true);
    navigationRequest.current++;
    setTagError("");
    setBatchNotice("");
    setBatchErrors([]);
    try {
      const result = await api<{
        items: {
          id: string;
          status: "updated" | "unchanged" | "failed";
          asset?: Asset;
          error?: string;
        }[];
      }>("/assets/tags", {
        method: "POST",
        body: JSON.stringify({
          assets: tagAction.assets.map(({ id, version }) => ({ id, version })),
          action: tagAction.mode,
          tags,
        }),
      });
      const failed = result.items.filter((item) => item.status === "failed");
      const updated = result.items.filter(
        (item) => item.status === "updated",
      ).length;
      const unchanged = result.items.filter(
        (item) => item.status === "unchanged",
      ).length;
      setBatchNotice(
        `标签处理完成：更新 ${updated} 项，无需修改 ${unchanged} 项${failed.length ? `，失败 ${failed.length} 项` : ""}。其他标签和分组保留。`,
      );
      setBatchErrors(
        failed.map(
          (item) =>
            `${tagAction.assets.find((asset) => asset.id === item.id)?.name ?? item.id}：${item.error}`,
        ),
      );
      for (const item of result.items)
        if (item.asset) snapshots.current.set(item.id, item.asset);
      setChosen(
        failed.length
          ? failed.map((item) => item.id)
          : tagAction.assets.map((asset) => asset.id),
      );
      setSelected((current) =>
        failed.length
          ? null
          : (result.items.find((item) => item.id === current?.id)?.asset ??
            current),
      );
      setTagAction(null);
    } catch (error) {
      setTagError(
        `未能确认批量标签结果：${message(error)}。输入已保留，可关闭后刷新核对再重试。`,
      );
    } finally {
      batchLock.current = false;
      setBatchBusy(false);
      refresh();
    }
  }

  function prepareTrash(restore: boolean) {
    void afterSaving(() => {
      const assets = chosen
        .map((id) => snapshots.current.get(id))
        .filter((item): item is Asset => !!item);
      if (assets.length) setTrashAction({ restore, assets });
    });
  }

  async function preparePurge(all: boolean) {
    if (batchLock.current) return;
    batchLock.current = true;
    setBatchBusy(true);
    try {
      const assets = chosen
        .map((id) => snapshots.current.get(id))
        .filter((a): a is Asset => !!a);
      const batch = await api<PurgeBatch>("/trash/purges", {
        method: "POST",
        body: JSON.stringify(
          all
            ? { all: true }
            : { assets: assets.map(({ id, version }) => ({ id, version })) },
        ),
      });
      setPurgeBatch(batch);
    } catch (error) {
      setError(message(error));
    } finally {
      batchLock.current = false;
      setBatchBusy(false);
    }
  }

  async function applyTrash() {
    if (!trashAction || batchLock.current) return;
    batchLock.current = true;
    setBatchBusy(true);
    setBatchErrors([]);
    try {
      const result = await api<{
        items: { id: string; status: string; error?: string }[];
      }>(trashAction.restore ? "/trash/restore" : "/trash", {
        method: "POST",
        body: JSON.stringify({
          assets: trashAction.assets.map(({ id, version }) => ({
            id,
            version,
          })),
        }),
      });
      const failed = result.items.filter((item) => item.status === "failed");
      setBatchNotice(
        `${trashAction.restore ? "已还原" : "已移入回收站"} ${result.items.length - failed.length} 个素材${failed.length ? `，${failed.length} 个失败` : ""}`,
      );
      setBatchErrors(
        failed.map(
          (item) =>
            `${trashAction.assets.find((a) => a.id === item.id)?.name ?? item.id}：${item.error}`,
        ),
      );
      setSelected(null);
      setChosen(failed.map((item) => item.id));
      setTrashAction(null);
      refresh();
    } catch (error) {
      setBatchNotice(`操作未确认，请刷新后检查：${message(error)}`);
      setTrashAction(null);
    } finally {
      batchLock.current = false;
      setBatchBusy(false);
    }
  }

  function startAssetDrag(asset: Asset, event: DragEvent) {
    if (batchLock.current || asset.deleted_at) {
      event.preventDefault();
      return;
    }
    const ids = chosen.includes(asset.id) ? chosen : [asset.id];
    internalDrag.current = ids;
    event.dataTransfer.effectAllowed = "copy";
    event.dataTransfer.setData(ASSET_DRAG, JSON.stringify(ids));
  }

  function previewAsset(asset: Asset) {
    if (asset.deleted_at) return;
    void afterSaving(() => {
      setChosen([asset.id]);
      setSelected((current) => (current?.id === asset.id ? current : asset));
      setPreview(asset);
    });
  }

  function currentThumbnail(asset: Asset) {
    return {
      ...asset,
      thumbnail:
        listing.items.find((item) => item.id === asset.id)?.thumbnail ??
        asset.thumbnail,
    };
  }

  function navigate(next: Location) {
    void afterSaving(() => {
      setLocation(next);
      setChosen([]);
      anchor.current = null;
      setPage(0);
      setSelected(null);
    });
  }
  function refresh() {
    setRevision((value) => value + 1);
  }

  useEffect(() => {
    const nextQuery = search.trim();
    if (nextQuery === query) return;
    const timer = setTimeout(() => {
      setQuery(nextQuery);
      setPage(0);
    }, 250);
    return () => clearTimeout(timer);
  }, [search, query]);

  useEffect(() => {
    const controller = new AbortController();
    const params = new URLSearchParams({
      offset: String(page * 72),
      limit: "72",
    });
    if (query) params.set("q", query);
    if (kind) params.set("kind", kind);
    params.set(location.type, location.value);
    setLoading(true);
    Promise.all([
      api<Summary>("/library", { signal: controller.signal }),
      api<Listing>(`/assets?${params}`, { signal: controller.signal }),
      api<UploadSession[]>("/uploads", { signal: controller.signal }),
    ])
      .then(([info, list, uploads]) => {
        setPendingUploads(uploads);
        setSummary(info);
        snapshots.current = new Map(
          list.items.map((asset) => [asset.id, asset]),
        );
        setListing(list);
        setChosen((current) =>
          current.filter((id) => list.items.some((item) => item.id === id)),
        );
        setError("");
      })
      .catch((error) => {
        if (!controller.signal.aborted) setError(message(error));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [location, query, kind, page, revision]);

  const pending = listing.items.some(
    (asset) =>
      !asset.deleted_at && ["pending", "processing"].includes(asset.thumbnail),
  );
  useEffect(() => {
    if (!pending) return;
    const timer = setTimeout(refresh, 2500);
    return () => clearTimeout(timer);
  }, [pending, revision]);

  async function importFiles(files: FileList | File[]) {
    if (uploadLock.current || files.length === 0) return;
    uploadLock.current = true;
    const input = resumeTarget.current
      ? Array.from(files).slice(0, 1)
      : Array.from(files);
    setResults([]);
    setShowTransfers(true);
    const resume = resumeTarget.current;
    resumeTarget.current = null;
    const group = resume
      ? resume.group_id
      : location.type === "group"
        ? location.value
        : null;
    const controller = new AbortController();
    uploadController.current = controller;
    try {
      for (const [index, file] of input.entries()) {
        if (controller.signal.aborted) break;
        setUpload({
          index: index + 1,
          total: input.length,
          name: file.name,
          size: file.size,
          offset: 0,
          phase: "正在检查文件",
        });
        try {
          const result = await uploadFile(
            file,
            group,
            resume,
            controller.signal,
            (offset, phase) => {
              setUpload((current) =>
                current ? { ...current, offset, phase } : current,
              );
            },
          );
          setResults((items) => [
            ...items.slice(-99),
            {
              name: file.name,
              state: result.duplicate ? "duplicate" : "success",
              note: result.duplicate
                ? result.group_added
                  ? `已为已有素材加入目标分组，原分组和标签保留`
                  : `已在素材库中：${result.asset.path}，分组与标签保持原样`
                : undefined,
            },
          ]);
          refresh();
        } catch (error) {
          setResults((items) => [
            ...items.slice(-99),
            {
              name: file.name,
              state: "error",
              note: controller.signal.aborted
                ? "已暂停；已确认进度保留，可选择原文件继续。"
                : `${message(error)}；已确认的上传进度保留。`,
            },
          ]);
        }
      }
    } finally {
      setUpload(null);
      uploadController.current = null;
      refresh();
      uploadLock.current = false;
      if (fileInput.current) fileInput.current.value = "";
    }
  }

  const navButton = (next: Location, icon: ReactNode, count?: number) => (
    <button
      onDragOver={(event) => {
        if (
          next.type === "group" &&
          internalDrag.current &&
          event.dataTransfer.types.includes(ASSET_DRAG) &&
          !batchLock.current
        ) {
          event.preventDefault();
          event.stopPropagation();
          event.dataTransfer.dropEffect = "copy";
          setDropGroup(next.value);
        }
      }}
      onDragLeave={() =>
        setDropGroup((current) => (current === next.value ? null : current))
      }
      onDrop={(event) => {
        if (
          next.type !== "group" ||
          !internalDrag.current ||
          !event.dataTransfer.types.includes(ASSET_DRAG)
        )
          return;
        event.preventDefault();
        event.stopPropagation();
        const ids = internalDrag.current;
        internalDrag.current = null;
        setDropGroup(null);
        void addToGroup(next.value, ids);
      }}
      className={`nav-item ${dropGroup === next.value && next.type === "group" ? "drop-target" : ""} ${location.type === next.type && location.value === next.value ? "active" : ""}`}
      disabled={batchBusy}
      onClick={() => navigate(next)}
      aria-current={
        location.type === next.type && location.value === next.value
          ? "page"
          : undefined
      }
    >
      {icon}
      <span>{next.title}</span>
      {count !== undefined && <small>{count}</small>}
    </button>
  );

  return (
    <div
      className="app-shell"
      onDragEnter={(event) => {
        if (event.dataTransfer.types.includes("Files")) {
          event.preventDefault();
          dragDepth.current++;
          setDragging(true);
        }
      }}
      onDragLeave={() => {
        dragDepth.current = Math.max(0, dragDepth.current - 1);
        if (!dragDepth.current) setDragging(false);
      }}
      onDragOver={(event) => {
        if (event.dataTransfer.types.includes("Files")) event.preventDefault();
      }}
      onDrop={(event) => {
        event.preventDefault();
        dragDepth.current = 0;
        setDragging(false);
        if (event.dataTransfer.types.includes("Files"))
          void importFiles(event.dataTransfer.files);
      }}
    >
      <aside className="sidebar" aria-label="素材导航">
        <a className="brand" href="/" aria-label="Pimg 首页">
          <span className="brand-mark">
            <ImageIcon size={23} />
          </span>
          <span>
            Pimg<small>你的灵感，有处可寻。</small>
          </span>
        </a>
        <div className="library-label">
          <span className="status-dot" />
          个人素材库
          <span className="local-badge">{onLogout ? "已登录" : "本机"}</span>
        </div>
        <nav>
          {navButton(home, <LayoutGrid size={17} />, summary?.total)}
          {navButton(
            { type: "view", value: "unorganized", title: "待整理" },
            <Inbox size={17} />,
            summary?.unorganized,
          )}
          <div className="subnav">
            {navButton(
              { type: "view", value: "ungrouped", title: "未分组" },
              <span className="nav-dot" />,
              summary?.ungrouped,
            )}
            {navButton(
              { type: "view", value: "untagged", title: "无标签" },
              <span className="nav-dot" />,
              summary?.untagged,
            )}
            {navButton(
              { type: "view", value: "unorganized-both", title: "两者皆缺" },
              <span className="nav-dot" />,
              summary
                ? summary.ungrouped + summary.untagged - summary.unorganized
                : undefined,
            )}
          </div>
          {navButton(
            { type: "view", value: "trash", title: "回收站" },
            <Trash2 size={17} />,
            summary?.trash_count,
          )}
          <div className="section-label">
            <span>分组</span>
            <button
              className="icon-button"
              aria-label="新建分组"
              title="新建分组"
              onClick={() => setNewGroup(true)}
            >
              <Plus size={16} />
            </button>
          </div>
          {summary?.groups.map((group) => (
            <div key={group.id}>
              {navButton(
                { type: "group", value: group.id, title: group.name },
                <Folder size={17} />,
                group.count,
              )}
            </div>
          ))}
          {summary?.groups.length === 0 && (
            <button className="add-group" onClick={() => setNewGroup(true)}>
              <FolderPlus size={16} />
              创建第一个分组
            </button>
          )}
          <div className="section-label tag-heading">标签</div>
          <div className="sidebar-tags">
            {summary?.tags.map((tag) => (
              <button
                key={tag}
                className={
                  location.type === "tag" && location.value === tag
                    ? "tag-chip active-tag"
                    : "tag-chip"
                }
                onClick={() =>
                  navigate({ type: "tag", value: tag, title: tag })
                }
              >
                {tag}
              </button>
            ))}
            {summary?.tags.length === 0 && (
              <p className="subtle">选中素材，为它添加标签。</p>
            )}
          </div>
        </nav>
        <button
          className="outline-button"
          onClick={() =>
            void afterSaving(() => {
              setEditAsset(null);
              setShowEditor(true);
            })
          }
        >
          编辑任务
        </button>
        <div className="sidebar-footer">
          <span className="status-dot" />
          <span>
            {onLogout ? window.location.host : "本地开发预览"}
            <small>
              {summary
                ? `${summary.total} 个素材 · 原件 ${bytes(summary.stored_bytes)} · 旧版 ${bytes(summary.version_bytes)} · 缓存 ${bytes(summary.cache_bytes)} / ${bytes(summary.cache_budget)}`
                : "正在连接素材库…"}
            </small>
          </span>
        </div>
      </aside>

      <a className="skip-link" href="#main-content">
        跳到素材区
      </a>
      <main className="workspace" id="main-content" tabIndex={-1}>
        <header className="topbar">
          <div className="breadcrumb">
            素材库
            <ChevronRight size={14} />
            <span>{location.title}</span>
          </div>
          <div className="top-actions">
            {canChangeKey && (
              <a
                className="quiet-button access-settings-link"
                href="./?settings=access-key"
                target="_blank"
                rel="noopener"
              >
                更改访问密钥
              </a>
            )}
            {onLogout && (
              <button
                className="quiet-button"
                disabled={!!upload || batchBusy}
                onClick={() =>
                  void afterSaving(() => {
                    void onLogout().catch((e) => setError(message(e)));
                  })
                }
              >
                退出登录
              </button>
            )}
            <button
              className="quiet-button"
              onClick={() => setShowTransfers(true)}
            >
              {upload ? (
                <LoaderCircle className="spin" size={16} />
              ) : (
                <ArrowDownToLine size={16} />
              )}
              <span>
                传输
                {upload
                  ? ` ${upload.index}/${upload.total}`
                  : pendingUploads.length
                    ? ` · ${pendingUploads.length} 项待继续`
                    : ""}
              </span>
            </button>
            <button
              className="primary-button"
              disabled={!!upload}
              onClick={() => fileInput.current?.click()}
            >
              <Plus size={17} />
              导入素材
            </button>
          </div>
        </header>
        <div className="workspace-heading">
          <div>
            <h1>{location.title}</h1>
            <p>
              {location.value === "unorganized"
                ? "还缺少分组或标签的素材，都在这里。"
                : location.value === "unorganized-both"
                  ? "同时没有分组和标签的素材，先从这里开始整理。"
                  : "把值得留住的画面、声音与灵感，放在一起。"}
            </p>
          </div>
          {location.type === "group" && (
            <div className="group-actions">
              <button
                className="quiet-button"
                disabled={batchBusy}
                onClick={() =>
                  void afterSaving(() => {
                    const group = summary?.groups.find(
                      (item) => item.id === location.value,
                    );
                    if (group) setRenamingGroup(group);
                  })
                }
              >
                分组改名
              </button>
              <button
                className="quiet-button"
                disabled={batchBusy}
                onClick={() =>
                  void afterSaving(() => {
                    const group = summary?.groups.find(
                      (item) => item.id === location.value,
                    );
                    if (group) setDeletingGroup(group);
                  })
                }
              >
                删除分组
              </button>
            </div>
          )}
          <span className="result-count">{listing.total} 个素材</span>
        </div>
        <div className="toolbar">
          <label className="search-box">
            <Search size={17} />
            <input
              aria-label="搜索素材"
              disabled={batchBusy}
              name="search"
              autoComplete="off"
              placeholder="搜索文件名、标签…"
              value={search}
              onChange={(event) => setSearch(event.target.value)}
            />
            {search && (
              <button
                className="icon-button"
                aria-label="清除搜索"
                onClick={() => setSearch("")}
              >
                <X size={14} />
              </button>
            )}
          </label>
          <div className="type-tabs" aria-label="媒体类型">
            {[
              ["", "全部"],
              ["image", "图片"],
              ["video", "视频"],
              ["audio", "音频"],
            ].map(([value, label]) => (
              <button
                key={value}
                aria-pressed={kind === value}
                className={kind === value ? "selected-tab" : ""}
                onClick={() =>
                  void afterSaving(() => {
                    setKind(value);
                    setChosen([]);
                    setPage(0);
                    setSelected(null);
                  })
                }
              >
                {label}
              </button>
            ))}
          </div>
          <button
            className="icon-button"
            title="刷新素材"
            aria-label="刷新素材"
            onClick={refresh}
          >
            <RefreshCw size={16} className={loading ? "spin" : ""} />
          </button>
        </div>
        <div className="batch-toolbar" aria-label="批量归类">
          <span>已选择 {chosen.length} 项</span>
          <button
            type="button"
            disabled={batchBusy || !listing.items.length}
            onClick={() => selectPage(true)}
          >
            全选本页
          </button>
          <button
            type="button"
            disabled={batchBusy || !chosen.length}
            onClick={() => selectPage(false)}
          >
            清除选择
          </button>
          <label>
            <span className="sr-only">批量目标分组</span>
            <select
              aria-label="批量目标分组"
              value={batchTarget}
              disabled={batchBusy || inTrash}
              onChange={(event) => setBatchTarget(event.target.value)}
            >
              <option value="">选择分组</option>
              {summary?.groups.map((group) => (
                <option key={group.id} value={group.id}>
                  {group.name}
                </option>
              ))}
            </select>
          </label>
          <button
            type="button"
            className="outline-button"
            disabled={batchBusy || inTrash || !chosen.length || !batchTarget}
            onClick={() => void addToGroup(batchTarget, chosen)}
          >
            {batchBusy ? "正在归类…" : "添加到分组"}
          </button>
          <button
            type="button"
            className="outline-button"
            disabled={batchBusy || inTrash || !chosen.length}
            onClick={prepareTags}
          >
            批量标签
          </button>
          <button
            type="button"
            className="outline-button"
            disabled={batchBusy || !chosen.length}
            onClick={() => prepareTrash(inTrash)}
          >
            {inTrash ? "还原所选" : "移入回收站"}
          </button>
          {inTrash && (
            <>
              <button
                className="outline-button"
                disabled={batchBusy || !chosen.length}
                onClick={() => void preparePurge(false)}
              >
                永久删除所选
              </button>
              <button
                className="outline-button"
                disabled={batchBusy || !summary?.trash_count}
                onClick={() => void preparePurge(true)}
              >
                清空整个回收站
              </button>
              <button
                className="quiet-button"
                onClick={() => setPurgeHistory(true)}
              >
                清理记录
              </button>
            </>
          )}
          <small>
            {inTrash
              ? `回收站保留全部副本，占用 ${bytes(summary?.trash_bytes ?? 0)}；可还原原分组。`
              : "勾选、Ctrl/⌘ 多选、Shift 连选 · 拖到分组即可添加"}
          </small>
        </div>
        {batchNotice && (
          <div className="batch-notice" role="status">
            {batchNotice}
            {batchErrors.length > 0 && (
              <ul>
                {batchErrors.map((error, index) => (
                  <li key={index}>{error}</li>
                ))}
              </ul>
            )}
          </div>
        )}
        {error && (
          <div className="error-banner" role="alert">
            <CircleAlert size={18} />
            <span>{error}。请确认本地服务已启动。</span>
            <button onClick={refresh}>重试</button>
          </div>
        )}
        <div className="content-area">
          <section
            className="gallery-section"
            aria-label="素材列表"
            aria-busy={loading}
          >
            {listing.items.length ? (
              <Gallery
                assets={listing.items}
                selectedIds={chosen}
                disabled={batchBusy}
                onDragStart={startAssetDrag}
                onDragEnd={() => {
                  internalDrag.current = null;
                  setDropGroup(null);
                }}
                onSelect={selectAsset}
                onPreview={previewAsset}
              />
            ) : (
              <div className="empty-state">
                <div className="empty-symbol">
                  <ImageIcon size={42} strokeWidth={1.2} />
                  <span>
                    <Plus size={15} />
                  </span>
                </div>
                <h2>
                  {loading
                    ? "正在打开素材库…"
                    : inTrash
                      ? "回收站为空"
                      : summary?.total
                        ? "没有找到符合条件的素材"
                        : "从第一份灵感开始"}
                </h2>
                <p>
                  {inTrash ? (
                    "删除的素材会保留在这里，可还原到原分组。"
                  ) : summary?.total ? (
                    "试试其他关键词、类型或分组。"
                  ) : (
                    <>
                      拖入图片、视频或音频，
                      <br />
                      让散落的收藏，变成有序的素材库。
                    </>
                  )}
                </p>
                {!inTrash && !summary?.total && !loading && (
                  <button
                    className="primary-button"
                    disabled={!!upload}
                    onClick={() => fileInput.current?.click()}
                  >
                    <Upload size={16} />
                    选择素材
                  </button>
                )}
                <small>原件保留 · 按分组存放 · 标签自由整理</small>
              </div>
            )}
            <footer className="gallery-footer">
              <span>
                {selected
                  ? `已选择 ${selected.name}`
                  : "单击查看详情，双击或空格预览"}
                {loading && listing.items.length > 0 ? " · 更新中" : ""}
              </span>
              <div className="pagination">
                <button
                  className="icon-button"
                  aria-label="上一页"
                  disabled={page === 0}
                  onClick={() =>
                    void afterSaving(() => {
                      setChosen([]);
                      setPage((value) => value - 1);
                      setSelected(null);
                    })
                  }
                >
                  <ArrowLeft size={15} />
                </button>
                <span>
                  {page + 1} / {Math.max(1, Math.ceil(listing.total / 72))}
                </span>
                <button
                  className="icon-button"
                  aria-label="下一页"
                  disabled={(page + 1) * 72 >= listing.total}
                  onClick={() =>
                    void afterSaving(() => {
                      setChosen([]);
                      setPage((value) => value + 1);
                      setSelected(null);
                    })
                  }
                >
                  <ArrowRight size={15} />
                </button>
              </div>
            </footer>
          </section>
          <aside
            className={`inspector ${selected ? "has-selection" : ""}`}
            aria-label="素材详情"
          >
            {selected?.deleted_at ? (
              <div className="inspector-body">
                <h2>{selected.name}</h2>
                <p>
                  已移入回收站 ·{" "}
                  {new Date(selected.deleted_at).toLocaleString("zh-CN")}
                </p>
                <p>
                  {selected.locations.length} 份原件 ·{" "}
                  {bytes(selected.size * selected.locations.length)}
                </p>
                <p>
                  原分组：
                  {selected.group_ids
                    .map(
                      (id) =>
                        summary?.groups.find((group) => group.id === id)
                          ?.name ?? "未知分组",
                    )
                    .join("、") || "未分组"}
                </p>
                <p>标签：{selected.tags.join("、") || "无"}</p>
                <p>
                  还原时保留全部副本、分组和标签。同名文件会自动使用新文件名。
                </p>
              </div>
            ) : selected ? (
              <Inspector
                key={`${selected.id}:${selected.version}`}
                asset={currentThumbnail(selected)}
                saveRef={editor}
                locked={batchBusy}
                groups={summary?.groups ?? []}
                onClose={() => void afterSaving(() => setSelected(null))}
                onPreview={() => setPreview(selected)}
                onEdit={() =>
                  void afterSaving(() => {
                    setEditAsset(
                      snapshots.current.get(selected.id) ?? selected,
                    );
                    setShowEditor(true);
                  })
                }
                onSaved={(asset) => {
                  snapshots.current.set(asset.id, asset);
                  setSelected(asset);
                  setListing((current) => ({
                    ...current,
                    items: current.items.map((item) =>
                      item.id === asset.id ? asset : item,
                    ),
                  }));
                  refresh();
                }}
              />
            ) : (
              <div className="inspector-empty">
                <SlidersHorizontal size={27} strokeWidth={1.3} />
                <h2>
                  {chosen.length > 1
                    ? `已选择 ${chosen.length} 个素材`
                    : "细节，让素材更好找"}
                </h2>
                <p>
                  {chosen.length > 1
                    ? "拖到左侧分组，或在上方选择目标分组。只增加归属，原有分组与标签保留。"
                    : "选择一个素材，查看文件信息，编辑分组和标签。"}
                </p>
              </div>
            )}
          </aside>
        </div>
      </main>
      <input
        ref={fileInput}
        type="file"
        multiple
        accept={accept}
        className="file-input"
        aria-label="选择导入文件"
        onChange={(event) => {
          if (event.target.files) void importFiles(event.target.files);
        }}
      />
      {dragging && (
        <div className="drop-overlay">
          <Upload size={42} />
          <h2>
            {upload
              ? "正在导入，请稍候"
              : `松开，导入到${location.type === "group" ? `「${location.title}」` : "素材库"}`}
          </h2>
          <p>图片、视频和音频都可以放进来</p>
        </div>
      )}
      {tagAction && (
        <Modal
          title="批量标签"
          onClose={() => {
            if (!batchLock.current) setTagAction(null);
          }}
        >
          <form
            onSubmit={(event) => {
              event.preventDefault();
              void applyTags();
            }}
          >
            <p>
              为 {tagAction.assets.length}{" "}
              个素材统一处理标签，其他标签和原有分组保留。
            </p>
            <label className="field-label" htmlFor="batch-tag-action">
              标签操作
            </label>
            <select
              id="batch-tag-action"
              value={tagAction.mode}
              disabled={batchBusy}
              onChange={(event) =>
                setTagAction(
                  (current) =>
                    current && {
                      ...current,
                      mode: event.target.value as "add" | "remove",
                    },
                )
              }
            >
              <option value="add">追加标签</option>
              <option value="remove">移除指定标签</option>
            </select>
            <label className="field-label" htmlFor="batch-tag-values">
              要处理的标签
            </label>
            <textarea
              id="batch-tag-values"
              rows={3}
              value={batchTagsText}
              disabled={batchBusy}
              onChange={(event) => setBatchTagsText(event.target.value)}
              placeholder="用逗号或换行分隔"
            />
            <p className="dialog-note">
              每个素材最多 50 个标签，每个标签最多 40
              个字符。修改期间若素材发生变化，会逐项说明失败原因。
            </p>
            <ul>
              {tagAction.assets.slice(0, 8).map((asset) => (
                <li key={asset.id}>{asset.name}</li>
              ))}
            </ul>
            {tagAction.assets.length > 8 && (
              <p>另有 {tagAction.assets.length - 8} 项</p>
            )}
            {tagError && <p role="alert">{tagError}</p>}
            <button
              className="primary-button"
              type="submit"
              disabled={batchBusy}
            >
              {batchBusy
                ? "正在处理标签…"
                : tagAction.mode === "add"
                  ? "确认追加"
                  : "确认移除"}
            </button>
          </form>
        </Modal>
      )}
      {trashAction && (
        <Modal
          title={trashAction.restore ? "还原素材" : "移入回收站"}
          onClose={() => {
            if (!batchBusy) setTrashAction(null);
          }}
        >
          <p>
            将{trashAction.restore ? "还原" : "移入回收站"}{" "}
            {trashAction.assets.length} 个素材。
          </p>
          <p>
            {trashAction.restore
              ? "恢复到原分组，保留标签；同名文件自动避让。"
              : "所有分组副本一起移入回收站，之后可以还原。不会永久删除原件。"}
          </p>
          <ul>
            {trashAction.assets.slice(0, 8).map((asset) => (
              <li key={asset.id}>{asset.name}</li>
            ))}
          </ul>
          <button
            className="primary-button"
            disabled={batchBusy}
            onClick={() => void applyTrash()}
          >
            {batchBusy
              ? "正在处理…"
              : trashAction.restore
                ? "确认还原"
                : "确认移入回收站"}
          </button>
        </Modal>
      )}
      {showEditor && (
        <Modal
          title={editAsset ? "编辑素材" : "编辑任务"}
          wide
          onClose={() => setShowEditor(false)}
        >
          <EditingPanel
            asset={editAsset ? currentThumbnail(editAsset) : null}
            onCompleted={(asset) => {
              snapshots.current.set(asset.id, asset);
              setEditAsset((current) =>
                current?.id === asset.id ? asset : current,
              );
              setSelected((current) =>
                current?.id === asset.id ? asset : current,
              );
              setListing((current) => ({
                ...current,
                items: current.items.map((item) =>
                  item.id === asset.id ? asset : item,
                ),
              }));
              refresh();
            }}
          />
        </Modal>
      )}
      {newGroup && (
        <NewGroupDialog
          onClose={() => setNewGroup(false)}
          onCreated={(group) => {
            setNewGroup(false);
            refresh();
            navigate({ type: "group", value: group.id, title: group.name });
          }}
        />
      )}
      {renamingGroup && (
        <NewGroupDialog
          group={renamingGroup}
          onClose={() => setRenamingGroup(null)}
          onCreated={(group) => {
            setRenamingGroup(null);
            setSelected(null);
            refresh();
            navigate({ type: "group", value: group.id, title: group.name });
          }}
        />
      )}
      {deletingGroup && (
        <DeleteGroupDialog
          group={deletingGroup}
          onClose={() => setDeletingGroup(null)}
          onDeleted={() => {
            setDeletingGroup(null);
            setSelected(null);
            setBatchTarget((current) =>
              current === deletingGroup.id ? "" : current,
            );
            refresh();
            navigate(home);
          }}
        />
      )}
      {purgeHistory && (
        <PurgeHistory
          onClose={() => setPurgeHistory(false)}
          onOpen={(batch) => {
            setPurgeHistory(false);
            setPurgeBatch(batch);
          }}
        />
      )}
      {purgeBatch && (
        <PurgeDialog
          key={purgeBatch.id}
          initial={purgeBatch}
          onClose={() => {
            setPurgeBatch(null);
            refresh();
          }}
          onChanged={() => {
            setSelected(null);
            refresh();
          }}
        />
      )}
      {preview && (
        <Preview
          asset={currentThumbnail(preview)}
          onClose={() => setPreview(null)}
        />
      )}
      {showTransfers && (
        <Modal title="导入记录" onClose={() => setShowTransfers(false)}>
          <div className="transfer-list">
            {upload && (
              <div className="current-upload" role="status">
                <LoaderCircle className="spin" size={20} />
                <div>
                  正在导入 {upload.index} / {upload.total}
                  <small>{upload.name}</small>
                  <small>
                    {upload.phase} · {bytes(upload.offset)} /{" "}
                    {bytes(upload.size)}
                  </small>
                  <progress
                    aria-label="上传进度"
                    value={upload.offset}
                    max={upload.size || 1}
                  />
                  <button
                    type="button"
                    className="outline-button"
                    disabled={upload.phase === "正在校验并入库"}
                    onClick={() => uploadController.current?.abort()}
                  >
                    暂停当前上传
                  </button>
                </div>
              </div>
            )}
            {!upload && pendingUploads.length > 0 && (
              <div className="pending-uploads">
                <h3>未完成的上传</h3>
                <p className="subtle">
                  重新选择原文件即可继续，已确认进度保留 7 天。
                </p>
                {pendingUploads.map((task) => (
                  <div className="transfer-row" key={task.id}>
                    <Upload size={17} />
                    <div>
                      <strong>{task.name}</strong>
                      <small>
                        {task.offset === task.size
                          ? "已传完，待入库"
                          : `${Math.floor((task.offset / task.size) * 100)}%`}{" "}
                        · {bytes(task.offset)} / {bytes(task.size)} ·{" "}
                        {summary?.groups.find((g) => g.id === task.group_id)
                          ?.name ?? "未分组"}
                      </small>
                      <div className="transfer-actions">
                        <button
                          type="button"
                          className="outline-button"
                          onClick={() => {
                            resumeTarget.current = task;
                            fileInput.current?.click();
                          }}
                        >
                          继续上传 {task.name}
                        </button>
                        <button
                          type="button"
                          className="outline-button"
                          onClick={() => {
                            void api(`/uploads/${task.id}`, {
                              method: "DELETE",
                            })
                              .then(refresh)
                              .catch((e) =>
                                setResults((items) => [
                                  ...items.slice(-99),
                                  {
                                    name: task.name,
                                    state: "error",
                                    note: message(e),
                                  },
                                ]),
                              );
                          }}
                        >
                          取消上传 {task.name}
                        </button>
                      </div>
                    </div>
                  </div>
                ))}
              </div>
            )}
            {results.length === 0 && !upload && pendingUploads.length === 0 && (
              <p className="subtle">还没有导入记录。点击“导入素材”开始。</p>
            )}
            {results.map((result, index) => (
              <div className={`transfer-row ${result.state}`} key={index}>
                {result.state === "error" ? (
                  <CircleAlert size={17} />
                ) : result.state === "duplicate" ? (
                  <CheckCheck size={17} />
                ) : (
                  <Check size={17} />
                )}
                <div>
                  <strong>{result.name}</strong>
                  <small>{result.note ?? "已导入，缩略图将在后台生成"}</small>
                </div>
              </div>
            ))}
          </div>
          <p className="dialog-note">
            页面记录保留最近 100
            项。断线或刷新后，在这里选择原文件继续；尚未开始的排队文件需重新选择。取消任务只清理上传暂存，不影响原件。
          </p>
        </Modal>
      )}
    </div>
  );
}

function Artwork({ asset }: { asset: Asset }) {
  const [failed, setFailed] = useState(false);
  useEffect(() => setFailed(false), [asset.sha256, asset.thumbnail]);
  useEffect(() => {
    const retry = () => setFailed(false);
    window.addEventListener("pimg-session-restored", retry);
    return () => window.removeEventListener("pimg-session-restored", retry);
  }, []);
  const Icon =
    asset.kind === "video" ? Film : asset.kind === "audio" ? Music2 : ImageIcon;
  return asset.thumbnail === "ready" && !failed ? (
    <ArtworkImage source={thumb(asset)} onError={() => setFailed(true)} />
  ) : (
    <div className={`artwork-placeholder ${asset.kind}`}>
      <Icon size={35} strokeWidth={1.2} />
      <small>
        {asset.deleted_at
          ? "已移入回收站"
          : ["pending", "processing"].includes(asset.thumbnail)
            ? "预览生成中"
            : mediaLabels[asset.kind]}
      </small>
    </div>
  );
}

function Gallery({
  assets,
  selectedIds,
  disabled,
  onDragStart,
  onDragEnd,
  onSelect,
  onPreview,
}: {
  assets: Asset[];
  selectedIds: string[];
  disabled: boolean;
  onDragStart: (asset: Asset, event: DragEvent) => void;
  onDragEnd: () => void;
  onSelect: (asset: Asset, mode?: SelectionMode) => void;
  onPreview: (asset: Asset) => void;
}) {
  const container = useRef<HTMLDivElement>(null);
  const [columns, setColumns] = useState(3);
  useEffect(() => {
    if (!container.current) return;
    const observer = new ResizeObserver((entries) =>
      setColumns(Math.max(1, Math.floor(entries[0].contentRect.width / 195))),
    );
    observer.observe(container.current);
    return () => observer.disconnect();
  }, []);
  const virtualizer = useVirtualizer({
    count: Math.ceil(assets.length / columns),
    getScrollElement: () => container.current,
    estimateSize: () => 218,
    overscan: 2,
  });
  return (
    <div ref={container} className="gallery-scroll">
      <div
        className="virtual-grid"
        style={{ height: virtualizer.getTotalSize() }}
      >
        {virtualizer.getVirtualItems().map((row) => (
          <div
            className="asset-row"
            key={row.key}
            style={{
              transform: `translateY(${row.start}px)`,
              gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))`,
            }}
          >
            {assets
              .slice(row.index * columns, (row.index + 1) * columns)
              .map((asset) => (
                <div
                  className={`asset-card ${selectedIds.includes(asset.id) ? "is-selected" : ""}`}
                  key={asset.id}
                  draggable={!disabled}
                  onDragStart={(event) => onDragStart(asset, event)}
                  onDragEnd={onDragEnd}
                >
                  <input
                    className="asset-select"
                    type="checkbox"
                    aria-label={`选择 ${asset.name}`}
                    checked={selectedIds.includes(asset.id)}
                    disabled={disabled}
                    onChange={() => onSelect(asset, "toggle")}
                  />
                  <button
                    className="asset-open"
                    disabled={disabled}
                    aria-label={`查看 ${asset.name}`}
                    aria-pressed={selectedIds.includes(asset.id)}
                    onClick={(event) =>
                      onSelect(
                        asset,
                        event.shiftKey
                          ? "range"
                          : event.ctrlKey || event.metaKey
                            ? "toggle"
                            : "single",
                      )
                    }
                    onDoubleClick={() => onPreview(asset)}
                    onKeyDown={(event) => {
                      if (event.key === " ") {
                        event.preventDefault();
                        onPreview(asset);
                      }
                    }}
                  >
                    <div className="asset-artwork">
                      <Artwork asset={asset} />
                      {selectedIds.includes(asset.id) && (
                        <span className="selection-tick">
                          <Check size={12} />
                        </span>
                      )}
                      {asset.kind !== "image" && (
                        <span className="type-badge">
                          {mediaLabels[asset.kind]}
                        </span>
                      )}
                    </div>
                    <div className="asset-caption">
                      <strong title={asset.name}>{asset.name}</strong>
                      <span>
                        {bytes(asset.size)}
                        <span>
                          {asset.tags.length
                            ? `${asset.tags.length} 个标签`
                            : "无标签"}
                        </span>
                      </span>
                    </div>
                  </button>
                </div>
              ))}
          </div>
        ))}
      </div>
    </div>
  );
}

type EditorHandle = { save: () => Promise<boolean> };

function Inspector({
  asset,
  groups,
  onClose,
  onPreview,
  onEdit,
  onSaved,
  saveRef,
  locked,
}: {
  asset: Asset;
  groups: Group[];
  onClose: () => void;
  onPreview: () => void;
  onSaved: (asset: Asset) => void;
  onEdit: () => void;
  saveRef: RefObject<EditorHandle | null>;
  locked: boolean;
}) {
  const [groupIds, setGroupIds] = useState(asset.group_ids);
  const [tags, setTags] = useState(asset.tags.join("，"));
  const [saving, setSaving] = useState(false);
  const inFlight = useRef<Promise<boolean> | null>(null);
  const [error, setError] = useState("");
  const parsed = Array.from(
    new Set(
      tags
        .split(/[,，\n]/)
        .map((tag) => tag.trim())
        .filter(Boolean),
    ),
  );
  const dirty =
    JSON.stringify([...groupIds].sort()) !==
      JSON.stringify([...asset.group_ids].sort()) ||
    JSON.stringify(parsed) !== JSON.stringify(asset.tags);
  useEffect(() => {
    function warn(event: BeforeUnloadEvent) {
      if (dirty) {
        event.preventDefault();
        event.returnValue = "";
      }
    }
    window.addEventListener("beforeunload", warn);
    return () => {
      window.removeEventListener("beforeunload", warn);
    };
  }, [dirty]);
  function save(): Promise<boolean> {
    if (inFlight.current) return inFlight.current;
    if (!dirty) return Promise.resolve(true);
    setSaving(true);
    setError("");
    const operation = (async () => {
      try {
        const updated = await api<Asset>(`/assets/${asset.id}`, {
          method: "PATCH",
          body: JSON.stringify({
            version: asset.version,
            group_ids: groupIds,
            tags: parsed,
          }),
        });
        onSaved(updated);
        return true;
      } catch (error) {
        setError(`保存失败，修改已保留：${message(error)}`);
        return false;
      } finally {
        inFlight.current = null;
        setSaving(false);
      }
    })();
    inFlight.current = operation;
    return operation;
  }
  useImperativeHandle(saveRef, () => ({ save }));
  return (
    <>
      <div className="inspector-title">
        <span>素材详情</span>
        <button className="icon-button" aria-label="关闭详情" onClick={onClose}>
          <X size={16} />
        </button>
      </div>
      <button
        className="detail-artwork"
        aria-label="打开素材预览"
        onClick={onPreview}
      >
        <Artwork asset={asset} />
      </button>
      <div className="inspector-body">
        <h2>{asset.name}</h2>
        <p className="file-type">
          {mediaLabels[asset.kind]}
          <span>{bytes(asset.size)}</span>
        </p>
        <form
          onSubmit={(event) => {
            event.preventDefault();
            void save();
          }}
        >
          <fieldset className="group-picker" disabled={saving || locked}>
            <legend className="field-label">
              <Folder size={15} />
              分组（可多选）
            </legend>
            <div className="group-options">
              {groups.map((item) => (
                <label key={item.id}>
                  <input
                    type="checkbox"
                    name="groups"
                    value={item.id}
                    checked={groupIds.includes(item.id)}
                    onChange={(event) =>
                      setGroupIds((current) =>
                        event.target.checked
                          ? [...current, item.id]
                          : current.filter((id) => id !== item.id),
                      )
                    }
                  />
                  <span>{item.name}</span>
                </label>
              ))}
            </div>
            <p className="group-hint">
              {groupIds.length
                ? `每组一份真实文件，${groupIds.length} 份共 ${bytes(asset.size * groupIds.length)}`
                : "未选择分组：保留一份到“未分组”"}
              。标签在所有分组共享。
            </p>
          </fieldset>
          <label className="field-label" htmlFor="asset-tags">
            <Tag size={15} />
            标签
          </label>
          <textarea
            id="asset-tags"
            disabled={saving || locked}
            name="tags"
            autoComplete="off"
            placeholder="输入标签，用逗号分隔"
            rows={3}
            value={tags}
            onChange={(event) => setTags(event.target.value)}
          />
          <div className="tag-preview">
            {parsed.map((tag) => (
              <span className="tag-chip" key={tag}>
                {tag}
              </span>
            ))}
          </div>
          {error && (
            <p className="form-error" role="alert">
              {error}
              <button
                type="button"
                disabled={saving || locked}
                onClick={() =>
                  api<Asset>(`/assets/${asset.id}`)
                    .then(onSaved)
                    .catch((e) => setError(message(e)))
                }
              >
                放弃修改并重新载入
              </button>
            </p>
          )}
          <button
            className="primary-button save-button"
            disabled={!dirty || saving || locked}
          >
            {saving ? (
              <LoaderCircle className="spin" size={16} />
            ) : (
              <Check size={16} />
            )}
            {saving ? "正在保存…" : dirty ? "保存更改" : "已保存"}
          </button>
        </form>
        <dl className="file-facts">
          <dt>媒体信息</dt>
          <dd>
            {asset.media_format ?? "待检查"}
            {asset.width && asset.height
              ? ` · ${asset.width} × ${asset.height}`
              : ""}
            {asset.duration != null ? ` · ${asset.duration.toFixed(1)} 秒` : ""}
          </dd>
          {asset.media_error && (
            <>
              <dt>预览状态</dt>
              <dd>{asset.media_error}；原件已保留。</dd>
            </>
          )}
          <dt>文件位置</dt>
          {asset.locations.map((location) => (
            <dd key={location.path}>{location.path}</dd>
          ))}
          <dt>导入时间</dt>
          <dd>{new Date(asset.created_at).toLocaleString("zh-CN")}</dd>
        </dl>
        <button
          className="outline-button"
          disabled={saving || locked}
          onClick={onEdit}
        >
          {asset.kind === "image"
            ? "裁剪与版本"
            : asset.kind === "audio"
              ? "截取与拼接"
              : "裁剪、拼接与压缩"}
        </button>
        <button className="outline-button" onClick={onPreview}>
          <ImageIcon size={16} />
          打开预览
        </button>
        <a
          className="download-link"
          href={original(asset)}
          download={asset.name}
        >
          <ArrowDownToLine size={15} />
          下载原件
        </a>
      </div>
    </>
  );
}

function Modal({
  title,
  onClose,
  children,
  wide = false,
}: {
  title: string;
  onClose: () => void;
  children: ReactNode;
  wide?: boolean;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  const [sessionLocked, setSessionLocked] = useState(false);
  const suspendedClose = useRef(false);
  useEffect(() => {
    const lock = () => setSessionLocked(true);
    const unlock = () => setSessionLocked(false);
    window.addEventListener("pimg-session-expired", lock);
    window.addEventListener("pimg-session-restored", unlock);
    return () => {
      window.removeEventListener("pimg-session-expired", lock);
      window.removeEventListener("pimg-session-restored", unlock);
    };
  }, []);
  useEffect(() => {
    const dialog = ref.current;
    if (!dialog) return;
    if (sessionLocked) {
      if (dialog.open) {
        // A hidden modal still makes the login form inert; retain its React draft.
        suspendedClose.current = true;
        dialog.close();
      }
    } else dialog.showModal();
  }, [sessionLocked]);
  return (
    <dialog
      className={`modal ${wide ? "wide-modal" : ""}`}
      ref={ref}
      onCancel={(event) => {
        event.preventDefault();
        onClose();
      }}
      onClose={() => {
        if (suspendedClose.current) suspendedClose.current = false;
        else onClose();
      }}
      aria-label={title}
    >
      <header>
        <h2>{title}</h2>
        <button className="icon-button" aria-label="关闭弹窗" onClick={onClose}>
          <X size={20} />
        </button>
      </header>
      {children}
    </dialog>
  );
}

function PurgeHistory({
  onClose,
  onOpen,
}: {
  onClose: () => void;
  onOpen: (batch: PurgeBatch) => void;
}) {
  const [items, setItems] = useState<PurgeBatch[]>([]);
  const [error, setError] = useState("");
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    const restored = () => setRevision((v) => v + 1);
    window.addEventListener("pimg-session-restored", restored);
    return () => window.removeEventListener("pimg-session-restored", restored);
  }, []);
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    async function poll() {
      try {
        const list = await api<PurgeBatch[]>("/trash/purges", {
          signal: controller.signal,
        });
        if (controller.signal.aborted) return;
        setItems(list);
        setError("");
        timer = setTimeout(poll, 1500);
      } catch (e) {
        if (!controller.signal.aborted) setError(message(e));
      }
    }
    void poll();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [revision]);
  return (
    <Modal title="清理记录" onClose={onClose}>
      <p className="dialog-note">
        最近 16 次确认的清理。关闭窗口后，已确认的任务仍会继续。
      </p>
      {error && <p role="alert">{error}</p>}
      {!items.length && !error && <p>暂无清理记录。</p>}
      {items.map((item) => (
        <p key={item.id}>
          <button className="quiet-button" onClick={() => onOpen(item)}>
            {item.state === "running"
              ? "清理中"
              : item.state === "blocked"
                ? "需要处理"
                : "已结束"}{" "}
            · 已删除 {item.deleted}/{item.total} · 未删除 {item.failed}
          </button>
        </p>
      ))}
    </Modal>
  );
}

function PurgeDialog({
  initial,
  onClose,
  onChanged,
}: {
  initial: PurgeBatch;
  onClose: () => void;
  onChanged: () => void;
}) {
  const [batch, setBatch] = useState(initial);
  const [confirmation, setConfirmation] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [revision, setRevision] = useState(0);
  const changed = useRef(`${initial.deleted}/${initial.failed}`);
  useEffect(() => {
    const restored = () => setRevision((v) => v + 1);
    window.addEventListener("pimg-session-restored", restored);
    return () => window.removeEventListener("pimg-session-restored", restored);
  }, []);
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    async function poll() {
      try {
        const next = await api<PurgeBatch>(`/trash/purges/${initial.id}`, {
          signal: controller.signal,
        });
        if (controller.signal.aborted) return;
        setBatch(next);
        const progress = `${next.deleted}/${next.failed}`;
        if (changed.current !== progress) {
          changed.current = progress;
          onChanged();
        }
        if (next.state === "running") timer = setTimeout(poll, 700);
      } catch (e) {
        if (!controller.signal.aborted) setError(message(e));
      }
    }
    void poll();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [initial.id, revision]);
  async function confirm() {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      setBatch(
        await api<PurgeBatch>(`/trash/purges/${batch.id}`, {
          method: "POST",
          body: JSON.stringify({ confirmation }),
        }),
      );
    } catch (e) {
      setError(
        `未能确认提交结果：${message(e)}。清单已保留，请查看当前进度后重试。`,
      );
    } finally {
      setBusy(false);
      setRevision((v) => v + 1);
    }
  }
  const needsConfirmation =
    batch.state === "preview" || batch.state === "blocked";
  async function close() {
    if (busy) return;
    if (batch.state !== "preview") return onClose();
    setBusy(true);
    try {
      await api(`/trash/purges/${batch.id}`, { method: "DELETE" });
      onClose();
    } catch (e) {
      setError(message(e));
      setRevision((v) => v + 1);
    } finally {
      setBusy(false);
    }
  }
  return (
    <Modal title="永久删除素材" onClose={() => void close()}>
      <p>
        本次清单：{batch.total} 个素材，原件和历史版本共 {bytes(batch.bytes)}。
      </p>
      <p className="dialog-note">
        将永久删除全部回收站副本、历史版本和派生缓存，无法从 Pimg
        还原。只处理这份固定清单；之后新移入回收站的素材会保留。
      </p>
      <ul>
        {batch.examples.map((item, index) => (
          <li key={index}>
            {item.name}
            {item.error ? `：${item.error}` : ""}
          </li>
        ))}
      </ul>
      {batch.total > batch.examples.length && (
        <p className="dialog-note">共 {batch.total} 项，以上最多列出 8 项。</p>
      )}
      <p role="status">
        {batch.state === "preview"
          ? "尚未确认，未删除文件。"
          : batch.state === "running"
            ? "正在清理，可关闭窗口，稍后在清理记录查看。"
            : batch.state === "blocked"
              ? "清理中断，部分文件可能已删除；请核对原因后恢复处理。"
              : "清理结束。"}{" "}
        已删除 {batch.deleted} 项，未删除 {batch.failed} 项，待处理{" "}
        {batch.pending} 项。
      </p>
      {batch.failed > 0 && (
        <p className="dialog-note">
          已还原、发生修改或遇到错误的素材会保留；处理原因后，请重新选择并确认。
        </p>
      )}
      {(error || batch.error) && (
        <p className="form-error" role="alert">
          {batch.error || error}
        </p>
      )}
      {needsConfirmation && (
        <label className="field-label">
          输入“永久删除”确认
          <input
            autoComplete="off"
            value={confirmation}
            disabled={busy}
            onChange={(e) => setConfirmation(e.target.value)}
          />
        </label>
      )}
      <div className="dialog-actions">
        <button
          autoFocus
          className="quiet-button"
          disabled={busy}
          onClick={() => void close()}
        >
          {batch.state === "preview" ? "取消" : "关闭"}
        </button>
        {needsConfirmation && (
          <button
            className="primary-button"
            disabled={busy || confirmation !== "永久删除" || batch.total === 0}
            onClick={() => void confirm()}
          >
            {busy
              ? "正在提交…"
              : batch.state === "blocked"
                ? "恢复已确认的清理"
                : "确认永久删除"}
          </button>
        )}
      </div>
    </Modal>
  );
}

function DeleteGroupDialog({
  group,
  onClose,
  onDeleted,
}: {
  group: Group;
  onClose: () => void;
  onDeleted: () => void;
}) {
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  async function remove() {
    if (saving) return;
    setSaving(true);
    setError("");
    try {
      await api(`/groups/${group.id}`, {
        method: "DELETE",
        body: JSON.stringify({ expected_name: group.name }),
      });
      onDeleted();
    } catch (error) {
      setError(message(error));
      setSaving(false);
    }
  }
  return (
    <Modal
      title="删除分组"
      onClose={() => {
        if (!saving) onClose();
      }}
    >
      <p>删除「{group.name}」及其分组目录？</p>
      <p className="dialog-note">
        素材和标签保留。有其他分组的素材保留其他副本；最后一个分组被删除时，素材转入“未分组”。回收站素材仍可还原，历史版本保留。
      </p>
      <p className="dialog-note">
        有未完成上传时，请先完成或取消上传。操作中断后会继续恢复，可能需要等待大文件校验和转移完成。
      </p>
      {error && (
        <p className="form-error" role="alert">
          {error} 可关闭弹窗刷新后重试，已完成的归类会保留。
        </p>
      )}
      <div className="dialog-actions">
        <button
          autoFocus
          className="quiet-button"
          disabled={saving}
          onClick={onClose}
        >
          取消
        </button>
        <button
          className="primary-button"
          disabled={saving}
          onClick={() => void remove()}
        >
          {saving ? "正在删除分组…" : "删除分组，保留素材"}
        </button>
      </div>
    </Modal>
  );
}

function NewGroupDialog({
  group,
  onClose,
  onCreated,
}: {
  group?: Group;
  onClose: () => void;
  onCreated: (group: Group) => void;
}) {
  const [name, setName] = useState(group?.name ?? "");
  const [error, setError] = useState("");
  const [saving, setSaving] = useState(false);
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (saving) return;
    setSaving(true);
    try {
      onCreated(
        await api<Group>(group ? `/groups/${group.id}` : "/groups", {
          method: group ? "PATCH" : "POST",
          body: JSON.stringify({
            name: name.trim(),
            ...(group ? { expected_name: group.name } : {}),
          }),
        }),
      );
    } catch (error) {
      setError(message(error));
      setSaving(false);
    }
  }
  return (
    <Modal
      title={group ? "分组改名" : "新建分组"}
      onClose={() => {
        if (!saving) onClose();
      }}
    >
      <form onSubmit={submit}>
        <label className="field-label" htmlFor="group-name">
          分组名称
        </label>
        <input
          autoFocus
          id="group-name"
          name="group-name"
          autoComplete="off"
          placeholder="例如：旅行、游戏参考、音乐"
          value={name}
          disabled={saving}
          onChange={(event) => setName(event.target.value)}
          required
        />
        <p className="dialog-note">
          {group
            ? "同步更改实际文件夹名称，保留素材、标签与其他分组。大分组需要校验原件，请等待完成。"
            : "素材会存放在以这个分组命名的目录中。"}
        </p>
        {error && (
          <p className="form-error" role="alert">
            {error}
          </p>
        )}
        <div className="dialog-actions">
          <button
            type="button"
            className="quiet-button"
            onClick={onClose}
            disabled={saving}
          >
            取消
          </button>
          <button className="primary-button" disabled={saving || !name.trim()}>
            {saving
              ? group
                ? "正在改名…"
                : "正在创建…"
              : group
                ? "保存名称"
                : "创建分组"}
          </button>
        </div>
      </form>
    </Modal>
  );
}

function Preview({ asset, onClose }: { asset: Asset; onClose: () => void }) {
  const playback = useCompatiblePlayback(asset);
  const { attachPlayer } = useMediaPlayer(playback.source);
  const [full, setFull] = useState(false);
  const [failed, setFailed] = useState(false);
  const [clearReady, setClearReady] = useState(false);
  const [clearFailed, setClearFailed] = useState(false);
  const [attempt, setAttempt] = useState(0);
  useEffect(
    () => setFailed(false),
    [asset.sha256, asset.thumbnail, playback.source],
  );
  return (
    <Modal title={asset.name} onClose={onClose} wide>
      <div className="preview-stage">
        {failed ? (
          <p>当前浏览器无法显示此格式，请下载原件查看。</p>
        ) : asset.kind === "image" ? (
          full ? (
            <img
              src={original(asset)}
              alt={asset.name}
              onError={() => setFailed(true)}
            />
          ) : (
            <>
              {!clearReady && <Artwork asset={asset} />}
              {!clearFailed && (
                <img
                  src={previewImage(asset, attempt)}
                  alt={asset.name}
                  style={{ display: clearReady ? "block" : "none" }}
                  onLoad={() => setClearReady(true)}
                  onError={() => setClearFailed(true)}
                />
              )}
            </>
          )
        ) : asset.kind === "video" ? (
          <video
            controls
            preload="metadata"
            ref={attachPlayer}
            onError={() => setFailed(true)}
          />
        ) : (
          <div className="audio-player">
            <Music2 size={52} strokeWidth={1} />
            <audio
              controls
              preload="metadata"
              ref={attachPlayer}
              onError={() => setFailed(true)}
            />
          </div>
        )}
      </div>
      <CompatiblePlayback playback={playback} />
      <div className="preview-footer">
        <span>
          {mediaLabels[asset.kind]} · {bytes(asset.size)}
          {asset.kind === "image"
            ? full
              ? " · 原件"
              : clearReady
                ? " · 清晰预览 · 最长边 2048 px"
                : clearFailed
                  ? " · 缩略预览 · 清晰预览暂不可用"
                  : " · 低流量预览 · 正在加载清晰预览…"
            : ""}
        </span>
        <div>
          {asset.kind === "image" && !full && clearFailed && (
            <button
              className="quiet-button"
              onClick={() => {
                setClearReady(false);
                setClearFailed(false);
                setAttempt((value) => value + 1);
              }}
            >
              重试清晰预览
            </button>
          )}
          {asset.kind === "image" && !full && (
            <button className="quiet-button" onClick={() => setFull(true)}>
              加载原图
            </button>
          )}
          <a
            className="quiet-button"
            href={original(asset)}
            download={asset.name}
          >
            <ArrowDownToLine size={15} />
            下载原件
          </a>
        </div>
      </div>
    </Modal>
  );
}
