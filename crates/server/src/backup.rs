//! Offline, independently verifiable backups. Existing destinations are never reused.
use crate::{
    error::{Error, Result},
    storage::{checked_path, file_hash, name_key, sync_directory, Library},
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sqlx::{
    sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePoolOptions},
    SqlitePool,
};
use std::{
    collections::{BTreeMap, HashSet},
    path::{Component, Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};
use tokio::{
    fs,
    io::{AsyncReadExt, AsyncWriteExt},
};

const DATABASE: &str = ".pimg/library.sqlite";
const INCOMPLETE: &str = ".pimg/restore-incomplete";
const MAX_MANIFEST: u64 = 64 * 1024 * 1024;
const MAX_ENTRIES: usize = 250_000;
const RESERVE: u64 = 128 * 1024 * 1024;
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct FileEntry {
    path: String,
    size: u64,
    sha256: String,
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Manifest {
    format: u32,
    application: String,
    created_at: u64,
    schema_version: i64,
    directories: Vec<String>,
    files: Vec<FileEntry>,
}
#[derive(Debug, Serialize)]
pub struct Report {
    pub files: usize,
    pub bytes: u64,
    pub schema_version: i64,
}

fn portable_path(value: &str) -> Result<()> {
    if value.is_empty()
        || value.len() > 4096
        || value.contains(['\\', ':'])
        || value.chars().any(char::is_control)
    {
        return Err(Error::bad("备份中包含不支持的路径"));
    }
    let parts: Vec<_> = Path::new(value).components().collect();
    if parts.len() > 64
        || parts.iter().any(|p| !matches!(p, Component::Normal(_)))
        || parts
            .iter()
            .map(|p| p.as_os_str().to_str().unwrap_or(""))
            .collect::<Vec<_>>()
            .join("/")
            != value
    {
        return Err(Error::bad("备份中包含不安全的相对路径"));
    }
    Ok(())
}
fn skipped(path: &str) -> bool {
    matches!(
        path,
        DATABASE
            | ".pimg/library.sqlite-wal"
            | ".pimg/library.sqlite-shm"
            | ".pimg/library.sqlite-journal"
            | ".pimg/server.lock"
            | ".pimg/cache"
    )
}
async fn inventory(
    root: &Path,
    exclude_generated: bool,
) -> Result<(Vec<String>, Vec<(String, u64)>)> {
    let mut dirs = Vec::new();
    let mut files = Vec::new();
    let mut pending = vec![String::new()];
    while let Some(parent) = pending.pop() {
        let mut entries = fs::read_dir(if parent.is_empty() {
            root.to_path_buf()
        } else {
            checked_path(root, &parent)?
        })
        .await?;
        while let Some(entry) = entries.next_entry().await? {
            let name = entry
                .file_name()
                .into_string()
                .map_err(|_| Error::bad("备份不支持非 UTF-8 文件名"))?;
            let path = if parent.is_empty() {
                name
            } else {
                format!("{parent}/{name}")
            };
            portable_path(&path)?;
            let kind = entry.file_type().await?;
            if kind.is_symlink() || (!kind.is_file() && !kind.is_dir()) {
                return Err(Error::bad("备份不允许符号链接或特殊文件"));
            }
            if exclude_generated && skipped(&path) {
                continue;
            }
            if path == INCOMPLETE {
                return Err(Error::bad("素材库恢复尚未完成"));
            }
            if kind.is_dir() {
                dirs.push(path.clone());
                pending.push(path);
            } else {
                files.push((path, entry.metadata().await?.len()));
            }
            if dirs.len() + files.len() > MAX_ENTRIES {
                return Err(Error::bad("备份目录和文件总数超过 250000 项"));
            }
        }
    }
    dirs.sort();
    files.sort_by(|a, b| a.0.cmp(&b.0));
    Ok((dirs, files))
}
fn new_destination(source: &Path, requested: &Path) -> Result<PathBuf> {
    let name = requested
        .file_name()
        .ok_or_else(|| Error::bad("请指定新的目标目录名称"))?;
    let parent = requested
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let parent = std::fs::canonicalize(parent)?;
    if parent.starts_with(source) {
        return Err(Error::bad("目标目录不能位于来源目录内部"));
    }
    let destination = parent.join(name);
    if std::fs::symlink_metadata(&destination).is_ok() {
        return Err(Error::conflict(
            "目标目录已存在，请使用新的目录；不会覆盖现有数据",
        ));
    }
    Ok(destination)
}
async fn private_directory(path: &Path) -> Result<()> {
    #[cfg(unix)]
    {
        let mut builder = std::fs::DirBuilder::new();
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700).create(path)?;
    }
    #[cfg(not(unix))]
    fs::create_dir(path).await?;
    sync_directory(path.parent().unwrap())
}
fn require_space(path: &Path, bytes: u64) -> Result<()> {
    if fs2::available_space(path)?
        < bytes
            .checked_add(RESERVE)
            .ok_or_else(|| Error::bad("备份大小溢出"))?
    {
        return Err(Error::bad("目标磁盘空间不足，至少还需预留 128 MiB"));
    }
    Ok(())
}
async fn readonly_db(root: &Path) -> Result<SqlitePool> {
    let path = checked_path(root, DATABASE)?;
    if !fs::metadata(&path).await?.is_file() {
        return Err(Error::bad("素材库索引不是普通文件"));
    }
    Ok(SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(
            SqliteConnectOptions::new()
                .filename(path)
                .read_only(true)
                .immutable(true)
                .foreign_keys(true),
        )
        .await?)
}
async fn check_database(db: &SqlitePool) -> Result<i64> {
    let integrity: Vec<String> = sqlx::query_scalar("PRAGMA quick_check")
        .fetch_all(db)
        .await?;
    if integrity != ["ok"]
        || !sqlx::query("PRAGMA foreign_key_check")
            .fetch_all(db)
            .await?
            .is_empty()
    {
        return Err(Error::bad("备份索引完整性检查失败"));
    }
    let applied: Vec<(i64, Vec<u8>, bool)> =
        sqlx::query_as("SELECT version,checksum,success FROM _sqlx_migrations ORDER BY version")
            .fetch_all(db)
            .await?;
    let migrations = sqlx::migrate!();
    let expected: Vec<_> = migrations.iter().collect();
    if applied.len() != expected.len()
        || applied
            .iter()
            .zip(&expected)
            .any(|((version, checksum, success), migration)| {
                !success
                    || *version != migration.version
                    || checksum.as_slice() != migration.checksum.as_ref()
            })
    {
        return Err(Error::bad(
            "备份的数据库结构与当前程序不匹配，请使用创建备份的版本恢复",
        ));
    }
    Ok(applied.last().map(|v| v.0).unwrap_or(0))
}
async fn check_references(
    db: &SqlitePool,
    files: &[FileEntry],
    directories: &[String],
) -> Result<()> {
    let map: BTreeMap<_, _> = files.iter().map(|f| (f.path.as_str(), f)).collect();
    let missing: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM assets a WHERE a.ready=1 AND NOT EXISTS(SELECT 1 FROM asset_locations l WHERE l.asset_id=a.id)").fetch_one(db).await?;
    if missing != 0 {
        return Err(Error::bad("索引中有素材缺少文件位置"));
    }
    let references:Vec<(String,String,i64)>=sqlx::query_as("SELECT l.path,a.sha256,a.size FROM asset_locations l JOIN assets a ON a.id=l.asset_id WHERE a.ready=1 UNION ALL SELECT json_extract(l.value,'$.path'),json_extract(v.content,'$.sha256'),json_extract(v.content,'$.size') FROM asset_versions v,json_each(v.locations) l").fetch_all(db).await?;
    for (path, hash, size) in references {
        if size <= 0
            || !map
                .get(path.as_str())
                .is_some_and(|entry| entry.sha256 == hash && entry.size == size as u64)
        {
            return Err(Error::bad(format!("原件或历史版本缺失/内容不符：{path}")));
        }
    }
    let groups: Vec<String> = sqlx::query_scalar("SELECT directory FROM groups")
        .fetch_all(db)
        .await?;
    let directory_set: HashSet<_> = directories.iter().collect();
    if groups.iter().any(|path| !directory_set.contains(path)) {
        return Err(Error::bad("备份缺少分组目录"));
    }
    Ok(())
}
async fn copy_file(
    source: &Path,
    destination: &Path,
    expected_size: u64,
    expected_hash: Option<&str>,
) -> Result<String> {
    if !fs::symlink_metadata(source).await?.is_file() {
        return Err(Error::bad("复制来源不是普通文件"));
    }
    let mut input = fs::File::open(source).await?;
    let mut output = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(destination)
        .await?;
    let mut buffer = vec![0u8; 64 * 1024];
    let mut hash = Sha256::new();
    let mut size = 0u64;
    loop {
        let count = input.read(&mut buffer).await?;
        if count == 0 {
            break;
        }
        size = size
            .checked_add(count as u64)
            .ok_or_else(|| Error::bad("文件大小溢出"))?;
        if size > expected_size {
            return Err(Error::conflict("复制期间来源文件变大，已停止"));
        }
        output.write_all(&buffer[..count]).await?;
        hash.update(&buffer[..count]);
    }
    output.sync_all().await?;
    let actual = format!("{:x}", hash.finalize());
    if size != expected_size
        || expected_hash.is_some_and(|h| h != actual)
        || file_hash(destination).await? != actual
    {
        return Err(Error::conflict(
            "复制校验失败，已停止；来源和已有目录未覆盖",
        ));
    }
    Ok(actual)
}
fn validate_manifest(manifest: &Manifest) -> Result<Report> {
    if manifest.format != 1
        || manifest.files.len() + manifest.directories.len() > MAX_ENTRIES
        || !manifest.files.iter().any(|f| f.path == DATABASE)
    {
        return Err(Error::bad("备份清单版本或条目无效"));
    }
    let mut unique = HashSet::new();
    let mut bytes = 0u64;
    for path in manifest
        .directories
        .iter()
        .chain(manifest.files.iter().map(|f| &f.path))
    {
        portable_path(path)?;
        if path == INCOMPLETE
            || (skipped(path) && path != DATABASE)
            || !unique.insert(name_key(path))
        {
            return Err(Error::bad("备份清单包含重复、保留或大小写冲突路径"));
        }
    }
    let directory_set: HashSet<_> = manifest.directories.iter().map(String::as_str).collect();
    for file in &manifest.files {
        if file.sha256.len() != 64 || !file.sha256.bytes().all(|v| v.is_ascii_hexdigit()) {
            return Err(Error::bad("备份文件摘要无效"));
        }
        bytes = bytes
            .checked_add(file.size)
            .ok_or_else(|| Error::bad("备份大小溢出"))?;
        let parent = Path::new(&file.path).parent().unwrap().to_str().unwrap();
        if !parent.is_empty() && !directory_set.contains(parent) {
            return Err(Error::bad("备份清单缺少父目录"));
        }
    }
    Ok(Report {
        files: manifest.files.len(),
        bytes,
        schema_version: manifest.schema_version,
    })
}
async fn load_verified(root: &Path) -> Result<(Manifest, Report)> {
    let path = checked_path(root, "manifest.json")?;
    if !fs::symlink_metadata(&path).await?.is_file()
        || fs::metadata(&path).await?.len() > MAX_MANIFEST
    {
        return Err(Error::bad("备份清单不是普通文件或超过 64 MiB"));
    }
    let mut bytes = Vec::new();
    fs::File::open(path)
        .await?
        .take(MAX_MANIFEST + 1)
        .read_to_end(&mut bytes)
        .await?;
    if bytes.len() as u64 > MAX_MANIFEST {
        return Err(Error::bad("备份清单超过 64 MiB"));
    }
    let manifest: Manifest = serde_json::from_slice(&bytes)
        .map_err(|_| Error::bad("备份清单缺失或损坏，可能未完成备份"))?;
    let report = validate_manifest(&manifest)?;
    let data = checked_path(root, "data")?;
    let (actual_dirs, actual_files) = inventory(&data, false).await?;
    let mut expected_dirs = manifest.directories.clone();
    expected_dirs.sort();
    let mut expected_files: Vec<_> = manifest
        .files
        .iter()
        .map(|file| (file.path.clone(), file.size))
        .collect();
    expected_files.sort();
    if actual_dirs != expected_dirs || actual_files != expected_files {
        return Err(Error::bad("备份内容与清单不一致，存在缺失或额外文件"));
    }
    for path in &manifest.directories {
        if !fs::symlink_metadata(checked_path(&data, path)?)
            .await?
            .is_dir()
        {
            return Err(Error::bad("备份目录缺失或不是目录"));
        }
    }
    for file in &manifest.files {
        let path = checked_path(&data, &file.path)?;
        let meta = fs::symlink_metadata(&path).await?;
        if !meta.is_file() || meta.len() != file.size || file_hash(&path).await? != file.sha256 {
            return Err(Error::bad(format!("备份文件校验失败：{}", file.path)));
        }
    }
    let db = readonly_db(&data).await?;
    let schema = check_database(&db).await?;
    if schema != manifest.schema_version {
        return Err(Error::bad("备份清单与索引版本不一致"));
    }
    check_references(&db, &manifest.files, &manifest.directories).await?;
    db.close().await;
    Ok((manifest, report))
}

pub async fn create(source: &Path, destination: &Path) -> Result<Report> {
    let source = fs::canonicalize(source).await?;
    if !fs::metadata(checked_path(&source, DATABASE)?)
        .await?
        .is_file()
    {
        return Err(Error::bad("来源不是已有素材库"));
    }
    let destination = new_destination(&source, destination)?;
    // Performs the same durable-operation recovery as server startup, without workers.
    let lib = Library::open(&source).await?;
    let schema_version = check_database(&lib.db).await?;
    let (directories, inventory) = inventory(&source, true).await?;
    let total = inventory
        .iter()
        .try_fold(0u64, |sum, (_, size)| sum.checked_add(*size))
        .ok_or_else(|| Error::bad("备份大小溢出"))?;
    let pages: i64 = sqlx::query_scalar("PRAGMA page_count")
        .fetch_one(&lib.db)
        .await?;
    let page_size: i64 = sqlx::query_scalar("PRAGMA page_size")
        .fetch_one(&lib.db)
        .await?;
    let required = total
        .checked_add(
            (pages as u64)
                .checked_mul(page_size as u64)
                .ok_or_else(|| Error::bad("索引大小溢出"))?,
        )
        .ok_or_else(|| Error::bad("备份大小溢出"))?;
    require_space(destination.parent().unwrap(), required)?;
    private_directory(&destination).await?;
    let data = destination.join("data");
    private_directory(&data).await?;
    for path in &directories {
        fs::create_dir_all(checked_path(&data, path)?).await?;
    }
    let database = checked_path(&data, DATABASE)?;
    sqlx::query("VACUUM INTO ?")
        .bind(
            database
                .to_str()
                .ok_or_else(|| Error::bad("目标路径必须是 UTF-8"))?,
        )
        .execute(&lib.db)
        .await?;
    std::fs::File::open(&database)?.sync_all()?;
    let mut files = vec![FileEntry {
        path: DATABASE.into(),
        size: fs::metadata(&database).await?.len(),
        sha256: file_hash(&database).await?,
    }];
    for (path, size) in inventory {
        let sha256 = copy_file(&lib.path(&path)?, &checked_path(&data, &path)?, size, None).await?;
        files.push(FileEntry { path, size, sha256 });
    }
    files.sort_by(|a, b| a.path.cmp(&b.path));
    let snapshot = readonly_db(&data).await?;
    check_database(&snapshot).await?;
    check_references(&snapshot, &files, &directories).await?;
    snapshot.close().await;
    let manifest = Manifest {
        format: 1,
        application: env!("CARGO_PKG_VERSION").into(),
        created_at: SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_err(|_| Error::bad("系统时钟无效"))?
            .as_secs(),
        schema_version,
        directories,
        files,
    };
    let report = validate_manifest(&manifest)?;
    let bytes = serde_json::to_vec_pretty(&manifest).map_err(|_| Error::bad("无法写入备份清单"))?;
    if bytes.len() as u64 > MAX_MANIFEST {
        return Err(Error::bad("备份清单超过 64 MiB"));
    }
    for path in manifest.directories.iter().rev() {
        sync_directory(&checked_path(&data, path)?)?;
    }
    sync_directory(&data)?;
    // Written last with create_new. A partial JSON document cannot verify as complete.
    let mut file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(destination.join("manifest.json"))
        .await?;
    file.write_all(&bytes).await?;
    file.sync_all().await?;
    sync_directory(&destination)?;
    lib.db.close().await;
    Ok(report)
}
pub async fn verify(source: &Path) -> Result<Report> {
    let source = fs::canonicalize(source).await?;
    Ok(load_verified(&source).await?.1)
}
pub async fn restore(source: &Path, destination: &Path) -> Result<Report> {
    let source = fs::canonicalize(source).await?;
    let destination = new_destination(&source, destination)?;
    let (manifest, report) = load_verified(&source).await?;
    require_space(destination.parent().unwrap(), report.bytes)?;
    private_directory(&destination).await?;
    fs::create_dir(destination.join(".pimg")).await?;
    let marker = checked_path(&destination, INCOMPLETE)?;
    let mut marker_file = fs::OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(&marker)
        .await?;
    marker_file
        .write_all(b"Restore incomplete. Do not open this directory as a library.\n")
        .await?;
    marker_file.sync_all().await?;
    sync_directory(&destination.join(".pimg"))?;
    // The library requires ordinary hardlinks for no-clobber file publication.
    let probe = destination.join(".pimg/restore-link-probe");
    fs::hard_link(&marker, &probe).await?;
    fs::remove_file(probe).await?;
    for path in &manifest.directories {
        fs::create_dir_all(checked_path(&destination, path)?).await?;
    }
    let data = checked_path(&source, "data")?;
    for file in &manifest.files {
        copy_file(
            &checked_path(&data, &file.path)?,
            &checked_path(&destination, &file.path)?,
            file.size,
            Some(&file.sha256),
        )
        .await?;
    }
    let db = SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(
            SqliteConnectOptions::new()
                .filename(checked_path(&destination, DATABASE)?)
                .journal_mode(SqliteJournalMode::Delete)
                .foreign_keys(true),
        )
        .await?;
    let mut tx = db.begin().await?;
    sqlx::query("DELETE FROM access_sessions")
        .execute(&mut *tx)
        .await?;
    sqlx::query("DELETE FROM purge_batches")
        .execute(&mut *tx)
        .await?;
    sqlx::query("UPDATE edit_jobs SET state='canceled',cancel_requested=1,error='从备份恢复后已取消，请检查素材后重新提交' WHERE state IN ('queued','running')").execute(&mut *tx).await?;
    sqlx::query("DELETE FROM thumbnail_cache")
        .execute(&mut *tx)
        .await?;
    sqlx::query("DELETE FROM playback_jobs")
        .execute(&mut *tx)
        .await?;
    sqlx::query("DELETE FROM playback_cache")
        .execute(&mut *tx)
        .await?;
    sqlx::query("DELETE FROM preview_cache")
        .execute(&mut *tx)
        .await?;
    sqlx::query("UPDATE assets SET thumbnail='pending' WHERE thumbnail IN ('ready','processing')")
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    check_database(&db).await?;
    check_references(&db, &manifest.files, &manifest.directories).await?;
    db.close().await;
    std::fs::File::open(checked_path(&destination, DATABASE)?)?.sync_all()?;
    for path in manifest.directories.iter().rev() {
        sync_directory(&checked_path(&destination, path)?)?;
    }
    sync_directory(&destination)?;
    fs::remove_file(marker).await?;
    sync_directory(&destination.join(".pimg"))?;
    Ok(report)
}
