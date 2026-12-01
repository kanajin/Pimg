use crate::{
    error::{Error, Result},
    storage::Library,
};
use axum::{extract::State, http::StatusCode, Json};
use serde::Deserialize;
use serde_json::{json, Value};

pub(crate) fn normalize(input: Vec<String>) -> Result<Vec<String>> {
    if input.len() > 50 {
        return Err(Error::bad("每个素材最多 50 个标签"));
    }
    let mut tags = Vec::new();
    for tag in input {
        let tag = tag.trim().to_string();
        if tag.is_empty() {
            continue;
        }
        if tag.chars().count() > 40 || tag.chars().any(char::is_control) {
            return Err(Error::bad("标签不能包含控制字符，且最多 40 个字符"));
        }
        if !tags.contains(&tag) {
            tags.push(tag);
        }
    }
    Ok(tags)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct VersionedAsset {
    id: String,
    version: i64,
}
#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum Action {
    Add,
    Remove,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Batch {
    assets: Vec<VersionedAsset>,
    action: Action,
    tags: Vec<String>,
}

pub(crate) async fn apply(
    State(lib): State<Library>,
    Json(input): Json<Batch>,
) -> Result<Json<Value>> {
    if input.assets.is_empty() || input.assets.len() > 120 {
        return Err(Error::bad("每次请选择 1–120 个素材"));
    }
    let tags = normalize(input.tags)?;
    if tags.is_empty() {
        return Err(Error::bad("请至少输入一个标签"));
    }
    let mut versions = std::collections::HashMap::new();
    for asset in &input.assets {
        if versions
            .insert(&asset.id, asset.version)
            .is_some_and(|version| version != asset.version)
        {
            return Err(Error::bad("同一素材不能提交不同版本，请刷新后重试"));
        }
    }
    let slot = lib.batch.clone().try_acquire_owned().map_err(|_| {
        Error(
            StatusCode::TOO_MANY_REQUESTS,
            "已有批量操作正在进行，请稍后重试".into(),
        )
    })?;
    // Finish an accepted batch even if the response is lost. Each change is atomic.
    tokio::spawn(async move {
        let _slot = slot;
        let _writer = lib.writer.lock().await;
        let mut seen = std::collections::HashSet::new();
        let mut items = Vec::new();
        for item in input.assets {
            if !seen.insert(item.id.clone()) {
                continue;
            }
            let result: Result<Value> = async {
                lib.recover().await?;
                let asset = lib.asset(&item.id).await?;
                let mut updated = asset.tags.clone();
                match input.action {
                    Action::Add => {
                        for tag in &tags {
                            if !updated.contains(tag) {
                                updated.push(tag.clone());
                            }
                        }
                    }
                    Action::Remove => updated.retain(|tag| !tags.contains(tag)),
                }
                // A retry whose requested effect already holds never changes metadata.
                if updated == asset.tags {
                    return Ok(json!({"id":item.id,"status":"unchanged","asset":asset}));
                }
                if asset.version != item.version {
                    return Err(Error::conflict("素材已被修改，请刷新确认标签后再操作"));
                }
                let updated = normalize(updated)?;
                lib.set_groups(
                    &asset,
                    asset.group_ids.clone(),
                    serde_json::to_string(&updated).unwrap(),
                )
                .await?;
                Ok(json!({"id":item.id,"status":"updated","asset":lib.asset(&item.id).await?}))
            }
            .await;
            items.push(match result {
                Ok(item) => item,
                Err(error) => {
                    json!({"id":item.id,"status":"failed","error":error.1,"code":error.0.as_u16()})
                }
            });
        }
        Ok(Json(json!({"items":items})))
    })
    .await
    .map_err(|_| Error::conflict("批量标签操作中断，请刷新后核对结果"))?
}
