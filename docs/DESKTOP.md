# Windows 客户端

## 客户端行为

- 安装包携带连接管理页，保存最多 8 个名称/地址，可分别保存 LAN 与 Tailscale 地址。切换连接记录前自动保存编辑，失败保留草稿；可明确放弃未保存修改。
- 地址必须为 HTTPS 源地址，HTTP 仅允许 localhost/回环 IP 测试。不接受账号密码、路径、查询参数、片段或反斜杠。连接配置只保存 ID、名称和地址，没有访问密钥或会话。
- 打开时先检查 `/api/health`：系统证书校验、10 秒超时、最多 4 KiB 响应、禁止重定向，远程 HTTPS 服务必须开启认证。不提供忽略证书错误的开关。
- 素材窗口直接访问所选服务，复用完整 React 界面、同源 Cookie 和媒体 Range；媒体不经过 Rust IPC 或额外本机转发服务。一次只打开一个素材窗口，重复打开同地址只激活窗口；换地址需先保存并关闭当前窗口，防止覆盖正在编辑的页面。
- 素材窗口只能在选定源内导航，不允许弹出新窗口，没有 Tauri capability；原生四个连接命令只授予随包连接页，并再次核对调用窗口与本地 URL。没有原生文件系统、shell、HTTP 插件授权给远程网页。文件选择和下载由系统 WebView 提供。
- 单实例启动，再次启动会显示连接页；连接记录使用独立临时文件、同步落盘后替换，损坏或不支持的配置拒绝覆盖。素材窗口关闭/应用退出已接入绑定素材窗口的原生提醒，Mac 的取消/确认关闭和菜单/快捷键退出已验证；Windows 行为仍需验收。

本轮对初稿“桌面携带全部前端”做了调整：本地携带连接页，素材页面同源从服务端加载，避免维护跨源凭据和媒体转发两套协议。服务端不可达时连接页仍可管理地址，素材页不提供离线浏览；离线编辑和后台自动同步没有因此被宣称实现。未来增加原生相册能力时应单独设计窄权限接口，不能给远程页面开放通用文件读取。

依据：[Tauri capabilities 与远程 API 默认隔离](https://v2.tauri.app/security/capabilities/)、[导航回调](https://docs.rs/tauri/latest/tauri/webview/struct.WebviewWindowBuilder.html#method.on_navigation)、[Windows 打包](https://v2.tauri.app/distribute/windows-installer/)。

## 目录与开发命令

`apps/desktop/src-tauri` 使用独立 Cargo workspace/锁文件；桌面依赖不进入 NAS 服务闭包。连接页是静态 HTML/CSS/JS，沿用项目配色与系统字体，无额外前端运行时。开发工具由根目录 direnv 加载，Tauri CLI 固定为 2.12.4。

```sh
direnv exec . cargo test --locked --manifest-path apps/desktop/src-tauri/Cargo.toml
direnv exec . cargo clippy --locked --manifest-path apps/desktop/src-tauri/Cargo.toml --all-targets -- -D warnings
direnv exec . cargo fmt --manifest-path apps/desktop/src-tauri/Cargo.toml --check
direnv exec . npx prettier --check apps/desktop/ui tests/desktop playwright.desktop.config.ts
direnv exec . npx playwright test -c playwright.desktop.config.ts
```

Mac 共用界面开发可从 `apps/desktop` 执行：

```sh
direnv exec . cargo tauri build --debug --bundles app --no-sign -- --locked
```

输出 `src-tauri/target/debug/bundle/macos/Pimg.app`，仅作本机开发，不是签名、公证或 macOS 正式发行。不需要为此次共用验证申请 Apple Developer 账号。

连接记录位于系统应用配置目录下的 `app.pimg.desktop/connections.json`；例如 Mac 为 `~/Library/Application Support/app.pimg.desktop/connections.json`。系统 WebView 另行管理其 Cookie/网站数据；Windows 会话跨重启、退出清理和证书行为仍需实测。

## Windows 构建

`.github/workflows/desktop-windows.yml` 已准备：Windows 2022 runner、Rust 1.99.1、Node 22、锁定的 npm/Cargo 依赖，执行 Rust 测试/Clippy/格式检查后生成当前用户安装的 NSIS 安装器，并附 SHA-256 文件。Actions 已固定到核对过的官方提交。工作流仅产出开发 artifact，不发布 release，不申请写仓库权限。

当前仓库没有远端，该工作流尚未运行。Windows 上需预先具备 Rust MSVC、Visual Studio C++ Build Tools 与 Windows SDK，然后在 `apps/desktop` 执行：

```powershell
.\build-windows.ps1 -PreflightOnly
.\build-windows.ps1
```

Windows 没有原生 Nix devShell；此处使用与项目对应的锁定工具链和项目依赖。不会借此修改 Mac 全局语言环境。输出路径为 `src-tauri/target/x86_64-pc-windows-msvc/release/bundle/nsis/`。若系统缺少 WebView2，安装器配置为下载其 bootstrapper，因此首次安装可能需要联网；离线安装方案和代码签名尚未完成。
