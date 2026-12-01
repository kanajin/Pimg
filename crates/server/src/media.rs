use crate::{
    error::{Error, Result},
    process,
    storage::{media_type, Library},
};
use std::{path::Path, time::Duration};
use tokio::{fs, io::AsyncReadExt, process::Command};

pub const MAX_PIXELS: u64 = 80_000_000;
pub const MAX_DIMENSION: u64 = 32_768;

pub struct Metadata {
    pub format: String,
    pub has_audio: bool,
    pub hdr: bool,
    pub width: Option<i64>,
    pub height: Option<i64>,
    pub duration: Option<f64>,
}

// Validate the signature before handing untrusted bytes to general-purpose parsers.
fn signature(name: &str, b: &[u8]) -> Result<&'static str> {
    let ext = Path::new(name)
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    let riff = |tag: &[u8]| b.starts_with(b"RIFF") && b.get(8..12) == Some(tag);
    let bmff = b.get(4..8) == Some(b"ftyp")
        || b.get(4..8) == Some(b"moov")
        || b.get(4..8) == Some(b"mdat")
        || b.get(4..8) == Some(b"wide")
        || b.get(4..8) == Some(b"free");
    let brand = |brands: &[&[u8]]| {
        b.get(4..8) == Some(b"ftyp")
            && b.get(8..).is_some_and(|rest| {
                rest.as_chunks::<4>()
                    .0
                    .iter()
                    .any(|chunk| brands.contains(&chunk.as_slice()))
            })
    };
    let (valid, format) = match ext.as_str() {
        "jpg" | "jpeg" => (b.starts_with(&[255, 216, 255]), "jpeg"),
        "png" => (b.starts_with(b"\x89PNG\r\n\x1a\n"), "png"),
        "gif" => (b.starts_with(b"GIF87a") || b.starts_with(b"GIF89a"), "gif"),
        "webp" => (riff(b"WEBP"), "webp"),
        "tif" | "tiff" => (
            b.starts_with(b"II\x2a\0")
                || b.starts_with(b"MM\0\x2a")
                || b.starts_with(b"II\x2b\0")
                || b.starts_with(b"MM\0\x2b"),
            "tiff",
        ),
        "avif" => (brand(&[b"avif", b"avis"]), "avif"),
        "heic" | "heif" => (
            brand(&[b"heic", b"heix", b"hevc", b"hevx", b"mif1", b"msf1"])
                && !brand(&[b"avif", b"avis"]),
            "heif",
        ),
        "mp4" | "m4v" | "mov" | "m4a" => (bmff, "mov"),
        "avi" => (riff(b"AVI "), "avi"),
        "mkv" | "webm" => (b.starts_with(&[0x1a, 0x45, 0xdf, 0xa3]), "matroska"),
        "wav" => (
            riff(b"WAVE") || (b.starts_with(b"RF64") && b.get(8..12) == Some(b"WAVE")),
            "wav",
        ),
        "flac" => (b.starts_with(b"fLaC"), "flac"),
        "mp3" => (
            b.starts_with(b"ID3") || (b.len() > 1 && b[0] == 255 && b[1] & 0xe6 == 0xe2),
            "mp3",
        ),
        "aac" => (
            b.starts_with(b"ID3") || (b.len() > 1 && b[0] == 255 && b[1] & 0xf6 == 0xf0),
            "aac",
        ),
        "ogg" => (b.starts_with(b"OggS"), "ogg"),
        _ => (false, ""),
    };
    if valid {
        Ok(format)
    } else {
        Err(Error::bad("文件内容与扩展名不符，或文件头已损坏"))
    }
}

fn dimensions(width: u64, height: u64) -> Result<()> {
    if width == 0
        || height == 0
        || width > MAX_DIMENSION
        || height > MAX_DIMENSION
        || width.saturating_mul(height) > MAX_PIXELS
    {
        return Err(Error::bad(
            "媒体尺寸超限：每帧最多 8000 万像素，单边最多 32768 像素",
        ));
    }
    Ok(())
}

pub fn ffmpeg_input(command: &mut Command, format: &str) {
    command.args([
        "-v",
        "error",
        "-threads",
        "1",
        "-max_alloc",
        "134217728",
        "-max_pixels",
        "80000000",
        "-probesize",
        "8388608",
        "-analyzeduration",
        "5000000",
        "-max_streams",
        "32",
        "-protocol_whitelist",
        "file",
        "-format_whitelist",
        format,
        "-f",
        format,
    ]);
    if format == "mov" {
        command.args(["-enable_drefs", "0", "-use_absolute_path", "0"]);
    }
}

// Caller owns the shared media permit, including throughout thumbnail generation.
pub async fn probe(path: &Path, name: &str) -> Result<Metadata> {
    let (kind, _) = media_type(name)?;
    let mut file = fs::File::open(path).await?;
    let mut header = [0u8; 256];
    let count = file.read(&mut header).await?;
    let format = signature(name, &header[..count])?;
    // PNG dimensions are available before any decoder allocation.
    if format == "png" && count >= 24 {
        dimensions(
            u32::from_be_bytes(header[16..20].try_into().unwrap()) as u64,
            u32::from_be_bytes(header[20..24].try_into().unwrap()) as u64,
        )?;
    }
    if kind == "image" {
        let mut command = Command::new("vipsheader");
        command
            .args([
                "--vips-concurrency=1",
                "--vips-cache-max-memory=33554432",
                "-a",
            ])
            .arg(path);
        let output = process::run(&mut command, Duration::from_secs(10)).await?;
        let text = String::from_utf8_lossy(&output);
        let field = |key: &str| {
            text.lines()
                .find_map(|line| line.strip_prefix(key)?.trim().parse::<u64>().ok())
        };
        let width = field("width:").ok_or_else(|| Error::bad("无法读取图片宽度"))?;
        let height = field("height:").ok_or_else(|| Error::bad("无法读取图片高度"))?;
        dimensions(width, height)?;
        return Ok(Metadata {
            format: format.into(),
            has_audio: false,
            hdr: false,
            width: Some(width as i64),
            height: Some(height as i64),
            duration: None,
        });
    }
    let mut command = Command::new("ffprobe");
    ffmpeg_input(&mut command, format);
    command.args(["-show_entries", "stream=codec_type,codec_name,width,height,color_transfer:stream_disposition=attached_pic:format=duration", "-of", "json"]).arg(path);
    let bytes = process::run(&mut command, Duration::from_secs(10)).await?;
    let value: serde_json::Value =
        serde_json::from_slice(&bytes).map_err(|_| Error::bad("媒体探测结果无效"))?;
    let streams = value["streams"]
        .as_array()
        .ok_or_else(|| Error::bad("媒体缺少可识别的音视频流"))?;
    let visual = streams
        .iter()
        .find(|s| s["codec_type"] == "video" && s["disposition"]["attached_pic"] != 1);
    let audio = streams
        .iter()
        .find(|s| s["codec_type"] == "audio" && s["codec_name"].is_string());
    if (kind == "video" && visual.is_none())
        || (kind == "audio" && (audio.is_none() || visual.is_some()))
    {
        return Err(Error::bad("实际音视频类型与扩展名不符，或缺少有效媒体流"));
    }
    let mut width = None;
    let mut height = None;
    // Check all visual streams, including album covers, before any later decode.
    for stream in streams.iter().filter(|s| s["codec_type"] == "video") {
        let w = stream["width"].as_u64().unwrap_or(0);
        let h = stream["height"].as_u64().unwrap_or(0);
        dimensions(w, h)?;
    }
    if let Some(stream) = visual {
        width = stream["width"].as_i64();
        height = stream["height"].as_i64();
    }
    let duration = value["format"]["duration"]
        .as_str()
        .and_then(|s| s.parse::<f64>().ok())
        .filter(|d| d.is_finite() && *d >= 0.0);
    Ok(Metadata {
        format: format.into(),
        has_audio: audio.is_some(),
        hdr: visual.is_some_and(|s| {
            matches!(
                s["color_transfer"].as_str(),
                Some("smpte2084" | "arib-std-b67")
            )
        }),
        width,
        height,
        duration,
    })
}

pub async fn store(lib: &Library, id: &str, result: &Metadata) -> Result<()> {
    sqlx::query("UPDATE assets SET media_format=?,width=?,height=?,duration=?,probe_status='ready',media_error=NULL WHERE id=?")
        .bind(&result.format).bind(result.width).bind(result.height).bind(result.duration).bind(id).execute(&lib.db).await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn signature_and_dimensions_boundaries() {
        assert!(signature("x.jpg", b"<svg></svg>").is_err());
        assert!(signature("x.mp4", b"#EXTM3U\nhttps://example.com").is_err());
        assert!(dimensions(10_000, 8_000).is_ok());
        assert!(dimensions(10_000, 8_001).is_err());
        assert!(dimensions(0, 1).is_err());
        assert!(dimensions(32_769, 1).is_err());
    }
}
