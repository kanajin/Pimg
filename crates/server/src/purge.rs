use crate::{
    error::{Error, Result},
    storage::{file_hash, sync_directory, Library, Location},
};
use axum::{
    extract::{Path, State},
    http::StatusCode,
    Json,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, BTreeSet},
    time::Duration,
};
use tokio::fs;
use uuid::Uuid;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Selection {
    #[serde(default)]
    all: bool,
    #[serde(default)]
    assets: Vec<Item>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Item {
    id: String,
    version: i64,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Confirmation {
    confirmation: String,
}

const SNAPSHOT: &str = "SELECT ?,a.id,a.version,a.name,a.size*(SELECT COUNT(*) FROM asset_locations l WHERE l.asset_id=a.id)+COALESCE((SELECT SUM(json_extract(v.content,'$.size')*json_array_length(v.locations)) FROM asset_versions v WHERE v.asset_id=a.id),0) FROM assets a WHERE a.ready=1 AND a.deleted_at IS NOT NULL";

pub async fn preview(
    State(lib): State<Library>,
    Json(input): Json<Selection>,
) -> Result<Json<Value>> {
    if (input.all && !input.assets.is_empty())
        || (!input.all && (input.assets.is_empty() || input.assets.len() > 120))
    {
        return Err(Error::bad("请选择 1–120 项，或选择清空整个回收站"));
    }
    let _guard = lib.writer.lock().await;
    lib.recover().await?;
    sqlx::query("DELETE FROM purge_batches WHERE (state='preview' AND created_at<unixepoch()-1800) OR (state='done' AND created_at<unixepoch()-604800)").execute(&lib.db).await?;
    let count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM purge_batches WHERE state='preview'")
        .fetch_one(&lib.db)
        .await?;
    if count >= 16 {
        return Err(Error::bad("待确认清单过多，请稍后重试；清单保留 30 分钟"));
    }
    let mut ids = BTreeMap::new();
    for item in input.assets {
        if ids
            .insert(item.id.clone(), item.version)
            .is_some_and(|v| v != item.version)
        {
            return Err(Error::bad("同一素材有不同版本，请刷新后重新选择"));
        }
        let asset = lib.asset_including_trash(&item.id).await?;
        if asset.deleted_at.is_none() || asset.version != item.version {
            return Err(Error::conflict("所选回收站素材已变化，请刷新后重新选择"));
        }
    }
    let id = Uuid::new_v4().to_string();
    let mut tx = lib.db.begin().await?;
    sqlx::query("INSERT INTO purge_batches(id,state) VALUES (?,'preview')")
        .bind(&id)
        .execute(&mut *tx)
        .await?;
    let insert =
        format!("INSERT INTO purge_items(batch_id,asset_id,version,name,bytes) {SNAPSHOT}");
    if input.all {
        sqlx::query(&insert).bind(&id).execute(&mut *tx).await?;
    } else {
        for asset_id in ids.keys() {
            sqlx::query(&format!("{insert} AND a.id=?"))
                .bind(&id)
                .bind(asset_id)
                .execute(&mut *tx)
                .await?;
        }
    }
    tx.commit().await?;
    status_value(&lib, &id).await.map(Json)
}

pub async fn status(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Value>> {
    status_value(&lib, &id).await.map(Json)
}
pub async fn discard(State(lib): State<Library>, Path(id): Path<String>) -> Result<Json<Value>> {
    let _guard = lib.writer.lock().await;
    let state: Option<String> = sqlx::query_scalar("SELECT state FROM purge_batches WHERE id=?")
        .bind(&id)
        .fetch_optional(&lib.db)
        .await?;
    if state.as_deref().is_some_and(|state| state != "preview") {
        return Err(Error::conflict("清理已经确认，无法取消；请查看清理记录"));
    }
    sqlx::query("DELETE FROM purge_batches WHERE id=? AND state='preview'")
        .bind(&id)
        .execute(&lib.db)
        .await?;
    Ok(Json(json!({"discarded":true})))
}
pub async fn list(State(lib): State<Library>) -> Result<Json<Value>> {
    let ids:Vec<String>=sqlx::query_scalar("SELECT id FROM purge_batches WHERE state!='preview' ORDER BY created_at DESC,rowid DESC LIMIT 16").fetch_all(&lib.db).await?;
    let mut items = Vec::new();
    for id in ids {
        items.push(status_value(&lib, &id).await?);
    }
    Ok(Json(json!(items)))
}
async fn status_value(lib: &Library, id: &str) -> Result<Value> {
    let (state, error): (String, Option<String>) =
        sqlx::query_as("SELECT state,error FROM purge_batches WHERE id=?")
            .bind(id)
            .fetch_optional(&lib.db)
            .await?
            .ok_or_else(Error::missing)?;
    let (total,deleted,failed,bytes):(i64,i64,i64,i64)=sqlx::query_as("SELECT COUNT(*),COALESCE(SUM(status='deleted'),0),COALESCE(SUM(status='failed'),0),COALESCE(SUM(bytes),0) FROM purge_items WHERE batch_id=?").bind(id).fetch_one(&lib.db).await?;
    let examples:Vec<(String,String,Option<String>)>=sqlx::query_as("SELECT name,status,error FROM purge_items WHERE batch_id=? ORDER BY status='failed' DESC,asset_id LIMIT 8").bind(id).fetch_all(&lib.db).await?;
    Ok(
        json!({"id":id,"state":state,"error":error,"total":total,"deleted":deleted,"failed":failed,"pending":total-deleted-failed,"bytes":bytes,"examples":examples.into_iter().map(|(name,status,error)|json!({"name":name,"status":status,"error":error})).collect::<Vec<_>>()}),
    )
}
pub async fn confirm(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Json(input): Json<Confirmation>,
) -> Result<(StatusCode, Json<Value>)> {
    if input.confirmation != "永久删除" {
        return Err(Error::bad("请输入“永久删除”确认不可恢复操作"));
    }
    let _guard = lib.writer.lock().await;
    let (state, expired): (String, bool) =
        sqlx::query_as("SELECT state,created_at<unixepoch()-1800 FROM purge_batches WHERE id=?")
            .bind(&id)
            .fetch_optional(&lib.db)
            .await?
            .ok_or_else(Error::missing)?;
    if state == "preview" && expired {
        return Err(Error::conflict("确认清单已过期，请重新查看回收站"));
    }
    let other: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM purge_batches WHERE state IN ('running','blocked') AND id<>?)",
    )
    .bind(&id)
    .fetch_one(&lib.db)
    .await?;
    if other && state != "done" {
        return Err(Error(
            StatusCode::TOO_MANY_REQUESTS,
            "已有永久删除任务，请先查看清理记录".into(),
        ));
    }
    if state == "preview" || state == "blocked" {
        sqlx::query("UPDATE purge_batches SET state='running',error=NULL WHERE id=?")
            .bind(&id)
            .execute(&lib.db)
            .await?;
    }
    Ok((StatusCode::ACCEPTED, Json(status_value(&lib, &id).await?)))
}

pub async fn run(lib: Library) {
    loop {
        if let Err(error) = next(&lib).await {
            eprintln!("purge worker: {}", error.1);
        }
        tokio::time::sleep(Duration::from_millis(300)).await;
    }
}
pub async fn next(lib: &Library) -> Result<()> {
    // Idle polling must not make user batches fail with a spurious busy response.
    let pending: bool =
        sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM purge_batches WHERE state='running')")
            .fetch_one(&lib.db)
            .await?;
    if !pending {
        return Ok(());
    }
    let Ok(_batch) = lib.batch.try_acquire() else {
        return Ok(());
    };
    let batch: Option<String> = sqlx::query_scalar(
        "SELECT id FROM purge_batches WHERE state='running' ORDER BY created_at,rowid LIMIT 1",
    )
    .fetch_optional(&lib.db)
    .await?;
    let Some(batch) = batch else {
        return Ok(());
    };
    // Wait for encoders to release their pinned files before permanently freeing content.
    let _media = lib.media.acquire().await.unwrap();
    let _writer = lib.writer.lock().await;
    let result:Result<()>=async {
        lib.recover().await?;
        let item:Option<(String,i64)>=sqlx::query_as("SELECT asset_id,version FROM purge_items WHERE batch_id=? AND status='pending' ORDER BY asset_id LIMIT 1").bind(&batch).fetch_optional(&lib.db).await?;
        if let Some((id,version))=item {
            match prepare(lib,&batch,&id,version).await {
                Ok(())=>lib.recover_purges().await?,
                Err(error)=>{
                    let journal:bool=sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM purge_operations WHERE asset_id=?)").bind(&id).fetch_one(&lib.db).await?;
                    if journal { return Err(error); }
                    sqlx::query("UPDATE purge_items SET status='failed',error=? WHERE batch_id=? AND asset_id=?").bind(error.1).bind(&batch).bind(&id).execute(&lib.db).await?;
                }
            }
        }
        sqlx::query("UPDATE purge_batches SET state='done' WHERE id=? AND NOT EXISTS(SELECT 1 FROM purge_items WHERE batch_id=? AND status='pending')").bind(&batch).bind(&batch).execute(&lib.db).await?;
        Ok(())
    }.await;
    if let Err(error) = result {
        sqlx::query("UPDATE purge_batches SET state='blocked',error=? WHERE id=?")
            .bind(
                error
                    .1
                    .replace("原件已保留", "已保留清理进度，部分文件可能已删除"),
            )
            .bind(batch)
            .execute(&lib.db)
            .await?;
    }
    Ok(())
}

#[derive(Serialize, Deserialize)]
struct File {
    path: String,
    hash: Option<String>,
}
#[derive(Serialize, Deserialize)]
struct Plan {
    files: Vec<File>,
    directories: BTreeSet<String>,
}

async fn directories(lib: &Library, id: &str) -> Result<BTreeSet<String>> {
    if Uuid::parse_str(id).is_err() {
        return Err(Error::conflict("素材标识无效，未永久删除"));
    }
    let mut dirs = BTreeSet::from([format!(".pimg/trash/{id}")]);
    for (table, parent) in [("asset_versions", "versions"), ("edit_jobs", "edits")] {
        let ids: Vec<String> =
            sqlx::query_scalar(&format!("SELECT id FROM {table} WHERE asset_id=?"))
                .bind(id)
                .fetch_all(&lib.db)
                .await?;
        for job in ids {
            if Uuid::parse_str(&job).is_err() {
                return Err(Error::conflict("历史记录标识无效，未永久删除"));
            }
            dirs.insert(format!(".pimg/{parent}/{job}"));
        }
    }
    Ok(dirs)
}
fn is_cache(path: &str, id: &str) -> bool {
    let Some(name) = path.strip_prefix(".pimg/cache/") else {
        return false;
    };
    if name == format!("{id}.source") || name == format!("{id}.tmp.jpg") {
        return true;
    }
    let Some(rest) = name.strip_prefix(&format!("{id}-")) else {
        return false;
    };
    let Some(hash) = rest
        .get(..64)
        .filter(|h| h.bytes().all(|v| v.is_ascii_hexdigit()))
    else {
        return false;
    };
    [
        crate::cache::path(id, hash),
        crate::cache::preview_path(id, hash),
        crate::cache::playback_path(id, hash),
    ]
    .iter()
    .any(|p| p == path)
}
fn validate_plan(plan: &Plan, id: &str, owned: &BTreeSet<String>) -> Result<()> {
    if &plan.directories != owned || plan.files.is_empty() {
        return Err(Error::conflict("永久删除文件清单不一致，已停止"));
    }
    let mut paths = BTreeSet::new();
    for file in &plan.files {
        let parent = std::path::Path::new(&file.path)
            .parent()
            .and_then(|p| p.to_str())
            .unwrap_or("");
        if !paths.insert(&file.path)
            || match &file.hash {
                Some(hash) => {
                    hash.len() != 64
                        || !hash.bytes().all(|v| v.is_ascii_hexdigit())
                        || !owned.contains(parent)
                        || parent.starts_with(".pimg/edits/")
                }
                None => !is_cache(&file.path, id),
            }
        {
            return Err(Error::conflict(
                "永久删除记录包含不属于该素材的路径，已停止",
            ));
        }
    }
    Ok(())
}
async fn check_file(lib: &Library, file: &File, allow_missing: bool) -> Result<bool> {
    let path = lib.path(&file.path)?;
    let metadata = match fs::symlink_metadata(&path).await {
        Ok(meta) => meta,
        Err(e)
            if e.kind() == std::io::ErrorKind::NotFound
                && (allow_missing || file.hash.is_none()) =>
        {
            return Ok(false)
        }
        Err(e) => return Err(e.into()),
    };
    if !metadata.is_file() {
        return Err(Error::conflict("待清理位置不是普通文件，已停止"));
    }
    if let Some(hash) = &file.hash {
        if file_hash(&path).await? != *hash {
            return Err(Error::conflict("待删除文件被外部修改，已停止并保留现场"));
        }
    }
    Ok(true)
}
async fn check_directories(lib: &Library, plan: &Plan) -> Result<()> {
    let files: BTreeSet<_> = plan.files.iter().map(|f| f.path.as_str()).collect();
    for dir in &plan.directories {
        let mut entries = match fs::read_dir(lib.path(dir)?).await {
            Ok(entries) => entries,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
            Err(e) => return Err(e.into()),
        };
        while let Some(entry) = entries.next_entry().await? {
            let relative = format!("{dir}/{}", entry.file_name().to_string_lossy());
            if !entry.file_type().await?.is_file() || !files.contains(relative.as_str()) {
                return Err(Error::conflict("待清理目录含未登记文件，请核对后重试"));
            }
        }
    }
    Ok(())
}
async fn prepare(lib: &Library, batch: &str, id: &str, version: i64) -> Result<()> {
    let asset = lib.asset_including_trash(id).await?;
    if asset.deleted_at.is_none() || asset.version != version {
        return Err(Error::conflict(
            "素材已还原或被修改，未永久删除，请重新确认",
        ));
    }
    let busy:bool=sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM edit_jobs j,json_tree(j.request) t WHERE j.state IN ('queued','running','publishing') AND t.key='asset_id' AND t.value=?) OR EXISTS(SELECT 1 FROM uploads WHERE asset_id=? AND state!='complete')").bind(id).bind(id).fetch_one(&lib.db).await?;
    if busy {
        return Err(Error::conflict(
            "仍有编辑或上传任务引用此素材，请先完成或取消任务",
        ));
    }
    let mut files = asset
        .locations
        .iter()
        .map(|l| File {
            path: l.path.clone(),
            hash: Some(asset.sha256.clone()),
        })
        .collect::<Vec<_>>();
    let rows: Vec<(String, String)> =
        sqlx::query_as("SELECT content,locations FROM asset_versions WHERE asset_id=?")
            .bind(id)
            .fetch_all(&lib.db)
            .await?;
    for (content, locations) in rows {
        let content: Value = serde_json::from_str(&content)
            .map_err(|_| Error::conflict("历史版本记录损坏，未永久删除"))?;
        let hash = content["sha256"]
            .as_str()
            .ok_or_else(|| Error::conflict("历史版本哈希缺失，未永久删除"))?;
        let locations: Vec<Location> = serde_json::from_str(&locations)
            .map_err(|_| Error::conflict("历史版本位置损坏，未永久删除"))?;
        files.extend(locations.into_iter().map(|l| File {
            path: l.path,
            hash: Some(hash.into()),
        }));
    }
    let mut entries = fs::read_dir(lib.path(".pimg/cache")?).await?;
    while let Some(entry) = entries.next_entry().await? {
        let path = format!(".pimg/cache/{}", entry.file_name().to_string_lossy());
        if is_cache(&path, id) {
            files.push(File { path, hash: None });
        }
    }
    let plan = Plan {
        files,
        directories: directories(lib, id).await?,
    };
    validate_plan(&plan, id, &plan.directories)?;
    check_directories(lib, &plan).await?;
    for file in &plan.files {
        check_file(lib, file, false).await?;
    }
    sqlx::query("INSERT INTO purge_operations(asset_id,batch_id,plan) VALUES (?,?,?)")
        .bind(id)
        .bind(batch)
        .bind(serde_json::to_string(&plan).unwrap())
        .execute(&lib.db)
        .await?;
    Ok(())
}

impl Library {
    // Caller owns writer; a durable, explicitly confirmed plan precedes the first unlink.
    pub(crate) async fn recover_purges(&self) -> Result<()> {
        let rows: Vec<(String, String, String)> =
            sqlx::query_as("SELECT asset_id,batch_id,plan FROM purge_operations ORDER BY rowid")
                .fetch_all(&self.db)
                .await?;
        for (id, batch, json) in rows {
            let result:Result<()>=async {
                let _cache=self.cache.lock().await;
                let plan:Plan=serde_json::from_str(&json).map_err(|_|Error::conflict("永久删除日志损坏，已停止"))?;
                validate_plan(&plan,&id,&directories(self,&id).await?)?;
                let authorized:bool=sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM purge_batches b JOIN purge_items i ON i.batch_id=b.id JOIN assets a ON a.id=i.asset_id WHERE b.id=? AND b.state IN ('running','blocked') AND i.asset_id=? AND i.status='pending' AND a.deleted_at IS NOT NULL AND a.version=i.version)").bind(&batch).bind(&id).fetch_one(&self.db).await?;
                if !authorized { return Err(Error::conflict("永久删除授权或素材版本不一致，已停止")); }
                check_directories(self,&plan).await?;
                for file in &plan.files { check_file(self,file,true).await?; }
                for file in &plan.files {
                    if check_file(self,file,true).await? {
                        let path=self.path(&file.path)?;
                        fs::remove_file(&path).await?;
                        sync_directory(path.parent().unwrap())?;
                    }
                }
                for dir in &plan.directories {
                    let path=self.path(dir)?;
                    match fs::remove_dir(&path).await { Ok(())=>{},Err(e) if e.kind()==std::io::ErrorKind::NotFound=>{},Err(e)=>return Err(e.into()) }
                    sync_directory(path.parent().unwrap())?;
                }
                let mut tx=self.db.begin().await?;
                for table in ["uploads","edit_jobs","asset_versions","asset_locations"] {
                    sqlx::query(&format!("DELETE FROM {table} WHERE asset_id=?")).bind(&id).execute(&mut *tx).await?;
                }
                sqlx::query("DELETE FROM assets WHERE id=?").bind(&id).execute(&mut *tx).await?;
                sqlx::query("UPDATE purge_items SET status='deleted',error=NULL WHERE batch_id=? AND asset_id=?").bind(&batch).bind(&id).execute(&mut *tx).await?;
                sqlx::query("DELETE FROM purge_operations WHERE asset_id=?").bind(&id).execute(&mut *tx).await?;
                tx.commit().await?;
                Ok(())
            }.await;
            result.map_err(|e| {
                Error(
                    e.0,
                    format!(
                        "永久删除未完成：{}",
                        e.1.replace("原件已保留", "已保留清理进度，部分文件可能已删除")
                    ),
                )
            })?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn idle_queue_check_does_not_reserve_batch_capacity() {
        use std::{
            future::Future,
            task::{Context, Waker},
        };
        let root = tempfile::tempdir().unwrap();
        let lib = Library::open(root.path()).await.unwrap();
        let mut connections = Vec::new();
        for _ in 0..lib.db.options().get_max_connections() {
            connections.push(lib.db.acquire().await.unwrap());
        }
        let mut check = Box::pin(next(&lib));
        assert!(check
            .as_mut()
            .poll(&mut Context::from_waker(Waker::noop()))
            .is_pending());
        let capacity = lib.batch.try_acquire();
        assert!(
            capacity.is_ok(),
            "checking an idle queue must not reject a user batch"
        );
        drop(capacity);
        drop(connections);
        check.await.unwrap();
    }
    async fn setup() -> (tempfile::TempDir, Library, String) {
        let root = tempfile::tempdir().unwrap();
        let lib = Library::open(root.path()).await.unwrap();
        let id = Uuid::new_v4().to_string();
        let dir = format!(".pimg/trash/{id}");
        let path = format!("{dir}/0-fixture.png");
        fs::create_dir(lib.path(&dir).unwrap()).await.unwrap();
        fs::write(lib.path(&path).unwrap(), b"kept").await.unwrap();
        let hash = file_hash(&lib.path(&path).unwrap()).await.unwrap();
        sqlx::query("INSERT INTO assets(id,name,path,sha256,size,kind,mime,ready,deleted_at) VALUES (?,'fixture.png',?,?,4,'image','image/png',1,'test')").bind(&id).bind(&path).bind(&hash).execute(&lib.db).await.unwrap();
        sqlx::query("INSERT INTO asset_locations(asset_id,path) VALUES (?,?)")
            .bind(&id)
            .bind(&path)
            .execute(&lib.db)
            .await
            .unwrap();
        sqlx::query("INSERT INTO trash_entries VALUES (?,?)")
            .bind(&id)
            .bind(json!([{"group_id":null,"path":"未分组/fixture.png"}]).to_string())
            .execute(&lib.db)
            .await
            .unwrap();
        let cache = crate::cache::path(&id, &hash);
        fs::write(lib.path(&cache).unwrap(), b"derived")
            .await
            .unwrap();
        sqlx::query("INSERT INTO thumbnail_cache(asset_id,path,bytes) VALUES (?,?,7)")
            .bind(&id)
            .bind(cache)
            .execute(&lib.db)
            .await
            .unwrap();
        (root, lib, id)
    }
    async fn batch(lib: &Library) -> String {
        let value = preview(
            State(lib.clone()),
            Json(Selection {
                all: true,
                assets: vec![],
            }),
        )
        .await
        .unwrap()
        .0;
        let id = value["id"].as_str().unwrap().to_owned();
        let (status, confirmed) = confirm(
            State(lib.clone()),
            Path(id.clone()),
            Json(Confirmation {
                confirmation: "永久删除".into(),
            }),
        )
        .await
        .unwrap();
        assert_eq!(status, StatusCode::ACCEPTED);
        assert_eq!(confirmed.0["state"], "running");
        id
    }
    #[tokio::test]
    async fn preview_cancellation_releases_capacity_without_revoking_confirmed_work() {
        let (_root, lib, id) = setup().await;
        for _ in 0..18 {
            let draft = preview(
                State(lib.clone()),
                Json(Selection {
                    all: true,
                    assets: vec![],
                }),
            )
            .await
            .unwrap()
            .0;
            let draft_id = draft["id"].as_str().unwrap().to_owned();
            assert_eq!(
                discard(State(lib.clone()), Path(draft_id.clone()))
                    .await
                    .unwrap()
                    .0["discarded"],
                true
            );
            assert_eq!(
                discard(State(lib.clone()), Path(draft_id.clone()))
                    .await
                    .unwrap()
                    .0["discarded"],
                true
            );
            assert!(status_value(&lib, &draft_id).await.is_err());
        }
        assert!(lib.asset_including_trash(&id).await.is_ok());
        let confirmed = batch(&lib).await;
        assert!(discard(State(lib.clone()), Path(confirmed.clone()))
            .await
            .is_err());
        next(&lib).await.unwrap();
        assert_eq!(status_value(&lib, &confirmed).await.unwrap()["deleted"], 1);
    }
    #[tokio::test]
    async fn purge_recovers_before_unlink_after_unlink_and_after_directory_removal() {
        for stage in 0..3 {
            let (root, lib, id) = setup().await;
            let batch = batch(&lib).await;
            prepare(&lib, &batch, &id, 0).await.unwrap();
            if stage >= 1 {
                fs::remove_file(
                    lib.path(&format!(".pimg/trash/{id}/0-fixture.png"))
                        .unwrap(),
                )
                .await
                .unwrap();
            }
            if stage == 2 {
                fs::remove_dir(lib.path(&format!(".pimg/trash/{id}")).unwrap())
                    .await
                    .unwrap();
            }
            lib.db.close().await;
            drop(lib);
            let lib = Library::open(root.path()).await.unwrap();
            assert!(lib.asset_including_trash(&id).await.is_err());
            assert!(!lib.path(&format!(".pimg/trash/{id}")).unwrap().exists());
            assert_eq!(crate::cache::bytes(&lib).await.unwrap(), 0);
            next(&lib).await.unwrap();
            let state = status_value(&lib, &batch).await.unwrap();
            assert_eq!(state["state"], "done");
            assert_eq!(state["deleted"], 1);
            lib.recover().await.unwrap();
        }
    }
    #[tokio::test]
    async fn purge_conflict_and_tampered_plan_preserve_foreign_content() {
        let (_root, lib, id) = setup().await;
        let batch = batch(&lib).await;
        prepare(&lib, &batch, &id, 0).await.unwrap();
        let original: String =
            sqlx::query_scalar("SELECT plan FROM purge_operations WHERE asset_id=?")
                .bind(&id)
                .fetch_one(&lib.db)
                .await
                .unwrap();
        let mut plan: Plan = serde_json::from_str(&original).unwrap();
        plan.files[0].path = "未分组/foreign.png".into();
        fs::write(lib.path("未分组/foreign.png").unwrap(), b"foreign")
            .await
            .unwrap();
        sqlx::query("UPDATE purge_operations SET plan=? WHERE asset_id=?")
            .bind(serde_json::to_string(&plan).unwrap())
            .bind(&id)
            .execute(&lib.db)
            .await
            .unwrap();
        assert!(lib.recover().await.is_err());
        assert_eq!(
            fs::read(lib.path("未分组/foreign.png").unwrap())
                .await
                .unwrap(),
            b"foreign"
        );
        sqlx::query("UPDATE purge_operations SET plan=? WHERE asset_id=?")
            .bind(original)
            .bind(&id)
            .execute(&lib.db)
            .await
            .unwrap();
        let path = lib
            .path(&format!(".pimg/trash/{id}/0-fixture.png"))
            .unwrap();
        fs::write(&path, b"changed").await.unwrap();
        assert!(lib.recover().await.is_err());
        assert_eq!(fs::read(&path).await.unwrap(), b"changed");
        assert_eq!(crate::cache::bytes(&lib).await.unwrap(), 7);
        fs::write(&path, b"kept").await.unwrap();
        lib.recover().await.unwrap();
        assert!(lib.asset_including_trash(&id).await.is_err());
    }
    #[tokio::test]
    async fn purge_rejects_expired_or_ambiguous_confirmation_and_resumes_confirmed_queue() {
        let (root, lib, id) = setup().await;
        assert!(preview(
            State(lib.clone()),
            Json(Selection {
                all: true,
                assets: vec![Item {
                    id: id.clone(),
                    version: 0
                }]
            })
        )
        .await
        .is_err());
        let stale = preview(
            State(lib.clone()),
            Json(Selection {
                all: true,
                assets: vec![],
            }),
        )
        .await
        .unwrap()
        .0;
        sqlx::query("UPDATE purge_batches SET created_at=0 WHERE id=?")
            .bind(stale["id"].as_str().unwrap())
            .execute(&lib.db)
            .await
            .unwrap();
        assert!(confirm(
            State(lib.clone()),
            Path(stale["id"].as_str().unwrap().into()),
            Json(Confirmation {
                confirmation: "永久删除".into()
            })
        )
        .await
        .is_err());
        let batch = batch(&lib).await;
        lib.db.close().await;
        drop(lib);
        let lib = Library::open(root.path()).await.unwrap();
        assert!(lib.asset_including_trash(&id).await.is_ok());
        next(&lib).await.unwrap();
        assert_eq!(status_value(&lib, &batch).await.unwrap()["deleted"], 1);
    }
}
