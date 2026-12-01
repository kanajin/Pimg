fn main() {
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(
        tauri_build::AppManifest::new().commands(&[
            "list_connections",
            "save_connection",
            "remove_connection",
            "open_connection",
        ]),
    ))
    .expect("build desktop permissions");
}
