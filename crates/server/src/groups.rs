use crate::{
    error::{Error, Result},
    storage::{file_hash, sync_directory, Asset, Library, Location},
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sqlx::{FromRow, QueryBuilder, Sqlite};
use std::collections::HashMap;
use tokio::{
    fs,
    io::{AsyncReadExt, AsyncWriteExt},
};
use uuid::Uuid;

#[derive(Serialize, Deserialize)]
struct CopyFile {
    destination: String,
    staging: String,
}

#[derive(Serialize, Deserialize)]
struct Plan {
    source: String,
    sha256: String,
    locations: Vec<Location>,
    copies: Vec<CopyFile>,
    remove: Vec<String>,
    tags: String,
    #[serde(default)]
    trash_original: Option<Vec<Location>>,
}

#[derive(FromRow)]
struct Row {
    asset_id: String,
    group_id: Option<String>,
    path: String,
}

impl Library {
    pub async fn hydrate(&self, mut assets: Vec<Asset>) -> Result<Vec<Asset>> {
        if assets.is_empty() {
            return Ok(assets);
        }
        let mut query = QueryBuilder::<Sqlite>::new(
            "SELECT asset_id, group_id, path FROM asset_locations WHERE asset_id IN (",
        );
        let mut separated = query.separated(",");
        for asset in &assets {
            separated.push_bind(&asset.id);
        }
        query.push(") ORDER BY group_id, path");
        let rows = query.build_query_as::<Row>().fetch_all(&self.db).await?;
        let mut locations: HashMap<String, Vec<Location>> = HashMap::new();
        for row in rows {
            locations.entry(row.asset_id).or_default().push(Location {
                group_id: row.group_id,
                path: row.path,
            });
        }
        for asset in &mut assets {
            asset.locations = locations.remove(&asset.id).unwrap_or_default();
            asset.group_ids = asset
                .locations
                .iter()
                .filter_map(|location| location.group_id.clone())
                .collect();
        }
        Ok(assets)
    }

    // Caller owns writer. The durable plan is created before publishing any file.
    pub async fn set_groups(
        &self,
        asset: &Asset,
        mut groups: Vec<String>,
        tags: String,
    ) -> Result<()> {
        if groups.len() > 32 {
            return Err(Error::bad("单个素材最多加入 32 个分组"));
        }
        groups.sort();
        groups.dedup();
        if groups == asset.group_ids {
            if tags != asset.tags_json {
                sqlx::query("UPDATE assets SET tags=?, version=version+1 WHERE id=?")
                    .bind(tags)
                    .bind(&asset.id)
                    .execute(&self.db)
                    .await?;
            }
            return Ok(());
        }
        let desired: Vec<Option<String>> = if groups.is_empty() {
            vec![None]
        } else {
            groups.into_iter().map(Some).collect()
        };
        let mut locations = Vec::new();
        let mut copies = Vec::new();
        for group_id in desired {
            let directory = self.group_directory(group_id.as_deref()).await?;
            if let Some(existing) = asset
                .locations
                .iter()
                .find(|location| location.group_id == group_id)
            {
                locations.push(existing.clone());
            } else {
                let destination = self.destination(&directory, &asset.name).await?;
                copies.push(CopyFile {
                    destination: destination.clone(),
                    staging: format!(".pimg/staging/{}.part", Uuid::new_v4()),
                });
                locations.push(Location {
                    group_id,
                    path: destination,
                });
            }
        }
        let required = (asset.size as u64)
            .saturating_mul(copies.len() as u64)
            .saturating_add(128 * 1024 * 1024);
        if !copies.is_empty() && fs2::available_space(&*self.root)? < required {
            return Err(Error::bad("剩余空间不足以准备新分组副本，未修改分组"));
        }
        for location in &asset.locations {
            self.verify(&location.path, &asset.sha256).await?;
        }
        let remove = asset
            .locations
            .iter()
            .filter(|old| !locations.iter().any(|new| new.path == old.path))
            .map(|old| old.path.clone())
            .collect();
        let plan = Plan {
            source: asset.path.clone(),
            sha256: asset.sha256.clone(),
            locations,
            copies,
            remove,
            tags,
            trash_original: None,
        };
        sqlx::query("INSERT INTO membership_operations(asset_id,plan) VALUES (?,?)")
            .bind(&asset.id)
            .bind(serde_json::to_string(&plan).unwrap())
            .execute(&self.db)
            .await?;
        self.recover_memberships().await
    }

    pub(crate) async fn recover_memberships(&self) -> Result<()> {
        let operations: Vec<(String, String, String)> =
            sqlx::query_as("SELECT asset_id,plan,phase FROM membership_operations ORDER BY rowid")
                .fetch_all(&self.db)
                .await?;
        for (id, json, phase) in operations {
            let plan: Plan = serde_json::from_str(&json)
                .map_err(|_| Error::conflict("分组操作记录损坏，已停止以保留原件"))?;
            if plan.locations.is_empty() {
                return Err(Error::conflict("操作必须保留至少一份文件"));
            }
            for copy in &plan.copies {
                if !copy.staging.starts_with(".pimg/staging/") || !copy.staging.ends_with(".part") {
                    return Err(Error::conflict("临时文件记录无效"));
                }
                let destination = self.path(&copy.destination)?;
                let staging = self.path(&copy.staging)?;
                if !fs::try_exists(&destination).await? {
                    let source = if fs::try_exists(self.path(&plan.source)?).await? {
                        plan.source.as_str()
                    } else {
                        plan.locations
                            .iter()
                            .find(|location| self.path(&location.path).is_ok_and(|p| p.is_file()))
                            .map(|l| l.path.as_str())
                            .ok_or_else(|| Error::conflict("无法找到完整原件，停止恢复"))?
                    };
                    self.copy_verified(source, &copy.staging, &plan.sha256)
                        .await?;
                    // This link only publishes the newly copied inode. Other group copies are independent.
                    fs::hard_link(&staging, &destination).await?;
                    sync_directory(destination.parent().unwrap())?;
                }
            }
            // Verify all destinations even after a previous metadata commit, before removing any source.
            for location in &plan.locations {
                self.verify(&location.path, &plan.sha256).await?;
            }
            if phase == "prepared" {
                let mut tx = self.db.begin().await?;
                sqlx::query("DELETE FROM asset_locations WHERE asset_id=?")
                    .bind(&id)
                    .execute(&mut *tx)
                    .await?;
                for location in &plan.locations {
                    sqlx::query(
                        "INSERT INTO asset_locations(asset_id,group_id,path) VALUES (?,?,?)",
                    )
                    .bind(&id)
                    .bind(&location.group_id)
                    .bind(&location.path)
                    .execute(&mut *tx)
                    .await?;
                }
                sqlx::query(
                    "UPDATE assets SET path=?, group_id=?, tags=?, version=version+1 WHERE id=?",
                )
                .bind(&plan.locations[0].path)
                .bind(&plan.locations[0].group_id)
                .bind(&plan.tags)
                .bind(&id)
                .execute(&mut *tx)
                .await?;
                if let Some(original) = &plan.trash_original {
                    sqlx::query("UPDATE trash_entries SET locations=? WHERE asset_id=?")
                        .bind(serde_json::to_string(original).unwrap())
                        .bind(&id)
                        .execute(&mut *tx)
                        .await?;
                }
                sqlx::query("UPDATE membership_operations SET phase='committed' WHERE asset_id=?")
                    .bind(&id)
                    .execute(&mut *tx)
                    .await?;
                tx.commit().await?;
            }
            for relative in &plan.remove {
                if plan.locations.iter().any(|l| l.path == *relative) {
                    return Err(Error::conflict("操作记录试图清理保留文件，已停止"));
                }
                let path = self.path(relative)?;
                if fs::try_exists(&path).await? {
                    self.verify(relative, &plan.sha256).await?;
                    fs::remove_file(&path).await?;
                    sync_directory(path.parent().unwrap())?;
                }
            }
            for copy in &plan.copies {
                let staging = self.path(&copy.staging)?;
                if fs::try_exists(&staging).await? {
                    fs::remove_file(staging).await?;
                }
            }
            sqlx::query("DELETE FROM membership_operations WHERE asset_id=?")
                .bind(id)
                .execute(&self.db)
                .await?;
        }
        Ok(())
    }

    pub(crate) async fn verify(&self, relative: &str, expected: &str) -> Result<()> {
        if file_hash(&self.path(relative)?).await? != expected {
            return Err(Error::conflict(
                "分组副本内容与索引不一致，未覆盖或删除，请检查外部修改",
            ));
        }
        Ok(())
    }

    pub(crate) async fn detach_trashed_group(&self, asset: &Asset, group: &str) -> Result<()> {
        let json: String =
            sqlx::query_scalar("SELECT locations FROM trash_entries WHERE asset_id=?")
                .bind(&asset.id)
                .fetch_one(&self.db)
                .await?;
        let mut original: Vec<Location> = serde_json::from_str(&json)
            .map_err(|_| Error::conflict("回收站原分组记录损坏，已保留文件"))?;
        if asset.deleted_at.is_none()
            || original.len() != asset.locations.len()
            || original
                .iter()
                .map(|l| &l.group_id)
                .collect::<std::collections::HashSet<_>>()
                != asset
                    .locations
                    .iter()
                    .map(|l| &l.group_id)
                    .collect::<std::collections::HashSet<_>>()
        {
            return Err(Error::conflict("回收站文件位置不一致，已保留文件"));
        }
        let mut locations = asset.locations.clone();
        let mut remove = Vec::new();
        if locations.len() == 1 {
            locations[0].group_id = None;
            let filename = std::path::Path::new(&original[0].path)
                .file_name()
                .and_then(|v| v.to_str())
                .ok_or_else(|| Error::conflict("回收站原文件名无效"))?;
            original[0] = Location {
                group_id: None,
                path: format!("未分组/{filename}"),
            };
        } else {
            locations.retain(|location| {
                if location.group_id.as_deref() == Some(group) {
                    remove.push(location.path.clone());
                    false
                } else {
                    true
                }
            });
            original.retain(|location| location.group_id.as_deref() != Some(group));
        }
        for location in &asset.locations {
            self.verify(&location.path, &asset.sha256).await?;
        }
        let plan = Plan {
            source: asset.path.clone(),
            sha256: asset.sha256.clone(),
            locations,
            copies: Vec::new(),
            remove,
            tags: asset.tags_json.clone(),
            trash_original: Some(original),
        };
        sqlx::query("INSERT INTO membership_operations(asset_id,plan) VALUES (?,?)")
            .bind(&asset.id)
            .bind(serde_json::to_string(&plan).unwrap())
            .execute(&self.db)
            .await?;
        self.recover_memberships().await
    }

    pub(crate) async fn copy_verified(
        &self,
        source: &str,
        staging: &str,
        expected: &str,
    ) -> Result<()> {
        let mut input = fs::File::open(self.path(source)?).await?;
        let mut output = fs::OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .open(self.path(staging)?)
            .await?;
        let mut buffer = vec![0; 64 * 1024];
        let mut hash = Sha256::new();
        loop {
            let count = input.read(&mut buffer).await?;
            if count == 0 {
                break;
            }
            output.write_all(&buffer[..count]).await?;
            hash.update(&buffer[..count]);
        }
        output.sync_all().await?;
        if format!("{:x}", hash.finalize()) != expected {
            return Err(Error::conflict("复制期间源文件发生变化，原件已保留"));
        }
        Ok(())
    }
}
