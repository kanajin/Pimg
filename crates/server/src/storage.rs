use crate::error::{Error, Result};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sqlx::{
    sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePoolOptions, SqliteSynchronous},
    FromRow, SqlitePool,
};
use std::{
    fs::File,
    path::{Component, Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use tokio::{
    fs,
    io::AsyncReadExt,
    sync::{Mutex, Semaphore},
};
use unicode_normalization::UnicodeNormalization;

#[derive(Clone)]
pub struct Library {
    pub root: Arc<PathBuf>,
    pub db: SqlitePool,
    pub writer: Arc<Mutex<()>>,
    pub media: Arc<Semaphore>,
    pub uploads: Arc<Semaphore>,
    pub batch: Arc<Semaphore>,
    pub cache: Arc<Mutex<()>>,
    pub cache_budget: u64,
    _lock: Arc<LibraryLock>,
}

struct LibraryLock(File);
impl Drop for LibraryLock {
    fn drop(&mut self) {
        // A concurrently forked codec briefly inherits descriptors before exec closes them.
        // Explicit unlock avoids letting such a child prolong a closed library's lock.
        let _ = fs2::FileExt::unlock(&self.0);
    }
}

#[derive(Serialize, FromRow, Debug)]
pub struct Asset {
    pub id: String,
    pub name: String,
    pub path: String,
    #[serde(skip)]
    pub group_id: Option<String>,
    #[sqlx(skip)]
    pub group_ids: Vec<String>,
    #[sqlx(skip)]
    pub locations: Vec<Location>,
    pub sha256: String,
    pub size: i64,
    pub kind: String,
    pub mime: String,
    #[sqlx(rename = "tags")]
    #[serde(skip)]
    pub tags_json: String,
    #[sqlx(skip)]
    pub tags: Vec<String>,
    pub version: i64,
    pub thumbnail: String,
    pub deleted_at: Option<String>,
    pub created_at: String,
    pub media_format: Option<String>,
    pub width: Option<i64>,
    pub height: Option<i64>,
    pub duration: Option<f64>,
    pub probe_status: String,
    pub media_error: Option<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize, FromRow, PartialEq, Eq)]
pub struct Location {
    pub group_id: Option<String>,
    pub path: String,
}

impl Asset {
    pub fn decoded(mut self) -> Result<Self> {
        self.tags =
            serde_json::from_str(&self.tags_json).map_err(|_| Error::bad("素材标签数据损坏"))?;
        Ok(self)
    }
}

#[derive(FromRow)]
struct Operation {
    asset_id: String,
    source: String,
    destination: String,
    group_id: Option<String>,
    tags: String,
    phase: String,
}

impl Library {
    pub async fn open(root: &Path) -> Result<Self> {
        Self::open_with_cache_budget(root, crate::cache::DEFAULT_BUDGET).await
    }

    pub async fn open_with_cache_budget(root: &Path, cache_budget: u64) -> Result<Self> {
        if !(16 * 1024 * 1024..=64 * 1024 * 1024 * 1024).contains(&cache_budget) {
            return Err(Error::bad("缩略图缓存预算须在 16 MiB 至 64 GiB 之间"));
        }
        fs::create_dir_all(root).await?;
        let root = fs::canonicalize(root).await?;
        if fs::try_exists(checked_path(&root, ".pimg/restore-incomplete")?).await? {
            return Err(Error::conflict(
                "此目录的备份恢复尚未完成，请保留现场并恢复到另一个新目录",
            ));
        }
        for relative in [
            ".pimg",
            ".pimg/staging",
            ".pimg/cache",
            ".pimg/edits",
            ".pimg/versions",
            ".pimg/trash",
            ".pimg/group-renames",
            "未分组",
        ] {
            let directory = checked_path(&root, relative)?;
            fs::create_dir_all(directory).await?;
        }
        let lock = std::fs::OpenOptions::new()
            .create(true)
            .truncate(false)
            .write(true)
            .open(checked_path(&root, ".pimg/server.lock")?)?;
        fs2::FileExt::try_lock_exclusive(&lock)
            .map_err(|_| Error::conflict("此素材库已被另一个服务打开"))?;
        let options = SqliteConnectOptions::new()
            .filename(checked_path(&root, ".pimg/library.sqlite")?)
            .create_if_missing(true)
            .foreign_keys(true)
            .journal_mode(SqliteJournalMode::Wal)
            .synchronous(SqliteSynchronous::Full)
            .busy_timeout(Duration::from_secs(5));
        let db = SqlitePoolOptions::new()
            .max_connections(4)
            .connect_with(options)
            .await?;
        let existing: bool =
            sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE name='assets')")
                .fetch_one(&db)
                .await?;
        let migrations = sqlx::migrate!();
        let upgrade = if existing {
            let applied: i64 = sqlx::query_scalar(
                "SELECT COALESCE(MAX(version),0) FROM _sqlx_migrations WHERE success=1",
            )
            .fetch_one(&db)
            .await?;
            migrations
                .iter()
                .any(|migration| migration.version > applied)
        } else {
            false
        };
        if upgrade {
            let backups = checked_path(&root, ".pimg/backups")?;
            fs::create_dir_all(&backups).await?;
            let backup = backups.join(format!("before-upgrade-{}.sqlite", uuid::Uuid::new_v4()));
            sqlx::query("VACUUM INTO ?")
                .bind(backup.to_string_lossy().as_ref())
                .execute(&db)
                .await?;
            File::open(&backup)?.sync_all()?;
            sync_directory(&backups)?;
        }
        migrations
            .run(&db)
            .await
            .map_err(|e| Error::bad(format!("数据库迁移失败：{e}")))?;
        let library = Self {
            root: Arc::new(root),
            db,
            writer: Arc::new(Mutex::new(())),
            media: Arc::new(Semaphore::new(1)),
            uploads: Arc::new(Semaphore::new(2)),
            batch: Arc::new(Semaphore::new(1)),
            cache: Arc::new(Mutex::new(())),
            cache_budget,
            _lock: Arc::new(LibraryLock(lock)),
        };
        library.recover().await?;
        crate::uploads::cleanup(&library).await?;
        crate::edits::startup(&library).await?;
        sqlx::query("UPDATE playback_jobs SET state='failed',error='服务重启中断了兼容播放生成，请重试' WHERE state='running'").execute(&library.db).await?;
        let resumable: Vec<String> =
            sqlx::query_scalar("SELECT id FROM uploads WHERE state='uploading'")
                .fetch_all(&library.db)
                .await?;
        // Only this process can own the library, and no upload has started yet.
        let mut staging = fs::read_dir(library.path(".pimg/staging")?).await?;
        while let Some(entry) = staging.next_entry().await? {
            if entry.file_type().await?.is_file()
                && entry.file_name().to_string_lossy().ends_with(".part")
                && !resumable
                    .iter()
                    .any(|id| entry.file_name().to_string_lossy() == format!("upload-{id}.part"))
            {
                fs::remove_file(entry.path()).await?;
            }
        }
        let mut cache = fs::read_dir(library.path(".pimg/cache")?).await?;
        while let Some(entry) = cache.next_entry().await? {
            let name = entry.file_name().to_string_lossy().into_owned();
            if entry.file_type().await?.is_file()
                && name
                    .strip_suffix(".source")
                    .or_else(|| name.strip_suffix(".tmp.jpg"))
                    .or_else(|| name.strip_suffix(".tmp.mp4"))
                    .is_some_and(|id| uuid::Uuid::parse_str(id).is_ok())
            {
                fs::remove_file(entry.path()).await?;
            }
        }
        sqlx::query("UPDATE assets SET thumbnail = 'pending' WHERE thumbnail = 'processing'")
            .execute(&library.db)
            .await?;
        crate::cache::reconcile(&library).await?;
        Ok(library)
    }

    pub fn path(&self, relative: &str) -> Result<PathBuf> {
        checked_path(&self.root, relative)
    }

    pub async fn asset(&self, id: &str) -> Result<Asset> {
        let asset = sqlx::query_as::<_, Asset>(
            "SELECT * FROM assets WHERE id = ? AND ready = 1 AND deleted_at IS NULL",
        )
        .bind(id)
        .fetch_optional(&self.db)
        .await?
        .ok_or_else(Error::missing)?
        .decoded()?;
        Ok(self.hydrate(vec![asset]).await?.remove(0))
    }

    pub async fn group_directory(&self, group_id: Option<&str>) -> Result<String> {
        match group_id {
            None => Ok("未分组".into()),
            Some(id) => {
                let (directory, deleting): (String, bool) = sqlx::query_as("SELECT directory, EXISTS(SELECT 1 FROM group_deletion_operations WHERE group_id=groups.id) FROM groups WHERE id=?")
                    .bind(id).fetch_optional(&self.db).await?.ok_or_else(Error::missing)?;
                if deleting {
                    return Err(Error::conflict("此分组正在删除，请等待恢复完成后刷新"));
                }
                Ok(directory)
            }
        }
    }

    pub async fn destination(&self, directory: &str, name: &str) -> Result<String> {
        let dir = self.path(directory)?;
        let mut existing = fs::read_dir(&dir).await?;
        let mut names = std::collections::HashSet::new();
        while let Some(entry) = existing.next_entry().await? {
            names.insert(name_key(&entry.file_name().to_string_lossy()));
        }
        let path = Path::new(name);
        let stem = path.file_stem().unwrap().to_string_lossy();
        let extension = path
            .extension()
            .map(|e| format!(".{}", e.to_string_lossy()))
            .unwrap_or_default();
        for index in 0..10000 {
            let candidate = if index == 0 {
                name.to_owned()
            } else {
                format!("{stem} ({index}){extension}")
            };
            if !names.contains(&name_key(&candidate)) {
                return Ok(format!("{directory}/{candidate}"));
            }
        }
        Err(Error::conflict("同名文件过多，请重命名后导入"))
    }

    // Caller holds writer during normal operation; startup runs before serving requests.
    pub async fn recover(&self) -> Result<()> {
        self.recover_group_names().await?;
        self.recover_legacy().await?;
        self.recover_memberships().await?;
        self.recover_trash().await?;
        self.recover_edits().await?;
        crate::uploads::recover(self).await?;
        self.recover_group_deletions().await?;
        self.recover_purges().await
    }

    async fn recover_legacy(&self) -> Result<()> {
        let operations =
            sqlx::query_as::<_, Operation>("SELECT * FROM file_operations ORDER BY rowid")
                .fetch_all(&self.db)
                .await?;
        for op in operations {
            let source = self.path(&op.source)?;
            let destination = self.path(&op.destination)?;
            let expected: String = sqlx::query_scalar("SELECT sha256 FROM assets WHERE id = ?")
                .bind(&op.asset_id)
                .fetch_one(&self.db)
                .await?;
            if fs::try_exists(&destination).await? {
                if file_hash(&destination).await? != expected {
                    return Err(Error::conflict(
                        "恢复操作遇到不同内容的目标文件；未覆盖，请保留现场",
                    ));
                }
            } else {
                if file_hash(&source).await? != expected {
                    return Err(Error::conflict("源文件内容已变化，停止移动以保护原件"));
                }
                // A temporary second link provides no-clobber publication on the same volume.
                // It is removed after committing the index, not used for multi-group storage.
                fs::hard_link(&source, &destination).await?;
                sync_directory(destination.parent().unwrap())?;
            }
            if op.phase == "prepared" {
                let mut tx = self.db.begin().await?;
                sqlx::query("UPDATE assets SET path = ?, group_id = ?, tags = ?, ready = 1, version = version + 1 WHERE id = ?")
                    .bind(&op.destination).bind(&op.group_id).bind(&op.tags).bind(&op.asset_id)
                    .execute(&mut *tx).await?;
                sqlx::query("UPDATE file_operations SET phase = 'committed' WHERE asset_id = ?")
                    .bind(&op.asset_id)
                    .execute(&mut *tx)
                    .await?;
                tx.commit().await?;
            }
            // A v1 operation may have been pending when the v2 migration backfilled locations.
            let mut tx = self.db.begin().await?;
            sqlx::query("DELETE FROM asset_locations WHERE asset_id=?")
                .bind(&op.asset_id)
                .execute(&mut *tx)
                .await?;
            sqlx::query("INSERT INTO asset_locations(asset_id,group_id,path) VALUES (?,?,?)")
                .bind(&op.asset_id)
                .bind(&op.group_id)
                .bind(&op.destination)
                .execute(&mut *tx)
                .await?;
            tx.commit().await?;
            if source != destination && fs::try_exists(&source).await? {
                // Do not remove a source edited externally after the commit.
                if file_hash(&source).await? != expected {
                    return Err(Error::conflict(
                        "源文件在操作期间发生变化，已保留，请检查素材库",
                    ));
                }
                fs::remove_file(&source).await?;
                sync_directory(source.parent().unwrap())?;
            }
            sqlx::query("DELETE FROM file_operations WHERE asset_id = ?")
                .bind(&op.asset_id)
                .execute(&self.db)
                .await?;
        }
        Ok(())
    }
}

pub fn checked_path(root: &Path, relative: &str) -> Result<PathBuf> {
    let mut result = root.to_path_buf();
    for component in Path::new(relative).components() {
        if !matches!(component, Component::Normal(_)) {
            return Err(Error::bad("不允许访问素材库以外的路径"));
        }
        result.push(component);
        match std::fs::symlink_metadata(&result) {
            Ok(metadata) if metadata.file_type().is_symlink() => {
                return Err(Error::bad("素材库内不允许符号链接"))
            }
            Ok(_) => {}
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(e.into()),
        }
    }
    Ok(result)
}

pub fn name_key(name: &str) -> String {
    name.nfc().collect::<String>().to_lowercase()
}

pub fn validate_name(name: &str) -> Result<String> {
    let normalized: String = name.nfc().collect();
    let stem = normalized
        .split('.')
        .next()
        .unwrap_or("")
        .to_ascii_uppercase();
    let reserved = [
        "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8",
        "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    ];
    if normalized.is_empty()
        || normalized.len() > 180
        || normalized.starts_with('.')
        || normalized.ends_with(['.', ' '])
        || normalized.trim() != normalized
        || normalized
            .chars()
            .any(|c| c.is_control() || "<>:\"/\\|?*".contains(c))
        || reserved.contains(&stem.as_str())
    {
        return Err(Error::bad(
            "名称无效：请使用 1–180 字节的普通文件名，避免路径字符、尾部空格和 Windows 保留名称",
        ));
    }
    Ok(normalized)
}

pub async fn file_hash(path: &Path) -> Result<String> {
    let mut file = fs::File::open(path).await?;
    let mut buffer = vec![0u8; 64 * 1024];
    let mut hash = Sha256::new();
    loop {
        let count = file.read(&mut buffer).await?;
        if count == 0 {
            break;
        }
        hash.update(&buffer[..count]);
    }
    Ok(format!("{:x}", hash.finalize()))
}

pub(crate) fn sync_directory(path: &Path) -> Result<()> {
    #[cfg(unix)]
    File::open(path)?.sync_all()?;
    #[cfg(not(unix))]
    let _ = path;
    Ok(())
}

pub fn media_type(name: &str) -> Result<(&'static str, &'static str)> {
    let extension = Path::new(name)
        .extension()
        .and_then(|v| v.to_str())
        .unwrap_or("")
        .to_lowercase();
    match extension.as_str() {
        "jpg" | "jpeg" => Ok(("image", "image/jpeg")),
        "png" => Ok(("image", "image/png")),
        "gif" => Ok(("image", "image/gif")),
        "webp" => Ok(("image", "image/webp")),
        "heic" | "heif" => Ok(("image", "image/heic")),
        "avif" => Ok(("image", "image/avif")),
        "tif" | "tiff" => Ok(("image", "image/tiff")),
        "mp4" | "m4v" => Ok(("video", "video/mp4")),
        "mov" => Ok(("video", "video/quicktime")),
        "avi" => Ok(("video", "video/x-msvideo")),
        "webm" => Ok(("video", "video/webm")),
        "mkv" => Ok(("video", "video/x-matroska")),
        "mp3" => Ok(("audio", "audio/mpeg")),
        "flac" => Ok(("audio", "audio/flac")),
        "wav" => Ok(("audio", "audio/wav")),
        "m4a" => Ok(("audio", "audio/mp4")),
        "aac" => Ok(("audio", "audio/aac")),
        "ogg" => Ok(("audio", "audio/ogg")),
        _ => Err(Error::bad("暂不支持此文件类型，请导入图片、音频或视频")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_unsafe_and_cross_platform_names() {
        for name in [
            "../photo.jpg",
            ".pimg",
            "a\\b.png",
            "CON.jpg",
            "nul",
            "x.",
            "x ",
            "a:b",
            "\n.jpg",
        ] {
            assert!(validate_name(name).is_err(), "{name}");
        }
        assert_eq!(validate_name("海边.jpg").unwrap(), "海边.jpg");
        assert_eq!(name_key("E\u{301}.JPG"), name_key("é.jpg"));
    }
    #[test]
    fn rejects_traversal_and_active_content() {
        assert!(checked_path(Path::new("/tmp"), "../outside").is_err());
        assert!(media_type("script.svg").is_err());
        assert!(media_type("page.html").is_err());
    }
}
