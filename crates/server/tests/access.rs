use axum::{
    body::Body,
    http::{Request, StatusCode},
    Router,
};
use http_body_util::BodyExt;
use pimg_server::{access::Config, router_with_access, storage::Library};
use serde_json::{json, Value};
use tower::ServiceExt;
const KEY: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
fn config() -> Config {
    Config::remote("https://pimg.example,https://pimg.tail.example", KEY).unwrap()
}
async fn request(
    app: &Router,
    method: &str,
    path: &str,
    headers: &[(&str, &str)],
    data: Option<Value>,
) -> (StatusCode, axum::http::HeaderMap, Vec<u8>) {
    let mut req = Request::builder()
        .method(method)
        .uri(path)
        .header("host", "pimg.example")
        .header("content-type", "application/json");
    for (name, value) in headers {
        req = req.header(*name, *value);
    }
    let response = app
        .clone()
        .oneshot(
            req.body(Body::from(data.map(|v| v.to_string()).unwrap_or_default()))
                .unwrap(),
        )
        .await
        .unwrap();
    let status = response.status();
    let headers = response.headers().clone();
    (
        status,
        headers,
        response
            .into_body()
            .collect()
            .await
            .unwrap()
            .to_bytes()
            .to_vec(),
    )
}
async fn login(app: &Router) -> String {
    let (status, headers, _) = request(
        app,
        "POST",
        "/api/auth/session",
        &[("origin", "https://pimg.example"), ("x-pimg-request", "1")],
        Some(json!({"access_key":KEY})),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let cookie = headers["set-cookie"].to_str().unwrap();
    for attr in [
        "HttpOnly",
        "Secure",
        "SameSite=Strict",
        "Path=/",
        "Max-Age=604800",
    ] {
        assert!(cookie.contains(attr));
    }
    assert_eq!(headers["cache-control"], "no-store");
    cookie.split(';').next().unwrap().to_owned()
}
#[tokio::test]
async fn protects_every_media_route_and_persists_revocable_sessions() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router_with_access(lib.clone(), config());
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/assets/tags",
            &[("origin", "https://pimg.example"), ("x-pimg-request", "1")],
            Some(json!({"assets":[],"action":"add","tags":[]}))
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    for path in [
        "/api/library",
        "/api/assets",
        "/api/assets/id/original",
        "/api/assets/id/thumbnail",
        "/api/assets/id/preview",
        "/api/assets/id/playback?content=test",
        "/api/assets/id/playback/file?content=test",
        "/api/uploads",
        "/api/edits",
        "/api/trash/purges",
        "/api/trash/purges/id",
    ] {
        let (status, headers, _) =
            request(&app, "GET", path, &[("range", "bytes=0-10")], None).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED, "{path}");
        assert_eq!(headers["cache-control"], "no-store");
    }
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/groups",
            &[("x-pimg-request", "1")],
            Some(json!({"name":"private"}))
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    for (method, path, data) in [
        ("POST", "/api/trash/purges", json!({"all":true})),
        (
            "POST",
            "/api/trash/purges/id",
            json!({"confirmation":"永久删除"}),
        ),
        ("DELETE", "/api/trash/purges/id", json!({})),
    ] {
        assert_eq!(
            request(&app, method, path, &[("x-pimg-request", "1")], Some(data))
                .await
                .0,
            StatusCode::UNAUTHORIZED
        );
    }
    let cookie = login(&app).await;
    assert_eq!(
        request(
            &app,
            "DELETE",
            "/api/groups/private",
            &[("x-pimg-request", "1")],
            Some(json!({"expected_name":"old"}))
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        request(
            &app,
            "PATCH",
            "/api/groups/private",
            &[("x-pimg-request", "1")],
            Some(json!({"name":"new","expected_name":"old"}))
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        request(&app, "GET", "/api/library", &[("cookie", &cookie)], None)
            .await
            .0,
        StatusCode::OK
    );
    let rows: Vec<String> = sqlx::query_scalar("SELECT token_hash FROM access_sessions")
        .fetch_all(&lib.db)
        .await
        .unwrap();
    assert_eq!(rows.len(), 1);
    assert!(!cookie.contains(&rows[0]));
    // Close and reopen the actual database to verify persisted sessions.
    drop(app);
    lib.db.close().await;
    drop(lib);
    let lib = Library::open(temp.path()).await.unwrap();
    let restarted = router_with_access(lib.clone(), config());
    assert_eq!(
        request(
            &restarted,
            "GET",
            "/api/library",
            &[("cookie", &cookie)],
            None
        )
        .await
        .0,
        StatusCode::OK
    );
    let rotated = router_with_access(
        lib.clone(),
        Config::remote("https://pimg.example", &"f".repeat(64)).unwrap(),
    );
    assert_eq!(
        request(
            &rotated,
            "GET",
            "/api/library",
            &[("cookie", &cookie)],
            None
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    let result = request(
        &restarted,
        "DELETE",
        "/api/auth/session",
        &[("cookie", &cookie), ("x-pimg-request", "1")],
        None,
    )
    .await;
    assert_eq!(result.0, StatusCode::OK);
    assert!(result.1["set-cookie"]
        .to_str()
        .unwrap()
        .contains("Max-Age=0"));
    assert_eq!(
        request(
            &restarted,
            "GET",
            "/api/library",
            &[("cookie", &cookie)],
            None
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    let cookie = login(&restarted).await;
    sqlx::query("UPDATE access_sessions SET expires_at=unixepoch()-1")
        .execute(&lib.db)
        .await
        .unwrap();
    assert_eq!(
        request(
            &restarted,
            "GET",
            "/api/library",
            &[("cookie", &cookie)],
            None
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
}
#[tokio::test]
async fn rejects_cross_origin_csrf_bad_cookies_and_brute_force() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let app = router_with_access(lib, config());
    let cookie = login(&app).await;
    for origin in [
        "http://pimg.example",
        "https://evil.example",
        "https://pimg.tail.example",
        "null",
    ] {
        assert_eq!(
            request(
                &app,
                "POST",
                "/api/groups",
                &[
                    ("cookie", &cookie),
                    ("origin", origin),
                    ("x-pimg-request", "1")
                ],
                Some(json!({"name":"no"}))
            )
            .await
            .0,
            StatusCode::FORBIDDEN
        );
    }
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/groups",
            &[("cookie", &cookie)],
            Some(json!({"name":"no"}))
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    assert_eq!(
        request(
            &app,
            "GET",
            "/api/library",
            &[("cookie", &cookie), ("sec-fetch-site", "cross-site")],
            None
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    for value in [
        format!("{cookie}; {cookie}"),
        "__Host-pimg-session=short".into(),
    ] {
        assert_eq!(
            request(&app, "GET", "/api/library", &[("cookie", &value)], None)
                .await
                .0,
            StatusCode::UNAUTHORIZED
        );
    }
    let req = Request::builder()
        .uri("/api/health")
        .header("host", "evil.example")
        .header("x-forwarded-host", "pimg.example")
        .body(Body::empty())
        .unwrap();
    assert_eq!(
        app.clone().oneshot(req).await.unwrap().status(),
        StatusCode::FORBIDDEN
    );
    for _ in 0..9 {
        assert_eq!(
            request(
                &app,
                "POST",
                "/api/auth/session",
                &[("x-pimg-request", "1")],
                Some(json!({"access_key":"wrong"}))
            )
            .await
            .0,
            StatusCode::UNAUTHORIZED
        );
    }
    let blocked = request(
        &app,
        "POST",
        "/api/auth/session",
        &[("x-pimg-request", "1")],
        Some(json!({"access_key":KEY})),
    )
    .await;
    assert_eq!(blocked.0, StatusCode::TOO_MANY_REQUESTS);
    assert_eq!(blocked.1["retry-after"], "60");
    // Existing authenticated clients are not blocked by login throttling.
    assert_eq!(
        request(&app, "GET", "/api/library", &[("cookie", &cookie)], None)
            .await
            .0,
        StatusCode::OK
    );
}
#[test]
fn remote_config_and_key_generation_fail_closed() {
    for origins in [
        "http://pimg.example",
        "https://pimg.example/path",
        "https://user@pimg.example",
        "https://pimg.example?query=1",
        "",
    ] {
        assert!(Config::remote(origins, KEY).is_err(), "{origins}");
    }
    assert!(Config::remote("https://pimg.example", "password").is_err());
    assert!(Config::remote("https://pimg.example:443/", KEY).is_ok());
    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("key");
    pimg_server::access::init_key(&path).unwrap();
    let key = std::fs::read_to_string(&path).unwrap();
    assert_eq!(key.trim().len(), 64);
    assert!(pimg_server::access::init_key(&path).is_err());
    assert_eq!(std::fs::read_to_string(&path).unwrap(), key);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
    }
}

#[tokio::test]
async fn session_cap_revokes_oldest_and_refresh_replaces_current_cookie() {
    let temp = tempfile::tempdir().unwrap();
    let lib = Library::open(temp.path()).await.unwrap();
    let mut first = String::new();
    let mut newest = String::new();
    // Fresh router budgets let the test issue enough sessions without waiting a minute.
    for index in 0..33 {
        let app = router_with_access(lib.clone(), config());
        newest = login(&app).await;
        if index == 0 {
            first = newest.clone();
        }
    }
    let count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM access_sessions")
        .fetch_one(&lib.db)
        .await
        .unwrap();
    assert_eq!(count, 32);
    let app = router_with_access(lib.clone(), config());
    assert_eq!(
        request(&app, "GET", "/api/library", &[("cookie", &first)], None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    let response = request(
        &app,
        "POST",
        "/api/auth/session",
        &[("x-pimg-request", "1"), ("cookie", &newest)],
        Some(json!({"access_key":KEY})),
    )
    .await;
    assert_eq!(response.0, StatusCode::OK);
    assert_eq!(
        request(&app, "GET", "/api/library", &[("cookie", &newest)], None)
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
}

#[test]
fn server_refuses_unconfigured_network_binding_before_opening_library() {
    let temp = tempfile::tempdir().unwrap();
    let root = temp.path().join("must-not-exist");
    for bind in ["0.0.0.0", "::"] {
        let output = std::process::Command::new(env!("CARGO_BIN_EXE_pimg-server"))
            .env_remove("PIMG_PUBLIC_ORIGINS")
            .env_remove("PIMG_ACCESS_KEY_FILE")
            .env("PIMG_BIND", bind)
            .env("PIMG_LIBRARY", &root)
            .output()
            .unwrap();
        assert!(!output.status.success());
        assert!(String::from_utf8_lossy(&output.stderr).contains("非本机绑定"));
        assert!(!root.exists());
    }
}

#[test]
fn server_requires_built_frontend_before_creating_a_library() {
    let temp = tempfile::tempdir().unwrap();
    let root = temp.path().join("must-not-exist");
    let output = std::process::Command::new(env!("CARGO_BIN_EXE_pimg-server"))
        .env_remove("PIMG_PUBLIC_ORIGINS")
        .env_remove("PIMG_ACCESS_KEY_FILE")
        .env("PIMG_BIND", "127.0.0.1")
        .env("PIMG_LIBRARY", &root)
        .env("PIMG_WEB_DIR", temp.path().join("missing-web"))
        .output()
        .unwrap();
    assert!(!output.status.success());
    assert!(String::from_utf8_lossy(&output.stderr).contains("前端产物缺失"));
    assert!(!root.exists());
}

#[tokio::test]
async fn managed_password_rotation_rejects_previous_credentials_and_survives_a_restart() {
    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("pimg-access.key");
    std::fs::write(&path, format!("{KEY}\n")).unwrap();
    let lib = Library::open(&temp.path().join("library")).await.unwrap();
    let make = |managed| {
        router_with_access(
            lib.clone(),
            Config::from_key_file("https://pimg.example", &path, managed).unwrap(),
        )
    };
    let app = make(true);
    let old_cookie = login(&app).await;
    let headers = [("origin", "https://pimg.example"), ("x-pimg-request", "1")];
    let endpoint = "/api/auth/session";
    let pass = "海岸 远山 八点看月亮";
    let change = |current: &str, new: &str| Some(json!({"access_key":current,"new_key":new}));
    assert_eq!(
        request(&app, "PUT", endpoint, &headers, change("incorrect", pass))
            .await
            .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        request(&app, "PUT", endpoint, &headers, change(KEY, "short"))
            .await
            .0,
        StatusCode::BAD_REQUEST
    );
    assert_eq!(
        request(
            &app,
            "PUT",
            endpoint,
            &[
                ("origin", "https://foreign.example"),
                ("x-pimg-request", "1")
            ],
            change(KEY, pass)
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    assert_eq!(
        request(&make(false), "PUT", endpoint, &headers, change(KEY, pass))
            .await
            .0,
        StatusCode::FORBIDDEN
    );
    assert_eq!(std::fs::read_to_string(&path).unwrap(), format!("{KEY}\n"));
    let (status, hdr, _) = request(&app, "PUT", endpoint, &headers, change(KEY, pass)).await;
    assert_eq!(status, StatusCode::OK);
    let new_cookie = hdr["set-cookie"]
        .to_str()
        .unwrap()
        .split(';')
        .next()
        .unwrap();
    assert_eq!(
        request(
            &app,
            "GET",
            "/api/library",
            &[("cookie", &old_cookie)],
            None
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        request(
            &app,
            "POST",
            endpoint,
            &headers,
            Some(json!({"access_key":KEY}))
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    let stored = std::fs::read_to_string(&path).unwrap();
    assert!(!stored.contains(pass) && !stored.contains(KEY));
    assert!(stored.lines().nth(1).unwrap().starts_with("$argon2id$"));
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
    }
    let reopened = make(true);
    assert_eq!(
        request(
            &reopened,
            "GET",
            "/api/library",
            &[("cookie", new_cookie)],
            None
        )
        .await
        .0,
        StatusCode::OK
    );
    assert_eq!(
        request(
            &reopened,
            "POST",
            endpoint,
            &headers,
            Some(json!({"access_key":pass}))
        )
        .await
        .0,
        StatusCode::OK
    );
    assert_eq!(
        request(&reopened, "PUT", endpoint, &headers, change(pass, pass))
            .await
            .0,
        StatusCode::BAD_REQUEST
    );
    let recovery = stored.lines().next().unwrap();
    assert_eq!(
        request(
            &reopened,
            "PUT",
            endpoint,
            &headers,
            change(recovery, "another memorable phrase")
        )
        .await
        .0,
        StatusCode::OK
    );
    assert_eq!(
        request(
            &reopened,
            "POST",
            endpoint,
            &headers,
            Some(json!({"access_key":pass}))
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        request(
            &reopened,
            "POST",
            endpoint,
            &headers,
            Some(json!({"access_key":recovery}))
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
    assert_eq!(
        request(
            &reopened,
            "GET",
            "/api/library",
            &[("cookie", new_cookie)],
            None
        )
        .await
        .0,
        StatusCode::UNAUTHORIZED
    );
}
