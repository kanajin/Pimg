use crate::{
    cache,
    error::{Error, Result},
    media, process,
    storage::{file_hash, Library},
    ContentQuery,
};
use axum::{
    body::Body,
    extract::{Path, Query, Request, State},
    http::{header, HeaderValue, StatusCode},
    response::Response,
};
use std::time::Duration;
use tokio::{fs, process::Command};
use tower::ServiceExt;
use tower_http::services::ServeFile;

// Caller holds the cache mutex so eviction cannot race the existence check.
async fn cached(lib: &Library, id: &str, hash: &str) -> Result<bool> {
    let relative = cache::preview_path(id, hash);
    let indexed: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM preview_cache WHERE asset_id=? AND path=?)",
    )
    .bind(id)
    .bind(&relative)
    .fetch_one(&lib.db)
    .await?;
    Ok(indexed && fs::try_exists(lib.path(&relative)?).await?)
}

pub(crate) async fn get(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Query(query): Query<ContentQuery>,
    request: Request,
) -> Result<Response> {
    let asset = lib.asset(&id).await?;
    if asset.kind != "image" {
        return Err(Error::bad("清晰预览仅支持图片"));
    }
    if query
        .content
        .as_ref()
        .is_some_and(|hash| *hash != asset.sha256)
    {
        return Err(Error::conflict("素材内容已更新，请重新打开预览"));
    }
    let hit = {
        let _cache = lib.cache.lock().await;
        cached(&lib, &id, &asset.sha256).await?
    };
    if !hit {
        let permit = lib.media.clone().try_acquire_owned().map_err(|_| {
            Error(
                StatusCode::TOO_MANY_REQUESTS,
                "媒体处理忙，请稍后重试清晰预览".into(),
            )
        })?;
        let worker = lib.clone();
        let worker_id = id.clone();
        let hash = asset.sha256.clone();
        // Keep the bounded job alive if the viewer closes, so it can clean up
        // its pinned source and temporary output before releasing the slot.
        tokio::spawn(async move {
            let _permit = permit;
            generate(&worker, &worker_id, &hash).await
        })
        .await
        .map_err(|_| {
            Error(
                StatusCode::INTERNAL_SERVER_ERROR,
                "清晰预览任务中断，请重试".into(),
            )
        })??;
    }
    let _cache = lib.cache.lock().await;
    if lib.asset(&id).await?.sha256 != asset.sha256 {
        return Err(Error::conflict("素材内容已更新，请重新打开预览"));
    }
    if !cached(&lib, &id, &asset.sha256).await? {
        return Err(Error::missing());
    }
    sqlx::query("UPDATE preview_cache SET accessed_at=unixepoch() WHERE asset_id=? AND accessed_at < unixepoch()-60")
        .bind(&id).execute(&lib.db).await?;
    let mut response = ServeFile::new(lib.path(&cache::preview_path(&id, &asset.sha256))?)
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

async fn generate(lib: &Library, id: &str, hash: &str) -> Result<()> {
    let guard = lib.writer.lock().await;
    let asset = lib.asset(id).await?;
    if asset.sha256 != hash {
        return Err(Error::conflict("素材内容已更新，请重新打开预览"));
    }
    {
        let _cache = lib.cache.lock().await;
        if cached(lib, id, hash).await? {
            return Ok(());
        }
    }
    if fs2::available_space(&*lib.root)? < 128 * 1024 * 1024 {
        return Err(Error::bad("剩余空间不足，已停止生成预览"));
    }
    let token = uuid::Uuid::new_v4();
    let pinned = lib.path(&format!(".pimg/cache/{token}.source"))?;
    let temporary = lib.path(&format!(".pimg/cache/{token}.tmp.jpg"))?;
    let result: Result<()> = async {
        fs::hard_link(lib.path(&asset.path)?, &pinned).await?;
        drop(guard);
        media::probe(&pinned, &asset.name).await?;
        if file_hash(&pinned).await? != hash {
            return Err(Error::conflict("原件已被外部修改，无法生成此版本的预览"));
        }
        let mut command = Command::new("vips");
        command
            .args([
                "--vips-concurrency=1",
                "--vips-cache-max-memory=33554432",
                "--vips-cache-max=0",
                "thumbnail",
            ])
            .arg(&pinned)
            .arg(&temporary)
            .args(["2048", "--size", "down"])
            .env("TMPDIR", lib.path(".pimg/cache")?);
        process::run(&mut command, Duration::from_secs(30)).await?;
        let size = fs::metadata(&temporary).await?.len();
        if size > 8 * 1024 * 1024 || size > lib.cache_budget {
            return Err(Error::bad("清晰预览超过缓存或 8 MiB 上限"));
        }
        let _writer = lib.writer.lock().await;
        if lib.asset(id).await?.sha256 != hash {
            return Err(Error::conflict("素材内容已更新，请重新打开预览"));
        }
        let _cache = lib.cache.lock().await;
        cache::trim(lib, lib.cache_budget - size).await?;
        let relative = cache::preview_path(id, hash);
        fs::rename(&temporary, lib.path(&relative)?).await?;
        sqlx::query("INSERT OR REPLACE INTO preview_cache(asset_id,path,bytes) VALUES (?,?,?)")
            .bind(id)
            .bind(relative)
            .bind(size as i64)
            .execute(&lib.db)
            .await?;
        Ok(())
    }
    .await;
    let _ = fs::remove_file(pinned).await;
    let _ = fs::remove_file(temporary).await;
    result
}
