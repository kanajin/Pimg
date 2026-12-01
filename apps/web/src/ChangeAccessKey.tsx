import { useEffect, useState, type FormEvent } from "react";
import { api, message } from "./api";

export function ChangeAccessKey() {
  const [available, setAvailable] = useState(false);
  const [busy, setBusy] = useState(false);
  const [saved, setSaved] = useState(false);
  const [error, setError] = useState("");
  useEffect(() => {
    let active = true;
    api<{ can_change_key?: boolean }>("/auth/session").then(
      (session) => {
        if (!active) return;
        if (session.can_change_key) setAvailable(true);
        else setError("此服务未启用网页改密。");
      },
      (reason) => {
        if (active) setError(message(reason));
      },
    );
    return () => {
      active = false;
    };
  }, []);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    const form = event.currentTarget;
    const fields = new FormData(form);
    const next = String(fields.get("new"));
    if (next !== fields.get("confirm")) {
      setError("两次输入的新口令不同。");
      return;
    }
    if (
      Array.from(next).length < 8 ||
      Array.from(next).length > 64 ||
      next.trim() !== next
    ) {
      setError("请使用 8 至 64 个字符，首尾避免空格。");
      return;
    }
    setBusy(true);
    setError("");
    try {
      await api("/auth/session", {
        method: "PUT",
        body: JSON.stringify({
          access_key: fields.get("current"),
          new_key: next,
        }),
      });
      form.reset();
      setSaved(true);
    } catch (reason) {
      setError(message(reason));
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="access-screen">
      <section className="access-card" aria-labelledby="change-key-title">
        <div className="access-brand" aria-hidden="true">
          P
        </div>
        <h1 id="change-key-title">{saved ? "新口令已生效" : "更改访问密钥"}</h1>
        {saved ? (
          <p role="status">这台浏览器已登录。其他设备请用新口令登录 Pimg。</p>
        ) : available ? (
          <form onSubmit={save}>
            <label htmlFor="current-key">当前访问密钥或口令</label>
            <input
              id="current-key"
              name="current"
              type="password"
              autoComplete="current-password"
              required
              disabled={busy}
            />
            <label htmlFor="new-key">新口令</label>
            <input
              id="new-key"
              name="new"
              type="password"
              autoComplete="new-password"
              aria-describedby="change-key-help"
              maxLength={128}
              required
              disabled={busy}
            />
            <p id="change-key-help" className="hint">
              可用中文或几个好记的词，共 8 至 64
              个字符。保存后其他设备需要重新登录。
            </p>
            <label htmlFor="confirm-key">再次输入新口令</label>
            <input
              id="confirm-key"
              name="confirm"
              type="password"
              autoComplete="new-password"
              maxLength={128}
              required
              disabled={busy}
            />
            <button className="primary-button" disabled={busy}>
              {busy ? "正在保存…" : "保存新口令"}
            </button>
          </form>
        ) : error ? null : (
          <p role="status">正在连接素材库…</p>
        )}
        {error && (
          <p role="alert" className="error">
            {error}
          </p>
        )}
        <a className="access-settings-link" href="./">
          打开素材库
        </a>
      </section>
    </main>
  );
}
