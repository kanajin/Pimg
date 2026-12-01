use super::{
    timeline::{self, Input},
    Content,
};
use crate::{
    error::{Error, Result},
    media, process,
    storage::{file_hash, validate_name, Asset, Library},
};
use serde::{Deserialize, Serialize};
use tokio::{fs, process::Command};

const MAX_FILE: u64 = 2 * 1024 * 1024 * 1024;
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Crop {
    x: f64,
    y: f64,
    width: f64,
    height: f64,
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Segment {
    pub(super) clip: timeline::Segment,
    crop: Crop,
}
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Settings {
    width: u32,
    height: u32,
    target_bytes: Option<u64>,
}

pub(super) fn validate(segments: &[Segment], settings: &Settings) -> Result<()> {
    if settings.width < 32
        || settings.height < 32
        || settings.width > 1920
        || settings.height > 1920
        || !settings.width.is_multiple_of(2)
        || !settings.height.is_multiple_of(2)
        || settings.width as u64 * settings.height as u64 > 1920 * 1080
    {
        return Err(Error::bad(
            "输出宽高须为 32–1920 的偶数，总像素不超过 1920×1080",
        ));
    }
    if settings
        .target_bytes
        .is_some_and(|v| !(256 * 1024..=MAX_FILE).contains(&v))
    {
        return Err(Error::bad("目标体积须在 256 KiB 至 2 GiB 之间"));
    }
    for segment in segments {
        let c = &segment.crop;
        if [c.x, c.y, c.width, c.height].iter().any(|v| !v.is_finite())
            || c.x < 0.
            || c.y < 0.
            || c.width <= 0.
            || c.height <= 0.
            || c.x + c.width > 1.00000001
            || c.y + c.height > 1.00000001
        {
            return Err(Error::bad("每段画面裁剪区域必须在画面范围内"));
        }
    }
    Ok(())
}
fn bitrate(target: u64, duration: f64) -> Result<(u64, u64)> {
    let total = target as f64 * 8. / duration;
    let audio = (total * 0.15).clamp(32000., 128000.) as u64;
    let video = (total * 0.93 - audio as f64 - 4096.).min(50_000_000.);
    if video < 64000. {
        return Err(Error::bad(
            "目标体积过小，无法在最低音视频码率下容纳所选时长，请提高目标体积",
        ));
    }
    Ok((video as u64, audio))
}

pub(super) async fn render(
    lib: &Library,
    job: &str,
    source: &Asset,
    inputs: &[Input],
    segments: &[Segment],
    settings: &Settings,
    output: &str,
) -> Result<Content> {
    validate(segments, settings)?;
    let duration: f64 = inputs.iter().map(|i| i.end - i.start).sum();
    let target_rate = settings
        .target_bytes
        .map(|target| bitrate(target, duration))
        .transpose()?;
    if fs2::available_space(&*lib.root)? < 5 * 1024 * 1024 * 1024 {
        return Err(Error::bad(
            "视频编辑至少需要 5 GiB 可用暂存空间，原件未修改",
        ));
    }
    let directory = format!(".pimg/edits/{job}");
    let mut manifest = String::new();
    let mut staged_bytes = 0;
    let mut actual = 0.;
    let mut direct_metadata = None;
    for (index, (input, segment)) in inputs.iter().zip(segments).enumerate() {
        if super::job_canceled(lib, job).await? {
            return Err(Error::conflict("编辑已取消"));
        }
        let metadata = media::probe(&lib.path(&input.pinned)?, &input.asset.name).await?;
        if metadata.hdr {
            return Err(Error::bad(
                "当前视频编辑仅输出 SDR，暂不支持 HDR 源文件，原件未修改",
            ));
        }
        // A single segment can be filtered directly, avoiding a lossy intermediate
        // and its disk quota. Multiple segments still need normalized concat inputs.
        if inputs.len() == 1 {
            actual = duration;
            direct_metadata = Some(metadata);
            continue;
        }
        let path = format!("{directory}/video-{index}.mkv");
        let remaining = MAX_FILE.saturating_sub(staged_bytes);
        if remaining < 1024 * 1024 {
            return Err(Error::bad(
                "视频片段暂存超过 2 GiB，请缩短时长或降低输出分辨率",
            ));
        }
        let mut command = segment_command(lib, input, segment, settings, &metadata)?;
        command
            .args([
                "-c:v",
                "libx264",
                "-preset",
                "veryfast",
                "-crf",
                "18",
                "-pix_fmt",
                "yuv420p",
                "-g",
                "60",
                "-c:a",
                "pcm_s16le",
                "-ar",
                "48000",
                "-ac",
                "2",
                "-threads",
                "1",
                "-filter_threads",
                "1",
                "-max_muxing_queue_size",
                "1024",
                "-fs",
            ])
            .arg(remaining.to_string())
            .arg("-y")
            .arg(lib.path(&path)?)
            .env("TMPDIR", lib.path(&directory)?);
        process::run_video(&mut command, remaining, timeline::canceled(lib, job)).await?;
        let normalized = media::probe(&lib.path(&path)?, "segment.mkv").await?;
        let seconds = normalized
            .duration
            .ok_or_else(|| Error::bad("无法验证视频片段时长"))?;
        if normalized.width != Some(settings.width as i64)
            || normalized.height != Some(settings.height as i64)
            || (seconds - (input.end - input.start)).abs() > 0.1
        {
            return Err(Error::bad("视频片段尺寸或时长不符合请求，未保存结果"));
        }
        actual += seconds;
        staged_bytes += fs::metadata(lib.path(&path)?).await?.len();
        if staged_bytes > MAX_FILE {
            return Err(Error::bad("视频片段暂存超过 2 GiB，未发布结果"));
        }
        manifest.push_str(&format!("file 'video-{index}.mkv'\n"));
    }
    let list = format!("{directory}/video-concat.txt");
    if direct_metadata.is_none() {
        fs::write(lib.path(&list)?, manifest).await?;
    }
    let command = || -> Result<Command> {
        if let Some(metadata) = &direct_metadata {
            let mut command = segment_command(lib, &inputs[0], &segments[0], settings, metadata)?;
            encode_options(&mut command);
            Ok(command)
        } else {
            final_command(lib, &list)
        }
    };
    if let Some((mut video_rate, audio_rate)) = target_rate {
        let target = settings.target_bytes.unwrap();
        for attempt in 0..2 {
            for pass in 1..=2 {
                let mut command = command()?;
                command
                    .args([
                        "-b:v",
                        &video_rate.to_string(),
                        "-pass",
                        &pass.to_string(),
                        "-passlogfile",
                    ])
                    .arg(lib.path(&format!("{directory}/rate"))?)
                    .args(["-x264-params", "mbtree=0"]);
                if pass == 1 {
                    command.args(["-an", "-f", "null", "-"]);
                } else {
                    command
                        .args([
                            "-c:a",
                            "aac",
                            "-b:a",
                            &audio_rate.to_string(),
                            "-movflags",
                            "+faststart",
                            "-fs",
                            "2147483648",
                            "-y",
                        ])
                        .arg(lib.path(output)?);
                }
                process::run_video(
                    &mut command,
                    if pass == 1 {
                        512 * 1024 * 1024
                    } else {
                        MAX_FILE
                    },
                    timeline::canceled(lib, job),
                )
                .await?;
            }
            let size = fs::metadata(lib.path(output)?).await?.len();
            if size <= target {
                break;
            }
            video_rate = (video_rate as f64 * target as f64 / size as f64 * 0.9) as u64;
            if attempt == 1 || video_rate < 64000 {
                return Err(Error::bad(
                    "输出未达到目标体积，原件未修改；请提高目标体积或降低分辨率",
                ));
            }
        }
    } else {
        let mut command = command()?;
        command
            .args([
                "-crf",
                "23",
                "-c:a",
                "aac",
                "-b:a",
                "128000",
                "-movflags",
                "+faststart",
                "-fs",
                "2147483648",
                "-y",
            ])
            .arg(lib.path(output)?);
        process::run_video(&mut command, MAX_FILE, timeline::canceled(lib, job)).await?;
    }
    let result = media::probe(&lib.path(output)?, "output.mp4").await?;
    if result.width != Some(settings.width as i64)
        || result.height != Some(settings.height as i64)
        || !result.has_audio
        || result.duration.is_none_or(|s| (s - actual).abs() > 0.15)
    {
        return Err(Error::bad("最终视频尺寸或时长校验失败，未发布"));
    }
    let size = fs::metadata(lib.path(output)?).await?.len();
    if size > MAX_FILE || settings.target_bytes.is_some_and(|target| size > target) {
        return Err(Error::bad("最终视频体积超限，未发布"));
    }
    let name = validate_name(&format!(
        "{}.mp4",
        std::path::Path::new(&source.name)
            .file_stem()
            .unwrap()
            .to_string_lossy()
    ))?;
    Ok(Content {
        name,
        sha256: file_hash(&lib.path(output)?).await?,
        size: size as i64,
        kind: "video".into(),
        mime: "video/mp4".into(),
        media_format: Some(result.format),
        width: result.width,
        height: result.height,
        duration: result.duration,
    })
}
fn segment_command(
    lib: &Library,
    input: &Input,
    segment: &Segment,
    settings: &Settings,
    metadata: &media::Metadata,
) -> Result<Command> {
    let mut command = Command::new("ffmpeg");
    command.args(["-nostdin", "-xerror"]);
    media::ffmpeg_input(&mut command, &metadata.format);
    command
        .arg("-ss")
        .arg(input.start.to_string())
        .arg("-i")
        .arg(lib.path(&input.pinned)?);
    if !metadata.has_audio {
        command.args(["-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo"]);
    }
    let crop = &segment.crop;
    let filter=format!("crop=w='max(2,trunc(iw*{}/2)*2)':h='max(2,trunc(ih*{}/2)*2)':x='min(iw-ow,trunc(iw*{}/2)*2)':y='min(ih-oh,trunc(ih*{}/2)*2)',scale={}:{}:force_original_aspect_ratio=decrease:force_divisible_by=2:reset_sar=1,pad={}:{}:(ow-iw)/2:(oh-ih)/2,setsar=1,fps=30,setpts=PTS-STARTPTS",crop.width,crop.height,crop.x,crop.y,settings.width,settings.height,settings.width,settings.height);
    command
        .args(["-map", "0:V:0", "-map"])
        .arg(if metadata.has_audio { "0:a:0" } else { "1:a:0" })
        .args(["-map_metadata", "-1", "-sn", "-dn", "-t"])
        .arg((input.end - input.start).to_string())
        .args([
            "-vf",
            &filter,
            "-af",
            "aresample=48000,asetpts=PTS-STARTPTS,apad",
        ]);
    Ok(command)
}

fn final_command(lib: &Library, list: &str) -> Result<Command> {
    let mut command = Command::new("ffmpeg");
    command
        .args([
            "-nostdin",
            "-v",
            "error",
            "-xerror",
            "-threads",
            "1",
            "-max_alloc",
            "134217728",
            "-protocol_whitelist",
            "file",
            "-format_whitelist",
            "concat,matroska",
            "-f",
            "concat",
            "-safe",
            "1",
            "-i",
        ])
        .arg(lib.path(list)?)
        .args([
            "-map",
            "0:V:0",
            "-map",
            "0:a:0",
            "-map_metadata",
            "-1",
            "-sn",
            "-dn",
        ]);
    encode_options(&mut command);
    Ok(command)
}

fn encode_options(command: &mut Command) {
    command.args([
        "-c:v",
        "libx264",
        "-preset",
        "veryfast",
        "-pix_fmt",
        "yuv420p",
        "-r",
        "30",
        "-ar",
        "48000",
        "-ac",
        "2",
        "-threads",
        "1",
        "-filter_threads",
        "1",
        "-max_muxing_queue_size",
        "1024",
    ]);
}
