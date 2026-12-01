use crate::{error::Result, storage::Library};
use tokio::fs;

pub const DEFAULT_BUDGET: u64 = 2 * 1024 * 1024 * 1024;
// Bump when changing dimensions, encoding parameters, or the pinned media toolchain.
const RECIPE: &str = "thumb480-v2";
const TABLES: [&str; 3] = ["thumbnail_cache", "preview_cache", "playback_cache"];

pub fn path(id: &str, hash: &str) -> String {
    format!(".pimg/cache/{id}-{hash}-{RECIPE}.jpg")
}

pub fn preview_path(id: &str, hash: &str) -> String {
    format!(".pimg/cache/{id}-{hash}-preview2048-v1.jpg")
}

pub fn playback_path(id: &str, hash: &str) -> String {
    format!(".pimg/cache/{id}-{hash}-playback720-v1.mp4")
}

fn derived_path(kind: usize, id: &str, hash: &str) -> String {
    match kind {
        0 => path(id, hash),
        1 => preview_path(id, hash),
        _ => playback_path(id, hash),
    }
}

pub async fn bytes(lib: &Library) -> Result<i64> {
    Ok(sqlx::query_scalar("SELECT COALESCE(SUM(bytes),0) FROM (SELECT bytes FROM thumbnail_cache UNION ALL SELECT bytes FROM preview_cache UNION ALL SELECT bytes FROM playback_cache)")
        .fetch_one(&lib.db).await?)
}

// Caller holds the cache mutex, after publishing replacement content.
pub async fn invalidate(lib: &Library, id: &str, hash: &str) -> Result<()> {
    for (table, relative) in [
        (TABLES[0], path(id, hash)),
        (TABLES[1], preview_path(id, hash)),
        (TABLES[2], playback_path(id, hash)),
    ] {
        match fs::remove_file(lib.path(&relative)?).await {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.into()),
        }
        sqlx::query(&format!("DELETE FROM {table} WHERE asset_id=? AND path=?"))
            .bind(id)
            .bind(relative)
            .execute(&lib.db)
            .await?;
    }
    Ok(())
}

// Startup only: repair publication/index interruptions, and discard legacy derived files.
pub async fn reconcile(lib: &Library) -> Result<()> {
    let mut keep = std::collections::HashSet::new();
    for (kind, table) in TABLES.iter().enumerate() {
        let entries: Vec<(String, String, i64)> =
            sqlx::query_as(&format!("SELECT asset_id,path,bytes FROM {table}"))
                .fetch_all(&lib.db)
                .await?;
        for (id, relative, bytes) in entries {
            let hash: Option<String> = sqlx::query_scalar("SELECT sha256 FROM assets WHERE id=?")
                .bind(&id)
                .fetch_optional(&lib.db)
                .await?;
            let valid = hash.is_some_and(|hash| derived_path(kind, &id, &hash) == relative)
                && fs::metadata(lib.path(&relative)?)
                    .await
                    .is_ok_and(|m| m.is_file() && m.len() == bytes as u64);
            if valid {
                keep.insert(relative);
            } else {
                sqlx::query(&format!("DELETE FROM {table} WHERE asset_id=?"))
                    .bind(id)
                    .execute(&lib.db)
                    .await?;
            }
        }
    }
    let mut directory = fs::read_dir(lib.path(".pimg/cache")?).await?;
    while let Some(entry) = directory.next_entry().await? {
        let name = entry.file_name().to_string_lossy().into_owned();
        let relative = format!(".pimg/cache/{name}");
        // Only our UUID-named derived artifacts belong to the cache manager.
        if entry.file_type().await?.is_file()
            && (name.ends_with(".jpg") || name.ends_with("-playback720-v1.mp4"))
            && name
                .get(..36)
                .is_some_and(|id| uuid::Uuid::parse_str(id).is_ok())
            && !keep.contains(&relative)
        {
            fs::remove_file(lib.path(&relative)?).await?;
        }
    }
    sqlx::query("UPDATE assets SET thumbnail='evicted' WHERE thumbnail='ready' AND NOT EXISTS(SELECT 1 FROM thumbnail_cache c WHERE c.asset_id=assets.id)")
        .execute(&lib.db).await?;
    trim(lib, lib.cache_budget).await
}

// Caller holds the cache mutex, or runs before requests/workers start.
pub async fn trim(lib: &Library, budget: u64) -> Result<()> {
    let mut bytes = bytes(lib).await?;
    while bytes as u64 > budget {
        let (id, relative, size, kind): (String, String, i64, i64) = sqlx::query_as(
            "SELECT asset_id,path,bytes,kind FROM (SELECT asset_id,path,bytes,accessed_at,0 AS kind FROM thumbnail_cache UNION ALL SELECT asset_id,path,bytes,accessed_at,1 AS kind FROM preview_cache UNION ALL SELECT asset_id,path,bytes,accessed_at,2 AS kind FROM playback_cache) ORDER BY accessed_at,asset_id,kind LIMIT 1",
        )
        .fetch_one(&lib.db)
        .await?;
        match fs::remove_file(lib.path(&relative)?).await {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.into()),
        }
        let mut tx = lib.db.begin().await?;
        let table = TABLES[kind as usize];
        sqlx::query(&format!("DELETE FROM {table} WHERE asset_id=?"))
            .bind(&id)
            .execute(&mut *tx)
            .await?;
        if kind == 0 {
            sqlx::query("UPDATE assets SET thumbnail='evicted' WHERE id=? AND thumbnail='ready'")
                .bind(&id)
                .execute(&mut *tx)
                .await?;
        }
        tx.commit().await?;
        bytes -= size;
    }
    Ok(())
}
