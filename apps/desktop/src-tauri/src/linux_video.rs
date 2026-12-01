use std::{fs, fs::OpenOptions, os::unix::fs::FileTypeExt, path::Path};

fn software_virtio(device: &Path) -> bool {
    // Virtio can expose a render node without host 3D. sysfs lists feature bits
    // low to high; VIRGL (0) and CONTEXT_INIT (4) must both be absent.
    let children = fs::read_dir(device)
        .into_iter()
        .flatten()
        .flatten()
        .filter(|entry| entry.file_name().to_string_lossy().starts_with("virtio"))
        .map(|entry| entry.path());
    std::iter::once(device.to_path_buf())
        .chain(children)
        .any(|path| {
            fs::read_link(path.join("driver"))
                .is_ok_and(|driver| driver.file_name().is_some_and(|name| name == "virtio_gpu"))
                && fs::read_to_string(path.join("features")).is_ok_and(|features| {
                    let bits = features.trim().as_bytes();
                    bits.len() >= 5
                        && bits.iter().all(|b| matches!(b, b'0' | b'1'))
                        && bits[0] == b'0'
                        && bits[4] == b'0'
                })
        })
}

fn available_device(directory: &Path, prefix: &str) -> bool {
    let Ok(entries) = fs::read_dir(directory) else {
        return false;
    };
    entries.flatten().any(|entry| {
        let name = entry.file_name();
        let Some(suffix) = name.to_str().and_then(|name| name.strip_prefix(prefix)) else {
            return false;
        };
        !suffix.is_empty()
            && suffix.bytes().all(|byte| byte.is_ascii_digit())
            && fs::metadata(entry.path()).is_ok_and(|meta| meta.file_type().is_char_device())
            && !(prefix == "renderD"
                && software_virtio(&Path::new("/sys/class/drm").join(&name).join("device")))
            && OpenOptions::new()
                .read(true)
                .write(true)
                .open(entry.path())
                .is_ok()
    })
}

pub fn configure() {
    // Software GL can fail to upload decoded frames on seek. Keep page compositing
    // and other GPU systems unchanged; explicit video sink choices win.
    if std::env::var_os("WEBKIT_GST_DISABLE_GL_SINK").is_none()
        && std::env::var_os("WEBKIT_GST_CUSTOM_VIDEO_SINK").is_none()
        && !available_device(Path::new("/dev/dri"), "renderD")
        && !available_device(Path::new("/dev"), "nvidia")
    {
        // Called before Tauri/GTK or any application worker threads are started.
        std::env::set_var("WEBKIT_GST_DISABLE_GL_SINK", "1");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;

    #[test]
    fn virtio_probe_preserves_accelerated_and_unknown_devices() {
        let directory = tempfile::tempdir().unwrap();
        let device = directory.path().join("virtio3");
        fs::create_dir(&device).unwrap();
        symlink("/sys/bus/virtio/drivers/virtio_gpu", device.join("driver")).unwrap();
        assert!(!software_virtio(directory.path()));
        for bits in ["", "0", "0000x", "10000\n", "00001\n"] {
            fs::write(device.join("features"), bits).unwrap();
            assert!(!software_virtio(directory.path()), "{bits:?}");
        }
        fs::write(
            device.join("features"),
            "010000000000000000000000000000001\n",
        )
        .unwrap();
        assert!(software_virtio(directory.path()));
        assert!(software_virtio(&device));
        fs::remove_file(device.join("driver")).unwrap();
        symlink("/sys/bus/pci/drivers/amdgpu", device.join("driver")).unwrap();
        assert!(!software_virtio(directory.path()));
    }

    #[test]
    fn gpu_probe_requires_an_accessible_character_device_with_numeric_id() {
        let directory = tempfile::tempdir().unwrap();
        assert!(!available_device(
            &directory.path().join("missing"),
            "renderD"
        ));
        fs::write(directory.path().join("renderD128"), b"not a device").unwrap();
        symlink("/dev/null", directory.path().join("renderD")).unwrap();
        symlink("/dev/null", directory.path().join("renderDinvalid")).unwrap();
        symlink("/dev/null", directory.path().join("nvidiactl")).unwrap();
        symlink(
            directory.path().join("missing"),
            directory.path().join("renderD129"),
        )
        .unwrap();
        assert!(!available_device(directory.path(), "renderD"));
        assert!(!available_device(directory.path(), "nvidia"));
        symlink("/dev/null", directory.path().join("renderD130")).unwrap();
        assert!(available_device(directory.path(), "renderD"));
        symlink("/dev/null", directory.path().join("nvidia1")).unwrap();
        assert!(available_device(directory.path(), "nvidia"));
    }
}
