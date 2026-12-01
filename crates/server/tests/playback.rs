use axum::{
    body::Body,
    http::{Request, StatusCode},
    Router,
};
use http_body_util::BodyExt;
use pimg_server::{
    cache, router,
    storage::{file_hash, Library},
};
use serde_json::{json, Value};
use std::{path::Path, process::Command, time::Duration};
use tower::ServiceExt;

async fn call(app: &Router, method: &str, path: &str) -> (StatusCode, Value) {
    let r = app
        .clone()
        .oneshot(
            Request::builder()
                .method(method)
                .uri(path)
                .header("host", "127.0.0.1:4317")
                .header("x-pimg-request", "1")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    let code = r.status();
    (
        code,
        serde_json::from_slice(&r.into_body().collect().await.unwrap().to_bytes()).unwrap(),
    )
}
async fn import(app: &Router, path: &Path) -> Value {
    let name = path.file_name().unwrap().to_str().unwrap();
    let mut body=format!("--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{name}\"\r\nContent-Type: application/octet-stream\r\n\r\n").into_bytes();
    body.extend(std::fs::read(path).unwrap());
    body.extend(b"\r\n--boundary--\r\n");
    let r = app
        .clone()
        .oneshot(
            Request::builder()
                .method("POST")
                .uri("/api/import")
                .header("host", "127.0.0.1:4317")
                .header("x-pimg-request", "1")
                .header("content-type", "multipart/form-data; boundary=boundary")
                .body(Body::from(body))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(r.status(), StatusCode::OK);
    serde_json::from_slice::<Value>(&r.into_body().collect().await.unwrap().to_bytes()).unwrap()
        ["asset"]
        .clone()
}
fn audio(path: &Path) {
    assert!(Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=1",
            "-y"
        ])
        .arg(path)
        .status()
        .unwrap()
        .success());
}
async fn done(app: &Router, endpoint: &str) -> Value {
    tokio::time::timeout(Duration::from_secs(30), async {
        loop {
            let (code, s) = call(app, "GET", endpoint).await;
            assert_eq!(code, StatusCode::OK);
            if s["state"] != "running" {
                return s;
            }
            tokio::time::sleep(Duration::from_millis(30)).await;
        }
    })
    .await
    .unwrap()
}
async fn idle(lib: &Library) {
    let permit = tokio::time::timeout(Duration::from_secs(10), lib.media.acquire())
        .await
        .unwrap()
        .unwrap();
    drop(permit);
    assert!(std::fs::read_dir(lib.path(".pimg/cache").unwrap())
        .unwrap()
        .all(|e| {
            let name = e.unwrap().file_name().to_string_lossy().to_string();
            !name.ends_with(".source") && !name.contains(".tmp.")
        }));
}

#[tokio::test]
async fn compatibility_audio_video_are_complete_cached_bounded_and_versioned() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open_with_cache_budget(&temp.path().join("library"), 16 * 1024 * 1024)
        .await
        .unwrap();
    let app = router(lib.clone());
    let wav = temp.path().join("sample.wav");
    audio(&wav);
    let avi = temp.path().join("sample.avi");
    assert!(Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=1600x900:rate=10",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=660:duration=1",
            "-t",
            "1",
            "-c:v",
            "ffv1",
            "-c:a",
            "pcm_s16le"
        ])
        .arg(&avi)
        .status()
        .unwrap()
        .success());
    for source in [&wav, &avi] {
        let a = import(&app, source).await;
        let id = a["id"].as_str().unwrap();
        let hash = a["sha256"].as_str().unwrap();
        let endpoint = format!("/api/assets/{id}/playback?content={hash}");
        assert_eq!(call(&app, "GET", &endpoint).await.1["state"], "missing");
        let (code, first) = call(&app, "POST", &endpoint).await;
        assert_eq!(code, StatusCode::ACCEPTED);
        let duplicate = call(&app, "POST", &endpoint).await.1;
        assert!(duplicate["state"] == "ready" || duplicate["job"] == first["job"]);
        let ready = done(&app, &endpoint).await;
        assert_eq!(ready["state"], "ready", "{ready}");
        idle(&lib).await;
        let permit = lib.media.acquire().await.unwrap();
        assert_eq!(
            call(&app, "POST", &endpoint).await.1["state"],
            "ready",
            "cache hit must not acquire codec slot"
        );
        let url = ready["url"].as_str().unwrap();
        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri(url)
                    .header("host", "127.0.0.1:4317")
                    .header("range", "bytes=0-15")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::PARTIAL_CONTENT);
        assert_eq!(
            response.headers()["content-type"],
            if source == &wav {
                "audio/mp4"
            } else {
                "video/mp4"
            }
        );
        assert_eq!(
            response
                .into_body()
                .collect()
                .await
                .unwrap()
                .to_bytes()
                .len(),
            16
        );
        drop(permit);
        let output = lib.path(&cache::playback_path(id, hash)).unwrap();
        let probe = Command::new("ffprobe")
            .args([
                "-v",
                "error",
                "-show_streams",
                "-show_format",
                "-of",
                "json",
            ])
            .arg(&output)
            .output()
            .unwrap();
        assert!(probe.status.success());
        let probe: Value = serde_json::from_slice(&probe.stdout).unwrap();
        let streams = probe["streams"].as_array().unwrap();
        assert!(streams.iter().any(|s| s["codec_name"] == "aac"));
        if source == &avi {
            let video = streams.iter().find(|s| s["codec_type"] == "video").unwrap();
            assert_eq!(video["codec_name"], "h264");
            assert_eq!(video["width"], 1280);
            assert_eq!(video["height"], 720);
        }
        assert!(
            (probe["format"]["duration"]
                .as_str()
                .unwrap()
                .parse::<f64>()
                .unwrap()
                - 1.0)
                .abs()
                < 0.1
        );
        assert!(Command::new("ffmpeg")
            .args(["-v", "error", "-xerror", "-i"])
            .arg(&output)
            .args(["-f", "null", "-"])
            .status()
            .unwrap()
            .success());
        assert_eq!(
            file_hash(&lib.path(a["path"].as_str().unwrap()).unwrap())
                .await
                .unwrap(),
            hash
        );
        assert_eq!(
            lib.asset(id).await.unwrap().version,
            a["version"].as_i64().unwrap()
        );
        assert!(cache::bytes(&lib).await.unwrap() <= 16 * 1024 * 1024);
        assert_eq!(
            call(
                &app,
                "POST",
                &format!("/api/assets/{id}/playback?content=stale")
            )
            .await
            .0,
            StatusCode::CONFLICT
        );
        {
            let _cache = lib.cache.lock().await;
            cache::trim(&lib, 0).await.unwrap();
        }
        assert!(!output.exists());
        assert_eq!(call(&app, "GET", &endpoint).await.1["state"], "missing");
        assert_eq!(call(&app, "POST", &endpoint).await.0, StatusCode::ACCEPTED);
        assert_eq!(done(&app, &endpoint).await["state"], "ready");
        idle(&lib).await;
        if source == &wav {
            let body = json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":a["version"],"mode":"replace","operation":{"type":"audio","format":"wav","segments":[{"asset_id":id,"version":a["version"],"start":0.1,"end":0.6}]}});
            let response = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method("POST")
                        .uri("/api/edits")
                        .header("host", "127.0.0.1:4317")
                        .header("x-pimg-request", "1")
                        .header("content-type", "application/json")
                        .body(Body::from(body.to_string()))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert!(response.status().is_success());
            let job: Value =
                serde_json::from_slice(&response.into_body().collect().await.unwrap().to_bytes())
                    .unwrap();
            pimg_server::edits::next(&lib).await.unwrap();
            let edited = call(
                &app,
                "GET",
                &format!("/api/edits/{}", job["id"].as_str().unwrap()),
            )
            .await
            .1;
            assert_eq!(edited["state"], "complete", "{edited}");
            assert!(
                !output.exists(),
                "actual overwrite must remove old compatibility copy"
            );
            assert_eq!(call(&app, "GET", url).await.0, StatusCode::CONFLICT);
            let current = lib.asset(id).await.unwrap();
            assert_ne!(current.sha256, hash);
            let next = format!("/api/assets/{id}/playback?content={}", current.sha256);
            assert_eq!(call(&app, "GET", &next).await.1["state"], "missing");
            assert_eq!(call(&app, "POST", &next).await.0, StatusCode::ACCEPTED);
            assert_eq!(done(&app, &next).await["state"], "ready");
            idle(&lib).await;
        } else {
            let _cache = lib.cache.lock().await;
            cache::invalidate(&lib, id, hash).await.unwrap();
            assert!(!output.exists());
        }
    }
}

#[tokio::test]
async fn compatibility_cancellation_restart_reconciliation_and_backup() {
    let temp = tempfile::tempdir().unwrap();
    let root = temp.path().join("library");
    let lib = Library::open(&root).await.unwrap();
    let app = router(lib.clone());
    let wav = temp.path().join("cancel.wav");
    audio(&wav);
    let a = import(&app, &wav).await;
    let id = a["id"].as_str().unwrap();
    let hash = a["sha256"].as_str().unwrap();
    let endpoint = format!("/api/assets/{id}/playback?content={hash}");
    let permit = lib.media.acquire().await.unwrap();
    assert_eq!(
        call(&app, "POST", &endpoint).await.0,
        StatusCode::TOO_MANY_REQUESTS
    );
    drop(permit);
    let first = call(&app, "POST", &endpoint).await.1;
    let cancel = format!("{endpoint}&job={}", first["job"].as_str().unwrap());
    assert_eq!(call(&app, "DELETE", &cancel).await.1["state"], "canceled");
    idle(&lib).await;
    assert_eq!(cache::bytes(&lib).await.unwrap(), 0);
    assert_eq!(call(&app, "POST", &endpoint).await.0, StatusCode::ACCEPTED);
    assert_eq!(done(&app, &endpoint).await["state"], "ready");
    idle(&lib).await;
    drop(app);
    lib.db.close().await;
    drop(lib);
    let backup = temp.path().join("backup");
    pimg_server::backup::create(&root, &backup).await.unwrap();
    pimg_server::backup::verify(&backup).await.unwrap();
    let restored = temp.path().join("restored");
    pimg_server::backup::restore(&backup, &restored)
        .await
        .unwrap();
    let recovered = Library::open(&restored).await.unwrap();
    assert_eq!(cache::bytes(&recovered).await.unwrap(), 0);
    assert_eq!(
        call(&router(recovered.clone()), "GET", &endpoint).await.1["state"],
        "missing"
    );
    assert_eq!(
        file_hash(&recovered.path(a["path"].as_str().unwrap()).unwrap())
            .await
            .unwrap(),
        hash
    );
    recovered.db.close().await;
    drop(recovered);
    let lib = Library::open(&root).await.unwrap();
    let job = uuid::Uuid::new_v4().to_string();
    sqlx::query("UPDATE playback_jobs SET id=?,state='running'")
        .bind(&job)
        .execute(&lib.db)
        .await
        .unwrap();
    for suffix in [".source", ".tmp.mp4"] {
        std::fs::write(
            lib.path(&format!(".pimg/cache/{job}{suffix}")).unwrap(),
            b"interrupted",
        )
        .unwrap();
    }
    std::fs::remove_file(lib.path(&cache::playback_path(id, hash)).unwrap()).unwrap();
    lib.db.close().await;
    drop(lib);
    let reopened = Library::open(&root).await.unwrap();
    let status = call(&router(reopened.clone()), "GET", &endpoint).await.1;
    assert_eq!(status["state"], "failed");
    assert!(status["error"].as_str().unwrap().contains("重启"));
    assert_eq!(cache::bytes(&reopened).await.unwrap(), 0);
    idle(&reopened).await;
    assert_eq!(
        call(
            &router(reopened.clone()),
            "GET",
            &format!("/api/assets/{id}/playback/file?content={hash}")
        )
        .await
        .0,
        StatusCode::NOT_FOUND
    );
}

#[tokio::test]
async fn compatibility_rejects_over_budget_output_and_external_source_changes() {
    let temp = tempfile::tempdir().unwrap();
    let mut lib = Library::open(temp.path()).await.unwrap();
    // Inject a tiny budget to exercise the same limit path without a large fixture.
    lib.cache_budget = 256;
    let app = router(lib.clone());
    let wav = temp.path().join("limited.wav");
    audio(&wav);
    let a = import(&app, &wav).await;
    let id = a["id"].as_str().unwrap();
    let hash = a["sha256"].as_str().unwrap();
    let endpoint = format!("/api/assets/{id}/playback?content={hash}");
    assert_eq!(call(&app, "POST", &endpoint).await.0, StatusCode::ACCEPTED);
    let failed = done(&app, &endpoint).await;
    assert_eq!(failed["state"], "failed", "{failed}");
    idle(&lib).await;
    assert_eq!(cache::bytes(&lib).await.unwrap(), 0);
    assert!(!lib.path(&cache::playback_path(id, hash)).unwrap().exists());
    assert_eq!(
        file_hash(&lib.path(a["path"].as_str().unwrap()).unwrap())
            .await
            .unwrap(),
        hash
    );
    let mut bytes = std::fs::read(&wav).unwrap();
    let last = bytes.len() - 1;
    bytes[last] ^= 1;
    std::fs::write(lib.path(a["path"].as_str().unwrap()).unwrap(), bytes).unwrap();
    assert_eq!(call(&app, "POST", &endpoint).await.0, StatusCode::ACCEPTED);
    let failed = done(&app, &endpoint).await;
    assert_eq!(failed["state"], "failed");
    assert!(failed["error"].as_str().unwrap().contains("外部修改"));
    idle(&lib).await;
    assert_eq!(cache::bytes(&lib).await.unwrap(), 0);
}

#[tokio::test]
async fn compatibility_cancel_stops_an_active_encoder_and_discards_output() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(&temp.path().join("library")).await.unwrap();
    let app = router(lib.clone());
    let video = temp.path().join("cancel-active.avi");
    assert!(Command::new("ffmpeg")
        .args([
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "testsrc=size=1280x720:rate=30",
            "-t",
            "20",
            "-c:v",
            "ffv1",
            "-threads",
            "1"
        ])
        .arg(&video)
        .status()
        .unwrap()
        .success());
    let a = import(&app, &video).await;
    let id = a["id"].as_str().unwrap();
    let hash = a["sha256"].as_str().unwrap();
    let endpoint = format!("/api/assets/{id}/playback?content={hash}");
    let job = call(&app, "POST", &endpoint).await.1;
    let job_id = job["job"].as_str().unwrap();
    let output = lib.path(&format!(".pimg/cache/{job_id}.tmp.mp4")).unwrap();
    tokio::time::timeout(Duration::from_secs(10), async {
        while !output.exists() {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .unwrap();
    assert_eq!(call(&app, "GET", &endpoint).await.1["state"], "running");
    assert_eq!(lib.media.available_permits(), 0);
    assert_eq!(
        call(&app, "DELETE", &format!("{endpoint}&job={job_id}"))
            .await
            .1["state"],
        "canceled"
    );
    idle(&lib).await;
    assert!(!output.exists());
    assert_eq!(call(&app, "GET", &endpoint).await.1["state"], "canceled");
    assert_eq!(cache::bytes(&lib).await.unwrap(), 0);
    assert_eq!(
        file_hash(&lib.path(a["path"].as_str().unwrap()).unwrap())
            .await
            .unwrap(),
        hash
    );
}
