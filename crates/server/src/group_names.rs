use crate::{
    error::{Error, Result},
    storage::{name_key, sync_directory, validate_name, Library},
};
use axum::{
    extract::{Path, State},
    Json,
};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{collections::HashSet, path::Path as FilePath};
use tokio::fs;
use unicode_normalization::UnicodeNormalization;
use uuid::Uuid;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Rename {
    name: String,
    expected_name: String,
}

#[derive(Serialize, Deserialize)]
struct Plan {
    old: String,
    new: String,
    staging: String,
    identity: (u64, u64),
}

pub(crate) async fn rename(
    State(lib): State<Library>,
    Path(id): Path<String>,
    Json(input): Json<Rename>,
) -> Result<Json<Value>> {
    let name = validate_name(&input.name)?;
    if name == "未分组" {
        return Err(Error::conflict("“未分组”是保留目录，请使用其他名称"));
    }
    // Keep the durable operation alive if the client disconnects.
    tokio::spawn(async move {
        let _guard = lib.writer.lock().await;
        lib.recover().await?;
        let old = lib.group_directory(Some(&id)).await?;
        if old != name {
            if old != input.expected_name {
                return Err(Error::conflict("分组名称已变化，请刷新后重试"));
            }
            let exists: bool = sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM groups WHERE name_key=? AND id<>?)")
                .bind(name_key(&name)).bind(&id).fetch_one(&lib.db).await?;
            if exists {
                return Err(Error::conflict("此分组已存在"));
            }
            let plan = Plan {
                identity: identity(&lib.path(&old)?)?.ok_or_else(Error::missing)?,
                old,
                new: name.clone(),
                staging: format!(".pimg/group-renames/{}", Uuid::new_v4()),
            };
            check_target(&lib, &plan).await?;
            check_contents(&lib, &id, &plan.old, &plan.old).await?;
            sync_directory(&lib.path(".pimg")?)?;
            sqlx::query("INSERT INTO group_rename_operations(group_id,plan) VALUES (?,?)")
                .bind(&id).bind(serde_json::to_string(&plan).unwrap()).execute(&lib.db).await?;
            lib.recover_group_names().await?;
        }
        let count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM asset_locations l JOIN assets a ON a.id=l.asset_id WHERE l.group_id=? AND a.ready=1 AND a.deleted_at IS NULL")
            .bind(&id).fetch_one(&lib.db).await?;
        Ok(Json(json!({"id":id,"name":name,"count":count})))
    }).await.map_err(|_| Error::conflict("分组改名中断，请刷新后重试；原件和恢复记录已保留"))?
}

impl Library {
    // Caller holds writer; recover this before any operation that consumes live paths.
    pub(crate) async fn recover_group_names(&self) -> Result<()> {
        let rows: Vec<(String, String)> =
            sqlx::query_as("SELECT group_id,plan FROM group_rename_operations ORDER BY rowid")
                .fetch_all(&self.db)
                .await?;
        for (id, json) in rows {
            let plan: Plan = serde_json::from_str(&json)
                .map_err(|_| Error::conflict("分组改名记录损坏，已保留现场"))?;
            let suffix = plan
                .staging
                .strip_prefix(".pimg/group-renames/")
                .ok_or_else(|| Error::conflict("改名暂存路径无效"))?;
            if Uuid::parse_str(suffix).is_err()
                || validate_name(&plan.old)? != plan.old
                || validate_name(&plan.new)? != plan.new
                || plan.new == "未分组"
                || plan.old == "未分组"
                || plan.old == plan.new
                || self.group_directory(Some(&id)).await? != plan.old
            {
                return Err(Error::conflict("分组改名记录不一致，已保留现场"));
            }
            let mut location = None;
            if identity(&self.path(&plan.staging)?)? == Some(plan.identity) {
                location = Some(plan.staging.clone());
            }
            let mut entries = fs::read_dir(&*self.root).await?;
            while let Some(entry) = entries.next_entry().await? {
                let name: String = entry.file_name().to_string_lossy().nfc().collect();
                if (name == plan.old || name == plan.new)
                    && identity(&self.path(&name)?)? == Some(plan.identity)
                    && location.replace(name).is_some()
                {
                    return Err(Error::conflict("分组目录身份重复，已保留现场"));
                }
            }
            let location =
                location.ok_or_else(|| Error::conflict("无法确认原分组目录，已停止恢复"))?;
            check_contents(self, &id, &plan.old, &location).await?;
            check_target(self, &plan).await?;
            if location == plan.old {
                rename_exclusive(&self.path(&plan.old)?, &self.path(&plan.staging)?)?;
                sync_directory(&self.root)?;
                sync_directory(&self.path(".pimg/group-renames")?)?;
            }
            if location != plan.new {
                rename_exclusive(&self.path(&plan.staging)?, &self.path(&plan.new)?)?;
            }
            // Re-sync even after restart: the last rename may have preceded a crash.
            sync_directory(&self.path(".pimg/group-renames")?)?;
            sync_directory(&self.root)?;
            let mut tx = self.db.begin().await?;
            sqlx::query("UPDATE assets SET path=? || substr(path,length(?)+1) WHERE path IN (SELECT l.path FROM asset_locations l JOIN assets a ON a.id=l.asset_id WHERE l.group_id=? AND a.deleted_at IS NULL)")
                .bind(&plan.new).bind(&plan.old).bind(&id).execute(&mut *tx).await?;
            sqlx::query("UPDATE asset_locations SET path=? || substr(path,length(?)+1) WHERE group_id=? AND asset_id IN (SELECT id FROM assets WHERE deleted_at IS NULL)")
                .bind(&plan.new).bind(&plan.old).bind(&id).execute(&mut *tx).await?;
            sqlx::query("UPDATE groups SET name=?,name_key=?,directory=? WHERE id=?")
                .bind(&plan.new)
                .bind(name_key(&plan.new))
                .bind(&plan.new)
                .bind(&id)
                .execute(&mut *tx)
                .await?;
            sqlx::query("DELETE FROM group_rename_operations WHERE group_id=?")
                .bind(&id)
                .execute(&mut *tx)
                .await?;
            tx.commit().await?;
        }
        Ok(())
    }
}

async fn check_target(lib: &Library, plan: &Plan) -> Result<()> {
    let mut entries = fs::read_dir(&*lib.root).await?;
    while let Some(entry) = entries.next_entry().await? {
        if name_key(&entry.file_name().to_string_lossy()) == name_key(&plan.new)
            && identity(&entry.path())? != Some(plan.identity)
        {
            return Err(Error::conflict(
                "目标名称已被文件或目录占用，未覆盖；请保留现场并消除冲突后重试",
            ));
        }
    }
    Ok(())
}

pub(crate) async fn check_contents(
    lib: &Library,
    id: &str,
    old: &str,
    directory: &str,
) -> Result<()> {
    let rows: Vec<(String, String)> = sqlx::query_as("SELECT l.path,a.sha256 FROM asset_locations l JOIN assets a ON a.id=l.asset_id WHERE l.group_id=? AND a.deleted_at IS NULL")
        .bind(id).fetch_all(&lib.db).await?;
    let mut expected = HashSet::new();
    for (path, hash) in rows {
        let filename = path
            .strip_prefix(&format!("{old}/"))
            .filter(|s| !s.contains('/'))
            .ok_or_else(|| Error::conflict("分组文件路径不一致，未更改分组"))?;
        let relative = format!("{directory}/{filename}");
        if !fs::symlink_metadata(lib.path(&relative)?).await?.is_file() {
            return Err(Error::conflict("分组原件不是普通文件，未更改分组"));
        }
        lib.verify(&relative, &hash).await?;
        expected.insert(filename.nfc().collect::<String>());
    }
    let mut entries = fs::read_dir(lib.path(directory)?).await?;
    while let Some(entry) = entries.next_entry().await? {
        let filename: String = entry.file_name().to_string_lossy().nfc().collect();
        if !entry.file_type().await?.is_file() || !expected.remove(&filename) {
            return Err(Error::conflict(
                "分组目录含未登记的文件或目录，请核对后再操作",
            ));
        }
    }
    if !expected.is_empty() {
        return Err(Error::conflict("分组文件缺失，未更改分组"));
    }
    Ok(())
}

pub(crate) fn identity(path: &FilePath) -> Result<Option<(u64, u64)>> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        match std::fs::symlink_metadata(path) {
            Ok(meta) if meta.is_dir() => Ok(Some((meta.dev(), meta.ino()))),
            Ok(_) => Ok(None),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(e.into()),
        }
    }
    #[cfg(not(unix))]
    {
        let _ = path;
        Err(Error::bad("当前服务端平台不支持安全目录改名"))
    }
}

fn rename_exclusive(source: &FilePath, destination: &FilePath) -> Result<()> {
    #[cfg(any(target_os = "macos", target_os = "linux"))]
    {
        use std::{ffi::CString, os::unix::ffi::OsStrExt};
        let source =
            CString::new(source.as_os_str().as_bytes()).map_err(|_| Error::bad("路径无效"))?;
        let destination =
            CString::new(destination.as_os_str().as_bytes()).map_err(|_| Error::bad("路径无效"))?;
        // Ordinary rename can overwrite an empty directory created after our precheck.
        #[cfg(target_os = "macos")]
        let result =
            unsafe { libc::renamex_np(source.as_ptr(), destination.as_ptr(), libc::RENAME_EXCL) };
        #[cfg(target_os = "linux")]
        let result = unsafe {
            libc::syscall(
                libc::SYS_renameat2,
                libc::AT_FDCWD,
                source.as_ptr(),
                libc::AT_FDCWD,
                destination.as_ptr(),
                libc::RENAME_NOREPLACE,
            )
        };
        if result != 0 {
            return Err(std::io::Error::last_os_error().into());
        }
        Ok(())
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    {
        let _ = (source, destination);
        Err(Error::bad("当前服务端平台不支持安全目录改名"))
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;

    #[test]
    fn exclusive_rename_never_replaces_an_empty_destination() {
        let root = tempfile::tempdir().unwrap();
        let a = root.path().join("a");
        let b = root.path().join("b");
        std::fs::create_dir(&a).unwrap();
        std::fs::create_dir(&b).unwrap();
        let before = identity(&b).unwrap();
        assert!(rename_exclusive(&a, &b).is_err());
        assert!(a.is_dir());
        assert_eq!(identity(&b).unwrap(), before);
    }

    #[tokio::test]
    async fn rename_recovery_covers_both_moves_and_case_only_names() {
        for (new, stage) in [
            ("海边", 0),
            ("海边", 1),
            ("海边", 2),
            ("OLD", 1),
            ("OLD", 2),
        ] {
            let root = tempfile::tempdir().unwrap();
            let lib = Library::open(root.path()).await.unwrap();
            fs::create_dir(lib.path("old").unwrap()).await.unwrap();
            fs::write(lib.path("old/sample.png").unwrap(), b"kept")
                .await
                .unwrap();
            let hash = crate::storage::file_hash(&lib.path("old/sample.png").unwrap())
                .await
                .unwrap();
            sqlx::query("INSERT INTO groups VALUES ('group','old','old','old')")
                .execute(&lib.db)
                .await
                .unwrap();
            sqlx::query("INSERT INTO assets(id,name,path,group_id,sha256,size,kind,mime,ready) VALUES ('asset','sample.png','old/sample.png','group',?,4,'image','image/png',1)")
                .bind(hash).execute(&lib.db).await.unwrap();
            sqlx::query("INSERT INTO asset_locations VALUES ('asset','group','old/sample.png')")
                .execute(&lib.db)
                .await
                .unwrap();
            let plan = Plan {
                old: "old".into(),
                new: new.into(),
                staging: format!(".pimg/group-renames/{}", Uuid::new_v4()),
                identity: identity(&lib.path("old").unwrap()).unwrap().unwrap(),
            };
            sqlx::query("INSERT INTO group_rename_operations VALUES ('group',?)")
                .bind(serde_json::to_string(&plan).unwrap())
                .execute(&lib.db)
                .await
                .unwrap();
            if stage >= 1 {
                rename_exclusive(
                    &lib.path(&plan.old).unwrap(),
                    &lib.path(&plan.staging).unwrap(),
                )
                .unwrap();
            }
            if stage == 2 {
                rename_exclusive(
                    &lib.path(&plan.staging).unwrap(),
                    &lib.path(&plan.new).unwrap(),
                )
                .unwrap();
            }
            lib.db.close().await;
            drop(lib);
            let lib = Library::open(root.path()).await.unwrap();
            let asset = lib.asset("asset").await.unwrap();
            assert_eq!(asset.path, format!("{new}/sample.png"));
            assert_eq!(asset.locations[0].path, asset.path);
            assert_eq!(asset.version, 0);
            assert_eq!(
                fs::read(lib.path(&asset.path).unwrap()).await.unwrap(),
                b"kept"
            );
            assert_eq!(
                identity(&lib.path(new).unwrap()).unwrap(),
                Some(plan.identity)
            );
            assert!(!lib.path(&plan.staging).unwrap().exists());
            lib.recover().await.unwrap();
        }
    }

    #[tokio::test]
    async fn interrupted_rename_preserves_conflicting_directory_until_resolved() {
        let root = tempfile::tempdir().unwrap();
        let lib = Library::open(root.path()).await.unwrap();
        fs::create_dir(lib.path("old").unwrap()).await.unwrap();
        sqlx::query("INSERT INTO groups VALUES ('group','old','old','old')")
            .execute(&lib.db)
            .await
            .unwrap();
        let plan = Plan {
            old: "old".into(),
            new: "new".into(),
            staging: format!(".pimg/group-renames/{}", Uuid::new_v4()),
            identity: identity(&lib.path("old").unwrap()).unwrap().unwrap(),
        };
        sqlx::query("INSERT INTO group_rename_operations VALUES ('group',?)")
            .bind(serde_json::to_string(&plan).unwrap())
            .execute(&lib.db)
            .await
            .unwrap();
        rename_exclusive(&lib.path("old").unwrap(), &lib.path(&plan.staging).unwrap()).unwrap();
        fs::create_dir(lib.path("new").unwrap()).await.unwrap();
        fs::write(lib.path("new/external.txt").unwrap(), b"not owned")
            .await
            .unwrap();
        assert!(lib.recover().await.is_err());
        assert_eq!(lib.group_directory(Some("group")).await.unwrap(), "old");
        assert_eq!(
            fs::read(lib.path("new/external.txt").unwrap())
                .await
                .unwrap(),
            b"not owned"
        );
        assert_eq!(
            identity(&lib.path(&plan.staging).unwrap()).unwrap(),
            Some(plan.identity)
        );
        fs::rename(
            lib.path("new").unwrap(),
            lib.path("external-backup").unwrap(),
        )
        .await
        .unwrap();
        lib.recover().await.unwrap();
        assert_eq!(lib.group_directory(Some("group")).await.unwrap(), "new");
    }
}
