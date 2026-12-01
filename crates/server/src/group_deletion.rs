use crate::{
    error::{Error, Result},
    group_names::{check_contents, identity},
    storage::{sync_directory, validate_name, Library},
};
use axum::{
    extract::{Path, State},
    Json,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::fs;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Delete {
    expected_name: String,
}

#[derive(Serialize, Deserialize)]
struct Plan {
    directory: String,
    identity: (u64, u64),
}

pub(crate) async fn delete(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Json(input): Json<Delete>,
) -> Result<Json<Value>> {
    tokio::spawn(async move {
        let _guard = lib.writer.lock().await;
        lib.recover().await?;
        let directory: Option<String> =
            sqlx::query_scalar("SELECT directory FROM groups WHERE id=?")
                .bind(&id)
                .fetch_optional(&lib.db)
                .await?;
        let Some(directory) = directory else {
            return Ok(Json(json!({"id":id,"status":"unchanged"})));
        };
        if directory != input.expected_name {
            return Err(Error::conflict("分组名称已变化，请刷新后再确认删除"));
        }
        ensure_no_uploads(&lib, &id).await?;
        check_contents(&lib, &id, &directory, &directory).await?;
        let ids: Vec<String> = sqlx::query_scalar(
            "SELECT asset_id FROM asset_locations WHERE group_id=? ORDER BY asset_id",
        )
        .bind(&id)
        .fetch_all(&lib.db)
        .await?;
        let mut required = 0u64;
        for asset_id in ids {
            let asset = lib.asset_including_trash(&asset_id).await?;
            for location in &asset.locations {
                if !fs::symlink_metadata(lib.path(&location.path)?)
                    .await?
                    .is_file()
                {
                    return Err(Error::conflict("素材原件不是普通文件，未删除分组"));
                }
                lib.verify(&location.path, &asset.sha256).await?;
            }
            if asset.deleted_at.is_none() && asset.locations.len() == 1 {
                required = required.saturating_add(asset.size as u64);
            }
        }
        if required > 0
            && fs2::available_space(&*lib.root)? < required.saturating_add(128 * 1024 * 1024)
        {
            return Err(Error::bad(
                "剩余空间不足以将最后一份素材安全转入未分组，未删除分组",
            ));
        }
        let plan = Plan {
            identity: identity(&lib.path(&directory)?)?.ok_or_else(Error::missing)?,
            directory,
        };
        sqlx::query("INSERT INTO group_deletion_operations(group_id,plan) VALUES (?,?)")
            .bind(&id)
            .bind(serde_json::to_string(&plan).unwrap())
            .execute(&lib.db)
            .await?;
        lib.recover_group_deletions().await?;
        Ok(Json(json!({"id":id,"status":"deleted"})))
    })
    .await
    .map_err(|_| Error::conflict("删除分组中断，已保留恢复记录；请刷新后重试"))?
}

async fn ensure_no_uploads(lib: &Library, group: &str) -> Result<()> {
    crate::uploads::cleanup(lib).await?;
    let pending: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM uploads WHERE group_id=? AND state!='complete')",
    )
    .bind(group)
    .fetch_one(&lib.db)
    .await?;
    if pending {
        return Err(Error::conflict(
            "此分组有未完成上传，请先在传输记录中完成或取消，再删除分组",
        ));
    }
    Ok(())
}

impl Library {
    // Caller owns writer. Individual membership journals finish before this outer operation resumes.
    pub(crate) async fn recover_group_deletions(&self) -> Result<()> {
        let rows: Vec<(String, String)> =
            sqlx::query_as("SELECT group_id,plan FROM group_deletion_operations ORDER BY rowid")
                .fetch_all(&self.db)
                .await?;
        for (id, json) in rows {
            let plan: Plan = serde_json::from_str(&json)
                .map_err(|_| Error::conflict("分组删除记录损坏，已保留现场"))?;
            let directory: String = sqlx::query_scalar("SELECT directory FROM groups WHERE id=?")
                .bind(&id)
                .fetch_one(&self.db)
                .await?;
            if plan.directory != directory
                || validate_name(&directory)? != directory
                || directory == "未分组"
            {
                return Err(Error::conflict("分组删除路径不一致，已停止恢复"));
            }
            ensure_no_uploads(self, &id).await?;
            check_identity(self, &plan)?;
            loop {
                let asset_id: Option<String> = sqlx::query_scalar("SELECT asset_id FROM asset_locations WHERE group_id=? ORDER BY asset_id LIMIT 1")
                    .bind(&id).fetch_optional(&self.db).await?;
                let Some(asset_id) = asset_id else {
                    break;
                };
                let asset = self.asset_including_trash(&asset_id).await?;
                if asset.deleted_at.is_some() {
                    self.detach_trashed_group(&asset, &id).await?;
                } else {
                    let groups = asset
                        .group_ids
                        .iter()
                        .filter(|g| *g != &id)
                        .cloned()
                        .collect();
                    self.set_groups(&asset, groups, asset.tags_json.clone())
                        .await?;
                }
            }
            check_identity(self, &plan)?;
            match fs::remove_dir(self.path(&directory)?).await {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => return Err(e.into()),
            }
            sync_directory(&self.root)?;
            let mut tx = self.db.begin().await?;
            // Completed receipts remain historical snapshots; never resurrect a removed group on replay.
            sqlx::query("UPDATE uploads SET group_id=NULL WHERE group_id=?")
                .bind(&id)
                .execute(&mut *tx)
                .await?;
            sqlx::query("DELETE FROM group_deletion_operations WHERE group_id=?")
                .bind(&id)
                .execute(&mut *tx)
                .await?;
            sqlx::query("DELETE FROM groups WHERE id=?")
                .bind(&id)
                .execute(&mut *tx)
                .await?;
            tx.commit().await?;
        }
        Ok(())
    }
}

fn check_identity(lib: &Library, plan: &Plan) -> Result<()> {
    let path = lib.path(&plan.directory)?;
    if path.exists() && identity(&path)? != Some(plan.identity) {
        return Err(Error::conflict(
            "分组目录已被外部替换，已保留文件并停止删除",
        ));
    }
    Ok(())
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;
    use crate::storage::file_hash;

    async fn setup() -> (tempfile::TempDir, Library) {
        let root = tempfile::tempdir().unwrap();
        let lib = Library::open(root.path()).await.unwrap();
        fs::create_dir(lib.path("old").unwrap()).await.unwrap();
        sqlx::query("INSERT INTO groups VALUES ('group','old','old','old')")
            .execute(&lib.db)
            .await
            .unwrap();
        for id in ["a", "b"] {
            let path = format!("old/{id}.png");
            fs::write(lib.path(&path).unwrap(), id.as_bytes())
                .await
                .unwrap();
            let hash = file_hash(&lib.path(&path).unwrap()).await.unwrap();
            sqlx::query("INSERT INTO assets(id,name,path,group_id,sha256,size,kind,mime,ready) VALUES (?,?,?,'group',?,1,'image','image/png',1)")
                .bind(id).bind(format!("{id}.png")).bind(&path).bind(hash).execute(&lib.db).await.unwrap();
            sqlx::query("INSERT INTO asset_locations VALUES (?,'group',?)")
                .bind(id)
                .bind(path)
                .execute(&lib.db)
                .await
                .unwrap();
        }
        (root, lib)
    }
    async fn journal(lib: &Library) {
        let plan = Plan {
            directory: "old".into(),
            identity: identity(&lib.path("old").unwrap()).unwrap().unwrap(),
        };
        sqlx::query("INSERT INTO group_deletion_operations VALUES ('group',?)")
            .bind(serde_json::to_string(&plan).unwrap())
            .execute(&lib.db)
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn group_deletion_resumes_membership_phases_and_removed_directory() {
        for phase in 0..4 {
            let (root, lib) = setup().await;
            journal(&lib).await;
            assert!(lib.group_directory(Some("group")).await.is_err());
            if phase == 1 || phase == 2 {
                let asset = lib.asset("a").await.unwrap();
                let plan = json!({"source":"old/a.png","sha256":asset.sha256,"locations":[{"group_id":null,"path":"未分组/a.png"}],"copies":[{"destination":"未分组/a.png","staging":format!(".pimg/staging/{}.part",uuid::Uuid::new_v4())}],"remove":["old/a.png"],"tags":"[]"});
                sqlx::query(
                    "INSERT INTO membership_operations(asset_id,plan,phase) VALUES ('a',?,?)",
                )
                .bind(plan.to_string())
                .bind(if phase == 1 { "prepared" } else { "committed" })
                .execute(&lib.db)
                .await
                .unwrap();
                if phase == 2 {
                    fs::copy(
                        lib.path("old/a.png").unwrap(),
                        lib.path("未分组/a.png").unwrap(),
                    )
                    .await
                    .unwrap();
                    sqlx::query("UPDATE assets SET path='未分组/a.png',group_id=NULL,version=version+1 WHERE id='a'").execute(&lib.db).await.unwrap();
                    sqlx::query("UPDATE asset_locations SET path='未分组/a.png',group_id=NULL WHERE asset_id='a'").execute(&lib.db).await.unwrap();
                }
            } else if phase == 3 {
                for id in ["a", "b"] {
                    let asset = lib.asset(id).await.unwrap();
                    lib.set_groups(&asset, vec![], asset.tags_json.clone())
                        .await
                        .unwrap();
                }
                fs::remove_dir(lib.path("old").unwrap()).await.unwrap();
            }
            lib.db.close().await;
            drop(lib);
            let lib = Library::open(root.path()).await.unwrap();
            assert!(!root.path().join("old").exists());
            for id in ["a", "b"] {
                let asset = lib.asset(id).await.unwrap();
                assert!(asset.group_ids.is_empty());
                assert_eq!(asset.version, 1);
                assert_eq!(
                    fs::read(lib.path(&asset.path).unwrap()).await.unwrap(),
                    id.as_bytes()
                );
            }
            assert_eq!(
                sqlx::query_scalar::<_, i64>("SELECT COUNT(*) FROM groups")
                    .fetch_one(&lib.db)
                    .await
                    .unwrap(),
                0
            );
            lib.recover().await.unwrap();
        }
    }

    #[tokio::test]
    async fn group_deletion_recovers_trash_membership_and_original_together() {
        let (root, lib) = setup().await;
        fs::create_dir_all(lib.path(".pimg/trash/a").unwrap())
            .await
            .unwrap();
        fs::rename(
            lib.path("old/a.png").unwrap(),
            lib.path(".pimg/trash/a/0-a.png").unwrap(),
        )
        .await
        .unwrap();
        sqlx::query(
            "UPDATE assets SET path='.pimg/trash/a/0-a.png',deleted_at='test' WHERE id='a'",
        )
        .execute(&lib.db)
        .await
        .unwrap();
        sqlx::query("UPDATE asset_locations SET path='.pimg/trash/a/0-a.png' WHERE asset_id='a'")
            .execute(&lib.db)
            .await
            .unwrap();
        sqlx::query("INSERT INTO trash_entries VALUES ('a',?)")
            .bind(json!([{"group_id":"group","path":"old/a.png"}]).to_string())
            .execute(&lib.db)
            .await
            .unwrap();
        journal(&lib).await;
        let asset = lib.asset_including_trash("a").await.unwrap();
        let plan = json!({"source":asset.path,"sha256":asset.sha256,"locations":[{"group_id":null,"path":asset.path}],"copies":[],"remove":[],"tags":"[]","trash_original":[{"group_id":null,"path":"未分组/a.png"}]});
        sqlx::query("INSERT INTO membership_operations(asset_id,plan) VALUES ('a',?)")
            .bind(plan.to_string())
            .execute(&lib.db)
            .await
            .unwrap();
        lib.db.close().await;
        drop(lib);
        let lib = Library::open(root.path()).await.unwrap();
        let asset = lib.asset_including_trash("a").await.unwrap();
        assert!(asset.deleted_at.is_some());
        assert!(asset.group_ids.is_empty());
        assert_eq!(asset.version, 1);
        assert_eq!(
            fs::read(lib.path(&asset.path).unwrap()).await.unwrap(),
            b"a"
        );
        let original: String =
            sqlx::query_scalar("SELECT locations FROM trash_entries WHERE asset_id='a'")
                .fetch_one(&lib.db)
                .await
                .unwrap();
        assert_eq!(
            serde_json::from_str::<Value>(&original).unwrap(),
            json!([{"group_id":null,"path":"未分组/a.png"}])
        );
    }

    #[tokio::test]
    async fn group_deletion_never_removes_an_externally_replaced_directory() {
        let (root, lib) = setup().await;
        journal(&lib).await;
        fs::rename(root.path().join("old"), root.path().join("preserved"))
            .await
            .unwrap();
        fs::create_dir(root.path().join("old")).await.unwrap();
        fs::write(root.path().join("old/external.txt"), b"not owned")
            .await
            .unwrap();
        assert!(lib.recover().await.is_err());
        assert_eq!(
            fs::read(root.path().join("old/external.txt"))
                .await
                .unwrap(),
            b"not owned"
        );
        assert_eq!(
            fs::read(root.path().join("preserved/a.png")).await.unwrap(),
            b"a"
        );
        assert_eq!(lib.asset("a").await.unwrap().version, 0);
    }
}
