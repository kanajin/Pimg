use crate::{
    error::{Error, Result},
    storage::{file_hash, Asset, Library},
};
use serde::{Deserialize, Serialize};
use std::time::Duration;
use tokio::fs;
#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Segment {
    pub(super) asset_id: String,
    pub(super) version: i64,
    pub(super) start: f64,
    pub(super) end: f64,
}
pub(super) struct Input {
    pub(super) asset: Asset,
    pub(super) pinned: String,
    pub(super) start: f64,
    pub(super) end: f64,
}

// Caller owns writer, both when validating a request and when pinning the exact input versions.
pub(super) async fn inputs(
    lib: &Library,
    segments: &[Segment],
    source: &Asset,
    directory: Option<&str>,
    kind: &str,
) -> Result<Vec<Input>> {
    if source.kind != kind || segments.is_empty() || segments.len() > 16 {
        return Err(Error::bad("编辑需要 1–16 段同类型媒体"));
    }
    if !segments
        .iter()
        .any(|s| s.asset_id == source.id && s.version == source.version)
    {
        return Err(Error::bad("片段列表必须包含当前素材的同一版本"));
    }
    let mut result = Vec::new();
    let mut seconds = 0.;
    for (index, segment) in segments.iter().enumerate() {
        let asset = lib.asset(&segment.asset_id).await?;
        if asset.version != segment.version {
            return Err(Error::conflict("拼接素材已变化，请重新选择"));
        }
        if asset.kind != kind {
            return Err(Error::bad("片段类型必须与当前素材一致"));
        }
        let duration = asset
            .duration
            .filter(|s| s.is_finite() && *s > 0.)
            .ok_or_else(|| Error::bad("无法确认媒体时长，不能安全截取"))?;
        if !segment.start.is_finite()
            || !segment.end.is_finite()
            || segment.start < 0.
            || segment.end <= segment.start
            || segment.end > duration + 0.05
        {
            return Err(Error::bad(
                "起止时间必须位于媒体范围内，结束时间须大于开始时间",
            ));
        }
        seconds += segment.end - segment.start;
        if seconds > 7200. {
            return Err(Error::bad("一次媒体编辑的总时长最多 2 小时"));
        }
        let pinned = if let Some(dir) = directory {
            let relative = format!("{dir}/input-{index}");
            fs::hard_link(lib.path(&asset.path)?, lib.path(&relative)?).await?;
            if file_hash(&lib.path(&relative)?).await? != asset.sha256 {
                return Err(Error::conflict("拼接原件被外部修改，未编辑"));
            }
            relative
        } else {
            asset.path.clone()
        };
        result.push(Input {
            asset,
            pinned,
            start: segment.start,
            end: segment.end,
        });
    }
    Ok(result)
}
pub(super) async fn verify_inputs(lib: &Library, inputs: &[Input]) -> Result<()> {
    for input in inputs {
        let current = lib.asset(&input.asset.id).await?;
        if current.version != input.asset.version
            || file_hash(&lib.path(&input.pinned)?).await? != input.asset.sha256
        {
            return Err(Error::conflict("处理期间拼接素材已变化，未发布结果"));
        }
    }
    Ok(())
}
pub(super) async fn canceled(lib: &Library, job: &str) {
    loop {
        // Failure to observe cancellation stops processing rather than leaving an unmanageable child.
        if !matches!(
            sqlx::query_scalar::<_, bool>("SELECT cancel_requested FROM edit_jobs WHERE id=?")
                .bind(job)
                .fetch_one(&lib.db)
                .await,
            Ok(false)
        ) {
            return;
        }
        tokio::time::sleep(Duration::from_millis(200)).await;
    }
}
