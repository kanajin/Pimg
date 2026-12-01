# 服务包与 NAS 容器部署

## 本机独立服务包

```sh
direnv exec . nix build .#server -o result-server
PIMG_LIBRARY=/绝对路径/专用测试库 ./result-server/bin/pimg-server
direnv exec . node tests/package-smoke.mjs
```

服务包固定前端静态文件和 FFmpeg/libvips 路径，可从项目外运行，不依赖开发 shell。`PIMG_WEB_DIR` 可显式覆盖静态目录，缺少 `index.html` 时在打开库之前失败。该产物依赖 Nix store，不能只复制可执行文件到另一台电脑；它也不是 Windows 安装程序。

## 构建镜像

```sh
# 必须有对应架构的 Linux 构建器；DS220+ 使用 x86_64-linux。
direnv exec . nix build .#packages.x86_64-linux.image -o result-server-image
direnv exec . nix build .#packages.x86_64-linux.proxy-image -o result-proxy-image
```

镜像分别标记为 `pimg-server:0.1.0-x86_64` 和 `pimg-proxy:0.1.0-x86_64`，包含运行闭包，NAS 不需安装 Nix。ARM 测试使用 `aarch64-linux`，标签为 `0.1.0-aarch64`。源码、Rust/npm 依赖和媒体工具由锁文件固定；构建 Rust 服务时执行后端测试。FFmpeg 使用 headless 变体，保留文件解码/编码，去掉桌面播放依赖。

有 KVM 支持的对应 Linux 构建器还可运行隔离验收：

```sh
direnv exec . nix build .#checks.aarch64-linux.container -o result-container-test
# x86_64 平台对应 checks.x86_64-linux.container
# Apple Silicon Mac 可使用原生虚拟化承载 ARM Linux guest：
direnv exec . nix build .#checks.aarch64-darwin.container -o result-container-test
```

该检查在临时 NixOS 虚拟机内加载真实镜像、使用仓库 Compose/Caddy 配置启动，验证 TLS、认证、导入/缩略图/Range、重启持久化、端口隔离、只读容器和离线备份恢复。Linux 执行器需真实可用的 KVM，不能只配置标签。Mac 执行器使用 Apple 虚拟化，但仍需 Linux 构建器生成 guest 和镜像。它不访问 NAS，也不更改宿主机 Docker 或信任证书。

当前锁定的 NixOS 测试驱动在 Darwin 上接受 socket 后继承非阻塞标志，导致读取 guest shell 时失败；`nix/test-driver-darwin-sockets.patch` 显式恢复阻塞模式。补丁仅用于 Mac 测试依赖，驱动自身测试仍执行，不修改系统 Nix 或产品镜像。

## 准备部署目录

先核验 NAS 身份、SSH 账号、专用空目录及服务 UID/GID。素材库必须是 NAS 本地文件系统，支持普通文件硬链接；不要指向 SMB 挂载或已有照片目录。保留至少一个独立备份位置。

将两个镜像文件和 `deploy/` 中的配置复制到已确认的部署目录。镜像导入可使用 Container Manager 的镜像导入，或已有权限的 Docker CLI：

```sh
docker load -i pimg-server.tar.gz
docker load -i pimg-proxy.tar.gz
```

将 `.env.example` 复制为 `.env`，填写真实 UID/GID、素材库绝对路径及访问地址。默认发布 `127.0.0.1:8443`，需明确指定已核验的 LAN/Tailscale 监听地址才可远程访问；`0.0.0.0` 会监听所有 IPv4 接口，不能无意中使用。

`PIMG_PUBLIC_ORIGINS` 必须是 HTTPS 源地址，端口与 `PIMG_HTTPS_PORT` 一致，默认 8443。若该端口被其他服务占用，同时修改 `PIMG_HTTPS_PORT` 和每个源地址中的端口；代理容器内外使用相同端口。多地址使用 **逗号加空格**，这是 Caddy 地址解析的要求，例如：

```dotenv
PIMG_PUBLIC_ORIGINS="https://nas.example:8443, https://nas-tail.example:8443"
```

在 `tls/server.crt` 和 `tls/server.key` 放置证书链与私钥。SAN 必须覆盖所有访问主机名/IP；所有客户端必须信任该证书。此模板使用手动证书，不自动签发或续期，不修改系统信任库。浏览器测试的临时自签名证书不能直接用于部署。

在本机生成访问密钥，再安全复制到部署目录的 `secrets/pimg-access.key`：

```sh
mkdir -p deploy/secrets
./result-server/bin/pimg-server --init-access-key deploy/secrets/pimg-access.key
```

密钥和 TLS 私钥需由服务 UID 可读，建议权限 `0600`。Compose 挂载的 `secrets/` 专用于 Pimg 登录凭据，须由服务 UID 拥有并可写（`0700`），以便网页改密时原子替换文件。TLS 私钥放在独立的 `tls/` 目录。素材库由服务 UID 可写。不要放宽为全员可写，也不要把密钥写入 `.env`、命令行参数或版本控制。生成命令不覆盖已有密钥。`secrets/`、`tls/` 和 `.env` 已被 Git 忽略。

## 启动与验收

在部署目录执行（Compose v2 使用 `docker compose`；项目开发环境提供 `docker-compose`）：

```sh
docker compose config --quiet
docker compose up -d --pull never
docker compose ps
docker compose logs --tail 100
```

配置禁止自动创建缺失的挂载路径。后端不发布端口，仅连接内部网络；代理默认发布 HTTPS 8443，可通过 `PIMG_HTTPS_PORT` 配合访问源地址修改。两个容器均以指定非 root 用户运行、根文件系统只读、去除 capabilities、禁止提权。服务端内存上限 1 GiB，代理 128 MiB，日志有滚动上限；默认共同绑定 CPU 0，可用 `PIMG_CPUSET` 改为主机实际允许的 CPU。DSM 实测没有 CFS quota/pids 控制器，因此使用 cpuset 和 `RLIMIT_NPROC=256`，后者按真实 UID 统计进程/线程，包含同 UID 的其他进程，不等同于独立的容器 PID 配额。必须使用非 root UID；单媒体处理额外受应用资源限制。素材、暂存、缓存和索引写入 `/library`，不是容器层。实际 DS220+ 负载表现仍需测量。

首次只用合成素材验证：设备证书无警告、未登录拒绝素材访问、登录导入与缩略图、音视频播放与 Range、增减真实分组副本、编辑覆盖/另存、回收站恢复、断点续传、服务重启后数据和会话、LAN/Tailscale 切换分别登录。确认宿主机 4317 不可远程访问。外部路由器不得转发后端端口。

## 更新、停止与备份

更新前停止服务，并使用旧版本工具做离线备份。新版本首次打开库可能迁移索引，不支持直接用旧版重新打开；回退应恢复备份到新的库目录。密钥和 TLS 文件在库外，另行安全保管。

```sh
docker compose stop pimg
# 按 BACKUPS.md，将素材库和独立备份父目录挂载给一次性服务容器。
# 使用同一服务 UID，关闭网络，目标必须是尚不存在的新目录。
docker run --rm --network none --read-only --user UID:GID --tmpfs /tmp \
  -v /已确认的素材库:/library -v /已确认的备份父目录:/archives \
  pimg-server:0.1.0-x86_64 --backup /library /archives/新备份名称
docker compose start pimg
```

备份命令会完成清单与内容校验，恢复仍需 `--restore` 到新目录。完整语义和失败处理见 [BACKUPS.md](BACKUPS.md)。不要在运行中的库上直接复制 SQLite 文件当作备份。
