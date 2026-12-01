//! Personal-library access. The HTTP listener must sit behind the configured TLS proxy.
use crate::{
    error::{Error, Result},
    storage::Library,
};
use argon2::{password_hash::SaltString, Argon2, PasswordHash, PasswordHasher, PasswordVerifier};
use axum::{
    extract::{DefaultBodyLimit, Request, State},
    http::{header, HeaderMap, HeaderValue, Method, StatusCode, Uri},
    middleware::Next,
    response::{IntoResponse, Response},
    routing::get,
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::Arc,
    time::{Duration, Instant},
};
use subtle::ConstantTimeEq;
use tokio::sync::{Mutex, RwLock};
use uuid::Uuid;

const COOKIE: &str = "__Host-pimg-session";
const LIFETIME: i64 = 7 * 24 * 60 * 60;

#[derive(Clone, Default)]
pub struct Config(Option<Arc<Remote>>);
struct Remote {
    authorities: Vec<String>,
    credential: RwLock<Credential>,
    managed_file: Option<PathBuf>,
}

#[derive(Clone, PartialEq, Eq)]
struct Credential {
    key_hash: [u8; 32],
    password_hash: Option<String>,
}

impl Credential {
    fn parse(record: &str) -> Result<Self> {
        let mut lines = record.trim().lines();
        let key = lines.next().unwrap_or("");
        if key.len() != 64 || !key.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(Error::bad("访问密钥文件的恢复密钥格式无效"));
        }
        let password_hash = lines.next().map(str::to_owned);
        if let Some(value) = &password_hash {
            let parsed = PasswordHash::new(value).map_err(|_| Error::bad("口令校验记录无效"))?;
            if parsed.algorithm.as_str() != "argon2id"
                || parsed.salt.is_none()
                || parsed.hash.is_none()
                || lines.next().is_some()
            {
                return Err(Error::bad("口令校验记录无效"));
            }
        }
        Ok(Self {
            key_hash: digest(key),
            password_hash,
        })
    }

    fn fingerprint(&self) -> String {
        format!("{:x}", Sha256::digest(self.key_hash))
    }

    fn accepts(&self, candidate: &str) -> bool {
        if bool::from(digest(candidate).ct_eq(&self.key_hash)) {
            return true;
        }
        self.password_hash
            .as_deref()
            .and_then(|p| PasswordHash::new(p).ok())
            .is_some_and(|p| {
                Argon2::default()
                    .verify_password(candidate.as_bytes(), &p)
                    .is_ok()
            })
    }
}

impl Config {
    pub fn remote(origins: &str, key: &str) -> Result<Self> {
        Self::configure(origins, Credential::parse(key)?, None)
    }

    pub fn from_key_file(origins: &str, path: &Path, managed: bool) -> Result<Self> {
        let mut record = String::new();
        std::fs::File::open(path)?
            .take(513)
            .read_to_string(&mut record)?;
        if record.len() > 512 {
            return Err(Error::bad("访问密钥文件过大"));
        }
        Self::configure(
            origins,
            Credential::parse(&record)?,
            managed.then(|| path.to_owned()),
        )
    }

    fn configure(
        origins: &str,
        credential: Credential,
        managed_file: Option<PathBuf>,
    ) -> Result<Self> {
        let mut authorities = Vec::new();
        for origin in origins.split(',') {
            let uri: Uri = origin
                .trim()
                .parse()
                .map_err(|_| Error::bad("HTTPS 地址格式不正确"))?;
            if uri.scheme_str() != Some("https")
                || uri.query().is_some()
                || !matches!(uri.path(), "" | "/")
            {
                return Err(Error::bad(
                    "远程地址须为 HTTPS 源地址，不得包含路径或查询参数",
                ));
            }
            let authority = uri
                .authority()
                .ok_or_else(|| Error::bad("远程地址缺少主机"))?;
            if authority.as_str().contains('@') || authority.host().is_empty() {
                return Err(Error::bad("远程地址不得包含用户信息"));
            }
            let normalized = normalize_authority(authority.as_str());
            if !authorities.contains(&normalized) {
                authorities.push(normalized);
            }
        }
        if authorities.is_empty() || authorities.len() > 8 {
            return Err(Error::bad("请配置 1–8 个 HTTPS 访问地址"));
        }
        Ok(Self(Some(Arc::new(Remote {
            authorities,
            credential: RwLock::new(credential),
            managed_file,
        }))))
    }
    fn can_change_key(&self) -> bool {
        self.0.as_ref().is_some_and(|r| r.managed_file.is_some())
    }
    pub fn requires_auth(&self) -> bool {
        self.0.is_some()
    }
}
fn normalize_authority(value: &str) -> String {
    let lower = value.to_ascii_lowercase();
    lower.strip_suffix(":443").unwrap_or(&lower).to_owned()
}
fn digest(value: &str) -> [u8; 32] {
    Sha256::digest(value.as_bytes()).into()
}
fn hash(value: &str) -> String {
    format!("{:x}", Sha256::digest(value.as_bytes()))
}
fn token() -> String {
    format!("{}{}", Uuid::new_v4().simple(), Uuid::new_v4().simple())
}

/// Writes a new secret without replacing an existing file or printing its contents.
pub fn init_key(path: &Path) -> std::io::Result<()> {
    let mut file = new_private_file(path)?;
    writeln!(file, "{}", token())?;
    file.sync_all()
}

fn new_private_file(path: &Path) -> std::io::Result<std::fs::File> {
    let mut options = std::fs::OpenOptions::new();
    options.create_new(true).write(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options.open(path)
}

// Replace both the recovery key and the password verifier with one rename.
fn replace_key(path: &Path, password: &str, previous: &Credential) -> Result<Credential> {
    let meta = std::fs::symlink_metadata(path)?;
    if !meta.is_file()
        || meta.len() > 512
        || Credential::parse(&std::fs::read_to_string(path)?)? != *previous
    {
        return Err(Error::conflict("磁盘上的密钥已更换，请重启服务后重试"));
    }
    let salt = SaltString::encode_b64(Uuid::new_v4().as_bytes())
        .map_err(|_| Error::bad("无法生成口令盐值"))?;
    let verifier = Argon2::default()
        .hash_password(password.as_bytes(), &salt)
        .map_err(|_| Error::bad("无法生成口令校验记录"))?;
    let record = format!("{}\n{verifier}\n", token());
    let credential = Credential::parse(&record)?;
    let temp = path.with_file_name(format!(".pimg-key-{}", Uuid::new_v4()));
    let mut file = new_private_file(&temp)?;
    let write = (|| {
        file.write_all(record.as_bytes())?;
        file.sync_all()?;
        drop(file);
        std::fs::rename(&temp, path)
    })();
    if let Err(e) = write {
        let _ = std::fs::remove_file(&temp);
        return Err(e.into());
    }
    Ok(credential)
}

#[derive(Clone)]
pub(crate) struct Access {
    lib: Library,
    config: Config,
    attempts: Arc<Mutex<(Instant, u32)>>,
}
impl Access {
    pub(crate) fn new(lib: Library, config: Config) -> Self {
        Self {
            lib,
            config,
            attempts: Arc::new(Mutex::new((Instant::now(), 0))),
        }
    }
    async fn authenticated(&self, headers: &HeaderMap) -> Result<bool> {
        let Some(remote) = &self.config.0 else {
            return Ok(true);
        };
        let Some(value) = cookie(headers) else {
            return Ok(false);
        };
        let present: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM access_sessions WHERE token_hash=? AND credential_hash=? AND expires_at>unixepoch()")
            .bind(hash(&value)).bind(remote.credential.read().await.fingerprint())
            .fetch_one(&self.lib.db).await?;
        Ok(present == 1)
    }
}
fn cookie(headers: &HeaderMap) -> Option<String> {
    let mut found = None;
    for header in headers.get_all(header::COOKIE) {
        for entry in header.to_str().ok()?.split(';') {
            let Some((name, value)) = entry.trim().split_once('=') else {
                continue;
            };
            if name == COOKIE {
                if found.is_some()
                    || value.len() != 64
                    || !value.bytes().all(|v| v.is_ascii_hexdigit())
                {
                    return None;
                }
                found = Some(value.to_owned());
            }
        }
    }
    found
}

pub(crate) fn routes(access: Access) -> Router {
    Router::new()
        .route(
            "/api/auth/session",
            get(status).post(login).put(change_key).delete(logout),
        )
        .layer(DefaultBodyLimit::max(1024))
        .with_state(access)
}
async fn status(State(access): State<Access>, headers: HeaderMap) -> Result<Json<Value>> {
    Ok(Json(
        json!({"required":access.config.requires_auth(),"authenticated":access.authenticated(&headers).await?,"can_change_key":access.config.can_change_key()}),
    ))
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Login {
    access_key: String,
}
async fn login(
    State(access): State<Access>,
    headers: HeaderMap,
    Json(input): Json<Login>,
) -> Result<Response> {
    authenticate(access, headers, input.access_key, None).await
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ChangeKey {
    access_key: String,
    new_key: String,
}
async fn change_key(
    State(access): State<Access>,
    headers: HeaderMap,
    Json(input): Json<ChangeKey>,
) -> Result<Response> {
    if !access.config.can_change_key() {
        return Err(Error(StatusCode::FORBIDDEN, "此服务未启用密钥管理".into()));
    }
    let candidate = &input.new_key;
    if !(8..=64).contains(&candidate.chars().count())
        || candidate.trim() != candidate
        || candidate.chars().any(char::is_control)
    {
        return Err(Error::bad(
            "请输入 8 至 64 个字符，首尾避免空格，可用中文和词组",
        ));
    }
    // Once file replacement starts, a browser disconnect must not interrupt activation.
    tokio::spawn(authenticate(
        access,
        headers,
        input.access_key,
        Some(input.new_key),
    ))
    .await
    .map_err(|_| Error::conflict("更改中断，请重新登录确认"))?
}

async fn authenticate(
    access: Access,
    headers: HeaderMap,
    current_key: String,
    new_key: Option<String>,
) -> Result<Response> {
    let Some(remote) = &access.config.0 else {
        return Err(Error::bad("本机模式无需登录"));
    };
    // Global budget is bounded even behind a proxy; forwarded client IP is not trusted.
    let mut attempts = access.attempts.lock().await;
    if attempts.0.elapsed() >= Duration::from_secs(60) {
        *attempts = (Instant::now(), 0);
    }
    if attempts.1 >= 10 {
        let mut response = Error(
            StatusCode::TOO_MANY_REQUESTS,
            "登录尝试过多，请一分钟后重试".into(),
        )
        .into_response();
        response
            .headers_mut()
            .insert(header::RETRY_AFTER, HeaderValue::from_static("60"));
        return Ok(response);
    }
    attempts.1 += 1;
    // Serialize credential checks and rotations, bounding concurrent Argon2 memory.
    let snapshot = remote.credential.read().await.clone();
    let (accepted, same, new_key) = tokio::task::spawn_blocking(move || {
        let accepted = snapshot.accepts(&current_key);
        let same = new_key
            .as_ref()
            .is_some_and(|p| accepted && snapshot.accepts(p));
        (accepted, same, new_key)
    })
    .await
    .map_err(|_| Error::conflict("口令校验中断，请重试"))?;
    if !accepted {
        return Err(Error(StatusCode::UNAUTHORIZED, "访问密钥不正确".into()));
    }
    if same {
        return Err(Error::bad("新口令与当前凭据相同"));
    }
    if let Some(password) = new_key {
        let path = remote
            .managed_file
            .as_ref()
            .ok_or_else(|| Error::bad("此服务未启用密钥管理"))?
            .clone();
        let parent = path
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .unwrap_or(Path::new("."))
            .to_owned();
        let mut active = remote.credential.write().await;
        let previous = active.clone();
        *active = tokio::task::spawn_blocking(move || replace_key(&path, &password, &previous))
            .await
            .map_err(|_| Error::conflict("写入口令中断，请重新登录确认"))??;
        // The rename has committed even if the final directory sync reports an error.
        crate::storage::sync_directory(&parent)
            .map_err(|_| Error::conflict("新口令已写入，目录同步失败，请用新口令重新登录"))?;
    }
    let value = token();
    let credential = remote.credential.read().await.fingerprint();
    let mut tx = access.lib.db.begin().await?;
    sqlx::query("DELETE FROM access_sessions WHERE expires_at<=unixepoch() OR credential_hash<>?")
        .bind(&credential)
        .execute(&mut *tx)
        .await?;
    if let Some(old) = cookie(&headers) {
        sqlx::query("DELETE FROM access_sessions WHERE token_hash=?")
            .bind(hash(&old))
            .execute(&mut *tx)
            .await?;
    }
    sqlx::query("DELETE FROM access_sessions WHERE token_hash IN (SELECT token_hash FROM access_sessions ORDER BY created_at DESC, rowid DESC LIMIT -1 OFFSET 31)").execute(&mut *tx).await?;
    sqlx::query("INSERT INTO access_sessions(token_hash,credential_hash,created_at,expires_at) VALUES (?,?,unixepoch(),unixepoch()+?)")
        .bind(hash(&value)).bind(credential).bind(LIFETIME).execute(&mut *tx).await?;
    tx.commit().await?;
    let mut response = Json(json!({"required":true,"authenticated":true,"can_change_key":access.config.can_change_key()})).into_response();
    response.headers_mut().insert(
        header::SET_COOKIE,
        HeaderValue::from_str(&format!(
            "{COOKIE}={value}; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age={LIFETIME}"
        ))
        .unwrap(),
    );
    Ok(response)
}
async fn logout(State(access): State<Access>, headers: HeaderMap) -> Result<Response> {
    if let Some(value) = cookie(&headers) {
        sqlx::query("DELETE FROM access_sessions WHERE token_hash=?")
            .bind(hash(&value))
            .execute(&access.lib.db)
            .await?;
    }
    let mut response = Json(json!({"required":access.config.requires_auth(),"authenticated":!access.config.requires_auth(),"can_change_key":access.config.can_change_key()})).into_response();
    response.headers_mut().insert(
        header::SET_COOKIE,
        HeaderValue::from_static(
            "__Host-pimg-session=; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=0",
        ),
    );
    response
        .headers_mut()
        .insert("clear-site-data", HeaderValue::from_static("\"cache\""));
    Ok(response)
}

pub(crate) async fn guard(State(access): State<Access>, request: Request, next: Next) -> Response {
    let api = request.uri().path().starts_with("/api/");
    let public = matches!(request.uri().path(), "/api/health" | "/api/auth/session");
    let result = if !trusted(&access.config, &request) {
        Error(StatusCode::FORBIDDEN, "请求来源或访问地址不受信任".into()).into_response()
    } else if api && !public {
        match access.authenticated(request.headers()).await {
            Ok(true) => next.run(request).await,
            Ok(false) => Error(
                StatusCode::UNAUTHORIZED,
                "请先登录素材库，原有修改已保留".into(),
            )
            .into_response(),
            Err(error) => error.into_response(),
        }
    } else {
        next.run(request).await
    };
    secure_headers(result, api, public, access.config.requires_auth())
}
fn trusted(config: &Config, request: &Request) -> bool {
    let headers = request.headers();
    let Some(host) = headers
        .get(header::HOST)
        .and_then(|h| h.to_str().ok())
        .and_then(|h| h.parse::<axum::http::uri::Authority>().ok())
    else {
        return false;
    };
    if host.as_str().contains('@') {
        return false;
    }
    let host_ok = if let Some(remote) = &config.0 {
        remote
            .authorities
            .contains(&normalize_authority(host.as_str()))
    } else {
        matches!(host.host(), "localhost" | "127.0.0.1" | "[::1]")
    };
    let origin_ok = headers
        .get(header::ORIGIN)
        .map(|value| {
            let Some(uri) = value.to_str().ok().and_then(|s| s.parse::<Uri>().ok()) else {
                return false;
            };
            if uri.query().is_some() || !matches!(uri.path(), "" | "/") {
                return false;
            }
            if config.requires_auth() {
                uri.scheme_str() == Some("https")
                    && uri.authority().is_some_and(|a| {
                        normalize_authority(a.as_str()) == normalize_authority(host.as_str())
                    })
            } else {
                uri.scheme_str() == Some("http")
                    && matches!(uri.host(), Some("localhost" | "127.0.0.1" | "[::1]"))
            }
        })
        .unwrap_or(true);
    let fetch_ok = headers
        .get("sec-fetch-site")
        .is_none_or(|v| v != "cross-site");
    let mutation = !matches!(
        *request.method(),
        Method::GET | Method::HEAD | Method::OPTIONS
    );
    host_ok
        && origin_ok
        && fetch_ok
        && (!mutation || headers.get("x-pimg-request").is_some_and(|v| v == "1"))
}
fn secure_headers(mut response: Response, api: bool, public: bool, remote: bool) -> Response {
    let success = response.status().is_success();
    let h = response.headers_mut();
    h.insert(
        "x-content-type-options",
        HeaderValue::from_static("nosniff"),
    );
    h.insert("referrer-policy", HeaderValue::from_static("no-referrer"));
    h.insert(
        "cross-origin-resource-policy",
        HeaderValue::from_static("same-origin"),
    );
    h.insert("content-security-policy", HeaderValue::from_static("default-src 'self'; img-src 'self' blob:; media-src 'self' blob:; style-src 'self' 'unsafe-inline'; script-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'"));
    if api && (public || !success) {
        h.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    } else if api && remote {
        h.insert(
            header::CACHE_CONTROL,
            HeaderValue::from_static("private, no-cache"),
        );
    }
    response
}
