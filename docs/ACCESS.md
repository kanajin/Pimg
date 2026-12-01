# 个人素材库访问认证

## 两种运行方式

- 未配置认证时只允许 loopback 绑定，默认 `127.0.0.1:4317`，保留本机开发流程。不要代理此模式到网络。
- 远程模式必须同时设置 `PIMG_PUBLIC_ORIGINS` 和 `PIMG_ACCESS_KEY_FILE`。地址必须为 HTTPS 源地址，逗号分隔最多 8 个，不带路径/查询参数。`PIMG_BIND` 可选择监听地址；非 loopback 未配认证时在打开素材库之前退出。
- 应用只监听 HTTP；由受控反向代理提供 HTTPS。代理必须保留外部 Host，并把整个网站（静态文件和 API）放在同一个源地址。应用不信任 `X-Forwarded-Host`、`X-Forwarded-For` 或 `Forwarded` 来绕过检查。
- 后端端口只能让反向代理访问，不能直接发布到 LAN 或公网。配置 HTTPS 地址并不会把原始 HTTP 监听器自动变成 TLS；部署网络隔离是必要条件。
- LAN 与 Tailscale 可以使用两个配置过的 HTTPS 地址。各地址分别登录，Cookie 不跨主机共享；每个地址均需设备信任的证书。当前没有绕过证书验证的客户端开关。

## 生成与保存密钥

在启用了 direnv 的项目中，创建一个位于素材库、静态目录和版本控制之外的新文件：

```sh
direnv exec . cargo run --locked -p pimg-server -- --init-access-key /安全目录/pimg-access.key
```

命令生成随机恢复密钥，Unix 文件权限为 `0600`。首次登录可以用这把密钥。启用网页改密的服务在登录页和素材库顶栏提供“更改访问密钥”，也可直接打开 `/?settings=access-key`。输入当前凭据，再输入两遍新口令。口令支持 8 至 64 个字符，可用中文和词组。保存后当前浏览器会取得新会话，其他设备用新口令重新登录。

密钥文件的首行始终是管理员恢复密钥。每次网页改密都会生成新的恢复密钥，第二行保存带随机盐的 Argon2id 口令校验值。忘记口令时，可在 NAS 管理终端读取第一行，再到网页重新设置。LAN 和 Tailscale 共用这份配置。

配置示意（地址和路径需替换成真实环境）：

```text
PIMG_BIND=127.0.0.1
PIMG_PORT=4317
PIMG_PUBLIC_ORIGINS=https://pimg.example, https://pimg.example-tailnet.ts.net
PIMG_ACCESS_KEY_FILE=/run/secrets/pimg-access.key
PIMG_MANAGE_ACCESS_KEY=1
```

启用改密需要将专用密钥目录提供给服务 UID 写入，以便原子替换文件。既有只读部署可以继续使用原密钥登录。通过管理终端更换密钥文件并重启服务后，使用旧密钥签发的会话不再有效；客户端重新登录。密钥是完整管理权限，不是只读分享链接；目前没有多用户、权限分级或 MFA。

## 会话与请求保护

- 登录接口仅接受 JSON，最多 1 KiB。每个服务全局每分钟最多 10 次登录尝试（成功也计数）；不根据可伪造的转发 IP 放宽额度。超额返回 429/Retry-After，已有登录不受影响。重启会重置此内存计数，不用于抵抗大规模公网攻击。
- 会话使用随机不透明令牌，数据库只存其 SHA-256 与凭据指纹；比较访问密钥摘要使用 constant-time equality。随机源来自 UUID v4，两枚拼接约 244 位随机性。
- Cookie 为 `__Host-pimg-session`，`Secure; HttpOnly; SameSite=Strict; Path=/`，无 Domain。有效期固定 7 天，不随访问延长；最多保存 32 个会话，超出撤销最早的。再次登录替换当前会话；退出删除对应服务端记录并清除 Cookie。
- 列表、原件/Range、缩略图、任务和所有写 API 均需会话。仅健康状态、会话查询/登录以及前端静态页面公开。健康接口不报告目录或素材信息。
- Host 必须匹配已配置地址；有 Origin 时必须和该 Host 属于同一 HTTPS 源，跨站 Fetch 被拒绝。所有写请求还需 `x-pimg-request: 1`。不开放跨源 CORS。
- 认证响应和错误 `no-store`；远程素材响应 `private, no-cache`，每次复用缓存都需重新验证授权。退出额外发送 `Clear-Site-Data: "cache"`。这不删除用户已经主动下载的文件。
- 不把访问密钥或会话令牌放进 URL、localStorage 或应用日志。Cookie 由浏览器保存，页面 JavaScript 无法读取。
- 退出前等待分组/标签保存；有上传或批量操作时退出按钮禁用。会话失效会隐藏素材界面、保留当前页草稿，重新登录后可继续保存。刷新/关页会丢失未保存草稿，登录页会明确提醒。服务端已排队的编辑任务不因客户端退出而取消。
