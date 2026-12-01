use pimg_server::media;
use std::{
    path::Path,
    process::{Command, Stdio},
};

fn generate(tool: &str, args: &[&str], output: &Path) {
    let status = Command::new(tool)
        .args(args)
        .arg(output)
        .env("VIPS_CONCURRENCY", "1")
        .env("OMP_NUM_THREADS", "1")
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .unwrap();
    assert!(
        status.success(),
        "fixture generation failed: {}",
        output.display()
    );
}

#[tokio::test]
async fn recognizes_real_image_video_and_audio_formats() {
    let temp = tempfile::tempdir().unwrap();
    let source = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/sample.png");
    for extension in ["jpg", "png", "gif", "webp", "tiff", "heic", "avif"] {
        let path = temp.path().join(format!("sample.{extension}"));
        generate("vips", &["copy", source.to_str().unwrap()], &path);
        let info = media::probe(&path, path.file_name().unwrap().to_str().unwrap())
            .await
            .unwrap_or_else(|e| panic!("{extension}: {}", e.1));
        assert_eq!(
            (info.width, info.height),
            (Some(32), Some(24)),
            "{extension}"
        );
    }
    for (extension, codec) in [
        ("mp4", "libx264"),
        ("mov", "libx264"),
        ("avi", "mpeg4"),
        ("mkv", "libx264"),
        ("webm", "libvpx-vp9"),
    ] {
        let path = temp.path().join(format!("sample.{extension}"));
        generate(
            "ffmpeg",
            &[
                "-nostdin",
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                "color=red:size=32x24:rate=5",
                "-t",
                "0.4",
                "-c:v",
                codec,
                "-threads",
                "1",
            ],
            &path,
        );
        let info = media::probe(&path, path.file_name().unwrap().to_str().unwrap())
            .await
            .unwrap_or_else(|e| panic!("{extension}: {}", e.1));
        assert_eq!(
            (info.width, info.height),
            (Some(32), Some(24)),
            "{extension}"
        );
        assert!(info.duration.unwrap() > 0.0);
        if extension == "mp4" {
            assert!(media::probe(&path, "disguised.m4a").await.is_err());
        }
    }
    for extension in ["mp3", "wav", "flac", "m4a", "aac", "ogg"] {
        let path = temp.path().join(format!("sample.{extension}"));
        generate(
            "ffmpeg",
            &[
                "-nostdin",
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=0.25",
                "-threads",
                "1",
            ],
            &path,
        );
        let info = media::probe(&path, path.file_name().unwrap().to_str().unwrap())
            .await
            .unwrap_or_else(|e| panic!("{extension}: {}", e.1));
        assert_eq!(info.width, None);
        assert!(info.duration.unwrap() > 0.0);
        if extension == "m4a" {
            assert!(media::probe(&path, "disguised.mp4").await.is_err());
        }
    }
}
