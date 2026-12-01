pub mod access;
pub mod backup;
pub mod cache;
pub mod edits;
pub mod error;
mod group_deletion;
mod group_names;
mod groups;
pub mod media;
mod playback;
mod previews;
mod process;
pub mod purge;
pub mod storage;
mod tags;
pub mod thumbnails;
mod trash;
mod uploads;

use axum::{
    body::Body,
    extract::{DefaultBodyLimit, Multipart, Path, Query, Request, State},
    http::{header, HeaderValue, StatusCode},
    middleware,
    response::Response,
    routing::{get, post},
    Json, Router,
};
use error::{Error, Result};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use sqlx::{FromRow, QueryBuilder, Sqlite};
use std::{path::PathBuf, time::Duration};
use storage::{media_type, name_key, validate_name, Asset, Library};
use tokio::{fs, io::AsyncWriteExt};
use tower::ServiceExt;
use tower_http::services::{ServeDir, ServeFile};
use uuid::Uuid;

pub fn web_directory() -> PathBuf {
    std::env::var_os("PIMG_WEB_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("apps/web/dist"))
}

const MAX_UPLOAD: usize = 2 * 1024 * 1024 * 1024;

struct UploadFile(Option<PathBuf>);
impl Drop for UploadFile {
    fn drop(&mut self) {
        if let Some(path) = &self.0 {
            let _ = std::fs::remove_file(path);
        }
    }
}

pub fn router(library: Library) -> Router {
    router_with_access(library, access::Config::default())
}

pub fn router_with_access(library: Library, config: access::Config) -> Router {
    let access = access::Access::new(library.clone(), config.clone());
    Router::new()
        .route(
            "/api/health",
            get(move || async move { Json(json!({"status":"ok", "mode":if config.requires_auth() { "authenticated" } else { "local-prototype" }})) }),
        )
        .route("/api/uploads", get(uploads::list).post(uploads::create))
        .route(
            "/api/uploads/{id}",
            get(uploads::status)
                .put(uploads::chunk)
                .delete(uploads::cancel),
        )
        .route("/api/uploads/{id}/complete", post(uploads::finish))
        .route("/api/library", get(summary))
        .route("/api/edits", get(edits::list).post(edits::create))
        .route("/api/edits/{id}", get(edits::status).delete(edits::cancel))
        .route("/api/assets/{id}/versions", get(edits::versions))
        .route("/api/trash", post(trash::delete))
        .route("/api/trash/restore", post(trash::restore))
        .route("/api/trash/purges", get(purge::list).post(purge::preview))
        .route("/api/trash/purges/{id}", get(purge::status).post(purge::confirm).delete(purge::discard))
        .route("/api/assets/tags", post(tags::apply))
        .route("/api/groups", post(create_group))
        .route("/api/groups/{id}", axum::routing::patch(group_names::rename).delete(group_deletion::delete))
        .route("/api/groups/{id}/assets", post(add_assets_to_group))
        .route("/api/assets", get(list_assets))
        .route("/api/assets/{id}", get(get_asset).patch(update_asset))
        .route("/api/assets/{id}/original", get(original))
        .route("/api/assets/{id}/thumbnail", get(thumbnail))
        .route("/api/assets/{id}/preview", get(previews::get))
        .route("/api/assets/{id}/playback", get(playback::status).post(playback::create).delete(playback::cancel))
        .route("/api/assets/{id}/playback/file", get(playback::file))
        .route(
            "/api/import",
            post(import).layer(DefaultBodyLimit::max(MAX_UPLOAD + 65536)),
        )
        .fallback_service(ServeDir::new(web_directory()))
        .with_state(library)
        .merge(access::routes(access.clone()))
        .layer(middleware::from_fn_with_state(access, access::guard))
}

#[derive(Serialize, FromRow)]
struct Group {
    id: String,
    name: String,
    count: i64,
}

async fn summary(State(lib): State<Library>) -> Result<Json<Value>> {
    let groups = sqlx::query_as::<_, Group>("SELECT g.id, g.name, COUNT(a.id) AS count FROM groups g LEFT JOIN asset_locations l ON l.group_id=g.id LEFT JOIN assets a ON a.id=l.asset_id AND a.ready=1 AND a.deleted_at IS NULL GROUP BY g.id ORDER BY g.name")
        .fetch_all(&lib.db).await?;
    let (total, ungrouped, untagged, unorganized, bytes): (i64,i64,i64,i64,i64) = sqlx::query_as("SELECT COUNT(*), COALESCE(SUM(NOT EXISTS(SELECT 1 FROM asset_locations l WHERE l.asset_id=assets.id AND l.group_id IS NOT NULL)),0), COALESCE(SUM(json_array_length(tags)=0),0), COALESCE(SUM(NOT EXISTS(SELECT 1 FROM asset_locations l WHERE l.asset_id=assets.id AND l.group_id IS NOT NULL) OR json_array_length(tags)=0),0), COALESCE(SUM(size),0) FROM assets WHERE ready=1 AND deleted_at IS NULL")
        .fetch_one(&lib.db).await?;
    let (copies, stored_bytes): (i64,i64) = sqlx::query_as("SELECT COUNT(*), COALESCE(SUM(a.size),0) FROM asset_locations l JOIN assets a ON a.id=l.asset_id WHERE a.ready=1 AND a.deleted_at IS NULL")
        .fetch_one(&lib.db).await?;
    let (trash_count, trash_bytes): (i64,i64) = sqlx::query_as("SELECT COUNT(*),COALESCE(SUM(size*(SELECT COUNT(*) FROM asset_locations l WHERE l.asset_id=assets.id)),0) FROM assets WHERE ready=1 AND deleted_at IS NOT NULL").fetch_one(&lib.db).await?;
    let version_bytes: i64 = sqlx::query_scalar("SELECT COALESCE(SUM(json_extract(content,'$.size')*json_array_length(locations)),0) FROM asset_versions").fetch_one(&lib.db).await?;
    let cache_bytes = cache::bytes(&lib).await?;
    let tags: Vec<String> = sqlx::query_scalar("SELECT DISTINCT j.value FROM assets a, json_each(a.tags) j WHERE a.ready = 1 AND a.deleted_at IS NULL ORDER BY j.value LIMIT 100")
        .fetch_all(&lib.db).await?;
    Ok(Json(
        json!({"groups":groups,"total":total,"ungrouped":ungrouped,"untagged":untagged,"unorganized":unorganized,"bytes":bytes,"stored_bytes":stored_bytes,"copies":copies,"tags":tags,"cache_bytes":cache_bytes,"cache_budget":lib.cache_budget,"trash_count":trash_count,"trash_bytes":trash_bytes,"version_bytes":version_bytes}),
    ))
}

#[derive(Deserialize)]
struct NewGroup {
    name: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AddAssets {
    asset_ids: Vec<String>,
}

async fn add_assets_to_group(
    State(lib): State<Library>,
    Path(group): Path<String>,
    Json(input): Json<AddAssets>,
) -> Result<Json<Value>> {
    if input.asset_ids.is_empty() || input.asset_ids.len() > 120 {
        return Err(Error::bad("每次请选择 1–120 个素材"));
    }
    let slot = lib.batch.clone().try_acquire_owned().map_err(|_| {
        Error(
            StatusCode::TOO_MANY_REQUESTS,
            "已有批量归类正在进行，请稍后重试".into(),
        )
    })?;
    // A disconnected browser must not interrupt a file publication halfway through.
    tokio::spawn(async move {
        let _slot = slot;
        let _guard = lib.writer.lock().await;
        lib.group_directory(Some(&group)).await?;
        let mut seen = std::collections::HashSet::new();
        let mut items = Vec::new();
        for id in input.asset_ids {
            if !seen.insert(id.clone()) {
                continue;
            }
            let result: Result<Value> = async {
                lib.recover().await?;
                let asset = lib.asset(&id).await?;
                if asset.group_ids.contains(&group) {
                    return Ok(json!({"id":id,"status":"unchanged","asset":asset}));
                }
                let mut groups = asset.group_ids.clone();
                groups.push(group.clone());
                // Add against the current server state; never overwrite membership/tags from a stale client list.
                lib.set_groups(&asset, groups, asset.tags_json.clone())
                    .await?;
                Ok(json!({"id":id,"status":"added","asset":lib.asset(&id).await?}))
            }
            .await;
            items.push(match result {
                Ok(item) => item,
                Err(error) => json!({"id":id,"status":"failed","error":error.1}),
            });
        }
        Ok(Json(json!({"items":items})))
    })
    .await
    .map_err(|_| Error::conflict("批量归类中断，请刷新后重试；已添加的分组不会重复复制"))?
}

async fn create_group(
    State(lib): State<Library>,
    Json(input): Json<NewGroup>,
) -> Result<(StatusCode, Json<Value>)> {
    let name = validate_name(&input.name)?;
    if name == "未分组" {
        return Err(Error::conflict("“未分组”是保留目录，请使用其他名称"));
    }
    let _guard = lib.writer.lock().await;
    lib.recover().await?;
    let exists: bool = sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM groups WHERE name_key = ?)")
        .bind(name_key(&name))
        .fetch_one(&lib.db)
        .await?;
    if exists {
        return Err(Error::conflict("此分组已存在"));
    }
    let mut entries = fs::read_dir(&*lib.root).await?;
    while let Some(entry) = entries.next_entry().await? {
        if name_key(&entry.file_name().to_string_lossy()) == name_key(&name) {
            return Err(Error::conflict("此名称对应的目录已经存在，请使用其他名称"));
        }
    }
    let id = Uuid::new_v4().to_string();
    fs::create_dir(lib.path(&name)?).await?;
    sqlx::query("INSERT INTO groups (id,name,name_key,directory) VALUES (?,?,?,?)")
        .bind(&id)
        .bind(&name)
        .bind(name_key(&name))
        .bind(&name)
        .execute(&lib.db)
        .await?;
    Ok((
        StatusCode::CREATED,
        Json(json!({"id":id,"name":name,"count":0})),
    ))
}

#[derive(Deserialize, Default)]
struct Filter {
    q: Option<String>,
    group: Option<String>,
    view: Option<String>,
    kind: Option<String>,
    tag: Option<String>,
    offset: Option<i64>,
    limit: Option<i64>,
}

fn filtered<'a>(prefix: &'a str, filter: &'a Filter) -> QueryBuilder<'a, Sqlite> {
    let mut query = QueryBuilder::new(prefix);
    query.push(" FROM assets WHERE ready=1");
    query.push(if filter.view.as_deref() == Some("trash") {
        " AND deleted_at IS NOT NULL"
    } else {
        " AND deleted_at IS NULL"
    });
    if let Some(group) = &filter.group {
        query.push(" AND EXISTS(SELECT 1 FROM asset_locations l WHERE l.asset_id=assets.id AND l.group_id=").push_bind(group).push(")");
    }
    if let Some(kind) = &filter.kind {
        query.push(" AND kind=").push_bind(kind);
    }
    if let Some(tag) = &filter.tag {
        query
            .push(" AND EXISTS(SELECT 1 FROM json_each(assets.tags) WHERE value=")
            .push_bind(tag)
            .push(")");
    }
    match filter.view.as_deref() {
        Some("ungrouped") => {
            query.push(" AND NOT EXISTS(SELECT 1 FROM asset_locations l WHERE l.asset_id=assets.id AND l.group_id IS NOT NULL)");
        }
        Some("untagged") => {
            query.push(" AND json_array_length(tags)=0");
        }
        Some("unorganized") => {
            query.push(" AND (NOT EXISTS(SELECT 1 FROM asset_locations l WHERE l.asset_id=assets.id AND l.group_id IS NOT NULL) OR json_array_length(tags)=0)");
        }
        Some("unorganized-both") => {
            query.push(" AND NOT EXISTS(SELECT 1 FROM asset_locations l WHERE l.asset_id=assets.id AND l.group_id IS NOT NULL) AND json_array_length(tags)=0");
        }
        _ => {}
    }
    if let Some(search) = &filter.q {
        query.push(" AND (instr(lower(name),lower(").push_bind(search).push(")) > 0 OR EXISTS(SELECT 1 FROM json_each(assets.tags) WHERE instr(lower(value),lower(").push_bind(search).push(")) > 0))");
    }
    query
}

async fn list_assets(
    State(lib): State<Library>,
    Query(filter): Query<Filter>,
) -> Result<Json<Value>> {
    let limit = filter.limit.unwrap_or(72).clamp(1, 120);
    let offset = filter.offset.unwrap_or(0).max(0);
    let total: i64 = filtered("SELECT COUNT(*)", &filter)
        .build_query_scalar()
        .fetch_one(&lib.db)
        .await?;
    let assets = filtered("SELECT *", &filter)
        .push(" ORDER BY created_at DESC, id DESC LIMIT ")
        .push_bind(limit)
        .push(" OFFSET ")
        .push_bind(offset)
        .build_query_as::<Asset>()
        .fetch_all(&lib.db)
        .await?
        .into_iter()
        .map(Asset::decoded)
        .collect::<Result<Vec<_>>>()?;
    let mut assets = lib.hydrate(assets).await?;
    // Eviction is terminal for background generation; only requested pages requeue it.
    for asset in &mut assets {
        if asset.thumbnail == "evicted" && asset.deleted_at.is_none() {
            sqlx::query("UPDATE assets SET thumbnail='pending' WHERE id=? AND thumbnail='evicted'")
                .bind(&asset.id)
                .execute(&lib.db)
                .await?;
            asset.thumbnail = "pending".into();
        }
    }
    Ok(Json(
        json!({"items":assets,"total":total,"offset":offset,"limit":limit}),
    ))
}

async fn get_asset(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Asset>> {
    Ok(Json(lib.asset(&id).await?))
}

async fn import(
    State(lib): State<Library>,
    Query(params): Query<Filter>,
    mut multipart: Multipart,
) -> Result<Json<Value>> {
    let _upload_permit = lib.uploads.try_acquire().map_err(|_| {
        Error(
            StatusCode::TOO_MANY_REQUESTS,
            "已有两个导入正在处理，请稍后重试".into(),
        )
    })?;
    lib.group_directory(params.group.as_deref()).await?;
    let mut field = tokio::time::timeout(Duration::from_secs(30), multipart.next_field())
        .await
        .map_err(|_| Error::bad("上传等待超时"))?
        .map_err(|_| Error::bad("无法读取上传内容"))?
        .ok_or_else(|| Error::bad("请选择文件"))?;
    let name = validate_name(field.file_name().ok_or_else(|| Error::bad("缺少文件名"))?)?;
    let (kind, mime) = media_type(&name)?;
    let id = Uuid::new_v4().to_string();
    let staging_relative = format!(".pimg/staging/{id}.part");
    let staging = lib.path(&staging_relative)?;
    let mut file = fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(&staging)
        .await?;
    let mut cleanup = UploadFile(Some(staging.clone()));
    let mut hash = Sha256::new();
    let mut size = 0usize;
    let streamed: Result<()> = tokio::time::timeout(Duration::from_secs(1200), async {
        let mut checked_at = 0;
        while let Some(chunk) = tokio::time::timeout(Duration::from_secs(30), field.chunk())
            .await
            .map_err(|_| Error::bad("上传停滞超过 30 秒，请重新导入"))?
            .map_err(|_| Error::bad("上传中断，请重新导入该文件"))?
        {
            if size.saturating_add(chunk.len()) > MAX_UPLOAD {
                return Err(Error::bad("本地预览版单文件上限为 2 GiB"));
            }
            if size == 0 || size - checked_at >= 64 * 1024 * 1024 {
                if fs2::available_space(&*lib.root)? < 128 * 1024 * 1024 {
                    return Err(Error::bad("磁盘剩余空间不足，已停止导入"));
                }
                checked_at = size;
            }
            file.write_all(&chunk).await?;
            hash.update(&chunk);
            size += chunk.len();
        }
        if size == 0 {
            return Err(Error::bad("不能导入空文件"));
        }
        file.sync_all().await?;
        Ok(())
    })
    .await
    .unwrap_or_else(|_| Err(Error::bad("上传超过 20 分钟，请重新导入")));
    drop(file);
    drop(field);
    if let Err(error) = streamed {
        let _ = fs::remove_file(&staging).await;
        return Err(error);
    }
    if tokio::time::timeout(Duration::from_secs(30), multipart.next_field())
        .await
        .map_err(|_| Error::bad("上传等待超时"))?
        .map_err(|_| Error::bad("上传内容无效"))?
        .is_some()
    {
        let _ = fs::remove_file(&staging).await;
        return Err(Error::bad("每次请求只能导入一个文件"));
    }
    let metadata = {
        let _media_permit = lib
            .media
            .acquire()
            .await
            .map_err(|_| Error::bad("媒体处理服务已关闭"))?;
        media::probe(&staging, &name).await?
    };
    let hash = format!("{:x}", hash.finalize());
    let _guard = lib.writer.lock().await;
    lib.recover().await?;
    cleanup.0 = None; // Recovery owns the file once publication may commit.
    let result = commit_import(
        &lib,
        PreparedImport {
            id,
            name,
            staging: staging_relative,
            hash,
            size: size as i64,
            kind,
            mime,
            metadata,
        },
        params.group.as_deref(),
        None,
    )
    .await?;
    Ok(Json(result))
}

struct PreparedImport {
    id: String,
    name: String,
    staging: String,
    hash: String,
    size: i64,
    kind: &'static str,
    mime: &'static str,
    metadata: media::Metadata,
}

// Caller holds writer. Used by both legacy multipart import and resumable completion.
async fn commit_import(
    lib: &Library,
    input: PreparedImport,
    group: Option<&str>,
    upload_id: Option<&str>,
) -> Result<Value> {
    let existing: Option<String> =
        sqlx::query_scalar("SELECT id FROM assets WHERE ready=1 AND deleted_at IS NULL AND sha256=? AND size=? LIMIT 1")
            .bind(&input.hash)
            .bind(input.size)
            .fetch_optional(&lib.db)
            .await?;
    if let Some(existing) = existing {
        let asset = lib.asset(&existing).await?;
        let group_added = group.is_some_and(|g| !asset.group_ids.iter().any(|id| id == g));
        if let Some(upload_id) = upload_id {
            sqlx::query("UPDATE uploads SET state='committing',asset_id=?,duplicate=1,group_added=? WHERE id=?")
                .bind(&existing).bind(group_added).bind(upload_id).execute(&lib.db).await?;
            lib.recover().await?;
        } else {
            if group_added {
                let mut groups = asset.group_ids.clone();
                groups.push(group.unwrap().into());
                lib.set_groups(&asset, groups, asset.tags_json.clone())
                    .await?;
            }
            fs::remove_file(lib.path(&input.staging)?).await?;
        }
        return Ok(
            json!({"duplicate":true,"group_added":group_added,"asset":lib.asset(&existing).await?}),
        );
    }
    let directory = lib.group_directory(group).await?;
    let destination = lib.destination(&directory, &input.name).await?;
    let mut tx = lib.db.begin().await?;
    sqlx::query("INSERT INTO assets (id,name,path,sha256,size,kind,mime,thumbnail,media_format,width,height,duration,probe_status) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'ready')")
        .bind(&input.id).bind(&input.name).bind(&input.staging).bind(&input.hash).bind(input.size).bind(input.kind).bind(input.mime)
        .bind(if input.kind == "audio" { "unavailable" } else { "pending" })
        .bind(&input.metadata.format).bind(input.metadata.width).bind(input.metadata.height).bind(input.metadata.duration).execute(&mut *tx).await?;
    sqlx::query("INSERT INTO file_operations (asset_id,source,destination,group_id,tags) VALUES (?,?,?,?, '[]')")
        .bind(&input.id).bind(&input.staging).bind(&destination).bind(group).execute(&mut *tx).await?;
    if let Some(upload_id) = upload_id {
        sqlx::query("UPDATE uploads SET state='committing',asset_id=? WHERE id=?")
            .bind(&input.id)
            .bind(upload_id)
            .execute(&mut *tx)
            .await?;
    }
    tx.commit().await?;
    lib.recover().await?;
    Ok(json!({"duplicate":false,"asset":lib.asset(&input.id).await?}))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Edit {
    version: i64,
    group_ids: Vec<String>,
    tags: Vec<String>,
}

async fn update_asset(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Json(input): Json<Edit>,
) -> Result<Json<Asset>> {
    let tags = tags::normalize(input.tags)?;
    let tags = serde_json::to_string(&tags).unwrap();
    let _guard = lib.writer.lock().await;
    lib.recover().await?;
    let asset = lib.asset(&id).await?;
    if asset.version != input.version {
        return Err(Error::conflict("素材已被修改，请重新载入后再保存"));
    }
    lib.set_groups(&asset, input.group_ids, tags).await?;
    Ok(Json(lib.asset(&id).await?))
}

#[derive(Deserialize)]
pub(crate) struct ContentQuery {
    content: Option<String>,
}

async fn original(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Query(query): Query<ContentQuery>,
    request: Request,
) -> Result<Response> {
    // Pin the served file descriptor before a content publication cleans old locations.
    let _guard = lib.writer.lock().await;
    let asset = lib.asset(&id).await?;
    if query
        .content
        .as_ref()
        .is_some_and(|hash| *hash != asset.sha256)
    {
        return Err(Error::conflict("素材内容已更新，请重新打开预览"));
    }
    let mime: mime::Mime = asset
        .mime
        .parse()
        .map_err(|_| Error::bad("媒体类型数据损坏"))?;
    let mut response = ServeFile::new_with_mime(lib.path(&asset.path)?, &mime)
        .oneshot(request)
        .await
        .unwrap()
        .map(Body::new);
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("private, no-cache"),
    );
    Ok(response)
}

async fn thumbnail(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Query(query): Query<ContentQuery>,
    request: Request,
) -> Result<Response> {
    let _guard = lib.cache.lock().await;
    let asset = lib.asset_including_trash(&id).await?;
    if query
        .content
        .as_ref()
        .is_some_and(|hash| *hash != asset.sha256)
    {
        return Err(Error::conflict("素材内容已更新，请刷新预览"));
    }
    if asset.thumbnail != "ready" {
        return Err(Error::missing());
    }
    let relative = cache::path(&id, &asset.sha256);
    if !fs::try_exists(lib.path(&relative)?).await? {
        sqlx::query("UPDATE assets SET thumbnail='pending' WHERE id=?")
            .bind(&id)
            .execute(&lib.db)
            .await?;
        sqlx::query("DELETE FROM thumbnail_cache WHERE asset_id=?")
            .bind(&id)
            .execute(&lib.db)
            .await?;
        return Err(Error::missing());
    }
    sqlx::query("UPDATE thumbnail_cache SET accessed_at=unixepoch() WHERE asset_id=? AND accessed_at < unixepoch()-60")
        .bind(&id).execute(&lib.db).await?;
    let mut response = ServeFile::new(lib.path(&relative)?)
        .oneshot(request)
        .await
        .unwrap()
        .map(Body::new);
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("private, max-age=3600"),
    );
    Ok(response)
}
