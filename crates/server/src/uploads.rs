use crate::{
    error::{Error, Result},
    media,
    storage::{media_type, sync_directory, validate_name, Library},
    PreparedImport,
};
use axum::{
    body::{to_bytes, Body},
    extract::{Path, Query, State},
    http::StatusCode,
    Json,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use sqlx::FromRow;
use std::{
    io::SeekFrom,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    fs,
    io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt},
    time::timeout,
};
use uuid::Uuid;

pub const CHUNK_SIZE: usize = 4 * 1024 * 1024;
const LIFETIME: i64 = 7 * 24 * 60 * 60;
fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs() as i64
}
pub fn staging(id: &str) -> String {
    format!(".pimg/staging/upload-{id}.part")
}

#[derive(FromRow, Serialize)]
pub struct Upload {
    pub id: String,
    client_key: String,
    pub name: String,
    pub size: i64,
    pub group_id: Option<String>,
    #[serde(skip)]
    hashes: String,
    pub offset: i64,
    state: String,
    asset_id: Option<String>,
    duplicate: bool,
    group_added: bool,
    #[serde(skip)]
    result: Option<String>,
    expires_at: i64,
}

async fn lookup(lib: &Library, id: &str) -> Result<Upload> {
    Uuid::parse_str(id).map_err(|_| Error::missing())?;
    let item = sqlx::query_as::<_, Upload>("SELECT * FROM uploads WHERE id=?")
        .bind(id)
        .fetch_optional(&lib.db)
        .await?
        .ok_or_else(Error::missing)?;
    if item.state != "committing" && item.expires_at <= now() {
        return Err(Error(StatusCode::GONE, "上传任务已过期，请重新导入".into()));
    }
    Ok(item)
}
fn response(item: Upload) -> Result<Json<Value>> {
    let result: Option<Value> = item
        .result
        .as_deref()
        .map(serde_json::from_str)
        .transpose()
        .map_err(|_| Error::conflict("上传结果记录损坏"))?;
    let mut value = serde_json::to_value(item).unwrap();
    value["result"] = json!(result);
    value["chunk_size"] = json!(CHUNK_SIZE);
    Ok(Json(value))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct NewUpload {
    client_key: String,
    name: String,
    size: i64,
    group_id: Option<String>,
    hashes: Vec<String>,
}

pub async fn create(
    State(lib): State<Library>,
    Json(input): Json<NewUpload>,
) -> Result<Json<Value>> {
    Uuid::parse_str(&input.client_key).map_err(|_| Error::bad("上传请求标识无效"))?;
    let name = validate_name(&input.name)?;
    media_type(&name)?;
    if input.size <= 0 || input.size > crate::MAX_UPLOAD as i64 {
        return Err(Error::bad("上传文件必须大于零且不超过 2 GiB"));
    }
    if input.hashes.len() != (input.size as usize).div_ceil(CHUNK_SIZE)
        || input.hashes.iter().any(|h| {
            h.len() != 64
                || !h
                    .bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        })
    {
        return Err(Error::bad("分块校验清单无效"));
    }
    let hashes = serde_json::to_string(&input.hashes).unwrap();
    let _guard = lib.writer.lock().await;
    cleanup(&lib).await?;
    lib.group_directory(input.group_id.as_deref()).await?;
    let existing = sqlx::query_as::<_, Upload>("SELECT * FROM uploads WHERE client_key=?")
        .bind(&input.client_key)
        .fetch_optional(&lib.db)
        .await?;
    if let Some(item) = existing {
        if item.name != name
            || item.size != input.size
            || item.group_id != input.group_id
            || item.hashes != hashes
        {
            return Err(Error::conflict(
                "所选文件与原上传任务不一致，请选择原文件或新建导入",
            ));
        }
        return response(item);
    }
    let (count, bytes, records): (i64,i64,i64) = sqlx::query_as("SELECT COALESCE(SUM(state!='complete'),0),COALESCE(SUM(CASE WHEN state!='complete' THEN size ELSE 0 END),0),COUNT(*) FROM uploads").fetch_one(&lib.db).await?;
    if count >= 32 || bytes + input.size > 8 * 1024 * 1024 * 1024 || records >= 4096 {
        return Err(Error::bad(
            "上传任务额度已满，请先完成或取消未完成任务；完成记录保留 7 天",
        ));
    }
    let id = Uuid::new_v4().to_string();
    sqlx::query("INSERT INTO uploads(id,client_key,name,size,group_id,hashes,expires_at) VALUES (?,?,?,?,?,?,?)")
        .bind(&id).bind(input.client_key).bind(name).bind(input.size).bind(input.group_id).bind(hashes).bind(now()+LIFETIME).execute(&lib.db).await?;
    response(lookup(&lib, &id).await?)
}

pub async fn list(State(lib): State<Library>) -> Result<Json<Vec<Upload>>> {
    Ok(Json(sqlx::query_as("SELECT * FROM uploads WHERE state!='complete' AND (expires_at>? OR state='committing') ORDER BY expires_at LIMIT 32").bind(now()).fetch_all(&lib.db).await?))
}
pub async fn status(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Value>> {
    response(lookup(&lib, &id).await?)
}

#[derive(Deserialize)]
pub struct Offset {
    offset: i64,
}
pub async fn chunk(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Query(input): Query<Offset>,
    body: Body,
) -> Result<Json<Value>> {
    let _slot = lib.uploads.clone().try_acquire_owned().map_err(|_| {
        Error(
            StatusCode::TOO_MANY_REQUESTS,
            "已有两个上传请求正在处理，请稍后重试".into(),
        )
    })?;
    let bytes = timeout(Duration::from_secs(30), to_bytes(body, CHUNK_SIZE))
        .await
        .map_err(|_| Error::bad("分块上传超时，已确认进度保留"))?
        .map_err(|_| Error::bad("分块超过 4 MiB 或传输中断，已确认进度保留"))?;
    tokio::spawn(async move {
        let _slot = _slot;
        let _guard = lib.writer.lock().await;
        let item = lookup(&lib, &id).await?;
        if item.state != "uploading" {
            return Err(Error::conflict("此任务已开始入库，请查询上传结果"));
        }
        if input.offset < 0
            || input.offset >= item.size
            || input.offset % CHUNK_SIZE as i64 != 0
            || bytes.len() as i64 != (item.size - input.offset).min(CHUNK_SIZE as i64)
        {
            return Err(Error::bad("分块位置或长度无效"));
        }
        let hashes: Vec<String> =
            serde_json::from_str(&item.hashes).map_err(|_| Error::conflict("分块清单损坏"))?;
        if format!("{:x}", Sha256::digest(&bytes)) != hashes[input.offset as usize / CHUNK_SIZE] {
            return Err(Error::conflict("分块内容校验失败，已确认进度保留"));
        }
        if input.offset < item.offset {
            return response(item);
        }
        if input.offset != item.offset {
            return Err(Error::conflict("上传进度已变化，请查询后从已确认位置继续"));
        }
        if fs2::available_space(&*lib.root)? < bytes.len() as u64 + 128 * 1024 * 1024 {
            return Err(Error::bad("磁盘剩余空间不足，已确认进度保留"));
        }
        let path = lib.path(&staging(&id))?;
        let mut file = fs::OpenOptions::new()
            .create(true)
            .truncate(false)
            .write(true)
            .open(&path)
            .await?;
        if file.metadata().await?.len() < item.offset as u64 {
            return Err(Error::conflict(
                "已确认的暂存内容缺失，请取消任务后重新导入",
            ));
        }
        file.set_len(item.offset as u64).await?; // Discard a previous write whose acknowledgement never committed.
        file.seek(SeekFrom::Start(item.offset as u64)).await?;
        file.write_all(&bytes).await?;
        file.sync_all().await?;
        sync_directory(path.parent().unwrap())?;
        sqlx::query("UPDATE uploads SET offset=?,expires_at=? WHERE id=?")
            .bind(item.offset + bytes.len() as i64)
            .bind(now() + LIFETIME)
            .bind(&id)
            .execute(&lib.db)
            .await?;
        response(lookup(&lib, &id).await?)
    })
    .await
    .map_err(|_| Error::conflict("上传写入中断，请查询已确认进度"))?
}

pub async fn finish(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Value>> {
    let _slot = lib.uploads.clone().try_acquire_owned().map_err(|_| {
        Error(
            StatusCode::TOO_MANY_REQUESTS,
            "已有两个上传请求正在处理，请稍后重试".into(),
        )
    })?;
    tokio::spawn(async move {
        let _slot = _slot;
        let _media = lib
            .media
            .acquire()
            .await
            .map_err(|_| Error::bad("媒体处理服务已关闭"))?;
        let _guard = lib.writer.lock().await;
        lib.recover().await?;
        let item = lookup(&lib, &id).await?;
        if item.state == "complete" {
            return response(item);
        }
        if item.offset != item.size {
            return Err(Error::conflict("文件尚未上传完整"));
        }
        let relative = staging(&id);
        let path = lib.path(&relative)?;
        let mut file = fs::File::open(&path).await?;
        if file.metadata().await?.len() != item.size as u64 {
            return Err(Error::conflict("暂存文件长度异常，不能入库"));
        }
        let hashes: Vec<String> =
            serde_json::from_str(&item.hashes).map_err(|_| Error::conflict("分块清单损坏"))?;
        let mut buffer = vec![0; CHUNK_SIZE];
        let mut whole_hash = Sha256::new();
        for (index, hash) in hashes.iter().enumerate() {
            let len = (item.size as usize - index * CHUNK_SIZE).min(CHUNK_SIZE);
            file.read_exact(&mut buffer[..len]).await?;
            whole_hash.update(&buffer[..len]);
            if format!("{:x}", Sha256::digest(&buffer[..len])) != *hash {
                return Err(Error::conflict("暂存文件内容发生变化，请取消后重新上传"));
            }
        }
        drop(file);
        let metadata = media::probe(&path, &item.name).await?;
        let hash = format!("{:x}", whole_hash.finalize());
        let (kind, mime) = media_type(&item.name)?;
        crate::commit_import(
            &lib,
            PreparedImport {
                id: id.clone(),
                name: item.name,
                staging: relative,
                hash,
                size: item.size,
                kind,
                mime,
                metadata,
            },
            item.group_id.as_deref(),
            Some(&id),
        )
        .await?;
        response(lookup(&lib, &id).await?)
    })
    .await
    .map_err(|_| Error::conflict("上传入库中断，请查询完成结果"))?
}

pub async fn cancel(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Value>> {
    let _guard = lib.writer.lock().await;
    let item = lookup(&lib, &id).await?;
    if item.state != "uploading" {
        return Err(Error::conflict("已开始入库，不能取消；请查询完成结果"));
    }
    remove(&lib, &id).await?;
    Ok(Json(json!({"cancelled":true})))
}

async fn remove(lib: &Library, id: &str) -> Result<()> {
    let path = lib.path(&staging(id))?;
    if fs::try_exists(&path).await? {
        fs::remove_file(&path).await?;
        sync_directory(path.parent().unwrap())?;
    }
    sqlx::query("DELETE FROM uploads WHERE id=?")
        .bind(id)
        .execute(&lib.db)
        .await?;
    Ok(())
}

// Caller owns writer (or startup has not begun serving requests).
pub async fn cleanup(lib: &Library) -> Result<()> {
    let ids: Vec<String> =
        sqlx::query_scalar("SELECT id FROM uploads WHERE state!='committing' AND expires_at<=?")
            .bind(now())
            .fetch_all(&lib.db)
            .await?;
    for id in ids {
        remove(lib, &id).await?;
    }
    Ok(())
}

pub async fn recover(lib: &Library) -> Result<()> {
    let items = sqlx::query_as::<_, Upload>("SELECT * FROM uploads WHERE state='committing'")
        .fetch_all(&lib.db)
        .await?;
    for item in items {
        let asset_id = item
            .asset_id
            .as_deref()
            .ok_or_else(|| Error::conflict("上传提交记录缺少素材 ID"))?;
        let asset = lib.asset(asset_id).await?;
        if item.group_added {
            if let Some(group) = &item.group_id {
                if !asset.group_ids.contains(group) {
                    let mut groups = asset.group_ids.clone();
                    groups.push(group.clone());
                    lib.set_groups(&asset, groups, asset.tags_json.clone())
                        .await?;
                }
            }
        }
        let result = json!({"duplicate":item.duplicate,"group_added":item.group_added,"asset":lib.asset(asset_id).await?});
        sqlx::query("UPDATE uploads SET state='complete',result=?,expires_at=? WHERE id=?")
            .bind(result.to_string())
            .bind(now() + LIFETIME)
            .bind(&item.id)
            .execute(&lib.db)
            .await?;
        let path = lib.path(&staging(&item.id))?;
        if fs::try_exists(&path).await? {
            fs::remove_file(path).await?;
        }
    }
    Ok(())
}
