use pimg_server::{access, backup, edits, router_with_access, storage::Library, thumbnails};
use std::{
    net::{IpAddr, SocketAddr},
    path::PathBuf,
};

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<_> = std::env::args_os().skip(1).collect();
    if !args.is_empty() {
        if args.len() == 2 && args[0] == "--init-access-key" {
            access::init_key(std::path::Path::new(&args[1]))?;
            println!("已创建访问密钥文件；请妥善保管，不要加入版本控制。");
            return Ok(());
        }
        let report = match args[0].to_str() {
            Some("--backup") if args.len() == 3 => Some(
                backup::create(
                    std::path::Path::new(&args[1]),
                    std::path::Path::new(&args[2]),
                )
                .await,
            ),
            Some("--restore") if args.len() == 3 => Some(
                backup::restore(
                    std::path::Path::new(&args[1]),
                    std::path::Path::new(&args[2]),
                )
                .await,
            ),
            Some("--verify-backup") if args.len() == 2 => {
                Some(backup::verify(std::path::Path::new(&args[1])).await)
            }
            _ => None,
        };
        if let Some(report) = report {
            let report = report.map_err(|error| error.1)?;
            println!(
                "操作完成：{} 个文件，{} 字节，索引版本 {}",
                report.files, report.bytes, report.schema_version
            );
            return Ok(());
        }
        return Err("用法：pimg-server [--init-access-key <新文件> | --backup <已停止的素材库> <新备份目录> | --verify-backup <备份目录> | --restore <备份目录> <新素材库目录>]".into());
    }
    let bind: IpAddr = std::env::var("PIMG_BIND")
        .unwrap_or_else(|_| "127.0.0.1".into())
        .parse()?;
    let access = match (
        std::env::var("PIMG_PUBLIC_ORIGINS").ok(),
        std::env::var_os("PIMG_ACCESS_KEY_FILE"),
    ) {
        (Some(origins), Some(path)) => access::Config::from_key_file(
            &origins,
            std::path::Path::new(&path),
            std::env::var("PIMG_MANAGE_ACCESS_KEY").as_deref() == Ok("1"),
        )
        .map_err(|error| error.1)?,
        (None, None) if bind.is_loopback() => access::Config::default(),
        (None, None) => return Err("非本机绑定必须配置 HTTPS 访问地址和密钥文件".into()),
        _ => return Err("PIMG_PUBLIC_ORIGINS 与 PIMG_ACCESS_KEY_FILE 必须同时设置".into()),
    };
    if !pimg_server::web_directory().join("index.html").is_file() {
        return Err("前端产物缺失，请先构建前端或设置 PIMG_WEB_DIR".into());
    }
    let root =
        PathBuf::from(std::env::var("PIMG_LIBRARY").unwrap_or_else(|_| ".data/library".into()));
    let port: u16 = std::env::var("PIMG_PORT")
        .unwrap_or_else(|_| "4317".into())
        .parse()?;
    let cache_mib: u64 = std::env::var("PIMG_CACHE_MIB")
        .unwrap_or_else(|_| "2048".into())
        .parse()?;
    let cache_budget = cache_mib.checked_mul(1024 * 1024).ok_or("缓存预算溢出")?;
    let library = Library::open_with_cache_budget(&root, cache_budget)
        .await
        .map_err(|error| error.1)?;
    let worker = tokio::spawn(thumbnails::run(library.clone()));
    let editor = tokio::spawn(edits::run(library.clone()));
    let purger = tokio::spawn(pimg_server::purge::run(library.clone()));
    let address = SocketAddr::new(bind, port);
    let listener = tokio::net::TcpListener::bind(address).await?;
    println!(
        "Pimg: http://{address} | library: {}",
        library.root.display()
    );
    axum::serve(listener, router_with_access(library, access))
        .with_graceful_shutdown(shutdown())
        .await?;
    worker.abort();
    editor.abort();
    purger.abort();
    Ok(())
}

async fn shutdown() {
    #[cfg(unix)]
    {
        let mut terminate =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
                .expect("register SIGTERM");
        tokio::select! { _ = tokio::signal::ctrl_c() => {}, _ = terminate.recv() => {} }
    }
    #[cfg(not(unix))]
    let _ = tokio::signal::ctrl_c().await;
}
