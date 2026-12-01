//! Explicit, bounded compatibility copies. Originals and asset identity never change.
use crate::{
    cache,
    error::{Error, Result},
    media, process,
    storage::{file_hash, Asset, Library},
};
use axum::{
    body::Body,
    extract::{Path, Query, Request, State},
    http::{header, HeaderValue, StatusCode},
    response::Response,
    Json,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::time::Duration;
use tokio::{fs, process::Command};
use tower::ServiceExt;
use tower_http::services::ServeFile;

#[derive(Deserialize)]
pub(crate) struct PlaybackQuery {
    content: String,
    job: Option<String>,
}

async fn asset(lib: &Library, id: &str, query: &PlaybackQuery) -> Result<Asset> {
    let asset = lib.asset(id).await?;
    if asset.kind != "audio" && asset.kind != "video" {
        return Err(Error::bad("兼容播放仅支持音视频"));
    }
    if asset.sha256 != query.content {
        return Err(Error::conflict("素材内容已更新，请重新打开预览"));
    }
    Ok(asset)
}

// Caller holds the cache mutex until opening the file or completing its decision.
async fn cached(lib: &Library, id: &str, hash: &str) -> Result<bool> {
    let relative = cache::playback_path(id, hash);
    let size: Option<i64> =
        sqlx::query_scalar("SELECT bytes FROM playback_cache WHERE asset_id=? AND path=?")
            .bind(id)
            .bind(&relative)
            .fetch_optional(&lib.db)
            .await?;
    let metadata = fs::metadata(lib.path(&relative)?).await;
    Ok(size.is_some_and(|size| metadata.is_ok_and(|m| m.is_file() && m.len() == size as u64)))
}

async fn state(lib: &Library, id: &str, hash: &str) -> Result<Value> {
    let _cache = lib.cache.lock().await;
    if cached(lib, id, hash).await? {
        return Ok(
            json!({"state":"ready", "url":format!("/api/assets/{id}/playback/file?content={hash}")}),
        );
    }
    let job: Option<(String, String, Option<String>)> =
        sqlx::query_as("SELECT id,state,error FROM playback_jobs WHERE asset_id=? AND content=?")
            .bind(id)
            .bind(hash)
            .fetch_optional(&lib.db)
            .await?;
    Ok(match job {
        Some((id, state, error)) if state != "ready" => {
            json!({"state":state,"job":id,"error":error})
        }
        _ => json!({"state":"missing"}),
    })
}

pub(crate) async fn status(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Query(query): Query<PlaybackQuery>,
) -> Result<Json<Value>> {
    let asset = asset(&lib, &id, &query).await?;
    Ok(Json(state(&lib, &id, &asset.sha256).await?))
}

pub(crate) async fn create(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Query(query): Query<PlaybackQuery>,
) -> Result<(StatusCode, Json<Value>)> {
    let guard = lib.writer.lock().await;
    let asset = asset(&lib, &id, &query).await?;
    let existing = state(&lib, &id, &asset.sha256).await?;
    if existing["state"] == "ready" || existing["state"] == "running" {
        return Ok((StatusCode::OK, Json(existing)));
    }
    let permit = lib.media.clone().try_acquire_owned().map_err(|_| {
        Error(
            StatusCode::TOO_MANY_REQUESTS,
            "媒体处理忙，请稍后生成兼容播放".into(),
        )
    })?;
    let id_job = uuid::Uuid::new_v4().to_string();
    sqlx::query(
        "INSERT OR REPLACE INTO playback_jobs(asset_id,id,content,state) VALUES (?,?,?,'running')",
    )
    .bind(&id)
    .bind(&id_job)
    .bind(&asset.sha256)
    .execute(&lib.db)
    .await?;
    let job = id_job.clone();
    drop(guard);
    tokio::spawn(async move {
        let _permit = permit;
        if let Err(error) = generate(&lib, &asset, &job).await {
            if let Err(db_error) = sqlx::query(
                "UPDATE playback_jobs SET state='failed',error=? WHERE id=? AND state='running'",
            )
            .bind(&error.1)
            .bind(&job)
            .execute(&lib.db)
            .await
            {
                eprintln!("playback status update: {db_error}");
            }
        }
    });
    Ok((
        StatusCode::ACCEPTED,
        Json(json!({"state":"running","job":id_job})),
    ))
}

pub(crate) async fn cancel(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Query(query): Query<PlaybackQuery>,
) -> Result<Json<Value>> {
    let _writer = lib.writer.lock().await;
    asset(&lib, &id, &query).await?;
    let job = query
        .job
        .ok_or_else(|| Error::bad("取消兼容播放需要指定任务"))?;
    sqlx::query("UPDATE playback_jobs SET state='canceled',error='生成已取消，原件保留' WHERE asset_id=? AND content=? AND id=? AND state='running'")
        .bind(&id).bind(&query.content).bind(job).execute(&lib.db).await?;
    Ok(Json(state(&lib, &id, &query.content).await?))
}

async fn running(lib: &Library, job: &str) -> Result<bool> {
    Ok(sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM playback_jobs j JOIN assets a ON a.id=j.asset_id WHERE j.id=? AND j.state='running' AND a.ready=1 AND a.deleted_at IS NULL AND a.sha256=j.content)")
        .bind(job).fetch_one(&lib.db).await?)
}

async fn generate(lib: &Library, source: &Asset, job: &str) -> Result<()> {
    let pinned = lib.path(&format!(".pimg/cache/{job}.source"))?;
    let output = lib.path(&format!(".pimg/cache/{job}.tmp.mp4"))?;
    let limit = lib.cache_budget.min(512 * 1024 * 1024);
    let result = async {
        {
            let _writer = lib.writer.lock().await;
            if !running(lib, job).await? { return Err(Error::conflict("兼容播放任务已取消或素材已更新")); }
            if fs2::available_space(&*lib.root)? < limit + 128 * 1024 * 1024 {
                return Err(Error::bad("剩余空间不足，已停止生成兼容播放"));
            }
            let current = lib.asset(&source.id).await?;
            fs::hard_link(lib.path(&current.path)?, &pinned).await?;
        }
        let metadata = media::probe(&pinned, &source.name).await?;
        if file_hash(&pinned).await? != source.sha256 { return Err(Error::conflict("原件已被外部修改，无法生成此版本的兼容播放")); }
        let duration = metadata.duration.filter(|d| *d > 0.0 && *d <= 7200.0)
            .ok_or_else(|| Error::bad("兼容播放需要有效时长，单项最长 2 小时"))?;
        if metadata.hdr { return Err(Error::bad("兼容播放暂不转换 HDR，请下载原件播放")); }
        let mut command = Command::new("ffmpeg");
        command.args(["-nostdin", "-xerror"]);
        media::ffmpeg_input(&mut command, &metadata.format);
        command.arg("-i").arg(&pinned);
        if source.kind == "video" {
            command.args(["-map", "0:V:0", "-map", "0:a:0?", "-vf",
                "scale=w='min(1280,iw)':h='min(720,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2:reset_sar=1,fps=30",
                "-c:v", "libx264", "-preset", "veryfast", "-crf", "26", "-pix_fmt", "yuv420p"]);
        } else { command.args(["-map", "0:a:0", "-vn"]); }
        command.args(["-c:a", "aac", "-b:a", "128k", "-ac", "2", "-ar", "48000",
            "-map_metadata", "-1", "-map_chapters", "-1", "-sn", "-dn", "-threads", "1", "-filter_threads", "1",
            "-movflags", "+faststart", "-fs"]).arg(limit.to_string()).args(["-y"]).arg(&output)
            .env("TMPDIR", lib.path(".pimg/cache")?);
        process::run_transcode_bounded(&mut command, limit + 1024 * 1024, async {
            loop {
                if !running(lib, job).await.unwrap_or(false) { break; }
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        }).await?;
        let bytes = fs::metadata(&output).await?.len();
        let result = media::probe(&output, if source.kind == "video" {"preview.mp4"} else {"preview.m4a"}).await?;
        if bytes > limit || !result.duration.is_some_and(|d| (d-duration).abs() <= 0.5) {
            return Err(Error::bad("兼容播放超过缓存上限或输出时长不完整，请下载原件播放"));
        }
        if file_hash(&pinned).await? != source.sha256 { return Err(Error::conflict("处理期间原件被外部修改，已丢弃兼容结果")); }
        let _writer = lib.writer.lock().await;
        if !running(lib, job).await? { return Err(Error::conflict("兼容播放任务已取消或素材已更新")); }
        let _cache = lib.cache.lock().await;
        cache::trim(lib, lib.cache_budget - bytes).await?;
        let relative = cache::playback_path(&source.id, &source.sha256);
        fs::rename(&output, lib.path(&relative)?).await?;
        let mut tx = lib.db.begin().await?;
        sqlx::query("INSERT OR REPLACE INTO playback_cache(asset_id,path,bytes) VALUES (?,?,?)")
            .bind(&source.id).bind(relative).bind(bytes as i64).execute(&mut *tx).await?;
        sqlx::query("UPDATE playback_jobs SET state='ready',error=NULL WHERE id=?").bind(job).execute(&mut *tx).await?;
        tx.commit().await?;
        Ok(())
    }.await;
    let _ = fs::remove_file(pinned).await;
    let _ = fs::remove_file(output).await;
    result
}

pub(crate) async fn file(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Query(query): Query<PlaybackQuery>,
    request: Request,
) -> Result<Response> {
    let _writer = lib.writer.lock().await;
    let asset = asset(&lib, &id, &query).await?;
    let _cache = lib.cache.lock().await;
    if !cached(&lib, &id, &query.content).await? {
        return Err(Error::missing());
    }
    sqlx::query("UPDATE playback_cache SET accessed_at=unixepoch() WHERE asset_id=? AND accessed_at < unixepoch()-60").bind(&id).execute(&lib.db).await?;
    let mut response = ServeFile::new(lib.path(&cache::playback_path(&id, &query.content))?)
        .oneshot(request)
        .await
        .unwrap()
        .map(Body::new);
    response.headers_mut().insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static(if asset.kind == "audio" {
            "audio/mp4"
        } else {
            "video/mp4"
        }),
    );
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("private, max-age=3600"),
    );
    Ok(response)
}
