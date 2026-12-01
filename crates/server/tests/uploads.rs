use axum::{
    body::Body,
    http::{Request, StatusCode},
    Router,
};
use http_body_util::BodyExt;
use pimg_server::{router, storage::Library};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tower::ServiceExt;

const CHUNK: usize = 4 * 1024 * 1024;
async fn call(app: &Router, method: &str, path: &str, body: Vec<u8>) -> (StatusCode, Value) {
    let result = app
        .clone()
        .oneshot(
            Request::builder()
                .method(method)
                .uri(path)
                .header("host", "127.0.0.1:4317")
                .header("x-pimg-request", "1")
                .header(
                    "content-type",
                    if method == "PUT" {
                        "application/octet-stream"
                    } else {
                        "application/json"
                    },
                )
                .body(Body::from(body))
                .unwrap(),
        )
        .await
        .unwrap();
    let status = result.status();
    let bytes = result.into_body().collect().await.unwrap().to_bytes();
    (
        status,
        serde_json::from_slice(&bytes).unwrap_or_else(|_| panic!("{status}: {:?}", bytes)),
    )
}
fn manifest(data: &[u8], key: &str, group: Option<&str>) -> Value {
    json!({"client_key":key,"name":"resume.png","size":data.len(),"group_id":group,"hashes":data.chunks(CHUNK).map(|b|format!("{:x}",Sha256::digest(b))).collect::<Vec<_>>()})
}
fn fixture() -> Vec<u8> {
    // A valid small PNG followed by inert bytes; enough for two network chunks.
    let mut data = include_bytes!("fixtures/sample.png").to_vec();
    data.resize(CHUNK + 123, 42);
    data
}
async fn create(app: &Router, data: &[u8]) -> (String, Value) {
    let value = manifest(data, &uuid::Uuid::new_v4().to_string(), None);
    let (status, result) = call(app, "POST", "/api/uploads", value.to_string().into_bytes()).await;
    assert_eq!(status, StatusCode::OK, "{result}");
    (result["id"].as_str().unwrap().into(), value)
}

#[tokio::test]
async fn resumes_after_restart_and_replays_lost_ack_and_completion() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let data = fixture();
    let (id, manifest) = create(&app, &data).await;
    let (status, first) = call(
        &app,
        "PUT",
        &format!("/api/uploads/{id}?offset=0"),
        data[..CHUNK].to_vec(),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{first}");
    assert_eq!(first["offset"], CHUNK);
    let path = temp.path().join(format!(".pimg/staging/upload-{id}.part"));
    // A write without a committed offset must be discarded on the next chunk.
    use std::io::Write;
    std::fs::OpenOptions::new()
        .append(true)
        .open(&path)
        .unwrap()
        .write_all(b"unacknowledged tail")
        .unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let (_, resumed) = call(
        &app,
        "POST",
        "/api/uploads",
        manifest.to_string().into_bytes(),
    )
    .await;
    assert_eq!(resumed["id"], id);
    assert_eq!(resumed["offset"], CHUNK);
    let (_, replay) = call(
        &app,
        "PUT",
        &format!("/api/uploads/{id}?offset=0"),
        data[..CHUNK].to_vec(),
    )
    .await;
    assert_eq!(replay["offset"], CHUNK);
    assert_eq!(
        call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![])
            .await
            .0,
        StatusCode::CONFLICT
    );
    let (status, last) = call(
        &app,
        "PUT",
        &format!("/api/uploads/{id}?offset={CHUNK}"),
        data[CHUNK..].to_vec(),
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{last}");
    let (status, result) = call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![]).await;
    assert_eq!(status, StatusCode::OK, "{result}");
    assert_eq!(result["state"], "complete");
    let (_, again) = call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![]).await;
    assert_eq!(again["result"], result["result"]);
    assert_eq!(
        std::fs::read(temp.path().join("未分组/resume.png")).unwrap(),
        data
    );
    assert!(!path.exists());
    assert_eq!(call(&app, "GET", "/api/assets", vec![]).await.1["total"], 1);
    drop(app);
    lib.db.close().await;
    drop(lib);
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib);
    assert_eq!(
        call(&app, "GET", &format!("/api/uploads/{id}"), vec![])
            .await
            .1["result"],
        result["result"]
    );
}

#[tokio::test]
async fn wrong_file_chunk_order_size_hash_expiry_and_cancel_are_safe() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let data = fixture();
    let (id, mut input) = create(&app, &data).await;
    input["hashes"][0] = json!("0".repeat(64));
    assert_eq!(
        call(&app, "POST", "/api/uploads", input.to_string().into_bytes())
            .await
            .0,
        StatusCode::CONFLICT
    );
    assert_eq!(
        call(
            &app,
            "PUT",
            &format!("/api/uploads/{id}?offset={CHUNK}"),
            data[CHUNK..].to_vec()
        )
        .await
        .0,
        StatusCode::CONFLICT
    );
    assert_eq!(
        call(
            &app,
            "PUT",
            &format!("/api/uploads/{id}?offset=0"),
            vec![0; CHUNK]
        )
        .await
        .0,
        StatusCode::CONFLICT
    );
    assert_eq!(
        call(
            &app,
            "PUT",
            &format!("/api/uploads/{id}?offset=0"),
            vec![0; CHUNK + 1]
        )
        .await
        .0,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        call(&app, "GET", &format!("/api/uploads/{id}"), vec![])
            .await
            .1["offset"],
        0
    );
    assert_eq!(
        call(
            &app,
            "PUT",
            &format!("/api/uploads/{id}?offset=0"),
            data[..CHUNK].to_vec()
        )
        .await
        .0,
        StatusCode::OK
    );
    assert_eq!(
        call(&app, "DELETE", &format!("/api/uploads/{id}"), vec![])
            .await
            .0,
        StatusCode::OK
    );
    assert!(!temp
        .path()
        .join(format!(".pimg/staging/upload-{id}.part"))
        .exists());
    assert_eq!(
        call(&app, "GET", &format!("/api/uploads/{id}"), vec![])
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    let (id, _) = create(&app, &data).await;
    sqlx::query("UPDATE uploads SET expires_at=0 WHERE id=?")
        .bind(&id)
        .execute(&lib.db)
        .await
        .unwrap();
    assert_eq!(
        call(&app, "GET", &format!("/api/uploads/{id}"), vec![])
            .await
            .0,
        StatusCode::GONE
    );
    create(&app, &data).await;
    assert_eq!(
        call(&app, "GET", &format!("/api/uploads/{id}"), vec![])
            .await
            .0,
        StatusCode::NOT_FOUND
    );
}

#[tokio::test]
async fn rejected_media_does_not_publish_and_cancel_removes_its_staging() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib);
    let data = b"<svg>fake media</svg>";
    let (id, _) = create(&app, data).await;
    assert_eq!(
        call(
            &app,
            "PUT",
            &format!("/api/uploads/{id}?offset=0"),
            data.to_vec()
        )
        .await
        .0,
        StatusCode::OK
    );
    assert_eq!(
        call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![])
            .await
            .0,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(call(&app, "GET", "/api/assets", vec![]).await.1["total"], 0);
    call(&app, "DELETE", &format!("/api/uploads/{id}"), vec![]).await;
    assert_eq!(
        std::fs::read_dir(temp.path().join(".pimg/staging"))
            .unwrap()
            .count(),
        0
    );
}

#[tokio::test]
async fn committing_duplicate_recovers_group_intent_once() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let data = include_bytes!("fixtures/sample.png");
    let (first, _) = create(&app, data).await;
    call(
        &app,
        "PUT",
        &format!("/api/uploads/{first}?offset=0"),
        data.to_vec(),
    )
    .await;
    let (_, complete) = call(
        &app,
        "POST",
        &format!("/api/uploads/{first}/complete"),
        vec![],
    )
    .await;
    let asset_id = complete["result"]["asset"]["id"].as_str().unwrap();
    let (_, group) = call(
        &app,
        "POST",
        "/api/groups",
        json!({"name":"续传分组"}).to_string().into_bytes(),
    )
    .await;
    let group_id = group["id"].as_str().unwrap();
    let input = manifest(data, &uuid::Uuid::new_v4().to_string(), Some(group_id));
    let (_, task) = call(&app, "POST", "/api/uploads", input.to_string().into_bytes()).await;
    let id = task["id"].as_str().unwrap();
    call(
        &app,
        "PUT",
        &format!("/api/uploads/{id}?offset=0"),
        data.to_vec(),
    )
    .await;
    // Durable duplicate decision persisted; interrupted before creating the group copy.
    sqlx::query(
        "UPDATE uploads SET state='committing',asset_id=?,duplicate=1,group_added=1 WHERE id=?",
    )
    .bind(asset_id)
    .bind(id)
    .execute(&lib.db)
    .await
    .unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let (_, done) = call(&app, "GET", &format!("/api/uploads/{id}"), vec![]).await;
    assert_eq!(done["state"], "complete");
    assert_eq!(done["result"]["group_added"], true);
    assert_eq!(
        std::fs::read(temp.path().join("续传分组/resume.png")).unwrap(),
        data
    );
    let version = lib.asset(asset_id).await.unwrap().version;
    call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![]).await;
    assert_eq!(lib.asset(asset_id).await.unwrap().version, version);
    assert_eq!(call(&app, "GET", "/api/assets", vec![]).await.1["total"], 1);
}

#[tokio::test]
async fn published_new_upload_recovers_after_service_restart() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let data = include_bytes!("fixtures/sample.png");
    let (id, _) = create(&app, data).await;
    call(
        &app,
        "PUT",
        &format!("/api/uploads/{id}?offset=0"),
        data.to_vec(),
    )
    .await;
    let source = format!(".pimg/staging/upload-{id}.part");
    let mut tx = lib.db.begin().await.unwrap();
    sqlx::query("INSERT INTO assets(id,name,path,sha256,size,kind,mime) VALUES (?,'resume.png',?,?,?,'image','image/png')")
        .bind(&id).bind(&source).bind(format!("{:x}",Sha256::digest(data))).bind(data.len() as i64).execute(&mut *tx).await.unwrap();
    sqlx::query("INSERT INTO file_operations(asset_id,source,destination,tags) VALUES (?,?,'未分组/resume.png','[]')")
        .bind(&id).bind(&source).execute(&mut *tx).await.unwrap();
    sqlx::query("UPDATE uploads SET state='committing',asset_id=? WHERE id=?")
        .bind(&id)
        .bind(&id)
        .execute(&mut *tx)
        .await
        .unwrap();
    tx.commit().await.unwrap();
    std::fs::hard_link(
        temp.path().join(&source),
        temp.path().join("未分组/resume.png"),
    )
    .unwrap();
    drop(app);
    lib.db.close().await;
    drop(lib);
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib);
    let (_, task) = call(&app, "GET", &format!("/api/uploads/{id}"), vec![]).await;
    assert_eq!(task["state"], "complete");
    assert_eq!(task["result"]["asset"]["id"], id);
    assert_eq!(task["result"]["duplicate"], false);
    assert!(!temp.path().join(source).exists());
    assert_eq!(
        std::fs::read(temp.path().join("未分组/resume.png")).unwrap(),
        data
    );
    assert_eq!(call(&app, "GET", "/api/assets", vec![]).await.1["total"], 1);
}

#[tokio::test]
async fn reserved_upload_budget_prevents_unbounded_abandoned_tasks() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib);
    let mut ids = vec![];
    for _ in 0..4 {
        let input = json!({"client_key":uuid::Uuid::new_v4().to_string(),"name":"large.mp4","size":2147483648i64,"hashes":vec!["0".repeat(64);512]});
        let (status, result) =
            call(&app, "POST", "/api/uploads", input.to_string().into_bytes()).await;
        assert_eq!(status, StatusCode::OK, "{result}");
        ids.push(result["id"].as_str().unwrap().to_owned());
    }
    let data = include_bytes!("fixtures/sample.png");
    let input = manifest(data, &uuid::Uuid::new_v4().to_string(), None);
    assert_eq!(
        call(&app, "POST", "/api/uploads", input.to_string().into_bytes())
            .await
            .0,
        StatusCode::BAD_REQUEST
    );
    call(&app, "DELETE", &format!("/api/uploads/{}", ids[0]), vec![]).await;
    create(&app, data).await;
}

#[tokio::test]
async fn offline_backup_preserves_acknowledged_upload_chunks_for_resume() {
    use pimg_server::backup;
    let source = tempfile::tempdir().unwrap();
    let output = tempfile::tempdir().unwrap();
    let lib = Library::open(source.path()).await.unwrap();
    let app = router(lib.clone());
    let data = fixture();
    let (id, _) = create(&app, &data).await;
    let (status, _) = call(
        &app,
        "PUT",
        &format!("/api/uploads/{id}?offset=0"),
        data[..CHUNK].to_vec(),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    drop(app);
    lib.db.close().await;
    drop(lib);
    let archive = output.path().join("backup");
    let destination = output.path().join("restored");
    backup::create(source.path(), &archive).await.unwrap();
    backup::restore(&archive, &destination).await.unwrap();
    let restored = Library::open(&destination).await.unwrap();
    let app = router(restored.clone());
    let (_, session) = call(&app, "GET", &format!("/api/uploads/{id}"), vec![]).await;
    assert_eq!(session["offset"], CHUNK);
    let (status, _) = call(
        &app,
        "PUT",
        &format!("/api/uploads/{id}?offset={CHUNK}"),
        data[CHUNK..].to_vec(),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (status, result) = call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![]).await;
    assert_eq!(status, StatusCode::OK, "{result}");
    assert_eq!(
        std::fs::read(
            restored
                .path(result["result"]["asset"]["path"].as_str().unwrap())
                .unwrap()
        )
        .unwrap(),
        data
    );
    backup::verify(&archive).await.unwrap();
}

#[tokio::test]
async fn deleting_completed_upload_group_keeps_receipt_without_restoring_membership() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let (_, group) = call(
        &app,
        "POST",
        "/api/groups",
        json!({"name":"upload-group"}).to_string().into_bytes(),
    )
    .await;
    let data = include_bytes!("fixtures/sample.png");
    let (_, upload) = call(
        &app,
        "POST",
        "/api/uploads",
        manifest(
            data,
            &uuid::Uuid::new_v4().to_string(),
            group["id"].as_str(),
        )
        .to_string()
        .into_bytes(),
    )
    .await;
    let id = upload["id"].as_str().unwrap();
    assert_eq!(
        call(
            &app,
            "PUT",
            &format!("/api/uploads/{id}?offset=0"),
            data.to_vec()
        )
        .await
        .0,
        StatusCode::OK
    );
    let (status, complete) =
        call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![]).await;
    assert_eq!(status, StatusCode::OK, "{complete}");
    assert_eq!(
        call(
            &app,
            "DELETE",
            &format!("/api/groups/{}", group["id"].as_str().unwrap()),
            json!({"expected_name":"upload-group"})
                .to_string()
                .into_bytes()
        )
        .await
        .0,
        StatusCode::OK
    );
    let (status, replay) = call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![]).await;
    assert_eq!(status, StatusCode::OK, "{replay}");
    assert_eq!(replay["result"], complete["result"]);
    let asset_id = complete["result"]["asset"]["id"].as_str().unwrap();
    let asset = lib.asset(asset_id).await.unwrap();
    assert!(asset.group_ids.is_empty());
    assert!(asset.path.starts_with("未分组/"));
    assert_eq!(std::fs::read(lib.path(&asset.path).unwrap()).unwrap(), data);
}

#[tokio::test]
async fn purging_uploaded_asset_invalidates_completed_receipt_without_resurrection() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router(lib.clone());
    let data = include_bytes!("fixtures/sample.png");
    let (id, _) = create(&app, data).await;
    assert_eq!(
        call(
            &app,
            "PUT",
            &format!("/api/uploads/{id}?offset=0"),
            data.to_vec()
        )
        .await
        .0,
        StatusCode::OK
    );
    let (status, complete) =
        call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![]).await;
    assert_eq!(status, StatusCode::OK);
    let asset = &complete["result"]["asset"];
    let (status, _) = call(
        &app,
        "POST",
        "/api/trash",
        json!({"assets":[{"id":asset["id"],"version":asset["version"]}]})
            .to_string()
            .into_bytes(),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (_, preview) = call(
        &app,
        "POST",
        "/api/trash/purges",
        json!({"all":true}).to_string().into_bytes(),
    )
    .await;
    let batch = preview["id"].as_str().unwrap();
    assert_eq!(
        call(
            &app,
            "POST",
            &format!("/api/trash/purges/{batch}"),
            json!({"confirmation":"永久删除"}).to_string().into_bytes()
        )
        .await
        .0,
        StatusCode::ACCEPTED
    );
    pimg_server::purge::next(&lib).await.unwrap();
    assert_eq!(
        call(&app, "POST", &format!("/api/uploads/{id}/complete"), vec![])
            .await
            .0,
        StatusCode::NOT_FOUND
    );
    let (_, summary) = call(&app, "GET", "/api/library", vec![]).await;
    assert_eq!(summary["total"], 0);
    assert_eq!(summary["trash_count"], 0);
}
