# PluxLogin 更新日志

- **配置文件版本**：settings.yml v1（messages.yml / gui.yml / actions.yml 结构未变，无需迁移）
- **插件版本**：PluxLogin v2.1.2
- **本次主题**：修复 2.1.1 遗留逻辑缺陷，强化防机器人 / 审计 / AuthMe 导入 / Web 接口 / 绑定与调度健壮性，改进各模块细节
- **构建产物**：`PluxLogin-2.1.2.jar`（约 17.84 MB / 18,709,032 字节，SHA256 `B8EE1DBDC6BA2F388E8AA8255EECB471FA97371F01CA7E2B78A561A69A5161DD`，maven-shade 打包，内含 SQLite-JDBC 3.42.0.0、HikariCP 4.0.3、jBCrypt 0.4、Gson 2.10.1、MySQL Connector/J 8.0.33、commons-email 1.5）
- **构建校验**：`mvn clean test` → 33 项测试全部通过 / `mvn clean package` → BUILD SUCCESS（Java 1.8 target）
- **兼容范围**：Minecraft 1.7.10 ~ 26.3+，Spigot / Paper / Purpur / Folia（folia-supported）
- **更新日期**：2026-12-31

---

## 【修复】

- **修复防机器人快速重入检测与 `max-kick-count` 惩罚命令从不触发**
  - 原因：2.1.1 为避免 `onQuit` 后 Map 无限增长，在退出时清除了 `joinTimes`、`fastJoins`、`kickCounts`。但退出事件是踢出/重连的必经路径：`joinTimes` 被清导致上一次加入时间永远读不到，快速重入计数恒为 0；`kickCounts` 被清导致达到 `max-wrong-password` 后被踢出的次数永远累计不到 `max-kick-count`，配套的踢出惩罚命令从未执行。
  - 方案：`onQuit` 仅清理会话内状态（验证码、错误次数、TOTP/找回临时状态、`resetRequests`），保留 `joinTimes`、`fastJoins`、`kickCounts` 跨重连；新增 `pruneAntiBotState(now)` 在加入时按阈值做有界清理：`joinTimes` 超过 1024 时移除超过 `max(10 分钟, min-interval × 10)` 的过期记录并同步清理对应 `fastJoins`，`tempBans` 超过 1024 时移除已过期项，`resetCooldowns` 按 1 小时清理。
  - 影响：防机器人与踢出惩罚链恢复设计预期，同时内存占用保持有界。

- **修复审计日志空记录时调用 `recent()` 抛下标越界**
  - 原因：`AuditLogger.recent(limit)` 先算 `count = Math.max(1, Math.min(limit, recent.size()))`，当最近记录为空时 `count = 1`，随后 `all.subList(all.size() - count, all.size())` 即 `subList(-1, 0)`，抛 `IllegalArgumentException`。新服或刚启动时访问 `/api/v1/audit`、本地控制台审计页或 GUI 审计页会直接 500。
  - 方案：先构造副本，若为空集合直接返回空列表，再计算 `count = Math.max(1, Math.min(limit, all.size()))`。
  - 影响：无审计记录时返回空数组而非报错。

- **修复 AuthMe 导入确认令牌并发竞态且排队失败也会被消费**
  - 原因：`AuthMeImportJobs.confirm` 在调用 `start(...)` 之前就把 `confirmationToken` / `source` 清空。若此时已有任务运行导致 `start` 抛状态冲突，令牌已被消费，管理员只能重新 dry-run；同时两个并发 confirm 请求可能同时读到同一令牌，一个成功、另一个抛异常，并可能互相覆盖清理状态。
  - 方案：以 `synchronized (preview)` 串行化校验与消费；校验通过后先 `start(...)` 成功排队新任务，再清空令牌与来源。失败时令牌保持有效，可在当前任务结束后重试；同时保留常量时间令牌比较。
  - 影响：确认流程具备幂等重试能力，不再因并发或暂时繁忙丢失预览结果。

- **修复 REST / 本地控制台 AuthMe 字段名与实现不一致**
  - 原因：实际实现读取 `/imports/authme/confirm` 的 `jobId`、`confirmationToken` 与 dry-run 的 `path`，而 `WEB-API.md` 写的是 `sourceJobId`、`confirmToken`、`sqlitePath`，按文档调用会直接报参数缺失。
  - 方案：`WebSupport.sourceConfig` 同时接受 `path` 与 `sqlitePath`；`WebApiServer` 与 `LocalWebConsole` 的 confirm 接口同时接受 `jobId` / `sourceJobId` 与 `confirmationToken` / `confirmToken`；同步修正 `WEB-API.md` 的请求与响应字段说明。
  - 影响：新旧字段均可正常调用，文档与实现一致。

- **修复 Web 层错误状态码映射不准确**
  - 原因：`WebSupport.failure` 仅识别 `RequestException` 与 `BusyException`，其余异常统一 500。AuthMe 确认的合法性校验抛 `IllegalArgumentException`、任务运行中的状态冲突抛 `IllegalStateException`，都会以 500 返回；玩家详情端点使用 POST 时先走到 `require(method, "GET")`，返回「仅允许 GET 请求」的 405 提示（实际语义应为 GET/DELETE）；`WebSupport.await` 未捕获 `CancellationException`；CORS 拒绝时错误体未带 `requestId`。
  - 方案：`failure` 增加 `IllegalArgumentException → 400`、`IllegalStateException → 409` 映射；玩家详情端点非 GET/DELETE 统一明确返回 405；`await` 增加 `CancellationException → 503`；CORS 拒绝透传 `requestId`。
  - 影响：接口错误语义准确，便于客户端与自动化脚本按状态码处理。

- **修复绑定请求并发竞争与失败后冷却仍被占用**
  - 原因：`requestEmail` / `requestQQ` 在 `startCooldown` 写入冷却后即执行异步数据库校验与邮件发送，当冷却配置为 0 或两次请求几乎同时到达时可能同时通过检查并各发一封邮件；数据库校验失败或邮件发送失败后冷却时间戳仍保留，用户必须等待冷却结束才能重试。
  - 方案：新增 `requesting` 在途集合拦截同一玩家并发请求（繁忙返回 `error.service-busy`）；`startCooldown` 改为返回预留的时间戳（被拒绝返回 -1）；异步链路 `whenComplete` 中无论成功失败都移除在途标记，且当 `error != null || !sent` 时用 `remove(uuid, reservedAt)` 精确回滚本次冷却；`clear(uuid)` 一并清理在途标记。
  - 影响：同一玩家同一时间只发出一个验证码请求；发送失败后无需等待冷却即可重试。

- **修复找回密码冷却与 PendingReset 绑定导致成功后冷却消失**
  - 原因：`requestPasswordReset` 用 `pendingResets` 的 `createdAt` 计算冷却，而重置成功或发信失败都会移除 pending 记录，冷却随之失效，用户可立即重复请求验证码。
  - 方案：新增独立 `resetCooldowns` 映射，请求开始时写入时间戳并据此判断冷却，与 pending 生命周期解耦；冷却提示带剩余秒数；`pruneAntiBotState` 中同步按 1 小时清理过期冷却记录。
  - 影响：无论重置成功或失败，找回验证码请求都遵守配置的冷却时间。

- **修复更新检查任务一次提交失败后永久停止**
  - 原因：`UpdateChecker.schedule` 在调度回调中调用 `plugin.getAsyncExecutor().http(...)` 后再调用 `schedule(CHECK_INTERVAL_TICKS)`，若提交阶段抛出运行时异常（如线程池已关闭或拒绝任务），后续调度不会执行，更新检查永久停止且无日志。
  - 方案：将提交包入 `try / catch(RuntimeException) / finally`，失败仅告警并在 `finally` 中继续下一次调度。
  - 影响：单次异常不再中断更新检查的生命周期。

- **修复 Folia 调度失败导致异步回调异常中断**
  - 原因：`PlatformScheduler.runAtPlayer` / `runAtPlayerTimer` 在 Folia 上反射调用失败或玩家已退出时直接抛 `IllegalStateException`。这些方法大量出现在异步 `whenComplete` 回调中，异常会中断后续通知逻辑；`runAtPlayerTimer` 在实体调度器返回 null 时还会构造空句柄后续取消时报错。
  - 方案：玩家离线时直接跳过（消息类任务无需执行）；反射调度异常改为记录 warning 并降级为空操作，不再向上抛出；`runAtPlayerTimer` 返回 `NO_OP` 句柄处理 null 句柄情况。
  - 影响：Folia 上玩家退出或区域卸载期间的异步回调不会因调度异常而中断。

- **修复仪表盘异步 future 在调度异常时永不完成**
  - 原因：`AdminService.dashboard` 通过 `runGlobal` 填充 `online` future，若调度器抛异常，future 不会完成，REST `/api/v1/status`、控制台总览与 GUI 仪表盘会一直等待到超时。
  - 方案：调度调用与内部 `Bukkit.getOnlinePlayers()` 均包裹 `try/catch`，任何异常都以 `completeExceptionally` 结束 future；调用方统一通过 `WebSupport.await` 映射为 503/500。
  - 影响：调度异常时快速失败，不再挂起请求线程。

- **修复 GUI 玩家列表末页仍可点击「下一页」**
  - 原因：玩家列表渲染只在有下一页时放入 `ARROW`，但点击处理仅判断 `slot == 53` 就调用 `openPlayers(page + 1)`，末页点击空白槽位会进入空页面且无法返回。
  - 方案：`Holder` 新增 `hasNext`，分页加载时按 `offset + size < total` 赋值，点击 53 槽时要求 `holder.hasNext` 为 true。
  - 影响：分页边界行为正确。

- **修复验证码可被无限次暴力尝试**
  - 原因：`CaptchaManager.validateCaptcha` 失败时仅返回 false，不限制尝试次数；短验证码（如 4 位数字）可在有效期内被反复尝试。
  - 方案：新增每玩家失败计数，连续失败 5 次后移除当前验证码（需重新获取/生成），验证成功或 `removeCaptcha` 时清零。
  - 影响：验证码抗暴力猜测能力增强，失败上限内行为不变。

- **修复配置重载后 BCrypt cost 不生效**
  - 原因：`PasswordService.bcryptCost` 为构造期 `final` 字段，`/pluxlogin reload` 重新加载 `password-policy.bcrypt-cost` 后，新哈希仍使用旧 cost，配置热重载名不副实。
  - 方案：`bcryptCost` 改为 `volatile`，新增 `setBcryptCost(int)`（钳制 10–14）与 `getBcryptCost()`；`AdminService.reload` 重载配置后同步更新该值，并在日志中说明哪些配置需重启生效；密码正则 `Pattern` 改为发布配置时编译缓存，避免每次校验重新编译。
  - 影响：调整 cost 后新注册/改密与重哈希立即采用新值；密码校验不再重复编译正则。

## 【优化】

- **AuthMe 导入身份检查改为轻量查询**
  - 背景：导入/预检对每一行依次调用 `findPlayer(uuid)` 与 `findPlayerByName(username)`，每次都会打开连接、查询全部字段（含邮箱/QQ/TOTP）并尝试解密，既浪费 I/O 也会因无关字段的密文问题把正常行判失败。
  - 方案：`DatabaseManager` 新增 `playerIdentityExists(uuid, username)`，使用单条 `SELECT 1 FROM players WHERE uuid = ? OR LOWER(username) = LOWER(?) LIMIT 1` 判断是否已存在；`AuthMeImportService` 改用该查询。
  - 影响：导入每行少一次连接与全字段解密，身份冲突判断更稳定。

- **TOTP 密钥生成复用共享 SecureRandom**
  - 背景：`TOTPManager.generateSecret` 每次调用都新建 `SecureRandom`，在 Linux 上可能阻塞于熵源初始化。
  - 方案：改用 `Utils.getSecureRandom()` 共享实例。
  - 影响：密钥生成开销更低且保持密码学安全随机。

- **补充模块回归测试**
  - 新增 `AuditLoggerTest`（2 项）：空审计记录返回空列表不再越界；`recent(limit)` 返回最新记录、数量受限制、审计字段中的分隔符与换行被替换，保证一行一条日志。
  - `PasswordServiceTest` 新增 1 项：运行期修改 cost 被钳制在 10–14，旧 cost 哈希验证成功且 `needsRehash()` 为 true，新哈希带有新 cost 前缀。
  - 测试总数由 30 增至 33，全部通过。

## 【其他】

- **版本统一**：`pom.xml`、`plugin.yml`、`settings.yml`（文件头）、`README.md`、`WEB-API.md`、本地控制台 `index.html` 全部统一为 **2.1.2**；Java 代码通过 `getDescription().getVersion()` 动态读取，无硬编码版本。
- **配置与数据库兼容**：`config-version` 仍为 1，数据库 schema 版本仍为 2，本次无结构变更；2.1.1 升级到 2.1.2 直接替换 JAR 即可，无需迁移配置或数据库。
- **行为兼容**：登录、注册、验证码、绑定、2FA、AuthMe 导入与 REST API 路由未改变；仅修正错误分支、并发、冷却与调度实现，并新增字段别名兼容。
- **构建校验**：`mvn clean test` 33 项测试全部通过（AuditLoggerTest × 2、AuthMeSourceReaderTest × 2、Base32Test × 3、FieldEncryptionServiceTest × 7、PasswordServiceTest × 9、DatabaseMigrationTest × 1、TOTPManagerTest × 5、WebSupportTest × 4）；`mvn clean package` BUILD SUCCESS，产物 `target/PluxLogin-2.1.2.jar`（18,709,032 字节，SHA256 `B8EE1DBDC6BA2F388E8AA8255EECB471FA97371F01CA7E2B78A561A69A5161DD`）。
- **真实服务端 / Folia / MySQL 外部实例 / 浏览器 UI**：本次修复通过单元测试与编译验证，但未在真实 Spigot/Paper/Folia 服务器上实机运行，也未对 MySQL 外部实例或浏览器端做冒烟测试；发布前建议在测试服回归：反机器人快速重入与踢出惩罚、找回/绑定冷却、2FA、AuthMe dry-run 与并发确认、审计空列表接口、控制台 `setup` 自动启动与 Folia 玩家任务。
