use super::{
    timeline::{canceled, Input},
    Content,
};
use crate::{
    error::{Error, Result},
    media, process,
    storage::{file_hash, validate_name, Asset, Library},
};
use serde::{Deserialize, Serialize};
use tokio::{fs, process::Command};

#[derive(Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum Format {
    Flac,
    Wav,
}
impl Format {
    pub(super) fn extension(self) -> &'static str {
        match self {
            Self::Flac => "flac",
            Self::Wav => "wav",
        }
    }
}
pub(super) async fn render(
    lib: &Library,
    job: &str,
    source: &Asset,
    inputs: &[Input],
    format: Format,
    directory: &str,
    output: &str,
) -> Result<Content> {
    let expected: f64 = inputs.iter().map(|i| i.end - i.start).sum();
    let pcm_bytes = (expected * 192000.).ceil() as u64;
    if fs2::available_space(&*lib.root)?
        < pcm_bytes
            .saturating_mul(3)
            .saturating_add(128 * 1024 * 1024)
    {
        return Err(Error::bad("剩余空间不足以准备音频片段与输出，原件未修改"));
    }
    let mut manifest = String::new();
    let mut actual = 0.;
    for (index, input) in inputs.iter().enumerate() {
        if super::job_canceled(lib, job).await? {
            return Err(Error::conflict("编辑已取消"));
        }
        let metadata = media::probe(&lib.path(&input.pinned)?, &input.asset.name).await?;
        let segment = format!("{directory}/segment-{index}.wav");
        let mut command = Command::new("ffmpeg");
        command.arg("-nostdin");
        media::ffmpeg_input(&mut command, &metadata.format);
        command
            .arg("-ss")
            .arg(input.start.to_string())
            .arg("-i")
            .arg(lib.path(&input.pinned)?)
            .args([
                "-map",
                "0:a:0",
                "-vn",
                "-sn",
                "-dn",
                "-map_metadata",
                "-1",
                "-t",
            ])
            .arg((input.end - input.start).to_string())
            .args([
                "-ar",
                "48000",
                "-ac",
                "2",
                "-c:a",
                "pcm_s16le",
                "-threads",
                "1",
                "-filter_threads",
                "1",
                "-fs",
                "2147483648",
                "-y",
            ])
            .arg(lib.path(&segment)?)
            .env("TMPDIR", lib.path(directory)?);
        process::run_transcode(&mut command, canceled(lib, job)).await?;
        let normalized = media::probe(&lib.path(&segment)?, "segment.wav").await?;
        let duration = normalized
            .duration
            .ok_or_else(|| Error::bad("无法验证截取结果时长"))?;
        if duration <= 0. || (duration - (input.end - input.start)).abs() > 0.1 {
            return Err(Error::bad("实际截取时长与请求不符，未保存结果"));
        }
        actual += duration;
        manifest.push_str(&format!("file 'segment-{index}.wav'\n"));
    }
    let list = format!("{directory}/concat.txt");
    fs::write(lib.path(&list)?, manifest).await?;
    let mut command = Command::new("ffmpeg");
    command
        .args([
            "-nostdin",
            "-v",
            "error",
            "-threads",
            "1",
            "-max_alloc",
            "134217728",
            "-protocol_whitelist",
            "file",
            "-format_whitelist",
            "concat,wav",
            "-f",
            "concat",
            "-safe",
            "1",
            "-i",
        ])
        .arg(lib.path(&list)?)
        .args([
            "-map",
            "0:a:0",
            "-map_metadata",
            "-1",
            "-ar",
            "48000",
            "-ac",
            "2",
            "-c:a",
        ])
        .arg(match format {
            Format::Flac => "flac",
            Format::Wav => "pcm_s16le",
        })
        .args([
            "-sample_fmt",
            "s16",
            "-threads",
            "1",
            "-filter_threads",
            "1",
            "-fs",
            "2147483648",
            "-y",
        ])
        .arg(lib.path(output)?)
        .env("TMPDIR", lib.path(directory)?);
    process::run_transcode(&mut command, canceled(lib, job)).await?;
    let name = validate_name(&format!(
        "{}.{}",
        std::path::Path::new(&source.name)
            .file_stem()
            .unwrap()
            .to_string_lossy(),
        format.extension()
    ))?;
    let metadata = media::probe(&lib.path(output)?, &name).await?;
    if metadata
        .duration
        .is_none_or(|duration| (duration - actual).abs() > 0.05)
    {
        return Err(Error::bad("拼接输出时长校验失败，未发布"));
    }
    Ok(Content {
        name,
        sha256: file_hash(&lib.path(output)?).await?,
        size: fs::metadata(lib.path(output)?).await?.len() as i64,
        kind: "audio".into(),
        mime: match format {
            Format::Flac => "audio/flac",
            Format::Wav => "audio/wav",
        }
        .into(),
        media_format: Some(metadata.format),
        width: None,
        height: None,
        duration: metadata.duration,
    })
}
