use crate::{
    error::{Error, Result},
    storage::{file_hash, sync_directory, Asset, Library, Location},
};
use axum::{extract::State, http::StatusCode, Json};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::fs;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Batch {
    assets: Vec<VersionedId>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct VersionedId {
    id: String,
    version: i64,
}

#[derive(Serialize, Deserialize)]
struct Move {
    source: String,
    destination: Location,
}

#[derive(Serialize, Deserialize)]
struct Plan {
    restore: bool,
    sha256: String,
    original: Vec<Location>,
    moves: Vec<Move>,
}

pub async fn delete(State(lib): State<Library>, Json(input): Json<Batch>) -> Result<Json<Value>> {
    apply(lib, input, false).await
}

pub async fn restore(State(lib): State<Library>, Json(input): Json<Batch>) -> Result<Json<Value>> {
    apply(lib, input, true).await
}

async fn apply(lib: Library, input: Batch, restore: bool) -> Result<Json<Value>> {
    if input.assets.is_empty() || input.assets.len() > 120 {
        return Err(Error::bad("每次请选择 1–120 个素材"));
    }
    let slot = lib.batch.clone().try_acquire_owned().map_err(|_| {
        Error(
            StatusCode::TOO_MANY_REQUESTS,
            "已有批量操作正在进行，请稍后重试".into(),
        )
    })?;
    tokio::spawn(async move {
        let _slot = slot;
        let _guard = lib.writer.lock().await;
        let mut items = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for item in input.assets {
            if !seen.insert(item.id.clone()) { continue; }
            let result: Result<Value> = async {
                lib.recover().await?;
                let asset = lib.asset_including_trash(&item.id).await?;
                if restore == asset.deleted_at.is_none() {
                    return Ok(json!({"id":item.id,"status":"unchanged","asset":asset}));
                }
                if asset.version != item.version {
                    return Err(Error::conflict("素材已被修改，请刷新后再操作"));
                }
                lib.trash_asset(&asset, restore).await?;
                Ok(json!({"id":item.id,"status":"done","asset":lib.asset_including_trash(&item.id).await?}))
            }.await;
            items.push(match result {
                Ok(item) => item,
                Err(error) => json!({"id":item.id,"status":"failed","error":error.1}),
            });
        }
        Ok(Json(json!({"items":items})))
    }).await.map_err(|_| Error::conflict("回收站操作中断，请刷新后检查结果"))?
}

impl Library {
    pub(crate) async fn asset_including_trash(&self, id: &str) -> Result<Asset> {
        let asset = sqlx::query_as::<_, Asset>("SELECT * FROM assets WHERE id=? AND ready=1")
            .bind(id)
            .fetch_optional(&self.db)
            .await?
            .ok_or_else(Error::missing)?
            .decoded()?;
        Ok(self.hydrate(vec![asset]).await?.remove(0))
    }

    async fn trash_asset(&self, asset: &Asset, restore: bool) -> Result<()> {
        let original: Vec<Location> = if restore {
            let json: String =
                sqlx::query_scalar("SELECT locations FROM trash_entries WHERE asset_id=?")
                    .bind(&asset.id)
                    .fetch_one(&self.db)
                    .await?;
            serde_json::from_str(&json)
                .map_err(|_| Error::conflict("原分组记录损坏，已保留回收站文件"))?
        } else {
            asset.locations.clone()
        };
        if original.is_empty() || original.len() != asset.locations.len() {
            return Err(Error::conflict("文件位置记录不完整，已停止操作"));
        }
        let mut moves = Vec::new();
        for (index, location) in asset.locations.iter().enumerate() {
            if file_hash(&self.path(&location.path)?).await? != asset.sha256 {
                return Err(Error::conflict(
                    "副本被外部修改，已保留所有文件，请检查后重试",
                ));
            }
            let destination = if restore {
                let previous = original
                    .iter()
                    .find(|old| old.group_id == location.group_id)
                    .ok_or_else(|| Error::conflict("原分组记录不完整"))?;
                let directory = self.group_directory(previous.group_id.as_deref()).await?;
                let name = std::path::Path::new(&previous.path)
                    .file_name()
                    .and_then(|s| s.to_str())
                    .ok_or_else(|| Error::conflict("原文件名无效"))?;
                self.destination(&directory, name).await?
            } else {
                format!(".pimg/trash/{}/{index}-{}", asset.id, asset.name)
            };
            moves.push(Move {
                source: location.path.clone(),
                destination: Location {
                    group_id: location.group_id.clone(),
                    path: destination,
                },
            });
        }
        if !restore {
            let directory = self.path(&format!(".pimg/trash/{}", asset.id))?;
            fs::create_dir_all(&directory).await?;
            sync_directory(directory.parent().unwrap())?;
        }
        let plan = Plan {
            restore,
            sha256: asset.sha256.clone(),
            original,
            moves,
        };
        sqlx::query("INSERT INTO trash_operations(asset_id,plan) VALUES (?,?)")
            .bind(&asset.id)
            .bind(serde_json::to_string(&plan).unwrap())
            .execute(&self.db)
            .await?;
        self.recover_trash().await
    }

    pub(crate) async fn recover_trash(&self) -> Result<()> {
        let rows: Vec<(String, String, String)> =
            sqlx::query_as("SELECT asset_id,plan,phase FROM trash_operations ORDER BY rowid")
                .fetch_all(&self.db)
                .await?;
        for (id, json, phase) in rows {
            let plan: Plan = serde_json::from_str(&json)
                .map_err(|_| Error::conflict("回收站操作记录损坏，已保留现场"))?;
            if plan.moves.is_empty() {
                return Err(Error::conflict("回收站操作不能丢弃全部位置"));
            }
            for item in &plan.moves {
                let source = self.path(&item.source)?;
                let destination = self.path(&item.destination.path)?;
                if !fs::try_exists(&destination).await? {
                    if file_hash(&source).await? != plan.sha256 {
                        return Err(Error::conflict("回收站源文件发生变化，停止恢复"));
                    }
                    // No-clobber publication of the same copy; the source link is removed only after commit.
                    fs::hard_link(&source, &destination).await?;
                    sync_directory(destination.parent().unwrap())?;
                }
                if file_hash(&destination).await? != plan.sha256 {
                    return Err(Error::conflict("回收站目标存在不同内容，未覆盖或删除文件"));
                }
            }
            if phase == "prepared" {
                let mut tx = self.db.begin().await?;
                sqlx::query("DELETE FROM asset_locations WHERE asset_id=?")
                    .bind(&id)
                    .execute(&mut *tx)
                    .await?;
                for item in &plan.moves {
                    sqlx::query(
                        "INSERT INTO asset_locations(asset_id,group_id,path) VALUES (?,?,?)",
                    )
                    .bind(&id)
                    .bind(&item.destination.group_id)
                    .bind(&item.destination.path)
                    .execute(&mut *tx)
                    .await?;
                }
                sqlx::query("UPDATE assets SET path=?,group_id=?,deleted_at=CASE WHEN ? THEN NULL ELSE strftime('%Y-%m-%dT%H:%M:%fZ','now') END,version=version+1 WHERE id=?")
                    .bind(&plan.moves[0].destination.path).bind(&plan.moves[0].destination.group_id).bind(plan.restore).bind(&id).execute(&mut *tx).await?;
                if plan.restore {
                    sqlx::query("DELETE FROM trash_entries WHERE asset_id=?")
                        .bind(&id)
                        .execute(&mut *tx)
                        .await?;
                } else {
                    sqlx::query("INSERT INTO trash_entries(asset_id,locations) VALUES (?,?)")
                        .bind(&id)
                        .bind(serde_json::to_string(&plan.original).unwrap())
                        .execute(&mut *tx)
                        .await?;
                }
                sqlx::query("UPDATE trash_operations SET phase='committed' WHERE asset_id=?")
                    .bind(&id)
                    .execute(&mut *tx)
                    .await?;
                tx.commit().await?;
            }
            for item in &plan.moves {
                if plan
                    .moves
                    .iter()
                    .any(|other| other.destination.path == item.source)
                {
                    return Err(Error::conflict("操作记录试图移除保留位置，已停止"));
                }
                let source = self.path(&item.source)?;
                if fs::try_exists(&source).await? {
                    if file_hash(&source).await? != plan.sha256 {
                        return Err(Error::conflict("源文件发生外部变化，已保留"));
                    }
                    fs::remove_file(&source).await?;
                    sync_directory(source.parent().unwrap())?;
                }
            }
            sqlx::query("DELETE FROM trash_operations WHERE asset_id=?")
                .bind(&id)
                .execute(&self.db)
                .await?;
            if plan.restore {
                // Remove only an empty managed directory, never unknown external files.
                let _ = fs::remove_dir(self.path(&format!(".pimg/trash/{id}"))?).await;
            }
        }
        Ok(())
    }
}
