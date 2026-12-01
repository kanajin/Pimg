#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod connections;
#[cfg(target_os = "linux")]
mod linux_video;

use connections::{origin, same_origin, Connection, Store};
use std::{
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};
use tauri::{Manager, WebviewUrl, WebviewWindow, WebviewWindowBuilder};
use tauri_plugin_dialog::{DialogExt, MessageDialogButtons, MessageDialogKind};

struct State {
    store: Mutex<Store>,
    opening: AtomicBool,
}

fn local_caller(window: &WebviewWindow) -> Result<(), String> {
    let url = window.url().map_err(|_| "无法验证连接窗口")?;
    let local = (url.scheme() == "tauri" && url.host_str() == Some("localhost"))
        || (matches!(url.scheme(), "http" | "https") && url.host_str() == Some("tauri.localhost"));
    if window.label() != "connections"
        || !local
        || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return Err("此操作只允许在客户端连接页执行".into());
    }
    Ok(())
}

#[tauri::command]
fn list_connections(
    window: WebviewWindow,
    state: tauri::State<'_, State>,
) -> Result<Vec<Connection>, String> {
    local_caller(&window)?;
    state.store.lock().map_err(|_| "连接配置暂不可用")?.load()
}

#[tauri::command]
fn save_connection(
    window: WebviewWindow,
    state: tauri::State<'_, State>,
    id: Option<String>,
    name: String,
    address: String,
) -> Result<Vec<Connection>, String> {
    local_caller(&window)?;
    state
        .store
        .lock()
        .map_err(|_| "连接配置暂不可用")?
        .save(id, name, address)
}

#[tauri::command]
fn remove_connection(
    window: WebviewWindow,
    state: tauri::State<'_, State>,
    id: String,
) -> Result<Vec<Connection>, String> {
    local_caller(&window)?;
    state
        .store
        .lock()
        .map_err(|_| "连接配置暂不可用")?
        .remove(&id)
}

async fn probe(address: &url::Url) -> Result<(), String> {
    let client = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(|_| "无法初始化安全连接")?;
    let mut response = client
        .get(address.join("api/health").map_err(|_| "地址无效")?)
        .send()
        .await
        .map_err(|_| "无法连接素材库。请检查地址、NAS 服务和网络，并确认系统信任 HTTPS 证书")?;
    if response.status() != reqwest::StatusCode::OK
        || response
            .content_length()
            .is_some_and(|length| length > 4096)
    {
        return Err("服务器未返回 Pimg 状态，请核对地址和服务版本".into());
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| "读取服务器状态失败")? {
        if bytes.len() + chunk.len() > 4096 {
            return Err("服务器状态响应过大".into());
        }
        bytes.extend_from_slice(&chunk);
    }
    let json: serde_json::Value =
        serde_json::from_slice(&bytes).map_err(|_| "这个地址没有提供 Pimg 服务")?;
    let mode = json["mode"].as_str();
    if json["status"] != "ok" || !matches!(mode, Some("authenticated" | "local-prototype")) {
        return Err("这个地址没有提供兼容的 Pimg 服务".into());
    }
    if address.scheme() == "https" && mode != Some("authenticated") {
        return Err("远程服务未开启访问认证，请先配置访问密钥".into());
    }
    Ok(())
}

#[tauri::command]
async fn open_connection(
    window: WebviewWindow,
    app: tauri::AppHandle,
    state: tauri::State<'_, State>,
    id: String,
) -> Result<(), String> {
    local_caller(&window)?;
    if state.opening.swap(true, Ordering::SeqCst) {
        return Err("正在打开素材库，请稍候".into());
    }
    let result = async {
        let connection = state
            .store
            .lock()
            .map_err(|_| "连接配置暂不可用")?
            .load()?
            .into_iter()
            .find(|entry| entry.id == id)
            .ok_or("连接已不存在")?;
        let address = origin(&connection.address)?;
        if let Some(existing) = app.get_webview_window("library") {
            if !same_origin(
                &address,
                &existing.url().map_err(|_| "无法读取当前素材窗口")?,
            ) {
                return Err("已有素材窗口打开。请保存修改并关闭它，再切换到另一个地址".into());
            }
            existing.show().map_err(|_| "无法显示素材窗口")?;
            return existing.set_focus().map_err(|_| "无法激活素材窗口".into());
        }
        probe(&address).await?;
        let navigation_origin = address.clone();
        WebviewWindowBuilder::new(&app, "library", WebviewUrl::External(address))
            .title(format!("{} · Pimg", connection.name))
            .inner_size(1360.0, 900.0)
            .min_inner_size(740.0, 540.0)
            .disable_drag_drop_handler()
            .on_navigation(move |next| same_origin(&navigation_origin, next))
            .on_new_window(|_, _| tauri::webview::NewWindowResponse::Deny)
            .build()
            .map_err(|_| "无法打开素材窗口，请检查系统 WebView 是否已安装")?;
        Ok(())
    }
    .await;
    state.opening.store(false, Ordering::SeqCst);
    result
}

fn main() {
    #[cfg(target_os = "linux")]
    linux_video::configure();
    let close_pending = Arc::new(AtomicBool::new(false));
    let exit_pending = close_pending.clone();
    let allow_exit = Arc::new(AtomicBool::new(false));
    let exit_flag = allow_exit.clone();
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _, _| {
            if let Some(window) = app.get_webview_window("connections") {
                let _ = window.show();
                let _ = window.set_focus();
            }
        }))
        .plugin(tauri_plugin_dialog::init())
        .menu(|app| {
            let menu = tauri::menu::Menu::default(app)?;
            #[cfg(target_os = "linux")]
            {
                use tauri::menu::{MenuItem, Submenu};
                // Tauri's Linux default menu omits File and native Quit.
                menu.insert(&Submenu::with_items(app, "File", true, &[
                    &MenuItem::with_id(app, "pimg-close", "Close Window", true, Some("Ctrl+W"))?,
                    &MenuItem::with_id(app, "pimg-quit", "Quit", true, Some("Ctrl+Q"))?,
                ])?, 0)?;
            }
            if cfg!(target_os = "windows") {
                use tauri::menu::{MenuItem, PredefinedMenuItem, Submenu};
                // The native Windows Quit item calls PostQuitMessage directly,
                // bypassing the ExitRequested confirmation just like macOS Quit.
                menu.remove_at(0)?;
                menu.insert(&Submenu::with_items(app, "File", true, &[
                    &PredefinedMenuItem::close_window(app, None)?,
                    &MenuItem::with_id(app, "pimg-quit", "Exit", true, None::<&str>)?,
                ])?, 0)?;
            }
            #[cfg(target_os = "macos")]
            {
                use tauri::menu::{MenuItem, PredefinedMenuItem, Submenu};
                // The native macOS Quit item calls NSApplication.terminate
                // directly, bypassing RunEvent::ExitRequested.
                menu.remove_at(0)?;
                menu.insert(&Submenu::with_items(app, "Pimg", true, &[
                    &PredefinedMenuItem::about(app, Some("关于 Pimg"), None)?,
                    &PredefinedMenuItem::separator(app)?,
                    &PredefinedMenuItem::services(app, None)?,
                    &PredefinedMenuItem::separator(app)?,
                    &PredefinedMenuItem::hide(app, None)?,
                    &PredefinedMenuItem::hide_others(app, None)?,
                    &PredefinedMenuItem::separator(app)?,
                    &MenuItem::with_id(app, "pimg-quit", "退出 Pimg", true, Some("CmdOrCtrl+Q"))?,
                ])?, 0)?;
            }
            Ok(menu)
        })
        .on_menu_event(|app, event| {
            if event.id().as_ref() == "pimg-quit" { app.exit(0); }
            #[cfg(target_os = "linux")]
            if event.id().as_ref() == "pimg-close" {
                if let Some(window) = app.webview_windows().values().find(|w| w.is_focused().unwrap_or(false)) {
                    let _ = window.close();
                }
            }
        })
        .setup(|app| {
            app.manage(State {
                store: Mutex::new(Store(app.path().app_config_dir()?.join("connections.json"))),
                opening: AtomicBool::new(false),
            });
            Ok(())
        })
        .on_window_event(move |window, event| {
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                if window.label() == "library" {
                    api.prevent_close();
                    if close_pending.swap(true, Ordering::SeqCst) { return; }
                    let window = window.clone();
                    let pending = close_pending.clone();
                    window.app_handle().dialog().message("未保存的修改和进行中的上传会中断。关闭前请确认已完成保存。已上传的素材会保留在素材库中。")
                        .parent(&window)
                        .title("关闭素材窗口？").kind(MessageDialogKind::Warning)
                        .buttons(MessageDialogButtons::OkCancelCustom("关闭窗口".into(), "继续整理".into()))
                        .show(move |confirmed| {
                            if confirmed {
                                if let Some(home) = window.app_handle().get_webview_window("connections") {
                                    let _ = home.show();
                                }
                                if cfg!(any(target_os = "windows", target_os = "linux")) {
                                    // Detach before destruction: Windows shares menu handles,
                                    // while GTK caches menubars by reusable window pointers.
                                    let _ = window.remove_menu();
                                }
                                let _ = window.destroy();
                            }
                            pending.store(false, Ordering::SeqCst);
                        });
                } else if window.app_handle().get_webview_window("library").is_some() {
                    api.prevent_close();
                    let _ = window.hide();
                }
            }
        })
        .invoke_handler(tauri::generate_handler![list_connections, save_connection, remove_connection, open_connection])
        .build(tauri::generate_context!())
        .expect("无法启动 Pimg 客户端")
        .run(move |app, event| {
            if let tauri::RunEvent::ExitRequested { api, .. } = event {
                if let Some(library) = app.get_webview_window("library").filter(|_| !exit_flag.load(Ordering::SeqCst)) {
                    api.prevent_exit();
                    if exit_pending.swap(true, Ordering::SeqCst) { return; }
                    let app = app.clone();
                    let allowed = allow_exit.clone();
                    let pending = exit_pending.clone();
                    app.dialog().message("未保存的修改和进行中的上传会中断。确认退出 Pimg？")
                        .parent(&library)
                        .title("退出 Pimg").buttons(MessageDialogButtons::OkCancel)
                        .show(move |confirmed| {
                            pending.store(false, Ordering::SeqCst);
                            if confirmed { allowed.store(true, Ordering::SeqCst); app.exit(0); }
                        });
                }
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::{Read, Write},
        net::TcpListener,
        thread,
    };

    fn check_response(status: &str, headers: &str, body: &str) -> Result<(), String> {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = origin(&format!("http://{}", listener.local_addr().unwrap())).unwrap();
        let response = format!(
            "HTTP/1.1 {status}\r\nConnection: close\r\nContent-Length: {}\r\n{headers}\r\n{body}",
            body.len()
        );
        let server = thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            socket
                .set_read_timeout(Some(Duration::from_secs(3)))
                .unwrap();
            let mut request = Vec::new();
            while !request.ends_with(b"\r\n\r\n") {
                let mut byte = [0];
                socket.read_exact(&mut byte).unwrap();
                request.push(byte[0]);
                assert!(request.len() < 8192);
            }
            assert!(request.starts_with(b"GET /api/health HTTP/1.1"));
            let _ = socket.write_all(response.as_bytes());
        });
        let result = tauri::async_runtime::block_on(probe(&address));
        server.join().unwrap();
        result
    }

    #[test]
    fn probe_accepts_pimg_and_rejects_redirects_unrelated_or_oversized_servers() {
        assert!(
            check_response("200 OK", "", r#"{"status":"ok","mode":"local-prototype"}"#).is_ok()
        );
        assert!(check_response("200 OK", "", r#"{"status":"ok","mode":"authenticated"}"#).is_ok());
        assert!(check_response("200 OK", "", "<html>unrelated</html>").is_err());
        assert!(check_response("200 OK", "", r#"{"status":"ok","mode":"unknown"}"#).is_err());
        assert!(check_response("302 Found", "Location: http://127.0.0.1:1/\r\n", "").is_err());
        assert!(check_response("200 OK", "", &"x".repeat(4097)).is_err());
    }
}
