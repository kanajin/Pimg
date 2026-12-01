mod audio;
mod timeline;
mod video;
use crate::{
    error::{Error, Result},
    media, process,
    storage::{file_hash, sync_directory, validate_name, Asset, Library, Location},
};
use axum::{
    extract::{Path, State},
    http::StatusCode,
    Json,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sqlx::FromRow;
use std::time::Duration;
use tokio::{fs, process::Command};
use uuid::Uuid;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct EditRequest {
    client_key: String,
    asset_id: String,
    version: i64,
    mode: Mode,
    operation: Operation,
}

#[derive(Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "snake_case")]
enum Mode {
    New,
    Replace,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
enum Operation {
    Crop {
        x: f64,
        y: f64,
        width: f64,
        height: f64,
    },
    Restore {
        version_id: String,
    },
    Audio {
        segments: Vec<timeline::Segment>,
        format: audio::Format,
    },
    Video {
        segments: Vec<video::Segment>,
        settings: video::Settings,
    },
}

#[derive(Serialize, FromRow)]
pub struct Job {
    id: String,
    asset_id: String,
    asset_name: String,
    state: String,
    cancel_requested: bool,
    #[serde(skip)]
    request: String,
    result: Option<String>,
    error: Option<String>,
    created_at: String,
}

#[derive(Serialize, Deserialize)]
struct Content {
    name: String,
    sha256: String,
    size: i64,
    kind: String,
    mime: String,
    media_format: Option<String>,
    width: Option<i64>,
    height: Option<i64>,
    duration: Option<f64>,
}
impl Content {
    fn from(asset: &Asset) -> Self {
        Self {
            name: asset.name.clone(),
            sha256: asset.sha256.clone(),
            size: asset.size,
            kind: asset.kind.clone(),
            mime: asset.mime.clone(),
            media_format: asset.media_format.clone(),
            width: asset.width,
            height: asset.height,
            duration: asset.duration,
        }
    }
}
#[derive(Serialize, Deserialize)]
struct Copy {
    staging: String,
    location: Location,
}
#[derive(Serialize, Deserialize)]
struct Backup {
    source: String,
    archive: Location,
}
#[derive(Serialize, Deserialize)]
struct Plan {
    asset_id: String,
    replace: bool,
    output: String,
    content: Content,
    previous: Content,
    tags: String,
    copies: Vec<Copy>,
    backups: Vec<Backup>,
}

pub async fn create(
    State(lib): State<Library>,
    Json(input): Json<EditRequest>,
) -> Result<(StatusCode, Json<Job>)> {
    Uuid::parse_str(&input.client_key).map_err(|_| Error::bad("编辑请求标识无效"))?;
    if let Operation::Crop {
        x,
        y,
        width,
        height,
    } = input.operation
    {
        if [x, y, width, height].iter().any(|v| !v.is_finite())
            || x < 0.
            || y < 0.
            || width <= 0.
            || height <= 0.
            || x + width > 1.00000001
            || y + height > 1.00000001
        {
            return Err(Error::bad("裁剪区域必须在图片范围内"));
        }
    }
    let request = serde_json::to_string(&input).unwrap();
    let _guard = lib.writer.lock().await;
    if let Some(job) = sqlx::query_as::<_, Job>("SELECT edit_jobs.*, (SELECT name FROM assets WHERE assets.id=edit_jobs.asset_id) AS asset_name FROM edit_jobs WHERE client_key=?")
        .bind(&input.client_key)
        .fetch_optional(&lib.db)
        .await?
    {
        if job.request != request {
            return Err(Error::conflict("相同编辑标识不能用于不同请求"));
        }
        return Ok((StatusCode::OK, Json(job)));
    }
    lib.recover().await?;
    let asset = lib.asset(&input.asset_id).await?;
    if asset.version != input.version {
        return Err(Error::conflict("素材已变化，请重新打开编辑器"));
    }
    if matches!(input.operation, Operation::Crop { .. }) && asset.kind != "image" {
        return Err(Error::bad("图片裁剪仅支持图片素材"));
    }
    if let Operation::Audio { ref segments, .. } = input.operation {
        timeline::inputs(&lib, segments, &asset, None, "audio").await?;
    }
    if let Operation::Video {
        ref segments,
        ref settings,
    } = input.operation
    {
        video::validate(segments, settings)?;
        timeline::inputs(
            &lib,
            &segments.iter().map(|s| s.clip.clone()).collect::<Vec<_>>(),
            &asset,
            None,
            "video",
        )
        .await?;
    }
    if let Operation::Restore { ref version_id } = input.operation {
        let exists: bool = sqlx::query_scalar(
            "SELECT EXISTS(SELECT 1 FROM asset_versions WHERE id=? AND asset_id=?)",
        )
        .bind(version_id)
        .bind(&asset.id)
        .fetch_one(&lib.db)
        .await?;
        if !exists {
            return Err(Error::missing());
        }
    }
    let pending: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM edit_jobs WHERE state IN ('queued','running','publishing')",
    )
    .fetch_one(&lib.db)
    .await?;
    if pending >= 16 {
        return Err(Error(
            StatusCode::TOO_MANY_REQUESTS,
            "已有 16 个编辑任务，请稍后重试".into(),
        ));
    }
    // Receipts are retained for at least seven days; versions have an independent lifetime.
    sqlx::query("DELETE FROM edit_jobs WHERE state IN ('complete','failed','canceled') AND created_at < strftime('%Y-%m-%dT%H:%M:%fZ','now','-7 days')")
        .execute(&lib.db).await?;
    let receipts: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM edit_jobs")
        .fetch_one(&lib.db)
        .await?;
    if receipts >= 4096 {
        return Err(Error(
            StatusCode::TOO_MANY_REQUESTS,
            "编辑任务记录达到 4096 项上限，请等待旧回执过期".into(),
        ));
    }
    let id = Uuid::new_v4().to_string();
    sqlx::query("INSERT INTO edit_jobs(id,client_key,asset_id,request) VALUES (?,?,?,?)")
        .bind(&id)
        .bind(&input.client_key)
        .bind(&asset.id)
        .bind(request)
        .execute(&lib.db)
        .await?;
    Ok((StatusCode::ACCEPTED, Json(job(&lib, &id).await?)))
}
async fn job(lib: &Library, id: &str) -> Result<Job> {
    sqlx::query_as("SELECT edit_jobs.*, (SELECT name FROM assets WHERE assets.id=edit_jobs.asset_id) AS asset_name FROM edit_jobs WHERE id=?")
        .bind(id)
        .fetch_optional(&lib.db)
        .await?
        .ok_or_else(Error::missing)
}
pub async fn status(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Job>> {
    Ok(Json(job(&lib, &id).await?))
}
pub async fn list(State(lib): State<Library>) -> Result<Json<Vec<Job>>> {
    Ok(Json(
        sqlx::query_as("SELECT edit_jobs.*, (SELECT name FROM assets WHERE assets.id=edit_jobs.asset_id) AS asset_name FROM edit_jobs ORDER BY created_at DESC,id DESC LIMIT 100")
            .fetch_all(&lib.db)
            .await?,
    ))
}
pub async fn cancel(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Job>> {
    let _guard = lib.writer.lock().await;
    let current = job(&lib, &id).await?;
    if current.state == "publishing" {
        return Err(Error::conflict("正在提交文件，不能取消；完成后可恢复旧版"));
    }
    sqlx::query("UPDATE edit_jobs SET cancel_requested=1,state=CASE WHEN state='queued' THEN 'canceled' ELSE state END WHERE id=? AND state IN ('queued','running')")
        .bind(&id).execute(&lib.db).await?;
    Ok(Json(job(&lib, &id).await?))
}
pub async fn versions(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Value>> {
    lib.asset(&id).await?;
    let rows: Vec<(String,String,String,String)> = sqlx::query_as("SELECT id,content,locations,created_at FROM asset_versions WHERE asset_id=? ORDER BY created_at DESC,id DESC LIMIT 100")
        .bind(id).fetch_all(&lib.db).await?;
    let mut result = Vec::new();
    for (id, content, locations, created) in rows {
        let content: Content =
            serde_json::from_str(&content).map_err(|_| Error::bad("版本记录损坏"))?;
        let locations: Vec<Location> =
            serde_json::from_str(&locations).map_err(|_| Error::bad("版本位置记录损坏"))?;
        result.push(json!({"id":id,"name":content.name,"size":content.size,"copies":locations.len(),"created_at":created}));
    }
    Ok(Json(json!(result)))
}

pub async fn startup(lib: &Library) -> Result<()> {
    sqlx::query("UPDATE edit_jobs SET state=CASE WHEN cancel_requested=1 THEN 'canceled' ELSE 'queued' END WHERE state='running'")
        .execute(&lib.db).await?;
    // Recovery has already finished every durable publication before scratch cleanup.
    let mut directories = fs::read_dir(lib.path(".pimg/edits")?).await?;
    while let Some(entry) = directories.next_entry().await? {
        let name = entry.file_name().to_string_lossy().into_owned();
        if entry.file_type().await?.is_dir() && Uuid::parse_str(&name).is_ok() {
            fs::remove_dir_all(lib.path(&format!(".pimg/edits/{name}"))?).await?;
        }
    }
    Ok(())
}
pub async fn run(lib: Library) {
    loop {
        if let Err(error) = next(&lib).await {
            eprintln!("edit worker: {}", error.1);
        }
        tokio::time::sleep(Duration::from_millis(300)).await;
    }
}
pub async fn next(lib: &Library) -> Result<()> {
    let _media = lib.media.acquire().await.unwrap();
    let guard = lib.writer.lock().await;
    lib.recover().await?;
    let Some(job) = sqlx::query_as::<_, Job>(
        "SELECT edit_jobs.*, (SELECT name FROM assets WHERE assets.id=edit_jobs.asset_id) AS asset_name FROM edit_jobs WHERE state='queued' ORDER BY created_at,id LIMIT 1",
    )
    .fetch_optional(&lib.db)
    .await?
    else {
        return Ok(());
    };
    sqlx::query("UPDATE edit_jobs SET state='running' WHERE id=?")
        .bind(&job.id)
        .execute(&lib.db)
        .await?;
    let input: EditRequest =
        serde_json::from_str(&job.request).map_err(|_| Error::bad("编辑任务记录损坏"))?;
    let directory = format!(".pimg/edits/{}", job.id);
    let result: Result<()> = async {
        let source = lib.asset(&input.asset_id).await?;
        if source.version != input.version {
            return Err(Error::conflict("素材已变化，未应用编辑；请重新打开编辑器"));
        }
        fs::create_dir_all(lib.path(&directory)?).await?;
        let pinned = format!("{directory}/source");
        fs::hard_link(lib.path(&source.path)?, lib.path(&pinned)?).await?;
        if file_hash(&lib.path(&pinned)?).await? != source.sha256 {
            return Err(Error::conflict("原件被外部修改，未应用编辑"));
        }
        let timeline_inputs = match &input.operation {
            Operation::Audio { segments, .. } => {
                timeline::inputs(lib, segments, &source, Some(&directory), "audio").await?
            }
            Operation::Video { segments, .. } => {
                timeline::inputs(
                    lib,
                    &segments.iter().map(|s| s.clip.clone()).collect::<Vec<_>>(),
                    &source,
                    Some(&directory),
                    "video",
                )
                .await?
            }
            _ => Vec::new(),
        };
        drop(guard);
        let extension = match &input.operation {
            Operation::Audio { format, .. } => format.extension(),
            Operation::Video { .. } => "mp4",
            _ => "png",
        };
        let output = format!("{directory}/output.{extension}");
        let content = match &input.operation {
            Operation::Crop {
                x,
                y,
                width,
                height,
            } => {
                media::probe(&lib.path(&pinned)?, &source.name).await?;
                if fs2::available_space(&*lib.root)? < 1152 * 1024 * 1024 {
                    return Err(Error::bad("编辑暂存至少需要 1152 MiB 可用空间"));
                }
                let oriented = format!("{directory}/oriented.png");
                let mut rotate = Command::new("vips");
                rotate
                    .args([
                        "--vips-concurrency=1",
                        "--vips-cache-max-memory=33554432",
                        "--vips-cache-max=0",
                        "autorot",
                    ])
                    .arg(lib.path(&pinned)?)
                    .arg(lib.path(&oriented)?)
                    .env("TMPDIR", lib.path(&directory)?);
                process::run_edit(&mut rotate).await?;
                let metadata = media::probe(&lib.path(&oriented)?, "oriented.png").await?;
                let w = metadata.width.unwrap();
                let h = metadata.height.unwrap();
                let left = (x * w as f64).floor() as i64;
                let top = (y * h as f64).floor() as i64;
                let crop_w = ((width * w as f64).round() as i64).max(1).min(w - left);
                let crop_h = ((height * h as f64).round() as i64).max(1).min(h - top);
                if crop_w < 1 || crop_h < 1 {
                    return Err(Error::bad("裁剪区域没有有效像素"));
                }
                let mut crop = Command::new("vips");
                crop.args([
                    "--vips-concurrency=1",
                    "--vips-cache-max-memory=33554432",
                    "--vips-cache-max=0",
                    "crop",
                ])
                .arg(lib.path(&oriented)?)
                .arg(lib.path(&output)?)
                .args([
                    left.to_string(),
                    top.to_string(),
                    crop_w.to_string(),
                    crop_h.to_string(),
                ])
                .env("TMPDIR", lib.path(&directory)?);
                process::run_edit(&mut crop).await?;
                let metadata = media::probe(&lib.path(&output)?, "output.png").await?;
                let stem = std::path::Path::new(&source.name)
                    .file_stem()
                    .unwrap()
                    .to_string_lossy();
                let name = validate_name(&format!("{stem}.png"))?;
                Content {
                    name,
                    sha256: file_hash(&lib.path(&output)?).await?,
                    size: fs::metadata(lib.path(&output)?).await?.len() as i64,
                    kind: "image".into(),
                    mime: "image/png".into(),
                    media_format: Some(metadata.format),
                    width: metadata.width,
                    height: metadata.height,
                    duration: None,
                }
            }
            Operation::Audio { format, .. } => {
                audio::render(
                    lib,
                    &job.id,
                    &source,
                    &timeline_inputs,
                    *format,
                    &directory,
                    &output,
                )
                .await?
            }
            Operation::Video { segments, settings } => {
                video::render(
                    lib,
                    &job.id,
                    &source,
                    &timeline_inputs,
                    segments,
                    settings,
                    &output,
                )
                .await?
            }
            Operation::Restore { version_id } => {
                let (content, locations): (String, String) = sqlx::query_as(
                    "SELECT content,locations FROM asset_versions WHERE id=? AND asset_id=?",
                )
                .bind(version_id)
                .bind(&source.id)
                .fetch_optional(&lib.db)
                .await?
                .ok_or_else(Error::missing)?;
                let content: Content =
                    serde_json::from_str(&content).map_err(|_| Error::bad("版本记录损坏"))?;
                let locations: Vec<Location> =
                    serde_json::from_str(&locations).map_err(|_| Error::bad("版本位置记录损坏"))?;
                let old = locations
                    .first()
                    .ok_or_else(|| Error::bad("版本原件位置缺失"))?;
                lib.copy_verified(&old.path, &output, &content.sha256)
                    .await?;
                content
            }
        };
        fs::File::open(lib.path(&output)?).await?.sync_all().await?;
        sync_directory(&lib.path(&directory)?)?;
        let _guard = lib.writer.lock().await;
        if job_canceled(lib, &job.id).await? {
            return Ok(());
        }
        let current = lib.asset(&source.id).await?;
        if current.version != input.version {
            return Err(Error::conflict(
                "处理期间素材已变化，未发布结果；请重新编辑",
            ));
        }
        timeline::verify_inputs(lib, &timeline_inputs).await?;
        prepare(
            lib,
            &job.id,
            &current,
            content,
            output,
            input.mode == Mode::Replace,
        )
        .await?;
        lib.recover_edits().await
    }
    .await;
    let _guard = lib.writer.lock().await;
    let publishing: bool =
        sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM edit_operations WHERE job_id=?)")
            .bind(&job.id)
            .fetch_one(&lib.db)
            .await?;
    if publishing {
        return result;
    } // Keep every source and plan available for recovery.
    if job_canceled(lib, &job.id).await? {
        // A cancellation wins over a concurrent codec error, without publishing output.
    } else if let Err(error) = result {
        sqlx::query("UPDATE edit_jobs SET state='failed',error=? WHERE id=?")
            .bind(error.1)
            .bind(&job.id)
            .execute(&lib.db)
            .await?;
    } else {
        job_canceled(lib, &job.id).await?;
    }
    if fs::try_exists(lib.path(&directory)?).await? {
        fs::remove_dir_all(lib.path(&directory)?).await?;
    }
    Ok(())
}
async fn job_canceled(lib: &Library, id: &str) -> Result<bool> {
    let canceled: bool = sqlx::query_scalar("SELECT cancel_requested FROM edit_jobs WHERE id=?")
        .bind(id)
        .fetch_one(&lib.db)
        .await?;
    if canceled {
        sqlx::query(
            "UPDATE edit_jobs SET state='canceled' WHERE id=? AND state IN ('queued','running')",
        )
        .bind(id)
        .execute(&lib.db)
        .await?;
    }
    Ok(canceled)
}

async fn prepare(
    lib: &Library,
    job: &str,
    source: &Asset,
    content: Content,
    output: String,
    replace: bool,
) -> Result<()> {
    let required = (content.size as u64)
        .saturating_mul(source.locations.len() as u64)
        .saturating_add(128 * 1024 * 1024);
    if fs2::available_space(&*lib.root)? < required {
        return Err(Error::bad("剩余空间不足以准备全部编辑副本，未修改原件"));
    }
    let mut copies = Vec::new();
    let mut backups = Vec::new();
    for (index, location) in source.locations.iter().enumerate() {
        if file_hash(&lib.path(&location.path)?).await? != source.sha256 {
            return Err(Error::conflict("分组副本被外部修改，未发布编辑"));
        }
        let directory = lib.group_directory(location.group_id.as_deref()).await?;
        let destination = lib.destination(&directory, &content.name).await?;
        copies.push(Copy {
            staging: format!(".pimg/edits/{job}/{index}.part"),
            location: Location {
                group_id: location.group_id.clone(),
                path: destination,
            },
        });
        if replace {
            backups.push(Backup {
                source: location.path.clone(),
                archive: Location {
                    group_id: location.group_id.clone(),
                    path: format!(".pimg/versions/{job}/{index}-{}", source.name),
                },
            });
        }
    }
    if replace {
        fs::create_dir_all(lib.path(&format!(".pimg/versions/{job}"))?).await?;
        sync_directory(&lib.path(".pimg/versions")?)?;
    }
    let plan = Plan {
        asset_id: if replace {
            source.id.clone()
        } else {
            Uuid::new_v4().to_string()
        },
        replace,
        output,
        content,
        previous: Content::from(source),
        tags: source.tags_json.clone(),
        copies,
        backups,
    };
    let mut tx = lib.db.begin().await?;
    sqlx::query("INSERT INTO edit_operations(job_id,plan) VALUES (?,?)")
        .bind(job)
        .bind(serde_json::to_string(&plan).unwrap())
        .execute(&mut *tx)
        .await?;
    sqlx::query("UPDATE edit_jobs SET state='publishing' WHERE id=?")
        .bind(job)
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    Ok(())
}

impl Library {
    pub(crate) async fn recover_edits(&self) -> Result<()> {
        let rows: Vec<(String, String, String)> =
            sqlx::query_as("SELECT job_id,plan,phase FROM edit_operations ORDER BY rowid")
                .fetch_all(&self.db)
                .await?;
        for (job, json, phase) in rows {
            let plan: Plan = serde_json::from_str(&json)
                .map_err(|_| Error::conflict("编辑发布记录损坏，保留全部文件"))?;
            if plan.copies.is_empty() {
                return Err(Error::conflict("编辑结果必须保留至少一份文件"));
            }
            for backup in &plan.backups {
                let archive = self.path(&backup.archive.path)?;
                if !fs::try_exists(&archive).await? {
                    if file_hash(&self.path(&backup.source)?).await? != plan.previous.sha256 {
                        return Err(Error::conflict("旧版原件变化，停止发布"));
                    }
                    fs::hard_link(self.path(&backup.source)?, &archive).await?;
                    sync_directory(archive.parent().unwrap())?;
                }
                if file_hash(&archive).await? != plan.previous.sha256 {
                    return Err(Error::conflict("旧版备份校验失败，停止发布"));
                }
            }
            for copy in &plan.copies {
                let destination = self.path(&copy.location.path)?;
                if !fs::try_exists(&destination).await? {
                    self.copy_verified(&plan.output, &copy.staging, &plan.content.sha256)
                        .await?;
                    fs::hard_link(self.path(&copy.staging)?, &destination).await?;
                    sync_directory(destination.parent().unwrap())?;
                }
                if file_hash(&destination).await? != plan.content.sha256 {
                    return Err(Error::conflict("编辑目标存在不同内容，未覆盖文件"));
                }
            }
            if phase == "prepared" {
                let mut tx = self.db.begin().await?;
                let c = &plan.content;
                let first = &plan.copies[0].location;
                if plan.replace {
                    sqlx::query("INSERT INTO asset_versions(id,asset_id,content,locations) VALUES (?,?,?,?)")
                        .bind(&job).bind(&plan.asset_id).bind(serde_json::to_string(&plan.previous).unwrap())
                        .bind(serde_json::to_string(&plan.backups.iter().map(|b|&b.archive).collect::<Vec<_>>()).unwrap()).execute(&mut *tx).await?;
                    sqlx::query("UPDATE assets SET name=?,path=?,group_id=?,sha256=?,size=?,kind=?,mime=?,media_format=?,width=?,height=?,duration=?,version=version+1,thumbnail=CASE WHEN ?='audio' THEN 'unavailable' ELSE 'pending' END,probe_status='ready',media_error=NULL WHERE id=?")
                        .bind(&c.name).bind(&first.path).bind(&first.group_id).bind(&c.sha256).bind(c.size).bind(&c.kind).bind(&c.mime).bind(&c.media_format).bind(c.width).bind(c.height).bind(c.duration).bind(&c.kind).bind(&plan.asset_id).execute(&mut *tx).await?;
                } else {
                    sqlx::query("INSERT INTO assets(id,name,path,group_id,sha256,size,kind,mime,tags,media_format,width,height,duration,ready,version,probe_status,thumbnail) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,1,1,'ready',CASE WHEN ?='audio' THEN 'unavailable' ELSE 'pending' END)")
                        .bind(&plan.asset_id).bind(&c.name).bind(&first.path).bind(&first.group_id).bind(&c.sha256).bind(c.size).bind(&c.kind).bind(&c.mime).bind(&plan.tags).bind(&c.media_format).bind(c.width).bind(c.height).bind(c.duration).bind(&c.kind).execute(&mut *tx).await?;
                }
                sqlx::query("DELETE FROM asset_locations WHERE asset_id=?")
                    .bind(&plan.asset_id)
                    .execute(&mut *tx)
                    .await?;
                for copy in &plan.copies {
                    sqlx::query(
                        "INSERT INTO asset_locations(asset_id,group_id,path) VALUES (?,?,?)",
                    )
                    .bind(&plan.asset_id)
                    .bind(&copy.location.group_id)
                    .bind(&copy.location.path)
                    .execute(&mut *tx)
                    .await?;
                }
                sqlx::query("UPDATE edit_operations SET phase='committed' WHERE job_id=?")
                    .bind(&job)
                    .execute(&mut *tx)
                    .await?;
                tx.commit().await?;
            }
            for backup in &plan.backups {
                let source = self.path(&backup.source)?;
                if fs::try_exists(&source).await? {
                    if file_hash(&source).await? != plan.previous.sha256 {
                        return Err(Error::conflict("旧文件被外部修改，已保留"));
                    }
                    fs::remove_file(&source).await?;
                    sync_directory(source.parent().unwrap())?;
                }
            }
            if plan.replace {
                let _cache = self.cache.lock().await;
                crate::cache::invalidate(self, &plan.asset_id, &plan.previous.sha256).await?;
            }
            let asset = self.asset(&plan.asset_id).await?;
            let mut tx = self.db.begin().await?;
            sqlx::query("UPDATE edit_jobs SET state='complete',result=? WHERE id=?")
                .bind(serde_json::to_string(&asset).unwrap())
                .bind(&job)
                .execute(&mut *tx)
                .await?;
            sqlx::query("DELETE FROM edit_operations WHERE job_id=?")
                .bind(&job)
                .execute(&mut *tx)
                .await?;
            tx.commit().await?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn publication_conflict_preserves_sources_then_recovers_once_after_reopen() {
        let temp = tempfile::tempdir().unwrap();
        let lib = Library::open(temp.path()).await.unwrap();
        let id = Uuid::new_v4().to_string();
        let job = Uuid::new_v4().to_string();
        let source = "未分组/old.png";
        let bytes = include_bytes!("../tests/fixtures/sample.png");
        fs::write(lib.path(source).unwrap(), bytes).await.unwrap();
        let hash = file_hash(&lib.path(source).unwrap()).await.unwrap();
        sqlx::query("INSERT INTO assets(id,name,path,sha256,size,kind,mime,ready,version,probe_status) VALUES (?,'old.png',?,?,?,'image','image/png',1,1,'ready')")
            .bind(&id).bind(source).bind(hash).bind(bytes.len() as i64).execute(&lib.db).await.unwrap();
        sqlx::query("INSERT INTO asset_locations(asset_id,path) VALUES (?,?)")
            .bind(&id)
            .bind(source)
            .execute(&lib.db)
            .await
            .unwrap();
        sqlx::query("INSERT INTO edit_jobs(id,client_key,asset_id,request,state) VALUES (?,?,?,'{}','running')").bind(&job).bind(&job).bind(&id).execute(&lib.db).await.unwrap();
        fs::create_dir_all(lib.path(&format!(".pimg/edits/{job}")).unwrap())
            .await
            .unwrap();
        let output = format!(".pimg/edits/{job}/output.png");
        let modified = [bytes.as_slice(), b"modified"].concat();
        fs::write(lib.path(&output).unwrap(), &modified)
            .await
            .unwrap();
        let asset = lib.asset(&id).await.unwrap();
        let mut content = Content::from(&asset);
        content.sha256 = file_hash(&lib.path(&output).unwrap()).await.unwrap();
        content.size = modified.len() as i64;
        prepare(&lib, &job, &asset, content, output, true)
            .await
            .unwrap();
        let json: String = sqlx::query_scalar("SELECT plan FROM edit_operations WHERE job_id=?")
            .bind(&job)
            .fetch_one(&lib.db)
            .await
            .unwrap();
        let plan: Plan = serde_json::from_str(&json).unwrap();
        let destination = lib.path(&plan.copies[0].location.path).unwrap();
        fs::write(&destination, b"external conflict").await.unwrap();
        assert!(lib.recover_edits().await.is_err());
        assert_eq!(fs::read(lib.path(source).unwrap()).await.unwrap(), bytes);
        assert_eq!(fs::read(&destination).await.unwrap(), b"external conflict");
        assert_eq!(lib.asset(&id).await.unwrap().version, 1);
        // Only the test removes its injected conflicting file. Production recovery never overwrites it.
        fs::remove_file(&destination).await.unwrap();
        lib.db.close().await;
        drop(lib);
        let lib = Library::open(temp.path()).await.unwrap();
        assert_eq!(lib.asset(&id).await.unwrap().version, 2);
        assert!(!lib.path(source).unwrap().exists());
        assert_eq!(fs::read(&destination).await.unwrap(), modified);
        assert_eq!(
            fs::read(lib.path(&plan.backups[0].archive.path).unwrap())
                .await
                .unwrap(),
            bytes
        );
        assert_eq!(super::job(&lib, &job).await.unwrap().state, "complete");
        lib.recover_edits().await.unwrap();
        assert_eq!(lib.asset(&id).await.unwrap().version, 2);
    }
}
