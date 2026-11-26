# PluxLogin 更新日志

- **配置文件版本**：settings.yml v1（messages.yml / gui.yml / actions.yml，旧 config.yml/message.yml 首次启动自动迁移并备份）
- **插件版本**：PluxLogin v2.1.0
- **构建产物**：`PluxLogin-2.1.0.jar`（约 17.84 MB / 18,701,425 字节，maven-shade 打包，内含 SQLite-JDBC 3.42.0.0、HikariCP 4.0.3、jBCrypt 0.4、Gson 2.10.1、MySQL Connector/J 8.0.33、commons-email 1.5）
- **构建校验**：`mvn clean test` → 26 项测试全部通过 / `mvn clean package` → BUILD SUCCESS（Java 1.8 target）
- **兼容范围**：Minecraft 1.7.10 ~ 26.3+，Spigot / Paper / Purpur / Folia（folia-supported）
- **更新日期**：2026-11-26

---

## 【架构升级】

- **有界异步执行架构**
  - 背景：原版本多数业务直接在命令线程/HTTP 线程同步执行密码哈希、数据库 I/O、邮件发送等阻塞操作，易导致主线程卡顿或 Folia Region 线程超时；无限制的 `CompletableFuture` 也可能堆积任务拖垮服务器。
  - 方案：新增 `AsyncDatabaseExecutor`，分离 DB 线程池、密码线程池、邮件线程池、HTTP 线程池，各自独立有界队列（默认 256 容量），拒绝策略固定为 `AbortPolicy` 禁止 `CallerRunsPolicy` 阻塞服务器线程；关闭时按序停止 HTTP → 排空各池 → 关闭数据库，确保进程退出无残留。
  - 影响：密码重哈希、字段加解密、邮件发送、HTTP 外部调用等全部移出服务器线程；关闭时不再因后台任务未停止而卡服。

- **统一调度抽象，原生兼容 Folia**
  - 背景：原版本定时与延迟任务全部通过 `BukkitRunnable` 提交，在 Folia 上会被强制绑定到单一 Region 线程池，非该 Region 的玩家任务无法正常调度。
  - 方案：新增 `PlatformScheduler`，通过反射在运行期识别 Folia 并桥接 `GlobalRegionScheduler` / `EntityScheduler`，统一提供全局任务、每玩家任务、延迟任务、周期任务四个入口；`ConfigManager.executeActions`、欢迎消息、Title/ActionBar 倒计时、邮件验证码发送、AuthMe 导入任务等全部迁移到该抽象层。
  - 影响：Folia 上登录/绑定/验证码/欢迎动作等行为与 Bukkit/Paper 表现一致，不再因调度器差异出问题。

- **配置快照化与首次启动拒绝默认覆盖**
  - 背景：原 `ConfigManager` 首次启动时若配置损坏，会静默回退内置默认值继续启动，导致管理员未意识到配置校验失败，留下安全隐患。
  - 方案：`validateAndPublish` 整体校验所有配置文件（settings/messages/gui/actions）后一次性发布字段；任何一份配置解析或校验失败都会保留上一次完整快照并抛异常，首次启动直接 `IllegalStateException` 拒绝使用默认值覆盖安全策略；新增 `mergeMissing` 确保新版本引入的新键自动补全，不破坏旧值。
  - 影响：配置损坏时插件启动失败并打印具体路径，不再半启动半运行。

## 【安全升级】

- **密码存储：BCrypt + 渐进式重哈希**
  - 背景：原版本使用无盐 SHA-256（`Utils.hashPassword`），易被彩虹表破解；AuthMe 导入用户原有 `$SHA$` / PBKDF2 / BCrypt 等算法无法直接兼容验证。
  - 方案：新建 `security/PasswordService`，统一 BCrypt（cost 钳制 10–14）写入，并在验证时兼容：
    - 无盐 SHA-256（旧 PluxLogin）
    - AuthMe `$SHA$` 加盐格式
    - AuthMe BCrypt（`$2a$` / `$2b$` / `$2y$`）
    - AuthMe PBKDF2
    - 本插件新 BCrypt
    验证成功后通过 CAS（数据库 revision 递增）将旧格式一次性重哈希为新 BCrypt；`credential_version` 字段记录当前密码算法。
  - 影响：所有新注册用户密码为 BCrypt；AuthMe 导入和旧 PluxLogin 用户首次登录时自动升级密码哈希，管理员无需干预。

- **敏感字段加密：AES-256-GCM + 盲索引**
  - 背景：原版本邮箱、QQ、TOTP 密钥以明文存储在 SQLite/MySQL，一旦数据库泄露即可直接获取敏感信息。
  - 方案：新增 `security/FieldEncryptionService`，使用 AES-256-GCM（随机 12 字节 IV、128 字节 Tag、UUID+字段名作为 AAD 绑定密文与玩家）；密钥存储在 `security/keys.yml`，插件首次启动自动生成并打印备份提醒。邮箱/QQ 额外生成 HMAC-SHA256 盲索引（`email_lookup` / `qq_lookup`），用于绑定冲突检测时不暴露明文；邮箱冲突时密文仍加密保存，盲索引置 `NULL`。
  - 影响：数据库中只存密文，外部直接查询无法还原邮箱/QQ/TOTP 密钥；密钥文件应与数据库一起离线备份并提交到 `.gitignore`。

- **配置校验安全边界**
  - 背景：原版本对 BCrypt cost 放行 4–31、未限制线程池/队列/连接池上限、MySQL `min-idle` 不校验与 `pool-size` 关系、API 启用时不检查 secret 强度。不合理配置可能把服务器资源耗尽，弱 secret 导致 Web API 裸奔。
  - 方案：`ConfigManager.validateSettings` 新增 20+ 项安全校验，覆盖：
    - BCrypt cost 必须在 10–14（与 PasswordService 钳制一致）
    - 密码最大长度 UTF-8 编码不能超过 BCrypt 72 字节上限
    - DB 线程 ≤ 16、密码线程 ≤ 8、队列 ≤ 4096、MySQL pool ≤ 32
    - MySQL `min-idle ≤ pool-size`，SQLite 路径非空
    - 认证超时 5–3600 秒、验证码长度 1–10
    - API 启用时 secret ≥ 32 字符、CORS Origin 不能为 `*` 且必须带 `http(s)://` 协议
    - 控制台 session-minutes 在 1–1440 之间
  - 影响：任何越界配置在启动或 reload 时直接报错，拒绝应用。

- **危险管理操作 CAS 保护**
  - 背景：原版本 `/regdel`、改密、解绑邮箱/QQ、关闭 2FA 等管理操作先查玩家再执行写库，precheck 与写库之间存在竞态窗口；并发两个管理操作可能出现条件校验通过但写入冲突。
  - 方案：`DatabaseManager` 为密码、邮箱、QQ、TOTP 密钥、玩家删除分别新增 `updateXxxStrict(..., long expectedRevision)` / `deletePlayerStrict(UUID, long expectedRevision)` 签名，原子地在 `WHERE revision=?` 条件下更新并自增 revision；`AdminService`、`WebApiServer`、GUI、本地控制台统一走 strict API，返回受影响行数（0 表示 revision 已变，操作被拒绝）。GUI 危险操作额外要求 10 秒一次性确认，本地网页要求输入完整玩家名二次确认，REST 要求携带当前 revision。
  - 影响：多管理员并发操作时数据库状态不会意外覆盖。

- **启动摘要状态修正**
  - 背景：原 `printStartupSummary()` 中 REST API 与本地控制台状态仅判断对象是否非空；但 LocalWebConsole 在无凭据文件时会静默 return（对象非空但未真正启动），导致日志显示"启用"误导管理员。
  - 方案：改为 `localWebConsole != null && localWebConsole.isRunning()`；WebApiServer 同理。
  - 影响：控制台状态真实反映 `HttpServer.start()` 后 `running=true`。

## 【修复】

- **修复 2FA 成功后重新进入 2FA 的死循环**
  - 原因：`AuthenticationService` 在 TOTP 验证通过后直接调用 `completeLogin()` 结束流程，但未清理 `SessionState.TOTP_VERIFY`；随后 `PlayerListener` 的 Title/ActionBar 刷新检测到状态仍为 TOTP_VERIFY，再次进入验证 UI。
  - 方案：TOTP 验证成功后先 `setState(SessionState.AUTHENTICATING)`，再判断是否需要强制邮箱门控，最后才 `AUTHENTICATED`。
  - 影响：2FA 玩家登录一次通过，不再循环弹出验证码提示。

- **修复 Title/ActionBar 倒计时只刷新一次**
  - 原因：`PlayerListener` 的定时器用递减秒数做 `second-last >= interval` 比较，比如 interval=3 时只在 3≥3 时刷新一次，后续 2≥3、1≥3 不再触发。
  - 方案：改为基于累计已过时间取模，每 `interval` 秒自然刷新一次；新状态重置 `lastTitle` / `lastActionbar` 时间戳避免脏值。
  - 影响：验证码/登录/注册提示每秒刷新剩余时间。

- **修复绑定冷却旧时间戳未被替换、邮件发送完成即清冷却**
  - 原因：原 `BindingService` 发完邮件/QQ 验证码后立即清除冷却时间戳，后续请求不被节流；且 pending 保存时未记录 revision，后续 confirm 无法做 CAS。
  - 方案：pending 保存目标 revision、发送时间和有效期；冷却时间戳在 confirm 后按配置保留一段时间；并发邮件请求被 `inFlight` 标记拦截。
  - 影响：同一玩家在冷却内不能重复请求验证码；并发请求不再重复发邮件。

- **修复异步线程读取玩家状态时的可见性问题**
  - 原因：`PlayerSession.state` / `authenticated` 等字段为普通字段，主线程写、异步线程读可能看到半更新值。
  - 方案：全部状态字段改为 `volatile`；`cancelTasks()` 和 `onQuit()` 清理 pending TOTP/reset 状态。

- **修复 AuthMe 导入任务快速完成状态被后续 RUNNING 覆盖**
  - 原因：`AuthMeImportJobs` 任务状态存储在普通 HashMap，快速完成的任务先写 SUCCESS，但同一玩家随后提交新任务时旧任务引用被覆盖。
  - 方案：改为按 jobId 唯一键存储，完成的任务独立保留 1 小时、上限 32 个；状态迁移带 CAS 条件防止 RUNNING 覆盖 SUCCESS。

- **修复 MySQL 连接校验 SSL 时恒为 false**
  - 原因：原 `DatabaseManager.initMySQL` 的 JDBC URL 硬编码 `verifyServerCertificate=false`，管理员启用 SSL 后连接仍不校验服务端证书。
  - 方案：`verifyServerCertificate` 随 `ssl=true` 同时开启。

- **修复 HTTP 路由异常未映射导致 500 崩溃**
  - 原因：`WebApiServer` 的路由 handler 中抛 `WebSupport.RequestException` 时（此前为 checked），调用方忘记 catch 直接 500。
  - 方案：`RequestException` 改为 RuntimeException，HTTP 层统一 catch 后映射为对应状态码 + 统一 JSON 错误响应体 `{"success": false, "error": {"message": "...", "requestId": "..."}}`。

- **修复玩家未认证时仍能执行管理命令**
  - 原因：`commandAllowed` 白名单中漏判 `/pluxlogin`，OP 可以在未登录时直接执行管理子命令。
  - 方案：未认证时显式拒绝 `/pluxlogin` 并回复 `restrictions.command-denied`。

## 【新增功能】

- **AuthMe 数据库导入**
  - dry-run → 5 分钟确认令牌 → 真实导入三阶段，统一由 `AuthMeImportJobs` 协调器管理，避免同一时间重复执行。
  - 支持 AuthMe SQLite 文件一键导入（默认路径 `plugins/AuthMe/authme.db`）和 MySQL 远端导入（仅服务端控制台可提交密码）。
  - Reader 优先使用 AuthMe 原生 `uuid` / `real_uuid` 列，没有则回退到 `OfflinePlayer:<name>` 离线 UUID；MySQL 连接显式 `setReadOnly(true)` + JDBC URL `readOnly=true`。
  - 密码算法识别覆盖 AuthMe 原生 `$SHA$`、BCrypt、PBKDF2；未知算法标记为"需重置"但不阻塞导入。
  - 邮箱冲突密文仍加密保存、盲索引置 NULL，不覆盖已有玩家。
  - 命令：`/pluxlogin import authme dry-run sqlite <文件> [表]` / `/pluxlogin import authme dry-run mysql <host> <port> <db> <user> <pass> [表]` / `/pluxlogin import authme confirm <jobId> <token>` / `/pluxlogin import authme status <jobId>`。
  - GUI 玩家管理面板 → AuthMe 子页、REST API `/api/v1/imports/authme/*`、本地控制台 → AuthMe 导入标签页，三端复用同一个协调器。

- **全新 REST API v1**
  - 默认监听 `127.0.0.1:8701`，Bearer 密钥 ≥ 32 字符，固定窗口限流（默认 120 req/min），分页上限 100。
  - 路由：`GET /api/v1/status`、`GET /api/v1/players?offset&limit&search`、`GET /api/v1/players/{uuid}`、`DELETE /api/v1/players/{uuid}`（body 带 revision）、`POST /api/v1/players/{uuid}/logout`、`POST /api/v1/players/{uuid}/password-reset|unbind-email|unbind-qq|disable-2fa`、`GET /api/v1/audit?limit`、`POST /api/v1/imports/authme/dry-run|confirm`、`GET /api/v1/imports`、`GET /api/v1/imports/{jobId}`。
  - 可选旧只读 API（默认关闭）：`/api/status`、`/api/players`、`/api/player?name=`，通过 `api.legacy-enabled: true` 开启。
  - 玩家 DTO 不返回密码哈希和 TOTP 密钥；PII（邮箱、QQ）默认掩码（如 `a***a@qq.com`）。
  - 完整接口文档见根目录 `WEB-API.md`。

- **插件内置本地网页管理控制台**
  - 默认监听 `127.0.0.1:8702`，首次启动需通过 `/pluxlogin console setup` 生成独立管理员账号（凭据存 `security/console.yml`，独立 BCrypt 哈希），凭据缺失时控制台静默不启动、不拖垮登录插件。
  - 安全层：强制回环地址绑定 + 远端回环头校验 + Host/Origin 匹配 + HttpOnly + SameSite=Strict Cookie + CSRF Token + 会话空闲 30 分钟/绝对 12 小时过期 + 固定窗口限流（登录 10/min、请求 30/min） + 全量安全响应头。
  - 功能：总览仪表盘、玩家搜索/详情/危险操作（需输入完整玩家名 + CAS revision 二次确认）、AuthMe 预检/确认/轮询、审计日志查看、控制台密码修改。
  - 静态资源（`index.html` / `app.css` / `app.js`）无外部 CDN 依赖，全部打包在 JAR 内，支持离线使用。

- **游戏内 GUI 全面升级**
  - 新增总览仪表盘、分页玩家列表、玩家详情面板、危险操作页、审计日志查看、AuthMe 导入子页。
  - 危险操作（删除账号、解绑邮箱/QQ、关闭 2FA、重置密码）需 10 秒一次性确认按钮点击后才执行，并走 revision CAS。
  - GUI 可对 `plugins/AuthMe/authme.db` 一键 dry-run、查看报告、提交确认令牌；自定义 MySQL 来源引导至本地网页（避免玩家在聊天中暴露数据库密码）。

- **新增玩家命令 `/resetpass`**
  - 用于未登录状态下通过邮箱/QQ/2FA 重置密码；与 `mailzhpass`/`qqzhpass` 走同一找回密码后端。

- **离线消息与欢迎动作系统重构**
  - `actions.yml` 替代旧 `welcome.txt` / `join.txt`，支持 `join`（加入）和 `authenticated`（登录成功）两个触发点；`[COMMAND]` 通过全局调度执行、`[TP]` / 消息走每玩家调度，Folia 兼容。
  - 首次启动自动迁移旧 `welcome.txt` / `join.txt` 到 `actions.yml` 并备份原文件到 `backups/config-yyyyMMdd-HHmmss-SSS/`。

## 【优化】

- **数据库查询统一超时 30s、分页上限 500**：`listPlayers` 强制 `LIMIT ≤ 500`，避免大结果集打爆内存。
- **密码重哈希 / 字段加解密移出主线程**：验证/加密操作提交到密码线程池，不阻塞登录链路。
- **Session epoch 排除晚到回调**：异步验证完成后检查 epoch 是否过期，防止玩家退出后回调误操作。
- **登录/注册/验证码/绑定状态机严格单调**：`LOADING → CAPTCHA/REGISTER/LOGIN → AUTHENTICATING → TOTP_VERIFY/FORCE_EMAIL → AUTHENTICATED`，不允许跳步和反向迁移。
- **AuthMe SourceReader MySQL fetchSize=Integer.MIN_VALUE 流式读取**，避免一次性加载大表到内存；SQLite 开启 WAL + busy_timeout=30s。
- **`PlayerListener` 额外限制未登录玩家的物品消耗、实体交互、伤害**，彻底封锁作弊可能路径。
- **`ConfigManager.mergeMissing` 只向用户文件写入缺失键**，用户已覆盖的值永不被重置。

## 【其他】

- **配置重命名**：旧 `config.yml` → `settings.yml`，`message.yml` → `messages.yml`；首次启动自动迁移并备份旧文件到 `backups/` 目录。旧文件保持不变，管理员可随时对比或回退。
- **废弃 `InventoryGui.java`**：原 `InventoryGui` 含同步 DB 查询且已被新 `GuiManager` 完全替代，已从代码库删除。
- **构建校验**：`mvn clean test` 26 项测试全部通过（AuthMeSourceReaderTest × 2、Base32Test × 3、FieldEncryptionServiceTest × 7、PasswordServiceTest × 8、DatabaseMigrationTest × 1、TOTPManagerTest × 5）；`mvn clean package` BUILD SUCCESS，产物 `target/PluxLogin-2.1.0.jar`。
- **版本统一**：`pom.xml`、`plugin.yml`、`settings.yml`（`config-version: 1`）全部统一为 **2.1.0**；Java 代码通过 `getDescription().getVersion()` 动态读取，无硬编码版本。
- **真实服务端 / Folia / MySQL 外部实例 / 浏览器 UI**：当前未在真实 Spigot/Paper/Folia 服务器上运行实机验证，也未对 MySQL 外部实例或浏览器端做冒烟测试；发布前建议在测试服上完整走过注册 → 登录 → 绑定邮箱 → 改密 → 2FA → AuthMe 导入 → GUI 危险操作 → REST API 全链路回归。

## 【安全操作清单（升级后立即执行）】

1. 将 `plugins/PluxLogin/security/keys.yml` 与数据库一起离线备份；该文件丢失后无法解密现有邮箱/QQ/TOTP 密文。
2. 旧密码用户首次登录时会被重哈希为 BCrypt，期间不需要管理员干预；想强制全部用户密码升级可在低峰期让所有活跃玩家登录一次。
3. 启用 REST API 时务必配置 ≥ 32 字符的 `api.secret`；默认监听 127.0.0.1，如需外网访问请走反代 + TLS。
4. 本地控制台首次使用需执行 `/pluxlogin console setup` 生成凭据；`resetpass` 命令可随时生成一次性随机密码。
5. AuthMe 导入前务必备份 AuthMe 数据库和 PluxLogin 当前数据库；dry-run 报告中的"需重置"账号导入后玩家需走邮箱/QQ 找回密码流程。
