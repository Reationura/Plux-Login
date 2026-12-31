# PluxLogin 2.1.2 Web API 使用教程

> 版本：v1 | 更新日期：2026-12-31 | 兼容 PluxLogin ≥ 2.1.0（已对齐 2.1.2 实现）

---

## 目录

1. [启用与鉴权](#1-启用与鉴权)
2. [通用约定](#2-通用约定)
3. [路由总览](#3-路由总览)
4. [玩家端点详解](#4-玩家端点详解)
5. [管理操作与 CAS revision](#5-管理操作与-cas-revision)
6. [AuthMe 导入任务](#6-authme-导入任务)
7. [旧只读 API 迁移](#7-旧只读-api-迁移)
8. [本地网页控制台](#8-本地网页控制台)
9. [安全与部署建议](#9-安全与部署建议)
10. [故障排查](#10-故障排查)

---

## 1. 启用与鉴权

### 1.1 启用

编辑 `settings.yml`：

```yaml
api:
  enabled: true                 # 关闭时 HTTP 服务不启动
  bind-address: 127.0.0.1       # 务必只绑定回环地址
  port: 8701
  secret: "至少32字符的随机密钥...  # 长度不足 32 时启动直接报错
  allowed-origins: []           # CORS 白名单；空列表=不发送 CORS 头；不能填 *
  rate-limit: 120               # 固定窗口限流，单位 req/分钟
  legacy-enabled: false         # 是否同时暴露旧只读 /api/status、/api/players
```

执行 `/pluxlogin reload` 重启 API（或重启服务器）。启动日志会打印 `REST API 已监听 127.0.0.1:8701（/api/v1，CORS 关闭/白名单）`。

### 1.2 鉴权

所有 `/api/v1/*` 请求必须携带 HTTP Header：

```
Authorization: Bearer <secret>
```

- `<secret>` 即 `settings.yml` 中 `api.secret` 的原值
- 比较使用常数时间算法抵御时序侧信道
- secret 长度 < 32 时 API 启动即拒绝（`IllegalStateException`）

### 1.3 快速健康检查

```bash
curl -H "Authorization: Bearer YOUR_SECRET" http://127.0.0.1:8701/api/v1/status
```

成功响应：

```json
{
  "success": true,
  "data": {
    "pluginVersion": "2.1.2",
    "databaseType": "SQLite",
    "playersRegistered": 42,
    "encryption": "AES-256-GCM",
    "uptimeSeconds": 3600
  }
}
```

---

## 2. 通用约定

### 2.1 响应格式

**成功**（HTTP 200）：

```json
{ "success": true, "data": { ... } }
```

**错误**（HTTP 4xx / 5xx）：

```json
{
  "success": false,
  "error": {
    "message": "人类可读的错误描述",
    "requestId": "8f3a2c1d-..."
  }
}
```

每个响应头都携带 `X-Request-Id` 用于链路追踪；排查问题时请提供此值。

### 2.2 状态码

| 状态码 | 含义 |
|--------|------|
| 200 OK | 请求成功 |
| 204 No Content | DELETE 或 POST 空响应 |
| 400 Bad Request | 参数错误（如 UUID 格式非法） |
| 401 Unauthorized | 未携带 Authorization 或 secret 不匹配 |
| 403 Forbidden | 无权限执行该操作（如 revision 过期） |
| 404 Not Found | 资源不存在 |
| 405 Method Not Allowed | 请求方法不支持（例如对玩家详情使用 POST） |
| 409 Conflict | 状态冲突（已有导入任务运行中 / 数据版本已变更） |
| 429 Too Many Requests | 超出 `api.rate-limit` 限流窗口 |
| 500 Internal Server Error | 服务端异常；查看 `error.message` 并提供 `X-Request-Id` |
| 503 Service Unavailable | API 未启用或 secret 为空 |

### 2.3 分页

列表接口统一使用 `offset` + `limit`（从 0 开始）：

```
GET /api/v1/players?offset=0&limit=50&search=john
```

- `limit` 上限 **100**，超过强制截断到 100
- `search` 对 `username` 做不区分大小写的 `LIKE %xxx%` 过滤
- 返回中不携带 `password_hash` 和 `totp_secret`

### 2.4 安全头

每个响应默认携带：

```
X-Content-Type-Options: nosniff
X-Frame-Options: DENY
Content-Security-Policy: default-src 'none'
Strict-Transport-Security: max-age=0   # 未启用 TLS 时
```

### 2.5 请求体上限

请求体最大 **16 KiB**；超过返回 400。

---

## 3. 路由总览

| 方法 | 路径 | 描述 |
|------|------|------|
| GET | `/api/v1/status` | 插件健康状态与版本信息 |
| GET | `/api/v1/players` | 分页查询玩家列表（支持 search） |
| GET | `/api/v1/players/{uuid}` | 查询单个玩家详情 |
| DELETE | `/api/v1/players/{uuid}` | 删除玩家注册数据（需 revision） |
| POST | `/api/v1/players/{uuid}/logout` | 强制玩家登出 |
| POST | `/api/v1/players/{uuid}/password-reset` | 重置玩家密码（需 revision） |
| POST | `/api/v1/players/{uuid}/unbind-email` | 解绑邮箱（需 revision） |
| POST | `/api/v1/players/{uuid}/unbind-qq` | 解绑 QQ（需 revision） |
| POST | `/api/v1/players/{uuid}/disable-2fa` | 关闭 2FA（需 revision） |
| GET | `/api/v1/audit` | 查询审计日志 |
| POST | `/api/v1/imports/authme/dry-run` | 提交 AuthMe dry-run 任务 |
| POST | `/api/v1/imports/authme/confirm` | 确认 AuthMe 真实导入 |
| GET | `/api/v1/imports` | 查询所有 AuthMe 导入任务 |
| GET | `/api/v1/imports/{jobId}` | 查询单个导入任务详情 |

### 3.1 旧只读 API（可选）

设置 `legacy-enabled: true` 后额外暴露：

| 方法 | 路径 | 描述 |
|------|------|------|
| GET | `/api/status` | 等同 `/api/v1/status` 的简化版 |
| GET | `/api/players` | 分页玩家列表 |
| GET | `/api/player?name=xxx` | 按玩家名查询 |

旧 API 返回纯 JSON（无 `{success, data}` 包装），不携带 revision 机制，仅用于向后兼容。

---

## 4. 玩家端点详解

### 4.1 查询玩家列表

```bash
curl -G -H "Authorization: Bearer YOUR_SECRET" \
  --data-urlencode "offset=0" --data-urlencode "limit=20" \
  --data-urlencode "search=john" \
  http://127.0.0.1:8701/api/v1/players
```

响应：

```json
{
  "success": true,
  "data": {
    "offset": 0,
    "limit": 20,
    "total": 3,
    "players": [
      {
        "uuid": "8f3a2c1d-e4f5-6789-0abc-def123456789",
        "username": "John_Doe",
        "email": "a***a@qq.com",           // 掩码显示，明文不会暴露
        "qq": null,                         // 未绑定时为 null
        "totpEnabled": true,
        "registerTime": 1729843200000,
        "lastLogin": 1732521600000,
        "credentialVersion": 2,             // 1=旧SHA  2=BCrypt
        "revision": 5
      }
    ]
  }
}
```

### 4.2 查询单个玩家

```bash
curl -H "Authorization: Bearer YOUR_SECRET" \
  http://127.0.0.1:8701/api/v1/players/8f3a2c1d-e4f5-6789-0abc-def123456789
```

### 4.3 强制登出

```bash
curl -X POST -H "Authorization: Bearer YOUR_SECRET" \
  http://127.0.0.1:8701/api/v1/players/8f3a2c1d-e4f5-6789-0abc-def123456789/logout
```

响应：

```json
{ "success": true, "data": { "message": "已向 John_Doe 发送强制登出指令" } }
```

---

## 5. 管理操作与 CAS revision

### 5.1 为什么需要 revision

玩家数据上的"危险操作"（删除、重置密码、解绑邮箱/QQ、关闭 2FA）采用 **compare-and-swap（CAS）** 保护：

1. **先查询**玩家，取 `revision` 字段（每次成功写库自增 1）
2. **提交修改**时携带 `expectedRevision`
3. 服务端原子执行 `UPDATE ... WHERE uuid=? AND revision=?`；受影响行数为 0 时返回 409 Conflict

这避免了"管理员 A 查了玩家 → 管理员 B 同时改了密码 → A 提交时数据已变"的竞态覆盖。

### 5.2 重置密码示例

Step 1：查询玩家拿 revision

```bash
# （同 4.2 示例）"revision": 5
```

Step 2：提交重置

```bash
curl -X POST -H "Authorization: Bearer YOUR_SECRET" \
  -H "Content-Type: application/json" \
  -d '{ "expectedRevision": 5 }' \
  http://127.0.0.1:8701/api/v1/players/8f3a2c1d-e4f5-6789-0abc-def123456789/password-reset
```

成功响应：

```json
{
  "success": true,
  "data": {
    "newPassword": "R7kX2mQ9vNp4",   // 一次性随机密码，立刻提示玩家修改
    "newRevision": 6
  }
}
```

失败（revision 已变）：

```json
{
  "success": false,
  "error": {
    "message": "玩家数据已被其他操作修改，请重新查询后再试",
    "requestId": "..."
  }
}
```

### 5.3 其他危险操作

以下端点请求体均只需要 `{ "expectedRevision": <number> }`：

| 端点 | 效果 |
|------|------|
| `POST .../password-reset` | 生成一次性随机密码，强制玩家下次登录改密 |
| `POST .../unbind-email` | 清除邮箱绑定及盲索引 |
| `POST .../unbind-qq` | 清除 QQ 绑定及盲索引 |
| `POST .../disable-2fa` | 关闭 TOTP 双因素认证 |
| `DELETE ...` | 彻底删除玩家注册数据（含密码、绑定关系） |

---

## 6. AuthMe 导入任务

### 6.1 三阶段生命周期

AuthMe 导入采用 **dry-run → confirm → execute** 三阶段设计，避免误操作：

```
[ POST /imports/authme/dry-run ]
        │
        ▼
  QUEUED → RUNNING → SUCCESS/FAILED   (报告候选/冲突/需重置数量)
        │
        ▼   (5 分钟内)
[ POST /imports/authme/confirm with token ]
        │
        ▼
  新任务 QUEUED → RUNNING → SUCCESS/FAILED   (真正写入数据库)
```

- 同一时间只允许一个 RUNNING 任务
- dry-run 完成后生成 **确认令牌（token）**，有效期 5 分钟
- confirm 必须携带正确 token 和 dry-run 的 jobId
- 完成的任务保留约 1 小时、上限 32 个
- 过期后需重新 dry-run

### 6.2 Dry-run（SQLite）

```bash
curl -X POST -H "Authorization: Bearer YOUR_SECRET" \
  -H "Content-Type: application/json" \
  -d '{
    "type": "sqlite",
    "path": "plugins/AuthMe/authme.db",
    "table": "authme"
  }' \
  http://127.0.0.1:8701/api/v1/imports/authme/dry-run
```

> 2.1.2 起同时兼容旧字段名 `sqlitePath`，两者等价，推荐使用 `path`。

Dry-run **不会写入** PluxLogin 数据库，只扫描源库并产出报告。接口立即返回 **202** 与任务快照（`id`、`status=QUEUED/RUNNING`），需按 6.4 轮询直到 `status=SUCCESS` 后再读取 `report` 与 `confirmationToken`。

### 6.3 Dry-run（MySQL）

```bash
curl -X POST -H "Authorization: Bearer YOUR_SECRET" \
  -H "Content-Type: application/json" \
  -d '{
    "type": "mysql",
    "host": "127.0.0.1",
    "port": 3306,
    "database": "authme_db",
    "username": "readonly_user",
    "password": "xxx",
    "table": "authme"
  }' \
  http://127.0.0.1:8701/api/v1/imports/authme/dry-run
```

MySQL 源将以 `setReadOnly(true)` 打开，不影响源数据库。

### 6.4 轮询任务状态

```bash
curl -H "Authorization: Bearer YOUR_SECRET" \
  http://127.0.0.1:8701/api/v1/imports/a1b2c3d4e5f6
```

响应（真实字段）：

```json
{
  "success": true,
  "data": {
    "id": "a1b2c3d4e5f6",
    "dryRun": true,                    // true=预检任务，false=真实导入任务
    "status": "SUCCESS",               // QUEUED / RUNNING / SUCCESS / FAILED
    "actor": "api@127.0.0.1",
    "createdAt": 1732521600000,
    "finishedAt": 1732521605000,
    "confirmationToken": "xK9mP2qZ...",     // 仅成功完成的 dry-run 且未过期时存在
    "confirmationExpiresAt": 1732521905000,
    "report": {
      "total": 1200,
      "imported": 0,
      "skipped": 0,
      "conflicts": 3,
      "failed": 0,
      "requiresReset": 12,
      "algorithms": { "BCRYPT": 900, "SHA256": 288, "UNKNOWN": 12 },
      "messages": ["DRY-RUN：未写入数据库；当前可导入候选 1185 个。"]
    }
  }
}
```

### 6.5 确认导入

```bash
curl -X POST -H "Authorization: Bearer YOUR_SECRET" \
  -H "Content-Type: application/json" \
  -d '{
    "jobId": "a1b2c3d4e5f6",
    "confirmationToken": "xK9mP2qZ..."
  }' \
  http://127.0.0.1:8701/api/v1/imports/authme/confirm
```

> 2.1.2 起同时兼容旧文档别名 `sourceJobId` / `confirmToken`。确认成功后返回 **202** 与新任务快照（`id` 为真正导入任务 ID，`dryRun=false`），可继续轮询该 ID；若因已有任务运行返回 **409**，确认令牌不会被消费，可在任务结束后重试。

导入后需重置密码的账号（`requiresReset > 0`）将无法直接使用 AuthMe 原始密码登录，玩家需走邮箱/QQ 找回密码流程。

### 6.6 常见字段说明

| 字段 | 说明 |
|------|------|
| `total` | AuthMe 源总行数（含 username/password 都存在才计数） |
| `imported` | 成功写入 PluxLogin 的数量 |
| `skipped` | 源用户名/Uuid 已在 PluxLogin 中存在，跳过 |
| `conflicts` | 源邮箱已在 PluxLogin 中绑定到其他账号；密文仍存，盲索引置 NULL |
| `failed` | 源记录字段缺失或写入异常 |
| `requiresReset` | 源密码算法不识别（如 AuthMe 自定义哈希），导入后需重置密码 |

---

## 7. 旧只读 API 迁移

旧版 `/api/status`、`/api/players`、`/api/player?name=` 仍可在 `legacy-enabled: true` 下使用。但建议迁移到 v1：

| 旧路径 | 迁移到 |
|--------|--------|
| `GET /api/status` | `GET /api/v1/status` |
| `GET /api/players` | `GET /api/v1/players?offset=N&limit=M` |
| `GET /api/player?name=xxx` | `GET /api/v1/players?search=xxx`（再从列表中取目标） |

迁移注意：
- v1 响应统一包在 `{success, data}` 中，消费端需从 `res.data` 提取
- v1 分页显式参数 `offset` / `limit`，旧 API 的隐式分页不再支持
- v1 玩家 DTO 默认掩码 PII 字段；如需明文请使用本地网页控制台或游戏内 GUI

---

## 8. 本地网页控制台

本地控制台独立于 REST API，是一个 **无外部依赖**、**仅回环地址** 的管理界面。

### 8.1 启用

```yaml
console:
  enabled: true
  bind-address: 127.0.0.1
  port: 8702
  session-minutes: 30           # 会话空闲超时
  rate-limit: 30                # 请求限流 req/min（登录 10/min 独立）
```

### 8.2 首次凭据初始化

```
/pluxlogin console setup
```

控制台在 `security/console.yml` 中生成独立 BCrypt 管理员账号，初始密码只在控制台输出一次。凭据缺失时控制台静默不启动（不影响插件其他功能）；2.1.2 起执行 `setup` 或 `reset-password` 生成凭据后若控制台已启用会自动启动 HTTP 服务，无需重启服务器。

### 8.3 访问

浏览器打开 `http://127.0.0.1:8702`（**必须在服务器本机**）。远程管理请走 SSH 隧道：

```bash
ssh -L 8702:127.0.0.1:8702 server@your-host
```

### 8.4 安全机制

| 机制 | 说明 |
|------|------|
| 回环地址强制 | `bind-address` 非回环时启动报错 |
| 远端回环校验 | `X-Forwarded-For` / `X-Real-IP` 等头指向公网 IP 时拒绝 |
| Host/Origin 匹配 | 只接受 `Host: 127.0.0.1:8702` |
| HttpOnly + SameSite=Strict Cookie | 会话 cookie 不暴露给 JS，跨站请求自动丢弃 |
| CSRF Token | 状态改变端点需携带表单 token，与 cookie 配对校验 |
| 双重过期 | 空闲 30 分钟 + 绝对 12 小时 |
| 固定窗口限流 | 登录 10/min、请求 30/min |
| 安全响应头 | 与 REST API 相同 |
| 无 CDN / 无外部 JS | 全部静态资源打包在 JAR 内，离线可用 |

### 8.5 功能一览

- 总览仪表盘：注册数、活跃玩家、数据库类型、加密状态、运行时长
- 玩家管理：搜索 / 详情 / 危险操作（输入完整玩家名 + CAS revision）
- AuthMe 导入：dry-run / 报告查看 / confirm / 轮询
- 审计日志：最近 50 条操作记录
- 控制台密码修改

### 8.6 重置控制台密码

遗忘凭据后可执行：

```
/pluxlogin console reset-password
```

命令会在控制台输出一次性随机密码并原子覆盖 `security/console.yml`，立即生效。

---

## 9. 安全与部署建议

### 9.1 网络

| 场景 | 建议 |
|------|------|
| 生产环境 | API + 控制台均只绑定 `127.0.0.1`，外部走反代 + TLS |
| 开发测试 | 本机直接 curl 即可，无需额外防护 |
| 多服务器集群 | 从站只读实例可指向主库的 AuthMe 源做 dry-run |

### 9.2 TLS 反代示例（Nginx）

```nginx
server {
    listen 443 ssl;
    server_name login-api.your-server.com;
    ssl_certificate     /path/to/fullchain.pem;
    ssl_certificate_key /path/to/privkey.pem;

    location / {
        proxy_pass http://127.0.0.1:8701;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    }
}
```

反代后 `api.bind-address` 仍应为 `127.0.0.1`，TLS 终止在 Nginx 层。

### 9.3 密钥备份

`security/keys.yml` 是 AES 加密邮箱/QQ/TOTP 字段的主密钥。**务必**：

1. 将该文件与数据库一起做离线备份
2. 加入 `.gitignore`，不要提交到版本库
3. 跨主机迁移时先拷走密钥再拷数据库

密钥丢失后：数据库中所有邮箱/QQ/TOTP 密文无法解密，玩家绑定关系和 2FA 全部失效。

### 9.4 SSH 隧道远程管理

不想暴露 API 到公网时：

```bash
# REST API 隧道
ssh -L 8701:127.0.0.1:8701 server@your-host

# 本地控制台隧道（另一个终端）
ssh -L 8702:127.0.0.1:8702 server@your-host
```

隧道建立后，本地 `localhost:8701` / `localhost:8702` 即可直接访问。

---

## 10. 故障排查

| 症状 | 排查 |
|------|------|
| 启动时 `api.secret` 报错 | 长度必须 ≥ 32 字符；生成命令：`openssl rand -hex 24` |
| API 返回 401 | 检查 `Authorization: Bearer` 拼写；常数时间比较导致不匹配时不会告诉你差在哪 |
| API 返回 429 | 超过 `api.rate-limit` 窗口；`X-RateLimit-Remaining` 头显示剩余配额 |
| 危险操作返回 409 | revision 已变；重新查询玩家拿新 revision 再提交 |
| 控制台静默不启动 | `security/console.yml` 不存在；执行 `/pluxlogin console setup`（2.1.2 起生成凭据后自动启动） |
| 控制台访问被拒绝 | 非回环地址；走 SSH 隧道或在服务器本机浏览器访问 |
| CORS 预检失败 | `api.allowed-origins` 不包含请求 Origin；检查是否误填了 `*` |
| AuthMe dry-run FAIL | 源库文件不存在、MySQL 账号无读权限、表缺少 `username` / `password` 列 |
| AuthMe confirm 超时 | token 有效期 5 分钟；过期后重新 dry-run |
| curl 报 SSL 问题 | 检查反代 TLS 证书链；或先用 `--insecure` 验证连通性 |

---

*本 API 设计遵循安全先行原则：默认只绑定回环地址、密钥强制最小长度、危险操作 CAS 保护、敏感字段掩码输出。请勿将 secret 或 `security/keys.yml` 提交到公共仓库。*
