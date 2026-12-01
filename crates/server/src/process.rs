//! Bounded media subprocesses. Limits apply to children, never to the HTTP server.
use crate::error::{Error, Result};
use std::{process::Stdio, time::Duration};
use tokio::{
    io::AsyncReadExt,
    process::Command,
    time::{sleep, timeout},
};

pub const MEMORY_LIMIT: u64 = 512 * 1024 * 1024;
const OUTPUT_LIMIT: u64 = 64 * 1024;

pub async fn run(command: &mut Command, deadline: Duration) -> Result<Vec<u8>> {
    run_with_limits(
        command,
        deadline,
        MEMORY_LIMIT,
        16 * 1024 * 1024,
        std::future::pending(),
    )
    .await
}

pub async fn run_edit(command: &mut Command) -> Result<Vec<u8>> {
    run_with_limits(
        command,
        Duration::from_secs(120),
        MEMORY_LIMIT,
        512 * 1024 * 1024,
        std::future::pending(),
    )
    .await
}

pub async fn run_transcode(
    command: &mut Command,
    canceled: impl std::future::Future<Output = ()>,
) -> Result<Vec<u8>> {
    run_transcode_bounded(command, 2 * 1024 * 1024 * 1024, canceled).await
}

pub async fn run_transcode_bounded(
    command: &mut Command,
    file_limit: u64,
    canceled: impl std::future::Future<Output = ()>,
) -> Result<Vec<u8>> {
    run_with_limits(
        command,
        Duration::from_secs(1800),
        MEMORY_LIMIT,
        file_limit,
        canceled,
    )
    .await
}

pub async fn run_video(
    command: &mut Command,
    file_limit: u64,
    canceled: impl std::future::Future<Output = ()>,
) -> Result<Vec<u8>> {
    run_with_limits(
        command,
        Duration::from_secs(6 * 60 * 60),
        MEMORY_LIMIT,
        file_limit,
        canceled,
    )
    .await
}

async fn run_with_limits(
    command: &mut Command,
    deadline: Duration,
    memory: u64,
    file_limit: u64,
    canceled: impl std::future::Future<Output = ()>,
) -> Result<Vec<u8>> {
    command
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .env("VIPS_CONCURRENCY", "1")
        .env("VIPS_DISC_THRESHOLD", "64m")
        .env("OMP_NUM_THREADS", "1")
        .env("OPENBLAS_NUM_THREADS", "1");
    #[cfg(unix)]
    unsafe {
        // Only async-signal-safe system calls may run between fork and exec.
        command.pre_exec(move || {
            for (resource, value) in [
                (libc::RLIMIT_CPU, deadline.as_secs().max(30)),
                (libc::RLIMIT_FSIZE, file_limit),
                (libc::RLIMIT_CORE, 0),
            ] {
                let limit = libc::rlimit {
                    rlim_cur: value,
                    rlim_max: value,
                };
                if libc::setrlimit(resource, &limit) != 0 {
                    return Err(std::io::Error::last_os_error());
                }
            }
            #[cfg(target_os = "linux")]
            {
                let limit = libc::rlimit {
                    rlim_cur: 1024 * 1024 * 1024,
                    rlim_max: 1024 * 1024 * 1024,
                };
                if libc::setrlimit(libc::RLIMIT_AS, &limit) != 0 {
                    return Err(std::io::Error::last_os_error());
                }
            }
            Ok(())
        });
    }
    let mut child = command.spawn().map_err(|e| {
        eprintln!("media process could not start: {e}");
        Error::bad("媒体工具无法启动，请检查 FFmpeg/libvips 安装与运行权限")
    })?;
    let pid = child.id().unwrap();
    let stdout = child.stdout.take().unwrap();
    let execute = async {
        let read = async {
            let mut output = Vec::new();
            stdout
                .take(OUTPUT_LIMIT + 1)
                .read_to_end(&mut output)
                .await?;
            if output.len() > OUTPUT_LIMIT as usize {
                return Err(Error::bad("媒体探测输出超过 64 KiB 限制"));
            }
            Ok(output)
        };
        let watch = async {
            loop {
                if let Some(status) = child.try_wait()? {
                    return if status.success() {
                        Ok(())
                    } else {
                        Err(Error::bad("媒体无法解析或超过处理资源限制"))
                    };
                }
                match resident_bytes(pid) {
                    Ok(Some(bytes)) if bytes > memory => {
                        return Err(Error::bad("媒体处理内存超过 512 MiB 限制"))
                    }
                    Err(_) => return Err(Error::bad("无法监测媒体处理内存，已停止处理")),
                    _ => {}
                }
                sleep(Duration::from_millis(50)).await;
            }
        };
        let (output, ()) = tokio::try_join!(read, watch)?;
        Ok(output)
    };
    let result = tokio::select! {
        result = timeout(deadline, execute) => result.unwrap_or_else(|_| Err(Error::bad("媒体处理超时，已停止处理"))),
        () = canceled => Err(Error::conflict("编辑已取消，未发布临时结果")),
    };
    if result.is_err() {
        let _ = child.kill().await;
    }
    let _ = child.wait().await;
    #[cfg(all(test, unix))]
    assert_eq!(
        unsafe { libc::kill(pid as i32, 0) },
        -1,
        "child must be reaped before releasing its media slot"
    );
    result
}

#[cfg(target_os = "macos")]
fn resident_bytes(pid: u32) -> std::io::Result<Option<u64>> {
    // Layout from the macOS SDK's sys/proc_info.h, PROC_PIDTASKINFO.
    #[repr(C)]
    #[derive(Default)]
    struct TaskInfo {
        sizes_and_times: [u64; 6],
        counters: [i32; 12],
    }
    #[link(name = "proc")]
    unsafe extern "C" {
        fn proc_pidinfo(
            pid: i32,
            flavor: i32,
            arg: u64,
            buffer: *mut libc::c_void,
            size: i32,
        ) -> i32;
    }
    let mut info = TaskInfo::default();
    let size = std::mem::size_of::<TaskInfo>() as i32;
    let read = unsafe { proc_pidinfo(pid as i32, 4, 0, &mut info as *mut _ as *mut _, size) };
    if read == size {
        return Ok(Some(info.sizes_and_times[1]));
    }
    let error = std::io::Error::last_os_error();
    if error.raw_os_error() == Some(libc::ESRCH) {
        Ok(None)
    } else {
        Err(error)
    }
}

#[cfg(target_os = "linux")]
fn resident_bytes(pid: u32) -> std::io::Result<Option<u64>> {
    let text = match std::fs::read_to_string(format!("/proc/{pid}/status")) {
        Ok(text) => text,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e),
    };
    Ok(text
        .lines()
        .find_map(|line| {
            line.strip_prefix("VmRSS:")?
                .split_whitespace()
                .next()?
                .parse::<u64>()
                .ok()
        })
        .map(|kb| kb * 1024))
}

#[cfg(not(any(target_os = "macos", target_os = "linux")))]
fn resident_bytes(_: u32) -> std::io::Result<Option<u64>> {
    Err(std::io::Error::new(
        std::io::ErrorKind::Unsupported,
        "media resource monitor not implemented on this platform",
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn bounded_output_timeout_and_reaping() {
        let mut command = Command::new("sh");
        command.args(["-c", "while :; do printf '12345678901234567890'; done"]);
        assert!(run(&mut command, Duration::from_secs(5))
            .await
            .unwrap_err()
            .1
            .contains("64 KiB"));
        let mut command = Command::new("sleep");
        command.arg("5");
        assert!(run(&mut command, Duration::from_millis(100))
            .await
            .unwrap_err()
            .1
            .contains("超时"));
        let mut command = Command::new("sleep");
        command.arg("5");
        assert!(run_with_limits(
            &mut command,
            Duration::from_secs(3),
            1,
            16 * 1024 * 1024,
            std::future::pending()
        )
        .await
        .unwrap_err()
        .1
        .contains("内存超过"));
    }

    #[tokio::test]
    async fn transcode_cancellation_reaps_child() {
        let mut command = Command::new("sleep");
        command.arg("5");
        let error = run_transcode(&mut command, async {
            sleep(Duration::from_millis(30)).await;
        })
        .await
        .unwrap_err();
        assert!(error.1.contains("取消"));
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn child_cannot_write_an_unbounded_scratch_file() {
        let temp = tempfile::tempdir().unwrap();
        let path = temp.path().join("scratch");
        let mut command = Command::new("dd");
        command
            .arg("if=/dev/zero")
            .arg(format!("of={}", path.display()))
            .args(["bs=1048576", "count=32"]);
        assert!(run(&mut command, Duration::from_secs(5)).await.is_err());
        assert!(std::fs::metadata(path).unwrap().len() <= 16 * 1024 * 1024);
    }
}
