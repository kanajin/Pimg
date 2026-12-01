use crate::{
    error::Result,
    media, process,
    storage::{Asset, Library},
};
use std::time::Duration;
use tokio::{fs, process::Command, time::sleep};

pub async fn run(lib: Library) {
    loop {
        if let Err(error) = next(&lib).await {
            eprintln!("thumbnail worker: {}", error.1);
        }
        sleep(Duration::from_millis(500)).await;
    }
}

pub async fn next(lib: &Library) -> Result<()> {
    let _permit = lib.media.acquire().await.unwrap();
    let guard = lib.writer.lock().await;
    let Some(asset) = sqlx::query_as::<_, Asset>(
        "SELECT * FROM assets WHERE ready=1 AND deleted_at IS NULL AND (probe_status='pending' OR thumbnail='pending') ORDER BY created_at LIMIT 1",
    ).fetch_optional(&lib.db).await? else { return Ok(()); };
    sqlx::query("UPDATE assets SET thumbnail='processing' WHERE id=?")
        .bind(&asset.id)
        .execute(&lib.db)
        .await?;
    let pinned = lib.path(&format!(".pimg/cache/{}.source", asset.id))?;
    let temporary = lib.path(&format!(".pimg/cache/{}.tmp.jpg", asset.id))?;
    let relative = crate::cache::path(&asset.id, &asset.sha256);
    let destination = lib.path(&relative)?;
    let result: Result<&str> = async {
        fs::hard_link(lib.path(&asset.path)?, &pinned).await?;
        drop(guard);
        // Recheck even previously probed files: external changes must not bypass decode limits.
        let metadata = media::probe(&pinned, &asset.name).await?;
        media::store(lib, &asset.id, &metadata).await?;
        if asset.kind == "audio" {
            return Ok("unavailable");
        }
        if fs2::available_space(&*lib.root)? < 128 * 1024 * 1024 {
            return Err(crate::error::Error::bad("剩余空间不足，已停止生成预览"));
        }
        let mut command = if asset.kind == "image" {
            let mut c = Command::new("vips");
            c.args([
                "--vips-concurrency=1",
                "--vips-cache-max-memory=33554432",
                "--vips-cache-max=0",
                "thumbnail",
            ])
            .arg(&pinned)
            .arg(&temporary)
            .args(["480", "--size", "down"]);
            c
        } else {
            let mut c = Command::new("ffmpeg");
            c.arg("-nostdin");
            media::ffmpeg_input(&mut c, &metadata.format);
            c.arg("-i")
                .arg(&pinned)
                .args([
                    "-map",
                    "0:V:0",
                    "-frames:v",
                    "1",
                    "-vf",
                    "scale=480:480:force_original_aspect_ratio=decrease:reset_sar=1",
                    "-threads",
                    "1",
                    "-filter_threads",
                    "1",
                    "-fs",
                    "8388608",
                    "-y",
                ])
                .arg(&temporary);
            c
        };
        // Put codec scratch files in the managed cache, never next to user originals.
        command.env("TMPDIR", lib.path(".pimg/cache")?);
        process::run(&mut command, Duration::from_secs(30)).await?;
        if fs::metadata(&temporary).await?.len() > 8 * 1024 * 1024 {
            return Err(crate::error::Error::bad("缩略图超过 8 MiB 限制"));
        }
        let _cache = lib.cache.lock().await;
        let size = fs::metadata(&temporary).await?.len();
        crate::cache::trim(lib, lib.cache_budget.saturating_sub(size)).await?;
        fs::rename(&temporary, &destination).await?;
        sqlx::query("INSERT OR REPLACE INTO thumbnail_cache(asset_id,path,bytes) VALUES (?,?,?)")
            .bind(&asset.id)
            .bind(&relative)
            .bind(size as i64)
            .execute(&lib.db)
            .await?;
        Ok("ready")
    }
    .await;
    let _ = fs::remove_file(&pinned).await;
    let _ = fs::remove_file(&temporary).await;
    match result {
        Ok(status) => {
            sqlx::query("UPDATE assets SET thumbnail=? WHERE id=?")
                .bind(status)
                .bind(&asset.id)
                .execute(&lib.db)
                .await?;
        }
        Err(error) => {
            // Failed legacy items stay visible and keep their originals, without an endless retry loop.
            sqlx::query("UPDATE assets SET thumbnail='unavailable',probe_status=CASE WHEN probe_status='pending' THEN 'failed' ELSE probe_status END,media_error=? WHERE id=?")
                .bind(&error.1).bind(&asset.id).execute(&lib.db).await?;
        }
    }
    Ok(())
}
