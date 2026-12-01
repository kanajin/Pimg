# Pimg

Pimg 是个人媒体资源管理工具，可在 Android 上直接整理已授权的本机相册，也可用桌面和 Web 客户端管理同一份 NAS 素材库。素材加入多个分组时，每个分组目录各存一份真实文件，在 Pimg 中共享素材 ID、标签和版本。

## Android 0.13

从桌面打开应用即可查看本机照片。左右滑动翻张，轻点全屏，点底部分组即可归类。确认复制完成后自动显示下一张。图库保留多选拖放、标签、编辑与 NAS 传输。

支持 Android 14 及以上。此版本通过 Android 14 模拟器回归，一加 12 的新版界面仍待实机验收。[下载 APK](https://github.com/kanajin/Pimg/releases/download/android-v0.13.0/Pimg-Android-0.13.0.apk) · [Release 与校验和](https://github.com/kanajin/Pimg/releases/tag/android-v0.13.0) · [Android 使用与构建说明](docs/ANDROID.md) · [整理页截图](docs/evidence/android-photo-sort/portrait.png)

## 在本机启动 Web 素材库

安装 Nix 与 direnv 后，在项目根目录执行以下命令。默认地址为 `http://127.0.0.1:4317`，默认测试库目录为 `.data/library/`。

```sh
direnv allow
direnv exec . npm ci
direnv exec . npm run build
direnv exec . cargo run --locked -p pimg-server
```

## 客户端与服务

- [Android 客户端](apps/android)使用系统媒体授权和本地索引。首次连接 NAS 时，在应用内填写自己的 HTTPS 地址。
- [Web 客户端](apps/web)与 [Rust 服务端](crates/server)提供素材浏览、分组、上传、编辑和回收站。
- [桌面客户端](apps/desktop)使用 Tauri 和系统 WebView。[Windows 构建](docs/DESKTOP.md) · [Linux 构建](README-LINUX.md)
- [NAS 部署](docs/DEPLOYMENT.md)使用容器与 HTTPS。请按自己的环境设置监听地址、存储目录和证书。[部署配置样例](deploy/.env.example)
- [多分组规则](docs/MULTI_GROUPS.md) · [编辑与恢复](docs/EDITING.md) · [原件备份](docs/BACKUPS.md) · [媒体处理限额](docs/MEDIA_LIMITS.md)
