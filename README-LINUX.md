# Linux 桌面客户端

Linux 复用现有 Tauri 连接管理和受限素材窗口；素材仍由 NAS 服务管理。当前提供 Nix 构建入口，支持 `aarch64-linux` 与 `x86_64-linux` 的配置。**ARM Linux发布包及隔离GUI基线已通过；x86_64配置尚未实际构建/运行，不能视为已验证。**

## 构建和启动

在 Linux 项目根目录使用锁定的环境：

```sh
direnv allow
direnv exec . nix build .#desktop -o result-desktop-linux -L
./result-desktop-linux/bin/pimg-desktop
```

构建包含 Rust 格式检查、测试和 Clippy。静态连接页直接嵌入应用，不需要另起前端开发服务器。构建包声明 GTK3、WebKitGTK 4.1、TLS/GIO 和 GStreamer 播放依赖，并提供桌面菜单文件与图标。运行时需要正常的图形会话、D-Bus 和桌面文件选择门户；声音输出还需要系统音频服务。

这是依赖 Nix store 的 Linux 软件包，不能将单个可执行文件复制到无 Nix 的电脑后当作便携安装包。尚未提供经过发行版验收的 DEB、RPM 或 AppImage，不以 ARM 虚拟机结果代替 x86_64 真机兼容性。

## 连接和关闭

远端连接必须使用 HTTPS，并由系统信任证书；不会忽略证书错误。连接记录不保存访问密钥，密钥仅在素材窗口登录时输入。HTTP 只允许本机回环测试地址。

Linux 的 File 菜单提供 Close Window（Ctrl+W）及 Quit（Ctrl+Q）。素材窗口关闭、退出共用现有未保存修改/上传中断确认。远端素材窗口没有本地连接管理命令权限，也不能跳转到其他来源或任意新开窗口。
