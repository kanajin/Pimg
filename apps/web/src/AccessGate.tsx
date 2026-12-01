import { useEffect, useState, type FormEvent } from "react";
import { App } from "./App";
import { api, message } from "./api";

type Session = {
  required: boolean;
  authenticated: boolean;
  can_change_key?: boolean;
};
export function AccessGate() {
  const [session, setSession] = useState<Session | null>(null);
  const [opened, setOpened] = useState(false);
  const [key, setKey] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  async function check() {
    setError("");
    try {
      const current = await api<Session>("/auth/session");
      setSession(current);
      if (current.authenticated) setOpened(true);
    } catch (e) {
      setError(message(e));
    }
  }
  useEffect(() => {
    void check();
    function expired() {
      document
        .querySelectorAll<HTMLMediaElement>("audio, video")
        .forEach((media) => media.pause());
      setSession((s) => ({ ...s, required: true, authenticated: false }));
      setError("登录已失效，请重新登录。当前页面的未保存修改仍保留。");
    }
    window.addEventListener("pimg-session-expired", expired);
    return () => window.removeEventListener("pimg-session-expired", expired);
  }, []);
  async function login(event: FormEvent) {
    event.preventDefault();
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      const current = await api<Session>("/auth/session", {
        method: "POST",
        body: JSON.stringify({ access_key: key.trim() }),
      });
      setKey("");
      setSession(current);
      setOpened(true);
      window.dispatchEvent(new Event("pimg-session-restored"));
    } catch (e) {
      setError(message(e));
    } finally {
      setBusy(false);
    }
  }
  async function logout() {
    setBusy(true);
    try {
      await api("/auth/session", { method: "DELETE" });
      setOpened(false);
      setSession((s) => ({ ...s, required: true, authenticated: false }));
      setError("");
    } finally {
      setBusy(false);
    }
  }
  const locked = !session?.authenticated;
  return (
    <>
      {opened && (
        <div hidden={locked} inert={locked || busy}>
          <App
            canChangeKey={session?.can_change_key}
            onLogout={session?.required ? logout : undefined}
          />
        </div>
      )}
      {busy && !locked && (
        <div className="access-progress" role="status">
          正在退出登录…
        </div>
      )}
      {locked && (
        <main className="access-screen">
          <section className="access-card" aria-labelledby="access-title">
            <div className="access-brand">P</div>
            <h1 id="access-title">
              {session ? "连接你的素材库" : "正在连接素材库…"}
            </h1>
            {session && (
              <p>输入当前访问密钥或自设口令。此设备的登录有效期为 7 天。</p>
            )}
            {error && (
              <p role="alert" className="error">
                {error}
              </p>
            )}
            {session ? (
              <form onSubmit={login}>
                <label htmlFor="access-key">访问密钥</label>
                <input
                  id="access-key"
                  type="password"
                  autoComplete="current-password"
                  spellCheck={false}
                  required
                  maxLength={128}
                  value={key}
                  onChange={(e) => setKey(e.target.value)}
                  disabled={busy}
                  autoFocus
                />
                <button
                  className="primary-button"
                  disabled={busy || !key.trim()}
                >
                  {busy ? "正在登录…" : "登录素材库"}
                </button>
                {opened && (
                  <p className="hint">
                    重新登录后可以继续保存刚才的修改；请勿刷新此页面。
                  </p>
                )}
              </form>
            ) : (
              error && (
                <button className="primary-button" onClick={() => void check()}>
                  重试连接
                </button>
              )
            )}
            {session?.can_change_key && (
              <a
                className="access-settings-link"
                href="./?settings=access-key"
                target="_blank"
                rel="noopener"
              >
                更改访问密钥
              </a>
            )}
          </section>
        </main>
      )}
    </>
  );
}
