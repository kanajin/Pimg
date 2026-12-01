use serde::{Deserialize, Serialize};
use std::{
    fs,
    io::{Read, Write},
    path::PathBuf,
};
use url::Url;
use uuid::Uuid;

#[derive(Clone, Debug, Deserialize, Serialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Connection {
    pub id: String,
    pub name: String,
    pub address: String,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Config {
    version: u32,
    connections: Vec<Connection>,
}

pub fn origin(input: &str) -> Result<Url, String> {
    let input = input.trim();
    if input.len() > 2048 || input.chars().any(char::is_control) || input.contains('\\') {
        return Err("地址格式不正确".into());
    }
    let url = Url::parse(input).map_err(|_| "请输入完整地址，例如 https://nas.example:8443")?;
    let loopback = url.host_str() == Some("localhost")
        || url.host().is_some_and(|host| match host {
            url::Host::Ipv4(ip) => ip.is_loopback(),
            url::Host::Ipv6(ip) => ip.is_loopback(),
            _ => false,
        });
    if url.scheme() != "https" && !(url.scheme() == "http" && loopback) {
        return Err("远程素材库必须使用 HTTPS；HTTP 只允许本机测试地址".into());
    }
    if url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.path() != "/"
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return Err("只填写服务器地址和端口，不包含账号、密码、路径或参数".into());
    }
    Ok(url)
}

pub fn same_origin(expected: &Url, next: &Url) -> bool {
    next.username().is_empty() && next.password().is_none() && expected.origin() == next.origin()
}

pub struct Store(pub PathBuf);

impl Store {
    pub fn load(&self) -> Result<Vec<Connection>, String> {
        let file = match fs::File::open(&self.0) {
            Ok(file) => file,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(vec![]),
            Err(_) => return Err("无法读取已保存的连接，请检查应用配置目录权限".into()),
        };
        let mut bytes = Vec::new();
        file.take(32769)
            .read_to_end(&mut bytes)
            .map_err(|_| "读取连接配置失败")?;
        let config: Config = serde_json::from_slice(&bytes)
            .map_err(|_| "连接配置损坏，原文件已保留，请备份后修复")?;
        if bytes.len() > 32768 || config.version != 1 || config.connections.len() > 8 {
            return Err("连接配置版本或大小不受支持，原文件已保留".into());
        }
        let mut ids = std::collections::HashSet::new();
        let mut addresses = std::collections::HashSet::new();
        for connection in &config.connections {
            let normalized = origin(&connection.address)?;
            if Uuid::parse_str(&connection.id).is_err()
                || !ids.insert(&connection.id)
                || !addresses.insert(normalized.to_string())
                || !valid_name(&connection.name)
            {
                return Err("连接配置包含无效或重复记录，原文件已保留".into());
            }
        }
        Ok(config.connections)
    }

    pub fn save(
        &self,
        id: Option<String>,
        name: String,
        address: String,
    ) -> Result<Vec<Connection>, String> {
        let mut connections = self.load()?;
        let name = name.trim().to_owned();
        if !valid_name(&name) {
            return Err("连接名称需为 1–60 个字符".into());
        }
        let address = origin(&address)?.to_string();
        if connections
            .iter()
            .any(|entry| entry.address == address && Some(&entry.id) != id.as_ref())
        {
            return Err("这个地址已经保存，请使用已有连接".into());
        }
        if let Some(id) = id {
            let connection = connections
                .iter_mut()
                .find(|entry| entry.id == id)
                .ok_or("连接已不存在，请重新载入")?;
            connection.name = name;
            connection.address = address;
        } else {
            if connections.len() >= 8 {
                return Err("最多保存 8 个地址，请先移除不再使用的连接".into());
            }
            connections.push(Connection {
                id: Uuid::new_v4().to_string(),
                name,
                address,
            });
        }
        self.write(&connections)?;
        Ok(connections)
    }

    pub fn remove(&self, id: &str) -> Result<Vec<Connection>, String> {
        let mut connections = self.load()?;
        connections.retain(|connection| connection.id != id);
        self.write(&connections)?;
        Ok(connections)
    }

    fn write(&self, connections: &[Connection]) -> Result<(), String> {
        let parent = self.0.parent().ok_or("无效配置路径")?;
        fs::create_dir_all(parent).map_err(|_| "无法创建应用配置目录")?;
        let temporary = parent.join(format!("connections-{}.tmp", Uuid::new_v4()));
        let result = (|| -> std::io::Result<()> {
            let mut file = fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&temporary)?;
            serde_json::to_writer_pretty(
                &mut file,
                &Config {
                    version: 1,
                    connections: connections.to_vec(),
                },
            )?;
            file.write_all(b"\n")?;
            file.sync_all()?;
            drop(file);
            fs::rename(&temporary, &self.0)
        })();
        if result.is_err() {
            let _ = fs::remove_file(&temporary);
            return Err("保存连接失败，已有配置未被清空，请检查磁盘和目录权限".into());
        }
        Ok(())
    }
}

fn valid_name(name: &str) -> bool {
    !name.trim().is_empty() && name.chars().count() <= 60 && !name.chars().any(char::is_control)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn addresses_enforce_tls_and_origin_boundaries() {
        for bad in [
            "http://100.64.0.2:8443",
            "file:///etc/passwd",
            "https://user:secret@nas/",
            "https://nas/api",
            "https://nas/?key=secret",
            "https://nas/#secret",
            "https://nas\\evil",
            "https://nas\n.example",
        ] {
            assert!(origin(bad).is_err(), "{bad}");
        }
        for good in [
            "https://100.64.0.2:8443",
            "https://nas.example",
            "http://127.0.0.1:4317",
            "http://[::1]:4317",
            "http://localhost:4317",
        ] {
            assert!(origin(good).is_ok(), "{good}");
        }
        let expected = origin("https://nas:8443").unwrap();
        assert!(same_origin(
            &expected,
            &Url::parse("https://nas:8443/api/assets/1/original").unwrap()
        ));
        for next in [
            "https://nas:8444",
            "https://nas.evil:8443",
            "http://nas:8443",
            "https://secret@nas:8443",
        ] {
            assert!(!same_origin(&expected, &Url::parse(next).unwrap()));
        }
    }

    #[test]
    fn connections_roundtrip_without_credentials_and_preserve_corrupt_files() {
        let root = tempfile::tempdir().unwrap();
        let store = Store(root.path().join("config/connections.json"));
        let saved = store
            .save(None, "家中局域网".into(), "https://nas:8443".into())
            .unwrap();
        let id = saved[0].id.clone();
        assert_eq!(store.load().unwrap(), saved);
        assert!(store
            .save(None, "重复地址".into(), "https://nas:8443/".into())
            .is_err());
        let saved = store
            .save(
                Some(id.clone()),
                "Tailscale".into(),
                "https://100.64.0.2:8443".into(),
            )
            .unwrap();
        assert_eq!(saved.len(), 1);
        assert_eq!(store.load().unwrap()[0].name, "Tailscale");
        assert!(store.remove(&id).unwrap().is_empty());
        fs::write(&store.0, b"broken-original").unwrap();
        assert!(store
            .save(None, "新地址".into(), "https://nas".into())
            .is_err());
        assert_eq!(fs::read(&store.0).unwrap(), b"broken-original");
    }
}
