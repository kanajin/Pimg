use axum::{
    body::Body,
    http::{Request, StatusCode},
    Router,
};
use http_body_util::BodyExt;
use pimg_server::{router, storage::Library};
use serde_json::{json, Value};
use tempfile::TempDir;
use tower::ServiceExt;

fn fixture(seed: &[u8]) -> Vec<u8> {
    let png = include_bytes!("fixtures/sample.png");
    let mut result = png[..png.len() - 12].to_vec();
    let content = [b"seed\0".as_slice(), seed].concat();
    let payload = [b"tEXt".as_slice(), &content].concat();
    let mut crc = 0xffffffffu32;
    for byte in &payload {
        crc ^= *byte as u32;
        for _ in 0..8 {
            crc = (crc >> 1) ^ if crc & 1 != 0 { 0xedb88320 } else { 0 };
        }
    }
    result.extend((content.len() as u32).to_be_bytes());
    result.extend(payload);
    result.extend((crc ^ 0xffffffff).to_be_bytes());
    result.extend(&png[png.len() - 12..]);
    result
}

async fn setup() -> (TempDir, Library, Router) {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    (temp, lib, app)
}

async fn request(
    app: &Router,
    method: &str,
    path: &str,
    data: Option<Value>,
) -> (StatusCode, Value) {
    let response = app
        .clone()
        .oneshot(
            Request::builder()
                .method(method)
                .uri(path)
                .header("host", "127.0.0.1:4317")
                .header("x-pimg-request", "1")
                .header("content-type", "application/json")
                .body(Body::from(data.map(|v| v.to_string()).unwrap_or_default()))
                .unwrap(),
        )
        .await
        .unwrap();
    let status = response.status();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    (status, serde_json::from_slice(&bytes).unwrap())
}

async fn upload(app: &Router, name: &str, data: &[u8]) -> (StatusCode, Value) {
    upload_to(app, name, data, "/api/import").await
}

async fn upload_to(app: &Router, name: &str, data: &[u8], endpoint: &str) -> (StatusCode, Value) {
    let data = if data.is_empty() {
        Vec::new()
    } else {
        fixture(data)
    };
    upload_raw(app, name, &data, endpoint).await
}

async fn upload_raw(app: &Router, name: &str, data: &[u8], endpoint: &str) -> (StatusCode, Value) {
    let mut body = format!("--boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{name}\"\r\nContent-Type: image/png\r\n\r\n").into_bytes();
    body.extend(data);
    body.extend(b"\r\n--boundary--\r\n");
    let response = app
        .clone()
        .oneshot(
            Request::builder()
                .method("POST")
                .uri(endpoint)
                .header("host", "127.0.0.1:4317")
                .header("x-pimg-request", "1")
                .header("content-type", "multipart/form-data; boundary=boundary")
                .body(Body::from(body))
                .unwrap(),
        )
        .await
        .unwrap();
    let status = response.status();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    (status, serde_json::from_slice(&bytes).unwrap())
}

#[tokio::test]
async fn import_move_tag_deduplicate_and_reopen() {
    let (temp, lib, app) = setup().await;
    let (status, first) = upload(&app, "海边.png", b"fixture-original-bytes").await;
    assert_eq!(status, StatusCode::OK, "{first}");
    let id = first["asset"]["id"].as_str().unwrap();
    assert_eq!(first["asset"]["path"], "未分组/海边.png");
    assert_eq!(first["asset"]["version"], 1);
    let (_, group) = request(&app, "POST", "/api/groups", Some(json!({"name":"旅行"}))).await;
    let (status, edited) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{id}"),
        Some(json!({"version":1,"group_ids":[group["id"]],"tags":[" 海边 ","夏天","海边"]})),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{edited}");
    assert_eq!(edited["path"], "旅行/海边.png");
    assert_eq!(edited["tags"], json!(["海边", "夏天"]));
    assert!(!temp.path().join("未分组/海边.png").exists());
    assert_eq!(
        std::fs::read(temp.path().join("旅行/海边.png")).unwrap(),
        fixture(b"fixture-original-bytes")
    );
    let (_, duplicate) = upload(&app, "另一个名字.png", b"fixture-original-bytes").await;
    assert_eq!(duplicate["duplicate"], true);
    assert_eq!(duplicate["asset"]["id"], id);
    assert_eq!(duplicate["asset"]["tags"], edited["tags"]);
    let (_, waiting) = request(&app, "GET", "/api/assets?view=unorganized", None).await;
    assert_eq!(waiting["total"], 0);
    let (_, search) = request(&app, "GET", "/api/assets?q=%E5%A4%8F%E5%A4%A9", None).await;
    assert_eq!(search["total"], 1);
    drop(app);
    lib.db.close().await;
    drop(lib);
    let reopened = Library::open(temp.path()).await.unwrap();
    assert_eq!(reopened.asset(id).await.unwrap().tags, vec!["海边", "夏天"]);
}

#[tokio::test]
async fn same_name_never_overwrites_and_stale_edits_conflict() {
    let (temp, _lib, app) = setup().await;
    let (_, first) = upload(&app, "photo.png", b"first").await;
    let (_, second) = upload(&app, "PHOTO.png", b"second").await;
    assert_eq!(second["asset"]["path"], "未分组/PHOTO (1).png");
    assert_eq!(
        std::fs::read(temp.path().join("未分组/photo.png")).unwrap(),
        fixture(b"first")
    );
    let path = format!("/api/assets/{}", first["asset"]["id"].as_str().unwrap());
    let update = json!({"version":1,"group_ids":[],"tags":["one"]});
    assert_eq!(
        request(&app, "PATCH", &path, Some(update.clone())).await.0,
        StatusCode::OK
    );
    assert_eq!(
        request(&app, "PATCH", &path, Some(update)).await.0,
        StatusCode::CONFLICT
    );
    assert_eq!(
        request(&app, "GET", &path, None).await.1["tags"],
        json!(["one"])
    );
}

#[tokio::test]
async fn range_reads_and_paginated_filters() {
    let (_temp, _lib, app) = setup().await;
    let (_, asset) = upload(&app, "clip.png", b"0123456789").await;
    let path = format!(
        "/api/assets/{}/original",
        asset["asset"]["id"].as_str().unwrap()
    );
    let response = app
        .clone()
        .oneshot(
            Request::builder()
                .uri(path)
                .header("host", "127.0.0.1:4317")
                .header("range", "bytes=2-5")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(
        response.headers()["content-range"],
        format!("bytes 2-5/{}", fixture(b"0123456789").len())
    );
    assert_eq!(
        &response.into_body().collect().await.unwrap().to_bytes()[..],
        &fixture(b"0123456789")[2..6]
    );
    assert_eq!(
        request(&app, "GET", "/api/assets?kind=video", None).await.1["total"],
        0
    );
    assert_eq!(
        request(&app, "GET", "/api/assets?view=untagged&limit=9999", None)
            .await
            .1["limit"],
        120
    );
    assert_eq!(
        request(&app, "GET", "/api/assets?offset=1", None).await.1["items"],
        json!([])
    );
}

#[tokio::test]
async fn rejects_unsafe_uploads_and_cross_site_mutations() {
    let (_temp, _lib, app) = setup().await;
    for filename in ["../outside.png", "CON.png", "active.html", "active.svg"] {
        assert_eq!(
            upload(&app, filename, b"payload").await.0,
            StatusCode::BAD_REQUEST
        );
    }
    assert_eq!(
        upload(&app, "empty.png", b"").await.0,
        StatusCode::BAD_REQUEST
    );
    for (host, origin, token) in [
        ("evil.test", "http://localhost:4317", "1"),
        ("127.0.0.1:4317", "https://evil.test", "1"),
        ("localhost:4317", "http://localhost:4317", ""),
    ] {
        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/groups")
                    .header("host", host)
                    .header("origin", origin)
                    .header("x-pimg-request", token)
                    .header("content-type", "application/json")
                    .body(Body::from("{\"name\":\"bad\"}"))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::FORBIDDEN);
    }
    assert_eq!(
        request(&app, "GET", "/api/library", None).await.1["total"],
        0
    );
}

#[tokio::test]
async fn journal_recovers_a_move_interrupted_after_file_publication() {
    let (temp, lib, app) = setup().await;
    let (_, asset) = upload(&app, "recover.png", b"recovery bytes").await;
    let id = asset["asset"]["id"].as_str().unwrap();
    let (_, group) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"恢复测试"})),
    )
    .await;
    sqlx::query("INSERT INTO file_operations (asset_id,source,destination,group_id,tags) VALUES (?,?,?,?,?)")
        .bind(id).bind("未分组/recover.png").bind("恢复测试/recover.png").bind(group["id"].as_str().unwrap()).bind("[\"恢复\"]")
        .execute(&lib.db).await.unwrap();
    std::fs::hard_link(
        temp.path().join("未分组/recover.png"),
        temp.path().join("恢复测试/recover.png"),
    )
    .unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let reopened = Library::open(temp.path()).await.unwrap();
    let recovered = reopened.asset(id).await.unwrap();
    assert_eq!(recovered.path, "恢复测试/recover.png");
    assert_eq!(recovered.tags, vec!["恢复"]);
    assert!(!temp.path().join("未分组/recover.png").exists());
    let count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM file_operations")
        .fetch_one(&reopened.db)
        .await
        .unwrap();
    assert_eq!(count, 0);
}

#[tokio::test]
async fn recovery_refuses_a_different_destination_and_preserves_both_files() {
    let (temp, lib, app) = setup().await;
    let (_, asset) = upload(&app, "safe.png", b"safe original").await;
    let id = asset["asset"]["id"].as_str().unwrap();
    std::fs::write(temp.path().join("未分组/other.png"), b"different file").unwrap();
    sqlx::query(
        "INSERT INTO file_operations (asset_id,source,destination,tags) VALUES (?,?,?,'[]')",
    )
    .bind(id)
    .bind("未分组/safe.png")
    .bind("未分组/other.png")
    .execute(&lib.db)
    .await
    .unwrap();
    assert!(lib.recover().await.is_err());
    assert_eq!(
        std::fs::read(temp.path().join("未分组/safe.png")).unwrap(),
        fixture(b"safe original")
    );
    assert_eq!(
        std::fs::read(temp.path().join("未分组/other.png")).unwrap(),
        b"different file"
    );
    assert_eq!(lib.asset(id).await.unwrap().version, 1);
}

#[tokio::test]
async fn only_one_service_can_open_a_library() {
    let (temp, _lib, _app) = setup().await;
    assert!(Library::open(temp.path()).await.is_err());
}

#[tokio::test]
async fn committed_recovery_preserves_last_source_when_destination_is_missing() {
    let (temp, lib, app) = setup().await;
    let (_, asset) = upload(&app, "last-copy.png", b"last good copy").await;
    let id = asset["asset"]["id"].as_str().unwrap();
    sqlx::query("UPDATE assets SET path='未分组/restored.png', version=2 WHERE id=?")
        .bind(id)
        .execute(&lib.db)
        .await
        .unwrap();
    sqlx::query("INSERT INTO file_operations (asset_id,source,destination,tags,phase) VALUES (?,?,?,'[]','committed')")
        .bind(id).bind("未分组/last-copy.png").bind("未分组/restored.png")
        .execute(&lib.db).await.unwrap();
    lib.recover().await.unwrap();
    assert_eq!(
        std::fs::read(temp.path().join("未分组/restored.png")).unwrap(),
        fixture(b"last good copy")
    );
    assert!(!temp.path().join("未分组/last-copy.png").exists());
    assert_eq!(lib.asset(id).await.unwrap().version, 2);
}

#[cfg(unix)]
#[tokio::test]
async fn refuses_symlink_escape() {
    let (temp, lib, app) = setup().await;
    let outside = tempfile::tempdir().unwrap();
    std::os::unix::fs::symlink(outside.path(), temp.path().join("escape")).unwrap();
    assert!(lib.path("escape/private.png").is_err());
    assert_eq!(
        request(&app, "POST", "/api/groups", Some(json!({"name":"escape"})))
            .await
            .0,
        StatusCode::CONFLICT
    );
}

#[tokio::test]
async fn groups_have_independent_files_shared_metadata_and_no_duplicate_listing() {
    let (temp, lib, app) = setup().await;
    let (_, uploaded) = upload(&app, "multi.png", b"shared content").await;
    let id = uploaded["asset"]["id"].as_str().unwrap();
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"旅行"}))).await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"参考"}))).await;
    let endpoint = format!("/api/assets/{id}");
    let (status, asset) = request(
        &app,
        "PATCH",
        &endpoint,
        Some(json!({"version":1,"group_ids":[a["id"],b["id"]],"tags":["共享"]})),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{asset}");
    assert_eq!(asset["locations"].as_array().unwrap().len(), 2);
    assert!(!temp.path().join("未分组/multi.png").exists());
    for folder in ["旅行", "参考"] {
        assert_eq!(
            std::fs::read(temp.path().join(folder).join("multi.png")).unwrap(),
            fixture(b"shared content")
        );
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        assert_ne!(
            std::fs::metadata(temp.path().join("旅行/multi.png"))
                .unwrap()
                .ino(),
            std::fs::metadata(temp.path().join("参考/multi.png"))
                .unwrap()
                .ino()
        );
    }
    assert_eq!(
        request(&app, "GET", "/api/assets", None).await.1["total"],
        1
    );
    let (_, info) = request(&app, "GET", "/api/library", None).await;
    assert_eq!(info["copies"], 2);
    assert_eq!(info["stored_bytes"], fixture(b"shared content").len() * 2);
    for group in [&a, &b] {
        let (_, list) = request(
            &app,
            "GET",
            &format!("/api/assets?group={}", group["id"].as_str().unwrap()),
            None,
        )
        .await;
        assert_eq!(list["total"], 1);
        assert_eq!(list["items"][0]["tags"], json!(["共享"]));
    }
    let (_, remaining) = request(
        &app,
        "PATCH",
        &endpoint,
        Some(json!({"version":2,"group_ids":[b["id"]],"tags":["共享"]})),
    )
    .await;
    assert_eq!(remaining["locations"].as_array().unwrap().len(), 1);
    assert!(!temp.path().join("旅行/multi.png").exists());
    assert!(temp.path().join("参考/multi.png").exists());
    let (_, ungrouped) = request(
        &app,
        "PATCH",
        &endpoint,
        Some(json!({"version":3,"group_ids":[],"tags":["共享"]})),
    )
    .await;
    assert_eq!(ungrouped["path"], "未分组/multi.png");
    assert!(temp.path().join("未分组/multi.png").exists());
    assert!(!temp.path().join("参考/multi.png").exists());
    assert_eq!(lib.asset(id).await.unwrap().tags, vec!["共享"]);
}

#[tokio::test]
async fn duplicate_import_adds_group_without_removing_previous_groups() {
    let (_temp, _lib, app) = setup().await;
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"A"}))).await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"B"}))).await;
    let (_, first) = upload_to(
        &app,
        "same.png",
        b"duplicate",
        &format!("/api/import?group={}", a["id"].as_str().unwrap()),
    )
    .await;
    let id = first["asset"]["id"].as_str().unwrap();
    request(
        &app,
        "PATCH",
        &format!("/api/assets/{id}"),
        Some(json!({"version":1,"group_ids":[a["id"]],"tags":["保留"]})),
    )
    .await;
    let (_, added) = upload_to(
        &app,
        "rename.png",
        b"duplicate",
        &format!("/api/import?group={}", b["id"].as_str().unwrap()),
    )
    .await;
    assert_eq!(added["asset"]["id"], id);
    assert_eq!(added["group_added"], true);
    assert_eq!(added["asset"]["tags"], json!(["保留"]));
    assert_eq!(added["asset"]["group_ids"].as_array().unwrap().len(), 2);
    let (_, again) = upload_to(
        &app,
        "same.png",
        b"duplicate",
        &format!("/api/import?group={}", b["id"].as_str().unwrap()),
    )
    .await;
    assert_eq!(again["group_added"], false);
    assert_eq!(again["asset"]["version"], added["asset"]["version"]);
}

#[tokio::test]
async fn invalid_group_and_externally_modified_copy_do_not_commit_metadata() {
    let (temp, _lib, app) = setup().await;
    let (_, first) = upload(&app, "safe.png", b"trusted bytes").await;
    let id = first["asset"]["id"].as_str().unwrap();
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"A"}))).await;
    let endpoint = format!("/api/assets/{id}");
    assert_eq!(
        request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"version":1,"group_ids":["missing"],"tags":[]}))
        )
        .await
        .0,
        StatusCode::NOT_FOUND
    );
    std::fs::write(temp.path().join("未分组/safe.png"), b"external bytes").unwrap();
    assert_eq!(
        request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"version":1,"group_ids":[a["id"]],"tags":[]}))
        )
        .await
        .0,
        StatusCode::CONFLICT
    );
    assert!(!temp.path().join("A/safe.png").exists());
    assert_eq!(request(&app, "GET", &endpoint, None).await.1["version"], 1);
}

#[tokio::test]
async fn partial_multigroup_copy_recovers_after_reopen() {
    let (temp, lib, app) = setup().await;
    let (_, first) = upload(&app, "recover.png", b"copy recovery").await;
    let id = first["asset"]["id"].as_str().unwrap();
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"A"}))).await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"B"}))).await;
    let plan = json!({"source":"未分组/recover.png","sha256":first["asset"]["sha256"],"locations":[{"group_id":a["id"],"path":"A/recover.png"},{"group_id":b["id"],"path":"B/recover.png"}],"copies":[{"destination":"A/recover.png","staging":".pimg/staging/one.part"},{"destination":"B/recover.png","staging":".pimg/staging/two.part"}],"remove":["未分组/recover.png"],"tags":"[\"恢复\"]"});
    sqlx::query("INSERT INTO membership_operations(asset_id,plan) VALUES (?,?)")
        .bind(id)
        .bind(plan.to_string())
        .execute(&lib.db)
        .await
        .unwrap();
    std::fs::copy(
        temp.path().join("未分组/recover.png"),
        temp.path().join("A/recover.png"),
    )
    .unwrap();
    std::fs::write(temp.path().join(".pimg/staging/two.part"), b"interrupted").unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let reopened = Library::open(temp.path()).await.unwrap();
    let asset = reopened.asset(id).await.unwrap();
    assert_eq!(asset.locations.len(), 2);
    assert_eq!(asset.version, 2);
    assert_eq!(asset.tags, vec!["恢复"]);
    assert!(!temp.path().join("未分组/recover.png").exists());
    assert_eq!(
        std::fs::read(temp.path().join("B/recover.png")).unwrap(),
        fixture(b"copy recovery")
    );
    assert_eq!(
        std::fs::read_dir(temp.path().join(".pimg/staging"))
            .unwrap()
            .count(),
        0
    );
}

#[tokio::test]
async fn upgrades_v1_database_with_backup_without_changing_identity() {
    let temp = tempfile::tempdir().unwrap();
    std::fs::create_dir(temp.path().join(".pimg")).unwrap();
    std::fs::create_dir(temp.path().join("未分组")).unwrap();
    std::fs::write(temp.path().join("未分组/old.png"), b"legacy").unwrap();
    let options = sqlx::sqlite::SqliteConnectOptions::new()
        .filename(temp.path().join(".pimg/library.sqlite"))
        .create_if_missing(true);
    let db = sqlx::sqlite::SqlitePoolOptions::new()
        .connect_with(options)
        .await
        .unwrap();
    let mut migrator = sqlx::migrate!();
    migrator.migrations = std::borrow::Cow::Owned(
        migrator
            .migrations
            .iter()
            .filter(|m| m.version == 1)
            .cloned()
            .collect(),
    );
    migrator.run(&db).await.unwrap();
    sqlx::query("INSERT INTO assets(id,name,path,sha256,size,kind,mime,tags,version,ready) VALUES ('stable-id','old.png','未分组/old.png','legacy',6,'image','image/png','[\"旧标签\"]',7,1)")
        .execute(&db).await.unwrap();
    db.close().await;
    let lib = Library::open(temp.path()).await.unwrap();
    let asset = lib.asset("stable-id").await.unwrap();
    assert_eq!(asset.locations.len(), 1);
    assert_eq!(asset.tags, vec!["旧标签"]);
    assert_eq!(asset.version, 7);
    assert_eq!(
        std::fs::read_dir(temp.path().join(".pimg/backups"))
            .unwrap()
            .count(),
        1
    );
    assert_eq!(
        std::fs::read(temp.path().join("未分组/old.png")).unwrap(),
        b"legacy"
    );
}

#[tokio::test]
async fn rejects_fake_truncated_and_oversized_media_without_staging_residue() {
    let (temp, _lib, app) = setup().await;
    let mut giant = fixture(b"huge");
    giant[16..20].copy_from_slice(&100_000u32.to_be_bytes());
    for (name, data, error) in [
        ("fake.jpg", b"<svg><script/></svg>".to_vec(), "内容与扩展名"),
        ("wrong.jpg", fixture(b"png bytes"), "内容与扩展名"),
        (
            "playlist.mp4",
            b"#EXTM3U\nhttp://127.0.0.1/private".to_vec(),
            "内容与扩展名",
        ),
        ("broken.png", b"\x89PNG\r\n\x1a\n".to_vec(), "无法解析"),
        ("huge.png", giant, "尺寸超限"),
    ] {
        let (status, result) = upload_raw(&app, name, &data, "/api/import").await;
        assert_eq!(status, StatusCode::BAD_REQUEST, "{name}: {result}");
        assert!(
            result["error"].as_str().unwrap().contains(error),
            "{result}"
        );
        assert_eq!(
            std::fs::read_dir(temp.path().join(".pimg/staging"))
                .unwrap()
                .count(),
            0
        );
    }
    assert_eq!(
        request(&app, "GET", "/api/assets", None).await.1["total"],
        0
    );
    let (status, valid) = upload(&app, "good.png", b"after rejection").await;
    assert_eq!(status, StatusCode::OK, "{valid}");
    assert_eq!(valid["asset"]["width"], 32);
    assert_eq!(valid["asset"]["height"], 24);
    assert_eq!(valid["asset"]["probe_status"], "ready");
}

#[tokio::test]
async fn limits_upload_concurrency_and_releases_slots() {
    let (_temp, lib, app) = setup().await;
    let busy = lib.uploads.acquire_many(2).await.unwrap();
    assert_eq!(
        upload(&app, "busy.png", b"busy").await.0,
        StatusCode::TOO_MANY_REQUESTS
    );
    drop(busy);
    assert_eq!(upload(&app, "ready.png", b"ready").await.0, StatusCode::OK);
    assert_eq!(lib.uploads.available_permits(), 2);
    assert_eq!(lib.media.available_permits(), 1);
}

#[tokio::test]
async fn legacy_invalid_media_keeps_original_and_does_not_retry_forever() {
    let (temp, lib, app) = setup().await;
    let (_, asset) = upload(&app, "legacy.png", b"legacy bytes").await;
    let id = asset["asset"]["id"].as_str().unwrap();
    std::fs::write(temp.path().join("未分组/legacy.png"), b"broken legacy file").unwrap();
    sqlx::query("UPDATE assets SET probe_status='pending' WHERE id=?")
        .bind(id)
        .execute(&lib.db)
        .await
        .unwrap();
    pimg_server::thumbnails::next(&lib).await.unwrap();
    let result = lib.asset(id).await.unwrap();
    assert_eq!(result.probe_status, "failed");
    assert_eq!(result.thumbnail, "unavailable");
    assert!(result.media_error.unwrap().contains("文件内容"));
    assert_eq!(
        std::fs::read(temp.path().join("未分组/legacy.png")).unwrap(),
        b"broken legacy file"
    );
    assert_eq!(
        std::fs::read_dir(temp.path().join(".pimg/cache"))
            .unwrap()
            .count(),
        0
    );
    pimg_server::thumbnails::next(&lib).await.unwrap();
    assert_eq!(lib.media.available_permits(), 1);
    let orphan = uuid::Uuid::new_v4();
    for name in [format!("{orphan}.source"), format!("{orphan}.tmp.jpg")] {
        std::fs::write(
            temp.path().join(".pimg/cache").join(name),
            b"interrupted preview",
        )
        .unwrap();
    }
    drop(app);
    lib.db.close().await;
    drop(lib);
    let reopened = Library::open(temp.path()).await.unwrap();
    assert_eq!(
        std::fs::read_dir(temp.path().join(".pimg/cache"))
            .unwrap()
            .count(),
        0
    );
    assert_eq!(reopened.asset(id).await.unwrap().probe_status, "failed");
}

#[tokio::test]
async fn batch_add_preserves_existing_groups_tags_and_is_idempotent() {
    let (temp, lib, app) = setup().await;
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"A"}))).await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"B"}))).await;
    let (_, target) = request(&app, "POST", "/api/groups", Some(json!({"name":"Target"}))).await;
    let (_, one) = upload_to(
        &app,
        "one.png",
        b"one",
        &format!("/api/import?group={}", a["id"].as_str().unwrap()),
    )
    .await;
    let (_, two) = upload_to(
        &app,
        "two.png",
        b"two",
        &format!("/api/import?group={}", b["id"].as_str().unwrap()),
    )
    .await;
    let id1 = one["asset"]["id"].as_str().unwrap();
    let id2 = two["asset"]["id"].as_str().unwrap();
    request(
        &app,
        "PATCH",
        &format!("/api/assets/{id1}"),
        Some(json!({"version":1,"group_ids":[a["id"]],"tags":["保留标签"]})),
    )
    .await;
    let path = format!("/api/groups/{}/assets", target["id"].as_str().unwrap());
    let input = json!({"asset_ids":[id1,id2,id1]});
    let (status, result) = request(&app, "POST", &path, Some(input.clone())).await;
    assert_eq!(status, StatusCode::OK, "{result}");
    assert_eq!(result["items"].as_array().unwrap().len(), 2);
    assert!(result["items"]
        .as_array()
        .unwrap()
        .iter()
        .all(|item| item["status"] == "added"));
    let one = lib.asset(id1).await.unwrap();
    let two = lib.asset(id2).await.unwrap();
    assert!(one
        .group_ids
        .contains(&a["id"].as_str().unwrap().to_string()));
    assert!(two
        .group_ids
        .contains(&b["id"].as_str().unwrap().to_string()));
    assert_eq!(one.tags, vec!["保留标签"]);
    assert_eq!(one.locations.len(), 2);
    assert_eq!(two.locations.len(), 2);
    for (folder, name, seed) in [
        ("A", "one.png", b"one".as_slice()),
        ("Target", "one.png", b"one"),
        ("B", "two.png", b"two"),
        ("Target", "two.png", b"two"),
    ] {
        assert_eq!(
            std::fs::read(temp.path().join(folder).join(name)).unwrap(),
            fixture(seed)
        );
    }
    let (_, again) = request(&app, "POST", &path, Some(input)).await;
    assert!(again["items"]
        .as_array()
        .unwrap()
        .iter()
        .all(|item| item["status"] == "unchanged"));
    assert_eq!(lib.asset(id1).await.unwrap().version, one.version);
    assert_eq!(lib.asset(id2).await.unwrap().version, two.version);
    let (_, summary) = request(&app, "GET", "/api/library", None).await;
    assert_eq!(summary["total"], 2);
    assert_eq!(summary["copies"], 4);
}

#[tokio::test]
async fn batch_reports_individual_failures_and_bounds_requests() {
    let (temp, lib, app) = setup().await;
    let (_, target) = request(&app, "POST", "/api/groups", Some(json!({"name":"Target"}))).await;
    let (_, bad) = upload(&app, "bad.png", b"bad").await;
    let (_, good) = upload(&app, "good.png", b"good").await;
    std::fs::write(temp.path().join("未分组/bad.png"), b"externally changed").unwrap();
    let path = format!("/api/groups/{}/assets", target["id"].as_str().unwrap());
    let input = json!({"asset_ids":[bad["asset"]["id"],good["asset"]["id"],"missing"]});
    let busy = lib.batch.acquire().await.unwrap();
    assert_eq!(
        request(&app, "POST", &path, Some(input.clone())).await.0,
        StatusCode::TOO_MANY_REQUESTS
    );
    drop(busy);
    let (status, result) = request(&app, "POST", &path, Some(input)).await;
    assert_eq!(status, StatusCode::OK, "{result}");
    assert_eq!(result["items"][0]["status"], "failed");
    assert_eq!(result["items"][1]["status"], "added");
    assert_eq!(result["items"][2]["status"], "failed");
    assert!(!temp.path().join("Target/bad.png").exists());
    assert_eq!(
        std::fs::read(temp.path().join("未分组/bad.png")).unwrap(),
        b"externally changed"
    );
    assert_eq!(
        std::fs::read(temp.path().join("Target/good.png")).unwrap(),
        fixture(b"good")
    );
    assert_eq!(
        request(&app, "POST", &path, Some(json!({"asset_ids":[]})))
            .await
            .0,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        request(
            &app,
            "POST",
            &path,
            Some(json!({"asset_ids":vec!["missing";121]}))
        )
        .await
        .0,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/groups/missing/assets",
            Some(json!({"asset_ids":[good["asset"]["id"]]}))
        )
        .await
        .0,
        StatusCode::NOT_FOUND
    );
}

#[tokio::test]
async fn cache_eviction_rebuild_and_restart_preserve_originals() {
    let (temp, lib, app) = setup().await;
    let (_, first) = upload(&app, "cache-a.png", b"cache-a").await;
    let (_, second) = upload(&app, "cache-b.png", b"cache-b").await;
    let first = first["asset"]["id"].as_str().unwrap();
    let second = second["asset"]["id"].as_str().unwrap();
    pimg_server::thumbnails::next(&lib).await.unwrap();
    pimg_server::thumbnails::next(&lib).await.unwrap();
    let original = lib.asset(first).await.unwrap();
    let original_path = lib.path(&original.path).unwrap();
    let original_bytes = tokio::fs::read(&original_path).await.unwrap();
    sqlx::query("UPDATE thumbnail_cache SET accessed_at=CASE WHEN asset_id=? THEN 1 ELSE 2 END")
        .bind(first)
        .execute(&lib.db)
        .await
        .unwrap();
    let second_size: i64 = sqlx::query_scalar("SELECT bytes FROM thumbnail_cache WHERE asset_id=?")
        .bind(second)
        .fetch_one(&lib.db)
        .await
        .unwrap();
    pimg_server::cache::trim(&lib, second_size as u64)
        .await
        .unwrap();
    assert_eq!(lib.asset(first).await.unwrap().thumbnail, "evicted");
    assert_eq!(lib.asset(second).await.unwrap().thumbnail, "ready");
    pimg_server::thumbnails::next(&lib).await.unwrap();
    assert_eq!(
        lib.asset(first).await.unwrap().thumbnail,
        "evicted",
        "worker must not regenerate an evicted item until requested"
    );
    let (status, listing) = request(&app, "GET", "/api/assets?q=cache-a", None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(listing["items"][0]["thumbnail"], "pending");
    pimg_server::thumbnails::next(&lib).await.unwrap();
    let rebuilt = lib.asset(first).await.unwrap();
    assert_eq!(rebuilt.thumbnail, "ready");
    assert_eq!(rebuilt.version, original.version);
    assert_eq!(
        tokio::fs::read(&original_path).await.unwrap(),
        original_bytes
    );
    // Simulate cache loss, an orphaned published file, and legacy cache naming.
    tokio::fs::remove_file(
        lib.path(&pimg_server::cache::path(first, &rebuilt.sha256))
            .unwrap(),
    )
    .await
    .unwrap();
    let orphan = lib
        .path(&format!(".pimg/cache/{}.jpg", uuid::Uuid::new_v4()))
        .unwrap();
    tokio::fs::write(&orphan, b"orphan").await.unwrap();
    let unrelated = lib.path(".pimg/cache/user-note.txt").unwrap();
    tokio::fs::write(&unrelated, b"keep").await.unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let reopened = Library::open(temp.path()).await.unwrap();
    assert_eq!(reopened.asset(first).await.unwrap().thumbnail, "evicted");
    assert!(!orphan.exists());
    assert!(unrelated.exists());
    assert_eq!(
        tokio::fs::read(original_path).await.unwrap(),
        original_bytes
    );
}

#[tokio::test]
async fn trash_all_copies_restore_membership_and_avoid_name_collisions() {
    let (_temp, lib, app) = setup().await;
    let (_, group1) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"trash-one"})),
    )
    .await;
    let (_, group2) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"trash-two"})),
    )
    .await;
    let (_, imported) = upload(&app, "trash.png", b"trash-original").await;
    let id = imported["asset"]["id"].as_str().unwrap();
    let (_, asset) = request(&app, "PATCH", &format!("/api/assets/{id}"), Some(json!({"version":imported["asset"]["version"],"group_ids":[group1["id"],group2["id"]],"tags":["保留"]}))).await;
    let old: Vec<String> = asset["locations"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v["path"].as_str().unwrap().to_owned())
        .collect();
    let input = json!({"assets":[{"id":id,"version":asset["version"]}]});
    let (status, result) = request(&app, "POST", "/api/trash", Some(input.clone())).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(result["items"][0]["status"], "done");
    let trashed = &result["items"][0]["asset"];
    for path in &old {
        assert!(!lib.path(path).unwrap().exists());
    }
    for location in trashed["locations"].as_array().unwrap() {
        assert!(lib
            .path(location["path"].as_str().unwrap())
            .unwrap()
            .exists());
    }
    assert!(lib.asset(id).await.is_err());
    assert_eq!(
        request(&app, "GET", "/api/assets", None).await.1["total"],
        0
    );
    assert_eq!(
        request(&app, "GET", "/api/assets?view=trash", None).await.1["total"],
        1
    );
    let summary = request(&app, "GET", "/api/library", None).await.1;
    assert_eq!(summary["trash_count"], 1);
    assert_eq!(summary["groups"][0]["count"], 0);
    assert_eq!(
        request(&app, "POST", "/api/trash", Some(input)).await.1["items"][0]["status"],
        "unchanged"
    );
    tokio::fs::write(lib.path(&old[0]).unwrap(), b"external file")
        .await
        .unwrap();
    let (_, result) = request(
        &app,
        "POST",
        "/api/trash/restore",
        Some(json!({"assets":[{"id":id,"version":trashed["version"]}]})),
    )
    .await;
    assert_eq!(result["items"][0]["status"], "done");
    let restored = lib.asset(id).await.unwrap();
    assert_eq!(restored.tags, ["保留"]);
    assert_eq!(restored.group_ids.len(), 2);
    assert_eq!(restored.locations.len(), 2);
    assert_ne!(restored.locations[0].path, old[0]);
    assert_eq!(
        tokio::fs::read(lib.path(&old[0]).unwrap()).await.unwrap(),
        b"external file"
    );
    for location in &restored.locations {
        assert_eq!(
            pimg_server::storage::file_hash(&lib.path(&location.path).unwrap())
                .await
                .unwrap(),
            restored.sha256
        );
    }
    assert_eq!(
        request(&app, "GET", "/api/library", None).await.1["trash_count"],
        0
    );
}

#[tokio::test]
async fn trash_partial_failure_stale_version_and_reimport_are_safe() {
    let (_temp, lib, app) = setup().await;
    let (_, a) = upload(&app, "stale.png", b"stale-trash").await;
    let (_, b) = upload(&app, "good.png", b"good-trash").await;
    let (_, c) = upload(&app, "changed.png", b"changed-trash").await;
    tokio::fs::write(
        lib.path(c["asset"]["path"].as_str().unwrap()).unwrap(),
        b"externally changed",
    )
    .await
    .unwrap();
    let (_, result) = request(
        &app,
        "POST",
        "/api/trash",
        Some(json!({"assets":[
            {"id":a["asset"]["id"],"version":-1},
            {"id":b["asset"]["id"],"version":b["asset"]["version"]},
            {"id":c["asset"]["id"],"version":c["asset"]["version"]}
        ]})),
    )
    .await;
    assert_eq!(result["items"][0]["status"], "failed");
    assert_eq!(result["items"][1]["status"], "done");
    assert_eq!(result["items"][2]["status"], "failed");
    assert!(lib.asset(a["asset"]["id"].as_str().unwrap()).await.is_ok());
    assert!(lib.asset(c["asset"]["id"].as_str().unwrap()).await.is_ok());
    let (_, imported) = upload(&app, "good.png", b"good-trash").await;
    assert_eq!(imported["duplicate"], false);
    assert_ne!(imported["asset"]["id"], b["asset"]["id"]);
    assert_eq!(
        request(&app, "GET", "/api/assets?view=trash", None).await.1["total"],
        1
    );
}

#[tokio::test]
async fn trash_journal_recovers_after_partial_publication_and_replays_once() {
    let (temp, lib, app) = setup().await;
    let (_, first) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"recover-a"})),
    )
    .await;
    let (_, second) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"recover-b"})),
    )
    .await;
    let (_, imported) = upload(&app, "recover-trash.png", b"recover-trash").await;
    let id = imported["asset"]["id"].as_str().unwrap();
    let (_, a) = request(&app, "PATCH", &format!("/api/assets/{id}"), Some(json!({"version":imported["asset"]["version"],"group_ids":[first["id"],second["id"]],"tags":["recover"]}))).await;
    let original = a["locations"].clone();
    let directory = lib.path(&format!(".pimg/trash/{id}")).unwrap();
    tokio::fs::create_dir_all(&directory).await.unwrap();
    let moves: Vec<Value> = original.as_array().unwrap().iter().enumerate().map(|(index, l)| json!({"source":l["path"],"destination":{"group_id":l["group_id"],"path":format!(".pimg/trash/{id}/{index}-recover-trash.png")}})).collect();
    sqlx::query("INSERT INTO trash_operations(asset_id,plan) VALUES (?,?)")
        .bind(id)
        .bind(
            json!({"restore":false,"sha256":a["sha256"],"original":original,"moves":moves})
                .to_string(),
        )
        .execute(&lib.db)
        .await
        .unwrap();
    tokio::fs::hard_link(
        lib.path(moves[0]["source"].as_str().unwrap()).unwrap(),
        lib.path(moves[0]["destination"]["path"].as_str().unwrap())
            .unwrap(),
    )
    .await
    .unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let (_, listing) = request(&app, "GET", "/api/assets?view=trash", None).await;
    let trashed = &listing["items"][0];
    assert_eq!(trashed["id"], id);
    assert_eq!(
        trashed["version"].as_i64().unwrap(),
        a["version"].as_i64().unwrap() + 1
    );
    for item in &moves {
        assert!(!lib.path(item["source"].as_str().unwrap()).unwrap().exists());
        assert!(lib
            .path(item["destination"]["path"].as_str().unwrap())
            .unwrap()
            .exists());
    }
    let remaining: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM trash_operations")
        .fetch_one(&lib.db)
        .await
        .unwrap();
    assert_eq!(remaining, 0);
    let (_, result) = request(
        &app,
        "POST",
        "/api/trash/restore",
        Some(json!({"assets":[{"id":id,"version":trashed["version"]}]})),
    )
    .await;
    assert_eq!(result["items"][0]["status"], "done");
    assert_eq!(lib.asset(id).await.unwrap().tags, ["recover"]);
}

async fn finish_edit(lib: &Library, app: &Router, input: Value) -> Value {
    let (status, job) = request(app, "POST", "/api/edits", Some(input)).await;
    assert!(status.is_success(), "{job}");
    pimg_server::edits::next(lib).await.unwrap();
    let (_, complete) = request(
        app,
        "GET",
        &format!("/api/edits/{}", job["id"].as_str().unwrap()),
        None,
    )
    .await;
    assert_eq!(complete["state"], "complete", "{complete}");
    serde_json::from_str(complete["result"].as_str().unwrap()).unwrap()
}

#[tokio::test]
async fn group_rename_preserves_copies_tags_versions_trash_and_backup() {
    let (temp, lib, app) = setup().await;
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"原分组"}))).await;
    let (_, b) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"保留分组"})),
    )
    .await;
    let (_, upload) = upload(&app, "rename.png", b"rename-lifecycle").await;
    let id = upload["asset"]["id"].as_str().unwrap();
    let (_, asset) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{id}"),
        Some(json!({"version":1,"group_ids":[a["id"],b["id"]],"tags":["保留标签"]})),
    )
    .await;
    let saved = finish_edit(&lib, &app, json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":asset["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}})).await;
    let before = lib.asset(id).await.unwrap();
    let endpoint = format!("/api/groups/{}", a["id"].as_str().unwrap());
    let (status, renamed) = request(
        &app,
        "PATCH",
        &endpoint,
        Some(json!({"name":"新分组","expected_name":"原分组"})),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{renamed}");
    let after = lib.asset(id).await.unwrap();
    assert_eq!(after.version, before.version);
    assert_eq!(after.tags, before.tags);
    assert_eq!(after.group_ids, before.group_ids);
    assert!(!temp.path().join("原分组").exists());
    for location in &after.locations {
        assert!(location.path.starts_with("新分组/") || location.path.starts_with("保留分组/"));
        assert_eq!(
            pimg_server::storage::file_hash(&lib.path(&location.path).unwrap())
                .await
                .unwrap(),
            after.sha256
        );
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        assert_ne!(
            std::fs::metadata(lib.path(&after.locations[0].path).unwrap())
                .unwrap()
                .ino(),
            std::fs::metadata(lib.path(&after.locations[1].path).unwrap())
                .unwrap()
                .ino()
        );
    }
    assert_eq!(
        request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"name":"新分组","expected_name":"原分组"}))
        )
        .await
        .0,
        StatusCode::OK
    );
    let (_, versions) = request(&app, "GET", &format!("/api/assets/{id}/versions"), None).await;
    let restored = finish_edit(&lib, &app, json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":saved["version"],"mode":"replace","operation":{"type":"restore","version_id":versions[0]["id"]}})).await;
    assert_eq!(restored["sha256"], asset["sha256"]);
    let (_, trash) = request(
        &app,
        "POST",
        "/api/trash",
        Some(json!({"assets":[{"id":id,"version":restored["version"]}]})),
    )
    .await;
    assert_eq!(trash["items"][0]["status"], "done");
    assert_eq!(
        request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"name":"归档","expected_name":"新分组"}))
        )
        .await
        .0,
        StatusCode::OK
    );
    let (_, trash_list) = request(&app, "GET", "/api/assets?view=trash", None).await;
    let (_, restore) = request(
        &app,
        "POST",
        "/api/trash/restore",
        Some(json!({"assets":[{"id":id,"version":trash_list["items"][0]["version"]}]})),
    )
    .await;
    assert_eq!(restore["items"][0]["status"], "done", "{restore}");
    assert!(lib
        .asset(id)
        .await
        .unwrap()
        .locations
        .iter()
        .any(|l| l.path.starts_with("归档/")));
    drop(app);
    lib.db.close().await;
    drop(lib);
    let destination = tempfile::tempdir().unwrap();
    pimg_server::backup::create(temp.path(), &destination.path().join("backup"))
        .await
        .unwrap();
    pimg_server::backup::restore(
        &destination.path().join("backup"),
        &destination.path().join("restored"),
    )
    .await
    .unwrap();
    let restored = Library::open(&destination.path().join("restored"))
        .await
        .unwrap();
    assert_eq!(restored.asset(id).await.unwrap().tags, ["保留标签"]);
    assert!(restored.path("归档/rename.png").unwrap().is_file());
}

#[tokio::test]
async fn group_rename_rejects_conflicts_external_files_and_allows_case_change() {
    let (temp, lib, app) = setup().await;
    let (_, group) = request(&app, "POST", "/api/groups", Some(json!({"name":"Album"}))).await;
    let endpoint = format!("/api/groups/{}", group["id"].as_str().unwrap());
    for name in ["未分组", "../outside", "CON", ".hidden"] {
        assert!(!request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"name":name,"expected_name":"Album"}))
        )
        .await
        .0
        .is_success());
    }
    assert_eq!(
        request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"name":"new","expected_name":"stale"}))
        )
        .await
        .0,
        StatusCode::CONFLICT
    );
    tokio::fs::create_dir(temp.path().join("occupied"))
        .await
        .unwrap();
    assert_eq!(
        request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"name":"OCCUPIED","expected_name":"Album"}))
        )
        .await
        .0,
        StatusCode::CONFLICT
    );
    tokio::fs::write(temp.path().join("Album/external.txt"), b"external")
        .await
        .unwrap();
    assert_eq!(
        request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"name":"new","expected_name":"Album"}))
        )
        .await
        .0,
        StatusCode::CONFLICT
    );
    assert_eq!(
        tokio::fs::read(temp.path().join("Album/external.txt"))
            .await
            .unwrap(),
        b"external"
    );
    tokio::fs::remove_file(temp.path().join("Album/external.txt"))
        .await
        .unwrap();
    assert_eq!(
        request(
            &app,
            "PATCH",
            &endpoint,
            Some(json!({"name":"ALBUM","expected_name":"Album"}))
        )
        .await
        .0,
        StatusCode::OK
    );
    assert_eq!(
        lib.group_directory(group["id"].as_str()).await.unwrap(),
        "ALBUM"
    );
    assert!(std::fs::read_dir(temp.path())
        .unwrap()
        .any(|e| e.unwrap().file_name() == "ALBUM"));
}

#[tokio::test]
async fn group_rename_during_edit_publishes_to_current_directory() {
    let (_temp, lib, app) = setup().await;
    let (_, group) = request(&app, "POST", "/api/groups", Some(json!({"name":"编辑前"}))).await;
    let (_, uploaded) = upload_to(
        &app,
        "editing.png",
        b"rename-running-edit",
        &format!("/api/import?group={}", group["id"].as_str().unwrap()),
    )
    .await;
    let source = &uploaded["asset"];
    let (_, job) = request(&app, "POST", "/api/edits", Some(json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source["id"],"version":source["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}}))).await;
    let worker = tokio::spawn({
        let lib = lib.clone();
        async move { pimg_server::edits::next(&lib).await }
    });
    let pinned = lib
        .path(&format!(
            ".pimg/edits/{}/source",
            job["id"].as_str().unwrap()
        ))
        .unwrap();
    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        while !pinned.exists() {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    let (status, renamed) = request(
        &app,
        "PATCH",
        &format!("/api/groups/{}", group["id"].as_str().unwrap()),
        Some(json!({"name":"编辑后","expected_name":"编辑前"})),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{renamed}");
    let (_, running) = request(
        &app,
        "GET",
        &format!("/api/edits/{}", job["id"].as_str().unwrap()),
        None,
    )
    .await;
    assert_eq!(
        running["state"], "running",
        "rename must overlap the pinned edit"
    );
    worker.await.unwrap().unwrap();
    let (_, complete) = request(
        &app,
        "GET",
        &format!("/api/edits/{}", job["id"].as_str().unwrap()),
        None,
    )
    .await;
    assert_eq!(complete["state"], "complete", "{complete}");
    let current = lib.asset(source["id"].as_str().unwrap()).await.unwrap();
    assert!(current.path.starts_with("编辑后/"));
    assert_eq!(current.width, Some(16));
    assert_eq!(current.version, source["version"].as_i64().unwrap() + 1);
    assert!(lib.path(&current.path).unwrap().is_file());
}

#[tokio::test]
async fn crop_new_replace_all_copies_and_restore_exact_old_bytes() {
    let (_temp, lib, app) = setup().await;
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"edit-a"}))).await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"edit-b"}))).await;
    let (_, original) = upload(&app, "original.png", b"original-metadata").await;
    let id = original["asset"]["id"].as_str().unwrap();
    let (_, source) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{id}"),
        Some(json!({"version":1,"group_ids":[a["id"],b["id"]],"tags":["inherit"]})),
    )
    .await;
    let operation = json!({"type":"crop","x":0.25,"y":0.25,"width":0.5,"height":0.5});
    let saved=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":source["version"],"mode":"new","operation":operation})).await;
    assert_ne!(saved["id"], id);
    assert_eq!(saved["width"], 16);
    assert_eq!(saved["height"], 12);
    assert_eq!(saved["tags"], source["tags"]);
    assert_eq!(saved["group_ids"], source["group_ids"]);
    assert_eq!(lib.asset(id).await.unwrap().sha256, source["sha256"]);
    let key = uuid::Uuid::new_v4().to_string();
    let input = json!({"client_key":key,"asset_id":id,"version":source["version"],"mode":"replace","operation":operation});
    let replaced = finish_edit(&lib, &app, input.clone()).await;
    assert_eq!(replaced["id"], id);
    assert_eq!(replaced["width"], 16);
    assert_eq!(replaced["tags"], source["tags"]);
    assert_eq!(replaced["locations"].as_array().unwrap().len(), 2);
    for location in replaced["locations"].as_array().unwrap() {
        assert_eq!(
            pimg_server::storage::file_hash(&lib.path(location["path"].as_str().unwrap()).unwrap())
                .await
                .unwrap(),
            replaced["sha256"]
        );
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let paths = replaced["locations"].as_array().unwrap();
        assert_ne!(
            std::fs::metadata(lib.path(paths[0]["path"].as_str().unwrap()).unwrap())
                .unwrap()
                .ino(),
            std::fs::metadata(lib.path(paths[1]["path"].as_str().unwrap()).unwrap())
                .unwrap()
                .ino()
        );
    }
    let (status, replay) = request(&app, "POST", "/api/edits", Some(input)).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(replay["state"], "complete");
    let (_, versions) = request(&app, "GET", &format!("/api/assets/{id}/versions"), None).await;
    assert_eq!(versions.as_array().unwrap().len(), 1);
    let restored=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":replaced["version"],"mode":"replace","operation":{"type":"restore","version_id":versions[0]["id"]}})).await;
    assert_eq!(restored["sha256"], source["sha256"]);
    assert_eq!(restored["width"], 32);
    for location in restored["locations"].as_array().unwrap() {
        assert_eq!(
            tokio::fs::read(lib.path(location["path"].as_str().unwrap()).unwrap())
                .await
                .unwrap(),
            fixture(b"original-metadata")
        );
    }
    assert_eq!(
        request(&app, "GET", &format!("/api/assets/{id}/versions"), None)
            .await
            .1
            .as_array()
            .unwrap()
            .len(),
        2
    );
}

#[tokio::test]
async fn edit_validation_cancel_and_version_conflict_preserve_source() {
    let (_temp, lib, app) = setup().await;
    let (_, imported) = upload(&app, "safe.png", b"safe-edit").await;
    let asset = &imported["asset"];
    let input = json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":asset["id"],"version":asset["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}});
    let mut invalid = input.clone();
    invalid["operation"]["width"] = json!(1.5);
    assert_eq!(
        request(&app, "POST", "/api/edits", Some(invalid)).await.0,
        StatusCode::BAD_REQUEST
    );
    let (_, job) = request(&app, "POST", "/api/edits", Some(input.clone())).await;
    request(
        &app,
        "DELETE",
        &format!("/api/edits/{}", job["id"].as_str().unwrap()),
        None,
    )
    .await;
    pimg_server::edits::next(&lib).await.unwrap();
    assert_eq!(
        request(
            &app,
            "GET",
            &format!("/api/edits/{}", job["id"].as_str().unwrap()),
            None
        )
        .await
        .1["state"],
        "canceled"
    );
    let mut changed = input.clone();
    changed["operation"]["width"] = json!(0.25);
    assert_eq!(
        request(&app, "POST", "/api/edits", Some(changed)).await.0,
        StatusCode::CONFLICT
    );
    let mut next = input;
    next["client_key"] = json!(uuid::Uuid::new_v4().to_string());
    let (_, job) = request(&app, "POST", "/api/edits", Some(next)).await;
    request(
        &app,
        "PATCH",
        &format!("/api/assets/{}", asset["id"].as_str().unwrap()),
        Some(json!({"version":asset["version"],"tags":["new"],"group_ids":[]})),
    )
    .await;
    pimg_server::edits::next(&lib).await.unwrap();
    assert_eq!(
        request(
            &app,
            "GET",
            &format!("/api/edits/{}", job["id"].as_str().unwrap()),
            None
        )
        .await
        .1["state"],
        "failed"
    );
    let current = lib.asset(asset["id"].as_str().unwrap()).await.unwrap();
    assert_eq!(current.sha256, asset["sha256"]);
    assert_eq!(current.tags, ["new"]);
    assert!(tokio::fs::read_dir(lib.path(".pimg/edits").unwrap())
        .await
        .unwrap()
        .next_entry()
        .await
        .unwrap()
        .is_none());
}

#[tokio::test]
async fn crop_respects_exif_orientation_and_transparent_pixels() {
    use std::process::Command;
    let (temp, lib, app) = setup().await;
    let fixture_path =
        std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/sample.png");
    let jpg = temp.path().join("oriented.jpg");
    assert!(Command::new("vips")
        .arg("copy")
        .arg(&fixture_path)
        .arg(&jpg)
        .status()
        .unwrap()
        .success());
    let raw = std::fs::read(&jpg).unwrap();
    let mut exif =
        b"Exif\0\0II\x2a\0\x08\0\0\0\x01\0\x12\x01\x03\0\x01\0\0\0\x06\0\0\0\0\0\0\0".to_vec();
    let mut oriented = raw[..2].to_vec();
    oriented.extend([0xff, 0xe1]);
    oriented.extend(((exif.len() + 2) as u16).to_be_bytes());
    oriented.append(&mut exif);
    oriented.extend(&raw[2..]);
    let (_, uploaded) = upload_raw(&app, "oriented.jpg", &oriented, "/api/import").await;
    assert!(uploaded["asset"]["id"].is_string(), "{uploaded}");
    let result=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":uploaded["asset"]["id"],"version":uploaded["asset"]["version"],"mode":"new","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}})).await;
    assert_eq!(result["width"], 12);
    assert_eq!(result["height"], 16);
    let black = temp.path().join("black.v");
    let rgba = temp.path().join("alpha.png");
    assert!(Command::new("vips")
        .args(["black"])
        .arg(&black)
        .args(["8", "6", "--bands", "4"])
        .status()
        .unwrap()
        .success());
    assert!(Command::new("vips")
        .arg("linear")
        .arg(&black)
        .arg(&rgba)
        .args(["0 0 0 0", "80 120 160 77"])
        .status()
        .unwrap()
        .success());
    let (_, uploaded) = upload_raw(
        &app,
        "alpha.png",
        &std::fs::read(rgba).unwrap(),
        "/api/import",
    )
    .await;
    let result=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":uploaded["asset"]["id"],"version":uploaded["asset"]["version"],"mode":"new","operation":{"type":"crop","x":0.25,"y":0,"width":0.5,"height":0.5}})).await;
    let point = Command::new("vips")
        .arg("getpoint")
        .arg(lib.path(result["path"].as_str().unwrap()).unwrap())
        .args(["0", "0"])
        .output()
        .unwrap();
    assert!(point.status.success());
    let channels: Vec<f64> = String::from_utf8(point.stdout)
        .unwrap()
        .split_whitespace()
        .map(|x| x.parse().unwrap())
        .collect();
    assert_eq!(channels, vec![80., 120., 160., 77.]);
}

#[tokio::test]
async fn interrupted_edit_requeues_and_running_cancel_does_not_publish() {
    let (temp, lib, app) = setup().await;
    let (_, uploaded) = upload(&app, "restart.png", b"edit-restart").await;
    let source = &uploaded["asset"];
    let input = json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source["id"],"version":source["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}});
    let (_, job) = request(&app, "POST", "/api/edits", Some(input.clone())).await;
    let id = job["id"].as_str().unwrap();
    sqlx::query("UPDATE edit_jobs SET state='running' WHERE id=?")
        .bind(id)
        .execute(&lib.db)
        .await
        .unwrap();
    let directory = lib.path(&format!(".pimg/edits/{id}")).unwrap();
    tokio::fs::create_dir_all(&directory).await.unwrap();
    tokio::fs::write(directory.join("partial.png"), b"incomplete")
        .await
        .unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    assert!(!directory.exists());
    assert_eq!(
        request(&app, "GET", &format!("/api/edits/{id}"), None)
            .await
            .1["state"],
        "queued"
    );
    pimg_server::edits::next(&lib).await.unwrap();
    assert_eq!(
        request(&app, "GET", &format!("/api/edits/{id}"), None)
            .await
            .1["state"],
        "complete"
    );
    let current = lib.asset(source["id"].as_str().unwrap()).await.unwrap();
    let mut next = input;
    next["client_key"] = json!(uuid::Uuid::new_v4().to_string());
    next["version"] = json!(current.version);
    let (_, job) = request(&app, "POST", "/api/edits", Some(next)).await;
    let id = job["id"].as_str().unwrap();
    let worker = tokio::spawn({
        let lib = lib.clone();
        async move { pimg_server::edits::next(&lib).await }
    });
    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        loop {
            let state: String = sqlx::query_scalar("SELECT state FROM edit_jobs WHERE id=?")
                .bind(id)
                .fetch_one(&lib.db)
                .await
                .unwrap();
            if state == "running" {
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    let (_, canceled) = request(&app, "DELETE", &format!("/api/edits/{id}"), None).await;
    assert_eq!(canceled["cancel_requested"], true);
    worker.await.unwrap().unwrap();
    assert_eq!(
        request(&app, "GET", &format!("/api/edits/{id}"), None)
            .await
            .1["state"],
        "canceled"
    );
    assert_eq!(lib.asset(&current.id).await.unwrap().sha256, current.sha256);
    assert_eq!(
        lib.asset(&current.id).await.unwrap().version,
        current.version
    );
}

fn tone_wav(frequency: f64, rate: u32, seconds: f64) -> Vec<u8> {
    let count = (rate as f64 * seconds) as u32;
    let mut result = b"RIFF".to_vec();
    result.extend((36 + count * 2).to_le_bytes());
    result.extend(b"WAVEfmt ");
    result.extend(16u32.to_le_bytes());
    result.extend(1u16.to_le_bytes());
    result.extend(1u16.to_le_bytes());
    result.extend(rate.to_le_bytes());
    result.extend((rate * 2).to_le_bytes());
    result.extend(2u16.to_le_bytes());
    result.extend(16u16.to_le_bytes());
    result.extend(b"data");
    result.extend((count * 2).to_le_bytes());
    for i in 0..count {
        let sample =
            (8000. * (i as f64 * frequency * std::f64::consts::TAU / rate as f64).sin()) as i16;
        result.extend(sample.to_le_bytes());
    }
    result
}

#[tokio::test]
async fn audio_trim_concat_preserves_order_groups_and_replace_restore() {
    use std::process::Command;
    let (temp, lib, app) = setup().await;
    let first_bytes = tone_wav(440., 44100, 2.);
    let (_, first) = upload_raw(&app, "first.wav", &first_bytes, "/api/import").await;
    let source_id = first["asset"]["id"].as_str().unwrap();
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"audio-a"}))).await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"audio-b"}))).await;
    let (_,source)=request(&app,"PATCH",&format!("/api/assets/{source_id}"),Some(json!({"version":first["asset"]["version"],"group_ids":[a["id"],b["id"]],"tags":["sound"]}))).await;
    let wav = temp.path().join("second.wav");
    let flac = temp.path().join("second.flac");
    std::fs::write(&wav, tone_wav(880., 32000, 2.)).unwrap();
    assert!(Command::new("ffmpeg")
        .args(["-nostdin", "-v", "error", "-i"])
        .arg(&wav)
        .args(["-ac", "2", "-c:a", "flac", "-threads", "1"])
        .arg(&flac)
        .status()
        .unwrap()
        .success());
    let (_, second) = upload_raw(
        &app,
        "second.flac",
        &std::fs::read(flac).unwrap(),
        "/api/import",
    )
    .await;
    let saved=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source_id,"version":source["version"],"mode":"new","operation":{"type":"audio","format":"flac","segments":[
        {"asset_id":source_id,"version":source["version"],"start":0.25,"end":0.75},
        {"asset_id":second["asset"]["id"],"version":second["asset"]["version"],"start":0.1,"end":0.85}
    ]}})).await;
    assert!((saved["duration"].as_f64().unwrap() - 1.25).abs() < 0.002);
    assert_eq!(saved["group_ids"], source["group_ids"]);
    assert_eq!(saved["tags"], source["tags"]);
    assert_eq!(saved["kind"], "audio");
    assert_eq!(saved["mime"], "audio/flac");
    assert_eq!(lib.asset(source_id).await.unwrap().sha256, source["sha256"]);
    let decoded = Command::new("ffmpeg")
        .args(["-nostdin", "-v", "error", "-i"])
        .arg(lib.path(saved["path"].as_str().unwrap()).unwrap())
        .args(["-f", "f32le", "-ac", "1", "-ar", "48000", "pipe:1"])
        .output()
        .unwrap();
    assert!(decoded.status.success());
    let samples: Vec<f32> = decoded
        .stdout
        .as_chunks::<4>()
        .0
        .iter()
        .map(|b| f32::from_le_bytes(*b))
        .collect();
    let frequency = |start: f64, end: f64| {
        let window = &samples[(start * 48000.) as usize..(end * 48000.) as usize];
        window
            .windows(2)
            .filter(|w| w[0] <= 0. && w[1] > 0.)
            .count() as f64
            / (end - start)
    };
    assert!((frequency(0.05, 0.45) - 440.).abs() < 5.);
    assert!((frequency(0.6, 1.2) - 880.).abs() < 5.);
    for l in saved["locations"].as_array().unwrap() {
        assert_eq!(
            pimg_server::storage::file_hash(&lib.path(l["path"].as_str().unwrap()).unwrap())
                .await
                .unwrap(),
            saved["sha256"]
        );
    }
    let replaced=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source_id,"version":source["version"],"mode":"replace","operation":{"type":"audio","format":"wav","segments":[{"asset_id":source_id,"version":source["version"],"start":0.3,"end":0.7}]}})).await;
    assert!((replaced["duration"].as_f64().unwrap() - 0.4).abs() < 0.002);
    assert_eq!(replaced["mime"], "audio/wav");
    assert_eq!(replaced["locations"].as_array().unwrap().len(), 2);
    let (_, versions) = request(
        &app,
        "GET",
        &format!("/api/assets/{source_id}/versions"),
        None,
    )
    .await;
    let restored=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source_id,"version":replaced["version"],"mode":"replace","operation":{"type":"restore","version_id":versions[0]["id"]}})).await;
    assert_eq!(restored["sha256"], source["sha256"]);
    assert_eq!(
        std::fs::read(lib.path(restored["path"].as_str().unwrap()).unwrap()).unwrap(),
        first_bytes
    );
}

#[tokio::test]
async fn audio_rejects_bad_ranges_stale_inputs_and_changed_queued_segments() {
    let (_temp, lib, app) = setup().await;
    let (_, first) = upload_raw(&app, "base.wav", &tone_wav(440., 8000, 1.), "/api/import").await;
    let (_, second) = upload_raw(&app, "join.wav", &tone_wav(880., 8000, 1.), "/api/import").await;
    let s = &first["asset"];
    let other = &second["asset"];
    let segment = json!({"asset_id":s["id"],"version":s["version"],"start":0,"end":0.5});
    let input = json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":s["id"],"version":s["version"],"mode":"new","operation":{"type":"audio","format":"flac","segments":[segment,{"asset_id":other["id"],"version":other["version"],"start":0,"end":0.5}]}});
    for (start, end) in [(-1., 0.5), (0.5, 0.5), (0., 2.)] {
        let mut bad = input.clone();
        bad["operation"]["segments"][0]["start"] = json!(start);
        bad["operation"]["segments"][0]["end"] = json!(end);
        assert_eq!(
            request(&app, "POST", "/api/edits", Some(bad)).await.0,
            StatusCode::BAD_REQUEST
        );
    }
    let mut bad = input.clone();
    bad["operation"]["segments"][1]["version"] = json!(-1);
    assert_eq!(
        request(&app, "POST", "/api/edits", Some(bad)).await.0,
        StatusCode::CONFLICT
    );
    let mut bad = input.clone();
    bad["operation"]["segments"] = json!(vec![segment; 17]);
    assert_eq!(
        request(&app, "POST", "/api/edits", Some(bad)).await.0,
        StatusCode::BAD_REQUEST
    );
    let (_, job) = request(&app, "POST", "/api/edits", Some(input)).await;
    request(
        &app,
        "PATCH",
        &format!("/api/assets/{}", other["id"].as_str().unwrap()),
        Some(json!({"version":other["version"],"group_ids":[],"tags":["changed"]})),
    )
    .await;
    pimg_server::edits::next(&lib).await.unwrap();
    let (_, result) = request(
        &app,
        "GET",
        &format!("/api/edits/{}", job["id"].as_str().unwrap()),
        None,
    )
    .await;
    assert_eq!(result["state"], "failed");
    assert_eq!(
        lib.asset(s["id"].as_str().unwrap()).await.unwrap().sha256,
        s["sha256"]
    );
    assert_eq!(
        request(&app, "GET", "/api/library", None).await.1["total"],
        2
    );
}

#[tokio::test]
async fn audio_inputs_changed_during_encoding_and_running_cancel_never_publish() {
    let (_temp, lib, app) = setup().await;
    let (_, first) = upload_raw(
        &app,
        "live-a.wav",
        &tone_wav(440., 16000, 2.),
        "/api/import",
    )
    .await;
    let (_, second) = upload_raw(
        &app,
        "live-b.wav",
        &tone_wav(880., 16000, 2.),
        "/api/import",
    )
    .await;
    let base = &first["asset"];
    let other = &second["asset"];
    for cancel in [false, true] {
        let extra = lib.asset(other["id"].as_str().unwrap()).await.unwrap();
        let input = json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":base["id"],"version":base["version"],"mode":"replace","operation":{"type":"audio","format":"flac","segments":[
            {"asset_id":base["id"],"version":base["version"],"start":0,"end":1},
            {"asset_id":extra.id,"version":extra.version,"start":0,"end":1}
        ]}});
        let (_, job) = request(&app, "POST", "/api/edits", Some(input)).await;
        let id = job["id"].as_str().unwrap();
        let worker = tokio::spawn({
            let lib = lib.clone();
            async move { pimg_server::edits::next(&lib).await }
        });
        let pinned = lib.path(&format!(".pimg/edits/{id}/input-1")).unwrap();
        tokio::time::timeout(std::time::Duration::from_secs(5), async {
            while !pinned.exists() {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        if cancel {
            let (_, result) = request(&app, "DELETE", &format!("/api/edits/{id}"), None).await;
            assert_eq!(result["cancel_requested"], true);
        } else {
            let _guard = lib.writer.lock().await;
            lib.set_groups(
                &extra,
                extra.group_ids.clone(),
                "[\"changed-during\"]".into(),
            )
            .await
            .unwrap();
        }
        worker.await.unwrap().unwrap();
        let (_, result) = request(&app, "GET", &format!("/api/edits/{id}"), None).await;
        assert_eq!(result["state"], if cancel { "canceled" } else { "failed" });
        if !cancel {
            assert!(result["error"]
                .as_str()
                .unwrap()
                .contains("处理期间拼接素材已变化"));
        }
        assert_eq!(
            lib.asset(base["id"].as_str().unwrap())
                .await
                .unwrap()
                .sha256,
            base["sha256"]
        );
        assert_eq!(
            lib.asset(base["id"].as_str().unwrap())
                .await
                .unwrap()
                .version,
            base["version"].as_i64().unwrap()
        );
        assert!(!pinned.exists());
    }
}

fn video_fixture(
    path: &std::path::Path,
    filter: &str,
    duration: &str,
    sound: bool,
    lossless: bool,
) {
    let mut command = std::process::Command::new("ffmpeg");
    command.args(["-nostdin", "-v", "error", "-f", "lavfi", "-i", filter]);
    if sound {
        command.args(["-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100"]);
    }
    command.args([
        "-t",
        duration,
        "-c:v",
        "libx264",
        "-preset",
        "ultrafast",
        "-crf",
        if lossless { "0" } else { "18" },
        "-pix_fmt",
        "yuv420p",
        "-threads",
        "1",
    ]);
    if sound {
        command.args(["-c:a", "aac"]);
    }
    assert!(command.arg(path).status().unwrap().success());
}

#[tokio::test]
async fn video_crop_trim_concat_keeps_order_and_fills_silent_segments() {
    use std::process::Command;
    let (temp, lib, app) = setup().await;
    let one = temp.path().join("one.mp4");
    let two = temp.path().join("two.mp4");
    video_fixture(
        &one,
        "color=c=red:s=160x96:r=15,drawbox=x=80:y=0:w=80:h=96:color=blue:t=fill",
        "1",
        true,
        false,
    );
    video_fixture(&two, "color=c=green:s=96x160:r=20", "1", false, false);
    let (_, first) = upload_raw(
        &app,
        "one.mp4",
        &std::fs::read(&one).unwrap(),
        "/api/import",
    )
    .await;
    let (_, second) = upload_raw(
        &app,
        "two.mp4",
        &std::fs::read(&two).unwrap(),
        "/api/import",
    )
    .await;
    let source = &first["asset"];
    let other = &second["asset"];
    let (_, group) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"video-edits"})),
    )
    .await;
    let (_, source) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{}", source["id"].as_str().unwrap()),
        Some(json!({"version":source["version"],"group_ids":[group["id"]],"tags":["video"]})),
    )
    .await;
    let operation = json!({"type":"video","settings":{"width":96,"height":96,"target_bytes":null},"segments":[
        {"clip":{"asset_id":source["id"],"version":source["version"],"start":0.2,"end":0.8},"crop":{"x":0.5,"y":0,"width":0.5,"height":1}},
        {"clip":{"asset_id":other["id"],"version":other["version"],"start":0.1,"end":0.7},"crop":{"x":0,"y":0,"width":1,"height":1}}
    ]});
    let saved=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source["id"],"version":source["version"],"mode":"new","operation":operation})).await;
    assert_eq!(saved["width"], 96);
    assert_eq!(saved["height"], 96);
    assert!((saved["duration"].as_f64().unwrap() - 1.2).abs() < 0.1);
    assert_eq!(saved["tags"], source["tags"]);
    assert_eq!(saved["group_ids"], source["group_ids"]);
    let output = lib.path(saved["path"].as_str().unwrap()).unwrap();
    let color = |time: &str| {
        let result = Command::new("ffmpeg")
            .args(["-nostdin", "-v", "error", "-ss", time, "-i"])
            .arg(&output)
            .args([
                "-frames:v",
                "1",
                "-vf",
                "crop=2:2:48:48",
                "-pix_fmt",
                "rgb24",
                "-f",
                "rawvideo",
                "pipe:1",
            ])
            .output()
            .unwrap();
        assert!(result.status.success());
        result.stdout
    };
    let blue = color("0.2");
    assert!(blue[2] > 150 && blue[0] < 60 && blue[1] < 60, "{blue:?}");
    let green = color("0.9");
    assert!(green[1] > 80 && green[0] < 60 && green[2] < 60, "{green:?}");
    let decoded = Command::new("ffmpeg")
        .args(["-nostdin", "-v", "error", "-i"])
        .arg(&output)
        .args(["-vn", "-f", "f32le", "-ac", "1", "-ar", "48000", "pipe:1"])
        .output()
        .unwrap();
    assert!(decoded.status.success());
    let samples: Vec<f32> = decoded
        .stdout
        .as_chunks::<4>()
        .0
        .iter()
        .map(|v| f32::from_le_bytes(*v))
        .collect();
    let rms = |start: f64, end: f64| {
        let window = &samples[(start * 48000.) as usize..(end * 48000.) as usize];
        (window.iter().map(|v| (*v as f64).powi(2)).sum::<f64>() / window.len() as f64).sqrt()
    };
    assert!(rms(0.1, 0.4) > 0.02);
    assert!(rms(0.8, 1.1) < 0.003);
    assert_eq!(
        lib.asset(source["id"].as_str().unwrap())
            .await
            .unwrap()
            .sha256,
        source["sha256"]
    );
}

#[tokio::test]
async fn single_video_trim_crop_and_silent_audio_work_in_both_encoding_modes() {
    use std::process::Command;
    let (temp, lib, app) = setup().await;
    let path = temp.path().join("changes.mp4");
    video_fixture(
        &path,
        "color=c=red:s=96x64:r=24,drawbox=x=48:y=0:w=48:h=64:color=blue:t=fill,drawbox=x=0:y=0:w=96:h=64:color=green:t=fill:enable='gte(t,1)'",
        "2",
        false,
        false,
    );
    let original = std::fs::read(&path).unwrap();
    let (_, imported) = upload_raw(&app, "changes.mp4", &original, "/api/import").await;
    let source = &imported["asset"];
    for target in [Value::Null, json!(256 * 1024)] {
        let saved = finish_edit(&lib, &app, json!({
            "client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source["id"],
            "version":source["version"],"mode":"new","operation":{
                "type":"video","settings":{"width":64,"height":64,"target_bytes":target},
                "segments":[{"clip":{"asset_id":source["id"],"version":source["version"],"start":1.1,"end":1.75},
                    "crop":{"x":0.5,"y":0,"width":0.5,"height":1}}]
            }
        })).await;
        assert!((saved["duration"].as_f64().unwrap() - 0.65).abs() < 0.1);
        assert_eq!(saved["width"], 64);
        assert_eq!(saved["height"], 64);
        if let Some(maximum) = target.as_u64() {
            assert!(saved["size"].as_u64().unwrap() <= maximum);
        }
        let output = lib.path(saved["path"].as_str().unwrap()).unwrap();
        let frame = Command::new("ffmpeg")
            .args(["-nostdin", "-v", "error", "-i"])
            .arg(&output)
            .args([
                "-frames:v",
                "1",
                "-pix_fmt",
                "rgb24",
                "-f",
                "rawvideo",
                "pipe:1",
            ])
            .output()
            .unwrap();
        assert!(frame.status.success());
        let pixel = |x: usize, y: usize| &frame.stdout[(y * 64 + x) * 3..(y * 64 + x) * 3 + 3];
        assert!(
            pixel(32, 32)[1] > 90 && pixel(32, 32)[0] < 25 && pixel(32, 32)[2] < 25,
            "trim must select the green second half, not the earlier red/blue frames"
        );
        assert!(
            pixel(2, 32).iter().all(|v| *v < 20),
            "cropped portrait must retain black side padding"
        );
        let sound = Command::new("ffmpeg")
            .args(["-nostdin", "-v", "error", "-i"])
            .arg(output)
            .args(["-vn", "-ac", "1", "-f", "f32le", "pipe:1"])
            .output()
            .unwrap();
        assert!(sound.status.success());
        assert!(sound.stdout.len() > 48000 * 4 / 2);
        assert!(sound.stdout.len().is_multiple_of(4));
        assert!(sound
            .stdout
            .as_chunks::<4>()
            .0
            .iter()
            .all(|b| f32::from_le_bytes(*b).abs() < 0.0001));
    }
    assert_eq!(
        std::fs::read(lib.path(source["path"].as_str().unwrap()).unwrap()).unwrap(),
        original
    );
}

#[tokio::test]
async fn video_target_size_replace_and_old_version_restore_are_verified() {
    let (temp, lib, app) = setup().await;
    let video = temp.path().join("noise.mp4");
    video_fixture(
        &video,
        "testsrc2=size=320x180:rate=30,noise=alls=50:allf=t+u",
        "3",
        true,
        true,
    );
    let original = std::fs::read(&video).unwrap();
    assert!(original.len() > 256 * 1024);
    let (_, imported) = upload_raw(&app, "noise.mp4", &original, "/api/import").await;
    let source = &imported["asset"];
    let settings = json!({"width":320,"height":180,"target_bytes":256*1024});
    let operation = json!({"type":"video","settings":settings,"segments":[{"clip":{"asset_id":source["id"],"version":source["version"],"start":0,"end":3},"crop":{"x":0,"y":0,"width":1,"height":1}}]});
    let input = json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source["id"],"version":source["version"],"mode":"replace","operation":operation});
    let mut bad = input.clone();
    bad["operation"]["settings"]["width"] = json!(319);
    assert_eq!(
        request(&app, "POST", "/api/edits", Some(bad)).await.0,
        StatusCode::BAD_REQUEST
    );
    let mut bad = input.clone();
    bad["operation"]["segments"][0]["crop"]["x"] = json!(0.5);
    assert_eq!(
        request(&app, "POST", "/api/edits", Some(bad)).await.0,
        StatusCode::BAD_REQUEST
    );
    let saved = finish_edit(&lib, &app, input).await;
    assert!(saved["size"].as_u64().unwrap() <= 256 * 1024);
    assert_eq!(saved["width"], 320);
    assert!((saved["duration"].as_f64().unwrap() - 3.).abs() < 0.1);
    let id = source["id"].as_str().unwrap();
    let (_, versions) = request(&app, "GET", &format!("/api/assets/{id}/versions"), None).await;
    let restored=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":saved["version"],"mode":"replace","operation":{"type":"restore","version_id":versions[0]["id"]}})).await;
    assert_eq!(
        std::fs::read(lib.path(restored["path"].as_str().unwrap()).unwrap()).unwrap(),
        original
    );
}

#[tokio::test]
async fn video_preserves_display_aspect_and_rejects_hdr_without_replacing_source() {
    use std::process::Command;
    let (temp, lib, app) = setup().await;
    for hdr in [false, true] {
        let path = temp.path().join(if hdr { "hdr.mp4" } else { "wide.mp4" });
        video_fixture(
            &path,
            if hdr {
                "color=c=red:s=96x96:r=30,setparams=color_trc=smpte2084"
            } else {
                "color=c=red:s=96x96:r=30,setsar=2"
            },
            "1",
            false,
            false,
        );
        let original = std::fs::read(&path).unwrap();
        let (_, imported) = upload_raw(
            &app,
            path.file_name().unwrap().to_str().unwrap(),
            &original,
            "/api/import",
        )
        .await;
        let source = &imported["asset"];
        let input = json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":source["id"],"version":source["version"],"mode":"replace","operation":{"type":"video","settings":{"width":96,"height":96,"target_bytes":null},"segments":[{"clip":{"asset_id":source["id"],"version":source["version"],"start":0,"end":1},"crop":{"x":0,"y":0,"width":1,"height":1}}]}});
        if hdr {
            assert!(
                pimg_server::media::probe(&path, "hdr.mp4")
                    .await
                    .unwrap()
                    .hdr
            );
            let (status, job) = request(&app, "POST", "/api/edits", Some(input)).await;
            assert_eq!(status, StatusCode::ACCEPTED);
            pimg_server::edits::next(&lib).await.unwrap();
            let (_, result) = request(
                &app,
                "GET",
                &format!("/api/edits/{}", job["id"].as_str().unwrap()),
                None,
            )
            .await;
            assert_eq!(result["state"], "failed");
            assert!(result["error"].as_str().unwrap().contains("HDR"));
            let unchanged = lib.asset(source["id"].as_str().unwrap()).await.unwrap();
            assert_eq!(unchanged.version, source["version"].as_i64().unwrap());
            assert_eq!(
                std::fs::read(lib.path(&unchanged.path).unwrap()).unwrap(),
                original
            );
        } else {
            let saved = finish_edit(&lib, &app, input).await;
            let decoded = Command::new("ffmpeg")
                .args(["-nostdin", "-v", "error", "-i"])
                .arg(lib.path(saved["path"].as_str().unwrap()).unwrap())
                .args([
                    "-frames:v",
                    "1",
                    "-pix_fmt",
                    "rgb24",
                    "-f",
                    "rawvideo",
                    "pipe:1",
                ])
                .output()
                .unwrap();
            assert!(decoded.status.success());
            let pixel =
                |x: usize, y: usize| &decoded.stdout[(y * 96 + x) * 3..(y * 96 + x) * 3 + 3];
            assert!(
                pixel(48, 10).iter().all(|v| *v < 20),
                "expected top letterbox"
            );
            assert!(pixel(48, 48)[0] > 150, "expected red center");
        }
    }
}

#[tokio::test]
async fn offline_backup_restores_copies_trash_versions_and_cancels_queued_writes() {
    use pimg_server::backup;
    let (temp, lib, app) = setup().await;
    let output = tempfile::tempdir().unwrap();
    let archive = output.path().join("snapshot");
    let destination = output.path().join("restored");
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"备份甲"}))).await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"备份乙"}))).await;
    let (_, empty) = request(&app, "POST", "/api/groups", Some(json!({"name":"空分组"}))).await;
    let (_, imported) = upload(&app, "source.png", b"backup-source").await;
    let id = imported["asset"]["id"].as_str().unwrap();
    let (_, source) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{id}"),
        Some(json!({"version":1,"group_ids":[a["id"],b["id"]],"tags":["备份标签"]})),
    )
    .await;
    let replaced=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":source["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}})).await;
    let (_, trash) = upload(&app, "trash.png", b"backup-trash").await;
    request(
        &app,
        "POST",
        "/api/trash",
        Some(json!({"assets":[{"id":trash["asset"]["id"],"version":1}]})),
    )
    .await;
    let (_,queued)=request(&app,"POST","/api/edits",Some(json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":replaced["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}}))).await;
    assert_eq!(
        get_preview(&app, id, replaced["sha256"].as_str().unwrap())
            .await
            .status(),
        StatusCode::OK
    );
    sqlx::query("INSERT INTO access_sessions VALUES ('old-session','old-credential',unixepoch(),unixepoch()+10000)").execute(&lib.db).await.unwrap();
    assert!(backup::create(temp.path(), &archive)
        .await
        .unwrap_err()
        .1
        .contains("另一个服务"));
    assert!(!archive.exists());
    drop(app);
    lib.db.close().await;
    drop(lib);
    let cli = std::process::Command::new(env!("CARGO_BIN_EXE_pimg-server"))
        .arg("--backup")
        .arg(temp.path())
        .arg(&archive)
        .output()
        .unwrap();
    assert!(
        cli.status.success(),
        "{}",
        String::from_utf8_lossy(&cli.stderr)
    );
    let report = backup::verify(&archive).await.unwrap();
    assert!(report.files >= 6);
    assert_eq!(backup::verify(&archive).await.unwrap().bytes, report.bytes);
    let manifest_before = std::fs::read(archive.join("manifest.json")).unwrap();
    let cli = std::process::Command::new(env!("CARGO_BIN_EXE_pimg-server"))
        .arg("--restore")
        .arg(&archive)
        .arg(&destination)
        .output()
        .unwrap();
    assert!(
        cli.status.success(),
        "{}",
        String::from_utf8_lossy(&cli.stderr)
    );
    let restored = Library::open(&destination).await.unwrap();
    let previews: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM preview_cache")
        .fetch_one(&restored.db)
        .await
        .unwrap();
    assert_eq!(
        previews, 0,
        "derived previews must be rebuilt after restore"
    );
    let api = router(restored.clone());
    let asset = restored.asset(id).await.unwrap();
    assert_eq!(asset.tags, ["备份标签"]);
    assert_eq!(asset.group_ids.len(), 2);
    assert_eq!(asset.sha256, replaced["sha256"]);
    for location in &asset.locations {
        assert_eq!(
            pimg_server::storage::file_hash(&restored.path(&location.path).unwrap())
                .await
                .unwrap(),
            asset.sha256
        );
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let first = std::fs::metadata(restored.path(&asset.locations[0].path).unwrap())
            .unwrap()
            .ino();
        assert_ne!(
            first,
            std::fs::metadata(restored.path(&asset.locations[1].path).unwrap())
                .unwrap()
                .ino()
        );
        assert_ne!(
            first,
            std::fs::metadata(temp.path().join(&asset.locations[0].path))
                .unwrap()
                .ino()
        );
    }
    let (_, summary) = request(&api, "GET", "/api/library", None).await;
    assert_eq!(summary["trash_count"], 1);
    assert!(summary["groups"]
        .as_array()
        .unwrap()
        .iter()
        .any(|g| g["id"] == empty["id"]));
    let sessions: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM access_sessions")
        .fetch_one(&restored.db)
        .await
        .unwrap();
    assert_eq!(sessions, 0);
    let (_, job) = request(
        &api,
        "GET",
        &format!("/api/edits/{}", queued["id"].as_str().unwrap()),
        None,
    )
    .await;
    assert_eq!(job["state"], "canceled");
    let (_, versions) = request(&api, "GET", &format!("/api/assets/{id}/versions"), None).await;
    let reverted=finish_edit(&restored,&api,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":asset.version,"mode":"replace","operation":{"type":"restore","version_id":versions[0]["id"]}})).await;
    assert_eq!(
        std::fs::read(restored.path(reverted["path"].as_str().unwrap()).unwrap()).unwrap(),
        fixture(b"backup-source")
    );
    let (_, trash_listing) = request(&api, "GET", "/api/assets?view=trash", None).await;
    let trashed = &trash_listing["items"][0];
    let (_, result) = request(
        &api,
        "POST",
        "/api/trash/restore",
        Some(json!({"assets":[{"id":trashed["id"],"version":trashed["version"]}]})),
    )
    .await;
    assert_eq!(result["items"][0]["status"], "done");
    // Neither verification nor restoring/editing the copy changes the backup.
    assert_eq!(
        std::fs::read(archive.join("manifest.json")).unwrap(),
        manifest_before
    );
    backup::verify(&archive).await.unwrap();
    assert_eq!(
        pimg_server::storage::file_hash(&temp.path().join(replaced["path"].as_str().unwrap()))
            .await
            .unwrap(),
        replaced["sha256"]
    );
}

#[tokio::test]
async fn backup_rejects_corruption_existing_targets_and_unsafe_paths() {
    use pimg_server::backup;
    let (temp, lib, app) = setup().await;
    let (_, item) = upload(&app, "checked.png", b"backup-corruption").await;
    let relative = item["asset"]["path"].as_str().unwrap().to_owned();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let output = tempfile::tempdir().unwrap();
    let archive = output.path().join("snapshot");
    backup::create(temp.path(), &archive).await.unwrap();
    assert!(backup::create(temp.path(), &archive).await.is_err());
    assert!(backup::create(temp.path(), &temp.path().join("nested"))
        .await
        .is_err());
    assert!(!temp.path().join("nested").exists());
    let existing = output.path().join("existing");
    std::fs::create_dir(&existing).unwrap();
    std::fs::write(existing.join("keep"), b"keep").unwrap();
    assert!(backup::restore(&archive, &existing).await.is_err());
    assert_eq!(std::fs::read(existing.join("keep")).unwrap(), b"keep");
    let data = archive.join("data");
    let original = std::fs::read(data.join(&relative)).unwrap();
    let mut damaged = original.clone();
    damaged[0] ^= 1;
    std::fs::write(data.join(&relative), damaged).unwrap();
    let target = output.path().join("failed");
    assert!(backup::restore(&archive, &target).await.is_err());
    assert!(!target.exists());
    std::fs::write(data.join(&relative), &original).unwrap();
    std::fs::write(data.join("extra"), b"not in manifest").unwrap();
    assert!(backup::verify(&archive).await.is_err());
    std::fs::remove_file(data.join("extra")).unwrap();
    let saved = std::fs::read(archive.join("manifest.json")).unwrap();
    let mut manifest: Value = serde_json::from_slice(&saved).unwrap();
    manifest["files"]
        .as_array_mut()
        .unwrap()
        .retain(|entry| entry["path"] != relative);
    std::fs::remove_file(data.join(&relative)).unwrap();
    std::fs::write(
        archive.join("manifest.json"),
        serde_json::to_vec(&manifest).unwrap(),
    )
    .unwrap();
    assert!(backup::verify(&archive)
        .await
        .unwrap_err()
        .1
        .contains("原件"));
    std::fs::write(data.join(&relative), &original).unwrap();
    manifest = serde_json::from_slice(&saved).unwrap();
    for unsafe_path in [
        "../escape",
        "/escape",
        "C:\\escape",
        ".pimg/restore-incomplete",
    ] {
        manifest["files"][0]["path"] = json!(unsafe_path);
        std::fs::write(
            archive.join("manifest.json"),
            serde_json::to_vec(&manifest).unwrap(),
        )
        .unwrap();
        assert!(backup::restore(&archive, &target).await.is_err());
        assert!(!target.exists());
    }
    std::fs::write(archive.join("manifest.json"), saved).unwrap();
    #[cfg(unix)]
    {
        std::fs::remove_file(data.join(&relative)).unwrap();
        std::os::unix::fs::symlink(temp.path().join(&relative), data.join(&relative)).unwrap();
        assert!(backup::verify(&archive).await.is_err());
    }
    std::fs::write(temp.path().join(&relative), b"externally changed").unwrap();
    let bad = output.path().join("bad-source");
    assert!(backup::create(temp.path(), &bad)
        .await
        .unwrap_err()
        .1
        .contains("内容不符"));
    assert!(!bad.join("manifest.json").exists());
}

#[tokio::test]
async fn unfinished_restore_marker_prevents_opening_a_partial_library() {
    let root = tempfile::tempdir().unwrap();
    std::fs::create_dir(root.path().join(".pimg")).unwrap();
    std::fs::write(root.path().join(".pimg/restore-incomplete"), b"partial").unwrap();
    assert!(Library::open(root.path())
        .await
        .err()
        .unwrap()
        .1
        .contains("尚未完成"));
    assert!(!root.path().join(".pimg/library.sqlite").exists());
}

async fn get_preview(app: &Router, id: &str, hash: &str) -> axum::response::Response {
    app.clone()
        .oneshot(
            Request::builder()
                .uri(format!("/api/assets/{id}/preview?content={hash}"))
                .header("host", "127.0.0.1:4317")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap()
}

#[tokio::test]
async fn bounded_preview_shares_budget_rebuilds_and_invalidates_after_edit() {
    use std::process::Command;
    let (temp, lib, app) = setup().await;
    let image = temp.path().join("large.png");
    assert!(Command::new("vips")
        .arg("black")
        .arg(&image)
        .args(["4096", "2048", "--bands", "3"])
        .status()
        .unwrap()
        .success());
    let original = std::fs::read(&image).unwrap();
    let (_, uploaded) = upload_raw(&app, "large.png", &original, "/api/import").await;
    let id = uploaded["asset"]["id"].as_str().unwrap();
    let asset = lib.asset(id).await.unwrap();
    let response = get_preview(&app, id, &asset.sha256).await;
    assert_eq!(response.status(), StatusCode::OK);
    assert_eq!(response.headers()["content-type"], "image/jpeg");
    let cached = lib
        .path(&pimg_server::cache::preview_path(id, &asset.sha256))
        .unwrap();
    for (field, expected) in [("width", "2048"), ("height", "1024")] {
        let size = Command::new("vipsheader")
            .args(["-f", field])
            .arg(&cached)
            .output()
            .unwrap();
        assert!(size.status.success());
        assert_eq!(String::from_utf8(size.stdout).unwrap().trim(), expected);
    }
    pimg_server::thumbnails::next(&lib).await.unwrap();
    let preview_size: i64 = sqlx::query_scalar("SELECT bytes FROM preview_cache WHERE asset_id=?")
        .bind(id)
        .fetch_one(&lib.db)
        .await
        .unwrap();
    assert!(pimg_server::cache::bytes(&lib).await.unwrap() > preview_size);
    sqlx::query("UPDATE thumbnail_cache SET accessed_at=1")
        .execute(&lib.db)
        .await
        .unwrap();
    pimg_server::cache::trim(&lib, preview_size as u64)
        .await
        .unwrap();
    assert_eq!(lib.asset(id).await.unwrap().thumbnail, "evicted");
    let busy = lib.media.acquire().await.unwrap();
    assert_eq!(
        get_preview(&app, id, &asset.sha256).await.status(),
        StatusCode::OK
    );
    pimg_server::cache::trim(&lib, 0).await.unwrap();
    assert!(!cached.exists());
    assert_eq!(
        get_preview(&app, id, &asset.sha256).await.status(),
        StatusCode::TOO_MANY_REQUESTS
    );
    drop(busy);
    assert_eq!(
        get_preview(&app, id, &asset.sha256).await.status(),
        StatusCode::OK
    );
    assert_eq!(
        get_preview(&app, id, "stale").await.status(),
        StatusCode::CONFLICT
    );
    assert_eq!(
        std::fs::read(lib.path(&asset.path).unwrap()).unwrap(),
        original
    );
    assert_eq!(lib.asset(id).await.unwrap().version, asset.version);
    let edited=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":asset.version,"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":1}})).await;
    assert!(!cached.exists());
    assert_eq!(
        get_preview(&app, id, &asset.sha256).await.status(),
        StatusCode::CONFLICT
    );
    let hash = edited["sha256"].as_str().unwrap();
    assert_eq!(get_preview(&app, id, hash).await.status(), StatusCode::OK);
    std::fs::remove_file(
        lib.path(&pimg_server::cache::preview_path(id, hash))
            .unwrap(),
    )
    .unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let reopened = Library::open(temp.path()).await.unwrap();
    let count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM preview_cache")
        .fetch_one(&reopened.db)
        .await
        .unwrap();
    assert_eq!(count, 0);
    assert_eq!(
        get_preview(&router(reopened.clone()), id, hash)
            .await
            .status(),
        StatusCode::OK
    );
}

#[tokio::test]
async fn closing_preview_request_keeps_one_bounded_job_and_cleans_temporary_files() {
    let (_temp, lib, app) = setup().await;
    let (_, uploaded) = upload(&app, "close-preview.png", b"preview-close").await;
    let id = uploaded["asset"]["id"].as_str().unwrap().to_owned();
    let hash = uploaded["asset"]["sha256"].as_str().unwrap().to_owned();
    let writer = lib.writer.lock().await;
    let request = tokio::spawn({
        let app = app.clone();
        let id = id.clone();
        let hash = hash.clone();
        async move { get_preview(&app, &id, &hash).await }
    });
    tokio::time::timeout(std::time::Duration::from_secs(5), async {
        while lib.media.available_permits() != 0 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    request.abort();
    let _ = request.await;
    assert_eq!(
        get_preview(&app, &id, &hash).await.status(),
        StatusCode::TOO_MANY_REQUESTS
    );
    drop(writer);
    tokio::time::timeout(std::time::Duration::from_secs(10), async {
        while lib.media.available_permits() != 1 {
            tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();
    assert!(lib
        .path(&pimg_server::cache::preview_path(&id, &hash))
        .unwrap()
        .exists());
    assert!(std::fs::read_dir(lib.path(".pimg/cache").unwrap())
        .unwrap()
        .all(|entry| {
            let name = entry.unwrap().file_name().to_string_lossy().into_owned();
            !name.ends_with(".source") && !name.ends_with(".tmp.jpg")
        }));
}

#[tokio::test]
async fn organization_filters_distinguish_missing_either_from_missing_both() {
    let (_temp, _lib, app) = setup().await;
    let (status, group) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"Organized"})),
    )
    .await;
    assert_eq!(status, StatusCode::CREATED);
    let mut ids = Vec::new();
    for (index, (has_group, has_tag)) in
        [(false, false), (true, false), (false, true), (true, true)]
            .into_iter()
            .enumerate()
    {
        let (status, imported) = upload(
            &app,
            &format!("organization-{index}.png"),
            &[index as u8 + 1],
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        let asset = &imported["asset"];
        let id = asset["id"].as_str().unwrap().to_owned();
        let (status, _) = request(
            &app,
            "PATCH",
            &format!("/api/assets/{id}"),
            Some(json!({
                "version": asset["version"],
                "group_ids": if has_group { vec![group["id"].as_str().unwrap()] } else { vec![] },
                "tags": if has_tag { vec!["done"] } else { vec![] },
            })),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        ids.push(id);
    }
    for (view, expected) in [
        ("unorganized", 3),
        ("ungrouped", 2),
        ("untagged", 2),
        ("unorganized-both", 1),
    ] {
        let (status, result) =
            request(&app, "GET", &format!("/api/assets?view={view}"), None).await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(result["total"], expected, "{view}");
        if view == "unorganized-both" {
            assert_eq!(result["items"][0]["id"], ids[0]);
        }
    }
    let (_, summary) = request(&app, "GET", "/api/library", None).await;
    assert_eq!(
        summary["ungrouped"].as_i64().unwrap() + summary["untagged"].as_i64().unwrap()
            - summary["unorganized"].as_i64().unwrap(),
        1
    );
    let (_, asset) = request(&app, "GET", &format!("/api/assets/{}", ids[0]), None).await;
    let (status, _) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{}", ids[0]),
        Some(json!({"version":asset["version"],"group_ids":[],"tags":["started"]})),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        request(&app, "GET", "/api/assets?view=unorganized-both", None)
            .await
            .1["total"],
        0
    );
    assert_eq!(
        request(&app, "GET", "/api/assets?view=unorganized", None)
            .await
            .1["total"],
        3
    );
}

#[tokio::test]
async fn batch_tags_append_remove_idempotently_without_touching_group_files() {
    let (_temp, lib, app) = setup().await;
    let (_, first) = upload(&app, "tag-first.png", b"tag-first").await;
    let (_, second) = upload(&app, "tag-second.png", b"tag-second").await;
    let (_, g1) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"tag-group-a"})),
    )
    .await;
    let (_, g2) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"tag-group-b"})),
    )
    .await;
    let (_, first)=request(&app,"PATCH",&format!("/api/assets/{}",first["asset"]["id"].as_str().unwrap()),Some(json!({"version":first["asset"]["version"],"group_ids":[g1["id"],g2["id"]],"tags":["私有","共同"]}))).await;
    let (_, second) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{}", second["asset"]["id"].as_str().unwrap()),
        Some(json!({"version":second["asset"]["version"],"group_ids":[g2["id"]],"tags":["另有"]})),
    )
    .await;
    let assets = vec![
        json!({"id":first["id"],"version":first["version"]}),
        json!({"id":second["id"],"version":second["version"]}),
    ];
    let mut inputs = assets.clone();
    inputs.push(assets[0].clone());
    let mut files = Vec::new();
    for a in [&first, &second] {
        for loc in a["locations"].as_array().unwrap() {
            let path = lib.path(loc["path"].as_str().unwrap()).unwrap();
            let metadata = std::fs::metadata(&path).unwrap();
            files.push((
                path.clone(),
                std::fs::read(path).unwrap(),
                metadata.modified().unwrap(),
            ));
        }
    }
    let input = json!({"assets":inputs,"action":"add","tags":[" 新增 ","共同","新增"]});
    let (code, added) = request(&app, "POST", "/api/assets/tags", Some(input.clone())).await;
    assert_eq!(code, StatusCode::OK);
    assert_eq!(added["items"].as_array().unwrap().len(), 2);
    for item in added["items"].as_array().unwrap() {
        assert_eq!(item["status"], "updated");
    }
    assert_eq!(
        added["items"][0]["asset"]["tags"],
        json!(["私有", "共同", "新增"])
    );
    assert_eq!(
        added["items"][1]["asset"]["tags"],
        json!(["另有", "新增", "共同"])
    );
    let (_, replay) = request(&app, "POST", "/api/assets/tags", Some(input)).await;
    for (old, item) in added["items"]
        .as_array()
        .unwrap()
        .iter()
        .zip(replay["items"].as_array().unwrap())
    {
        assert_eq!(item["status"], "unchanged");
        assert_eq!(item["asset"]["version"], old["asset"]["version"]);
    }
    let current: Vec<Value> = added["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|i| json!({"id":i["id"],"version":i["asset"]["version"]}))
        .collect();
    let remove = json!({"assets":current,"action":"remove","tags":["共同","不存在"]});
    let (_, removed) = request(&app, "POST", "/api/assets/tags", Some(remove.clone())).await;
    assert_eq!(
        removed["items"][0]["asset"]["tags"],
        json!(["私有", "新增"])
    );
    assert_eq!(
        removed["items"][1]["asset"]["tags"],
        json!(["另有", "新增"])
    );
    let (_, replay) = request(&app, "POST", "/api/assets/tags", Some(remove)).await;
    assert!(replay["items"]
        .as_array()
        .unwrap()
        .iter()
        .all(|i| i["status"] == "unchanged"));
    for (source, item) in [&first, &second]
        .into_iter()
        .zip(removed["items"].as_array().unwrap())
    {
        assert_eq!(item["asset"]["group_ids"], source["group_ids"]);
        assert_eq!(item["asset"]["locations"], source["locations"]);
        assert_eq!(item["asset"]["sha256"], source["sha256"]);
        assert_eq!(
            item["asset"]["version"].as_i64().unwrap(),
            source["version"].as_i64().unwrap() + 2
        );
    }
    for (path, bytes, modified) in files {
        assert_eq!(std::fs::read(&path).unwrap(), bytes);
        assert_eq!(
            std::fs::metadata(path).unwrap().modified().unwrap(),
            modified
        );
    }
}

#[tokio::test]
async fn batch_tags_report_conflicts_and_limits_per_item_and_validate_before_mutation() {
    let (_temp, lib, app) = setup().await;
    let (_, a) = upload(&app, "stale-tags.png", b"stale-tags").await;
    let a = &a["asset"];
    let (_, b) = upload(&app, "full-tags.png", b"full-tags").await;
    let b = &b["asset"];
    let (_, c) = upload(&app, "good-tags.png", b"good-tags").await;
    let c = &c["asset"];
    let (code, new_a) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{}", a["id"].as_str().unwrap()),
        Some(json!({"version":a["version"],"group_ids":[],"tags":["其他设备"]})),
    )
    .await;
    assert_eq!(code, StatusCode::OK);
    let full: Vec<String> = (0..50).map(|i| format!("tag-{i}")).collect();
    let (_, b) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{}", b["id"].as_str().unwrap()),
        Some(json!({"version":b["version"],"group_ids":[],"tags":full})),
    )
    .await;
    let assets = vec![
        json!({"id":a["id"],"version":a["version"]}),
        json!({"id":b["id"],"version":b["version"]}),
        json!({"id":c["id"],"version":c["version"]}),
        json!({"id":"missing","version":1}),
    ];
    let (code, result) = request(
        &app,
        "POST",
        "/api/assets/tags",
        Some(json!({"assets":assets,"action":"add","tags":["批次"]})),
    )
    .await;
    assert_eq!(code, StatusCode::OK);
    assert_eq!(result["items"][0]["code"], 409);
    assert_eq!(result["items"][1]["code"], 400);
    assert_eq!(result["items"][2]["status"], "updated");
    assert_eq!(result["items"][3]["code"], 404);
    assert_eq!(
        lib.asset(a["id"].as_str().unwrap()).await.unwrap().version,
        new_a["version"].as_i64().unwrap()
    );
    assert_eq!(
        lib.asset(b["id"].as_str().unwrap())
            .await
            .unwrap()
            .tags
            .len(),
        50
    );
    let fresh = lib.asset(c["id"].as_str().unwrap()).await.unwrap();
    let input =
        json!({"assets":[{"id":fresh.id,"version":fresh.version}],"action":"add","tags":["valid"]});
    for tags in [
        json!([]),
        json!(["   "]),
        json!(["x\ny"]),
        json!(["界".repeat(41)]),
        json!((0..51).map(|i| i.to_string()).collect::<Vec<_>>()),
    ] {
        let mut bad = input.clone();
        bad["tags"] = tags;
        assert_eq!(
            request(&app, "POST", "/api/assets/tags", Some(bad)).await.0,
            StatusCode::BAD_REQUEST
        );
    }
    for assets in [
        json!([]),
        json!(vec![json!({"id":fresh.id,"version":fresh.version}); 121]),
        json!([{"id":fresh.id,"version":fresh.version},{"id":fresh.id,"version":fresh.version+1}]),
    ] {
        let mut bad = input.clone();
        bad["assets"] = assets;
        assert_eq!(
            request(&app, "POST", "/api/assets/tags", Some(bad)).await.0,
            StatusCode::BAD_REQUEST
        );
    }
    assert_eq!(lib.asset(&fresh.id).await.unwrap().version, fresh.version);
    let slot = lib.batch.acquire().await.unwrap();
    assert_eq!(
        request(&app, "POST", "/api/assets/tags", Some(input.clone()))
            .await
            .0,
        StatusCode::TOO_MANY_REQUESTS
    );
    drop(slot);
    let (_, trash) = request(
        &app,
        "POST",
        "/api/trash",
        Some(json!({"assets":[{"id":fresh.id,"version":fresh.version}]})),
    )
    .await;
    assert_eq!(trash["items"][0]["status"], "done");
    assert_eq!(
        request(&app, "POST", "/api/assets/tags", Some(input))
            .await
            .1["items"][0]["code"],
        404
    );
}

#[tokio::test]
async fn accepted_batch_tags_finish_after_response_is_dropped() {
    let (_temp, lib, app) = setup().await;
    let (_, a) = upload(&app, "lost-tag-reply.png", b"lost-tag-reply").await;
    let a = &a["asset"];
    let input =
        json!({"assets":[{"id":a["id"],"version":a["version"]}],"action":"add","tags":["已接收"]});
    let writer = lib.writer.lock().await;
    let pending = tokio::spawn({
        let app = app.clone();
        let input = input.clone();
        async move { request(&app, "POST", "/api/assets/tags", Some(input)).await }
    });
    tokio::time::timeout(std::time::Duration::from_secs(3), async {
        while lib.batch.available_permits() != 0 {
            tokio::time::sleep(std::time::Duration::from_millis(5)).await;
        }
    })
    .await
    .unwrap();
    pending.abort();
    assert!(pending.await.unwrap_err().is_cancelled());
    drop(writer);
    let slot = tokio::time::timeout(std::time::Duration::from_secs(3), lib.batch.acquire())
        .await
        .unwrap()
        .unwrap();
    drop(slot);
    assert_eq!(
        lib.asset(a["id"].as_str().unwrap()).await.unwrap().tags,
        vec!["已接收"]
    );
    assert_eq!(
        request(&app, "POST", "/api/assets/tags", Some(input))
            .await
            .1["items"][0]["status"],
        "unchanged"
    );
}

#[tokio::test]
async fn deleting_group_preserves_live_trash_history_and_backup() {
    let (temp, lib, app) = setup().await;
    let (_, a) = request(
        &app,
        "POST",
        "/api/groups",
        Some(json!({"name":"待删除组"})),
    )
    .await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"保留组"}))).await;
    let mut assets = Vec::new();
    for index in 0..4 {
        let (_, uploaded) = upload_to(
            &app,
            &format!("keep-{index}.png"),
            format!("delete-group-{index}").as_bytes(),
            &format!("/api/import?group={}", a["id"].as_str().unwrap()),
        )
        .await;
        let source = &uploaded["asset"];
        let groups = if index % 2 == 0 {
            json!([a["id"]])
        } else {
            json!([a["id"], b["id"]])
        };
        let (_, mut asset) = request(
            &app,
            "PATCH",
            &format!("/api/assets/{}", source["id"].as_str().unwrap()),
            Some(json!({"version":source["version"],"group_ids":groups,"tags":["保留标签"]})),
        )
        .await;
        if index == 0 {
            asset = finish_edit(&lib, &app, json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":asset["id"],"version":asset["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}})).await;
        }
        if index >= 2 {
            let (_, result) = request(
                &app,
                "POST",
                "/api/trash",
                Some(json!({"assets":[{"id":asset["id"],"version":asset["version"]}]})),
            )
            .await;
            assert_eq!(result["items"][0]["status"], "done", "{result}");
            asset = result["items"][0]["asset"].clone();
        }
        assets.push(asset);
    }
    let endpoint = format!("/api/groups/{}", a["id"].as_str().unwrap());
    let (status, result) = request(
        &app,
        "DELETE",
        &endpoint,
        Some(json!({"expected_name":"待删除组"})),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{result}");
    assert_eq!(result["status"], "deleted");
    assert!(!temp.path().join("待删除组").exists());
    assert_eq!(
        request(
            &app,
            "DELETE",
            &endpoint,
            Some(json!({"expected_name":"待删除组"}))
        )
        .await
        .1["status"],
        "unchanged"
    );
    let (_, trash) = request(&app, "GET", "/api/assets?view=trash", None).await;
    for (index, before) in assets.iter().enumerate() {
        let id = before["id"].as_str().unwrap();
        let current = if index < 2 {
            request(&app, "GET", &format!("/api/assets/{id}"), None)
                .await
                .1
        } else {
            trash["items"]
                .as_array()
                .unwrap()
                .iter()
                .find(|a| a["id"] == before["id"])
                .unwrap()
                .clone()
        };
        assert_eq!(current["tags"], before["tags"]);
        assert_eq!(
            current["version"].as_i64().unwrap(),
            before["version"].as_i64().unwrap() + 1
        );
        assert_eq!(current["locations"].as_array().unwrap().len(), 1);
        assert_eq!(
            current["group_ids"],
            if index % 2 == 0 {
                json!([])
            } else {
                json!([b["id"]])
            }
        );
        let path = current["locations"][0]["path"].as_str().unwrap();
        assert_eq!(
            pimg_server::storage::file_hash(&lib.path(path).unwrap())
                .await
                .unwrap(),
            before["sha256"]
        );
        if index >= 2 {
            assert!(path.starts_with(".pimg/trash/"));
            let (_, result) = request(
                &app,
                "POST",
                "/api/trash/restore",
                Some(json!({"assets":[{"id":id,"version":current["version"]}]})),
            )
            .await;
            assert_eq!(result["items"][0]["status"], "done", "{result}");
        }
        let restored = lib.asset(id).await.unwrap();
        assert!(restored.path.starts_with(if index % 2 == 0 {
            "未分组/"
        } else {
            "保留组/"
        }));
    }
    let id = assets[0]["id"].as_str().unwrap();
    let (_, versions) = request(&app, "GET", &format!("/api/assets/{id}/versions"), None).await;
    let current = lib.asset(id).await.unwrap();
    let restored = finish_edit(&lib, &app, json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":current.version,"mode":"replace","operation":{"type":"restore","version_id":versions[0]["id"]}})).await;
    assert_eq!(restored["width"], 32);
    assert_eq!(
        tokio::fs::read(lib.path(restored["path"].as_str().unwrap()).unwrap())
            .await
            .unwrap(),
        fixture(b"delete-group-0")
    );
    drop(app);
    lib.db.close().await;
    drop(lib);
    let backup = tempfile::tempdir().unwrap();
    pimg_server::backup::create(temp.path(), &backup.path().join("backup"))
        .await
        .unwrap();
    pimg_server::backup::restore(
        &backup.path().join("backup"),
        &backup.path().join("restored"),
    )
    .await
    .unwrap();
    let reopened = Library::open(&backup.path().join("restored"))
        .await
        .unwrap();
    assert_eq!(reopened.asset(id).await.unwrap().group_ids.len(), 0);
    assert_eq!(reopened.asset(id).await.unwrap().tags, ["保留标签"]);
}

#[tokio::test]
async fn deleting_group_blocks_uploads_stale_names_and_unmanaged_content() {
    let (temp, lib, app) = setup().await;
    let (_, group) = request(&app, "POST", "/api/groups", Some(json!({"name":"guarded"}))).await;
    let id = group["id"].as_str().unwrap();
    let endpoint = format!("/api/groups/{id}");
    assert_eq!(
        request(
            &app,
            "DELETE",
            &endpoint,
            Some(json!({"expected_name":"stale"}))
        )
        .await
        .0,
        StatusCode::CONFLICT
    );
    let (_, upload) = request(&app, "POST", "/api/uploads", Some(json!({"client_key":uuid::Uuid::new_v4().to_string(),"name":"pending.png","size":4,"group_id":id,"hashes":["00".repeat(32)]}))).await;
    assert!(upload["id"].is_string(), "{upload}");
    let (status, result) = request(
        &app,
        "DELETE",
        &endpoint,
        Some(json!({"expected_name":"guarded"})),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT, "{result}");
    assert!(result["error"].as_str().unwrap().contains("未完成上传"));
    request(
        &app,
        "DELETE",
        &format!("/api/uploads/{}", upload["id"].as_str().unwrap()),
        None,
    )
    .await;
    tokio::fs::write(temp.path().join("guarded/external.txt"), b"unmanaged")
        .await
        .unwrap();
    assert_eq!(
        request(
            &app,
            "DELETE",
            &endpoint,
            Some(json!({"expected_name":"guarded"}))
        )
        .await
        .0,
        StatusCode::CONFLICT
    );
    assert_eq!(
        tokio::fs::read(temp.path().join("guarded/external.txt"))
            .await
            .unwrap(),
        b"unmanaged"
    );
    tokio::fs::remove_file(temp.path().join("guarded/external.txt"))
        .await
        .unwrap();
    sqlx::query("INSERT INTO uploads(id,client_key,name,size,group_id,hashes,expires_at) VALUES ('expired','expired','expired.png',4,?,'[]',0)").bind(id).execute(&lib.db).await.unwrap();
    assert_eq!(
        request(
            &app,
            "DELETE",
            &endpoint,
            Some(json!({"expected_name":"guarded"}))
        )
        .await
        .0,
        StatusCode::OK
    );
    assert!(!temp.path().join("guarded").exists());
}

async fn purge_preview(app: &Router, data: Value) -> Value {
    let (status, batch) = request(app, "POST", "/api/trash/purges", Some(data)).await;
    assert_eq!(status, StatusCode::OK, "{batch}");
    batch
}
async fn purge_confirm(app: &Router, batch: &Value) {
    let (status, value) = request(
        app,
        "POST",
        &format!("/api/trash/purges/{}", batch["id"].as_str().unwrap()),
        Some(json!({"confirmation":"永久删除"})),
    )
    .await;
    assert_eq!(status, StatusCode::ACCEPTED, "{value}");
}
async fn purge_finish(lib: &Library, app: &Router, batch: &Value) -> Value {
    for _ in 0..10 {
        pimg_server::purge::next(lib).await.unwrap();
        let (_, state) = request(
            app,
            "GET",
            &format!("/api/trash/purges/{}", batch["id"].as_str().unwrap()),
            None,
        )
        .await;
        if state["state"] == "done" || state["state"] == "blocked" {
            return state;
        }
    }
    panic!("purge did not finish");
}

#[tokio::test]
async fn permanent_purge_removes_all_copies_history_and_cache_only_after_confirmation() {
    let (temp, lib, app) = setup().await;
    let (_, a) = request(&app, "POST", "/api/groups", Some(json!({"name":"purge-a"}))).await;
    let (_, b) = request(&app, "POST", "/api/groups", Some(json!({"name":"purge-b"}))).await;
    let (_, uploaded) = upload(&app, "purge.png", b"purge-original").await;
    let id = uploaded["asset"]["id"].as_str().unwrap();
    let (_, source) = request(
        &app,
        "PATCH",
        &format!("/api/assets/{id}"),
        Some(json!({"version":1,"group_ids":[a["id"],b["id"]],"tags":["delete-me"]})),
    )
    .await;
    let edited=finish_edit(&lib,&app,json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":id,"version":source["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}})).await;
    pimg_server::thumbnails::next(&lib).await.unwrap();
    let thumbnail = pimg_server::cache::path(id, edited["sha256"].as_str().unwrap());
    assert!(lib.path(&thumbnail).unwrap().is_file());
    let (_, versions) = request(&app, "GET", &format!("/api/assets/{id}/versions"), None).await;
    let history_dir = format!(".pimg/versions/{}", versions[0]["id"].as_str().unwrap());
    let (_, trashed) = request(
        &app,
        "POST",
        "/api/trash",
        Some(json!({"assets":[{"id":id,"version":edited["version"]}]})),
    )
    .await;
    let trash = &trashed["items"][0]["asset"];
    let batch = purge_preview(
        &app,
        json!({"assets":[{"id":id,"version":trash["version"]}]}),
    )
    .await;
    assert_eq!(batch["total"], 1);
    assert_eq!(
        batch["bytes"].as_i64().unwrap(),
        2 * (source["size"].as_i64().unwrap() + edited["size"].as_i64().unwrap())
    );
    pimg_server::purge::next(&lib).await.unwrap();
    assert!(lib.path(trash["path"].as_str().unwrap()).unwrap().is_file());
    assert_eq!(
        request(
            &app,
            "POST",
            &format!("/api/trash/purges/{}", batch["id"].as_str().unwrap()),
            Some(json!({"confirmation":"yes"}))
        )
        .await
        .0,
        StatusCode::BAD_REQUEST
    );
    purge_confirm(&app, &batch).await;
    let state = purge_finish(&lib, &app, &batch).await;
    assert_eq!(state["deleted"], 1, "{state}");
    assert_eq!(state["failed"], 0);
    assert!(!lib.path(&format!(".pimg/trash/{id}")).unwrap().exists());
    assert!(!lib.path(&history_dir).unwrap().exists());
    assert!(!lib.path(&thumbnail).unwrap().exists());
    assert!(temp.path().join("purge-a").is_dir());
    assert!(temp.path().join("purge-b").is_dir());
    assert_eq!(
        request(&app, "GET", &format!("/api/assets/{id}"), None)
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    let (_, summary) = request(&app, "GET", "/api/library", None).await;
    assert_eq!(summary["trash_count"], 0);
    assert_eq!(summary["version_bytes"], 0);
    assert_eq!(summary["cache_bytes"], 0);
    purge_confirm(&app, &batch).await;
    assert_eq!(purge_finish(&lib, &app, &batch).await["deleted"], 1);
}

#[tokio::test]
async fn clear_trash_uses_confirmed_snapshot_skips_restored_items_and_preserves_unmanaged_files() {
    let (temp, lib, app) = setup().await;
    let mut assets = Vec::new();
    for i in 0..4 {
        let (_, u) = upload(
            &app,
            &format!("clear-{i}.png"),
            format!("clear-{i}").as_bytes(),
        )
        .await;
        assets.push(u["asset"].clone());
        if i < 3 {
            request(
                &app,
                "POST",
                "/api/trash",
                Some(json!({"assets":[{"id":assets[i]["id"],"version":assets[i]["version"]}]})),
            )
            .await;
        }
    }
    let batch = purge_preview(&app, json!({"all":true})).await;
    assert_eq!(batch["total"], 3);
    let (_, trash) = request(&app, "GET", "/api/assets?view=trash", None).await;
    let restoring = trash["items"]
        .as_array()
        .unwrap()
        .iter()
        .find(|a| a["id"] == assets[0]["id"])
        .unwrap();
    request(
        &app,
        "POST",
        "/api/trash/restore",
        Some(json!({"assets":[{"id":restoring["id"],"version":restoring["version"]}]})),
    )
    .await;
    let external = temp.path().join(format!(
        ".pimg/trash/{}/external.txt",
        assets[1]["id"].as_str().unwrap()
    ));
    tokio::fs::write(&external, b"not-owned").await.unwrap();
    request(
        &app,
        "POST",
        "/api/trash",
        Some(json!({"assets":[{"id":assets[3]["id"],"version":assets[3]["version"]}]})),
    )
    .await;
    purge_confirm(&app, &batch).await;
    let state = purge_finish(&lib, &app, &batch).await;
    assert_eq!(state["deleted"], 1, "{state}");
    assert_eq!(state["failed"], 2);
    assert!(lib.asset(assets[0]["id"].as_str().unwrap()).await.is_ok());
    assert_eq!(tokio::fs::read(external).await.unwrap(), b"not-owned");
    let (_, remaining) = request(&app, "GET", "/api/assets?view=trash", None).await;
    assert_eq!(remaining["total"], 2);
    assert!(remaining["items"]
        .as_array()
        .unwrap()
        .iter()
        .any(|a| a["id"] == assets[3]["id"]));
    assert!(remaining["items"]
        .as_array()
        .unwrap()
        .iter()
        .any(|a| a["id"] == assets[1]["id"]));
}

#[tokio::test]
async fn restored_backup_discards_pending_permanent_deletion_authorization() {
    let (temp, lib, app) = setup().await;
    let (_, u) = upload(&app, "backup-purge.png", b"backup-purge").await;
    request(
        &app,
        "POST",
        "/api/trash",
        Some(json!({"assets":[{"id":u["asset"]["id"],"version":u["asset"]["version"]}]})),
    )
    .await;
    let batch = purge_preview(&app, json!({"all":true})).await;
    purge_confirm(&app, &batch).await;
    drop(app);
    lib.db.close().await;
    drop(lib);
    let out = tempfile::tempdir().unwrap();
    pimg_server::backup::create(temp.path(), &out.path().join("backup"))
        .await
        .unwrap();
    pimg_server::backup::restore(&out.path().join("backup"), &out.path().join("restored"))
        .await
        .unwrap();
    let lib = Library::open(&out.path().join("restored")).await.unwrap();
    pimg_server::purge::next(&lib).await.unwrap();
    let app = router(lib);
    assert_eq!(
        request(&app, "GET", "/api/assets?view=trash", None).await.1["total"],
        1
    );
    assert_eq!(
        request(&app, "GET", "/api/trash/purges", None).await.1,
        json!([])
    );
}

#[tokio::test]
async fn purge_defers_assets_used_by_queued_edit_until_user_cancels() {
    let (_temp, lib, app) = setup().await;
    let (_, u) = upload(&app, "queued-purge.png", b"queued-purge").await;
    let asset = &u["asset"];
    let (status,job)=request(&app,"POST","/api/edits",Some(json!({"client_key":uuid::Uuid::new_v4().to_string(),"asset_id":asset["id"],"version":asset["version"],"mode":"replace","operation":{"type":"crop","x":0,"y":0,"width":0.5,"height":0.5}}))).await;
    assert!(status.is_success(), "{job}");
    request(
        &app,
        "POST",
        "/api/trash",
        Some(json!({"assets":[{"id":asset["id"],"version":asset["version"]}]})),
    )
    .await;
    let batch = purge_preview(&app, json!({"all":true})).await;
    purge_confirm(&app, &batch).await;
    let state = purge_finish(&lib, &app, &batch).await;
    assert_eq!(state["failed"], 1, "{state}");
    assert_eq!(state["deleted"], 0);
    request(
        &app,
        "DELETE",
        &format!("/api/edits/{}", job["id"].as_str().unwrap()),
        None,
    )
    .await;
    let batch = purge_preview(&app, json!({"all":true})).await;
    purge_confirm(&app, &batch).await;
    assert_eq!(purge_finish(&lib, &app, &batch).await["deleted"], 1);
}
