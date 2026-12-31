# PluxLogin 更新日志

- **配置文件版本**：settings.yml v1（messages.yml / gui.yml / actions.yml 结构未变，无需迁移）
- **插件版本**：PluxLogin v2.1.1
- **本次主题**：修复调度兼容与并发逻辑缺陷，优化启动期数据库迁移开销，补齐命令与配置一致性
- **构建产物**：`PluxLogin-2.1.1.jar`（约 17.84 MB / 18,705,289 字节，SHA256 `4F72383621B78AF8AEB966F4B8DA203864F89392C5E649A1D18B21DBE3FFF2F9`，maven-shade 打包，内含 SQLite-JDBC 3.42.0.0、HikariCP 4.0.3、jBCrypt 0.4、Gson 2.10.1、MySQL Connector/J 8.0.33、commons-email 1.5）
- **构建校验**：`mvn clean test` → 30 项测试全部通过 / `mvn clean package` → BUILD SUCCESS（Java 1.8 target）
- **兼容范围**：Minecraft 1.7.10 ~ 26.3+，Spigot / Paper / Purpur / Folia（folia-supported）
- **更新日期**：2026-12-06

---

## 【修复】

- **修复 Folia 下 `PlatformScheduler.runGlobalLater` 使用错误签名的调度 API**
  - 原因：延迟任务通过反射查找 `GlobalRegionScheduler#runDelayed(Plugin, Runnable, long)`，而 Folia 的实际签名为 `runDelayed(Plugin, Consumer<ScheduledTask>, long)`。查找必然抛 `NoSuchMethodException`，被包装为 `IllegalStateException`，导致所有走该入口的延迟任务在 Folia 上直接失败。
  - 方案：改为按 `java.util.function.Consumer` 查找并传入忽略参数的 `Consumer`；`Bukkit` 分支仍使用 `runTaskLater`。同步复核 `runGlobal` / `runAtPlayer` / `runAtPlayerTimer` 的签名与 Folia API 一致。
  - 影响：更新检查器、GUI 面板刷新、AuthMe 导入命令的延迟任务在 Folia 上恢复可用，与 Bukkit/Paper 行为一致。

- **修复找回密码并发请求重复发送验证码邮件**
  - 原因：`requestPasswordReset` 仅检查 `PendingReset.createdAt` 是否在硬编码 60 秒内，且没有在途请求标记。两个并发请求可在 `pendingResets.put` 之前同时通过检查，各自查询数据库并各发一封验证码邮件；冷却提示还使用了未替换占位符的 `global.cooldown`。
  - 方案：新增 `resetRequests`（`ConcurrentHashMap.newKeySet`）在途标记，请求开始 `add`、在 future 的 `whenComplete` 中 `remove`；冷却时长改为读取 `bindings.email.cooldown` / `bindings.qq.cooldown`，并按类型输出带剩余秒数的冷却消息；请求前校验邮箱 / QQ 功能是否启用。
  - 影响：同一玩家同一时间只有一个找回请求，冷却按配置文件生效，不再出现重复邮件与占位符裸露。

- **修复 `/regdel` 在异步线程直接回复命令发送者**
  - 原因：`thenAccept` 在数据库线程执行，直接调用 `sender.sendMessage`；当发送者是玩家时属于跨线程操作，可能触发并发异常或消息丢失；同时未处理 future 异常，数据库故障时管理员收不到任何反馈。
  - 方案：新增 `reply(sender, message)`：玩家发送者通过 `PlatformScheduler.runAtPlayer` 回到玩家线程，控制台通过 `runGlobal` 回到全局线程；并为 future 增加 `error` 分支输出 `error.database-error`，玩家不存在时给出 `error.player-not-found`。
  - 影响：删除注册数据的反馈稳定送达，异常可见。

- **修复关闭 2FA 的结果判定不准确**
  - 原因：原实现用单个布尔值承载「密码/验证码校验」和「数据库更新成功」，当账号本身未开启 2FA 或 revision 冲突时统一回复 `totp.verify-failed`，误导玩家反复尝试。
  - 方案：引入 `DisableResult` 枚举（`SUCCESS / NOT_ENABLED / CONFLICT / INVALID`），分别映射为「已关闭」「未开启」「数据已变更」「校验失败」；成功时清理临时状态，更新仍走 `updateTotpSecretStrict` 的 revision CAS。
  - 影响：玩家能准确知道关闭失败的真正原因；并发修改被正确识别。

- **修复 `/pluxlogin help` 版本号硬编码**
  - 原因：帮助文本固定写死 `PluxLogin 2.1.0`，版本升级后与实际 `plugin.yml` 不一致。
  - 方案：改为 `plugin.getVersion()` 动态读取。
  - 影响：帮助信息始终与插件版本一致。

- **修复 GUI 危险操作确认窗口忽略配置**
  - 原因：确认页有效期与提示文本硬编码 `10 秒`，而 `gui.yml` 提供了 `confirm-timeout-seconds`（默认 15），配置从未生效。
  - 方案：改为读取 `getGuiConfirmTimeoutSeconds()` 计算过期时间，并动态生成「N 秒内有效」提示；下限保护为 1 秒。
  - 影响：管理员可通过 `gui.yml` 调整确认窗口，提示与实际一致。

- **补齐 `/pluxlogin console reset-password` 命令**
  - 原因：`README.md` 与 `WEB-API.md` 均记录了 `reset-password`，但代码只识别 `setup`，执行会落到用法提示。
  - 方案：`setup` 与 `reset-password` 共用 `LocalWebConsole.resetAdminPassword`，生成一次性随机密码并原子覆盖 `security/console.yml`，同时清空已有会话。
  - 影响：文档与实现一致；遗忘控制台密码时可立即重置。

- **修复 REST API 对非 POST 动作请求先读取请求体**
  - 原因：`/players/{uuid}/{action}` 在 `require(method, "POST")` 之前就读取并校验 `revision`，GET 等错误方法会先命中「缺少 revision」返回 400，而非语义正确的 405。
  - 方案：先校验方法、再读取请求体与 revision；未知 action 直接 404。
  - 影响：错误语义正确，避免无谓读取请求体。

- **清理配置校验中的自相矛盾项**
  - 原因：`validateSettings` 先允许 `bcrypt-cost` 4–31，随后又强制 10–14，前一判断为无效死代码，易让维护者误解真实边界。
  - 方案：删除 4–31 的冗余判断，仅保留与 `PasswordService` 钳制一致的 10–14 校验。
  - 影响：配置错误信息与实际安全边界一致。

- **修复配置补全可能写入来源配置节对象**
  - 原因：`mergeMissing` 遍历 `getKeys(true)` 时会把配置节本身当作键，若用户文件缺少整节，可能把默认配置的 `ConfigurationSection` 对象直接 `set` 进用户配置，序列化行为依赖实现细节。
  - 方案：只补全叶子键，跳过 `isConfigurationSection(path)`；缺失的节由 `set()` 自动创建。
  - 影响：配置补全更稳健，不会写入跨文件共享的可变节对象。

- **修复会话级临时状态未随退出清理**
  - 原因：`onQuit` 清理了验证码、错误次数、TOTP 与找回状态，但 `joinTimes`、`fastJoins`、`kickCounts`、`resetRequests` 未清理，长期运行的服务器上会随登录过的 UUID 持续增长。
  - 方案：`onQuit` 一并移除上述 Map/Set 条目；`tempBans` 保留（跨重连生效）。
  - 影响：内存占用不再随历史玩家数无界增长。

## 【优化】

- **数据库迁移启动快速路径**
  - 背景：`DatabaseMigration.migrate` 每次开服都会遍历全表，逐行解密并执行 `UPDATE`，再重建全部唯一盲索引。玩家量较大时，启动期会产生 O(n) 的写放大和长事务。
  - 方案：读取 `schema_meta`，当 `schema_version=2` 且 `field_encryption_version=1`、且全表无明文行时，跳过逐行重写，改为对最多 32 行做有界解密抽样校验密钥有效性；抽样失败仍中止启动。明文检测与统计逻辑抽为 `plaintextRows` 复用。
  - 影响：已完成迁移的数据库每次开服不再全表更新，启动更快；密钥不匹配仍会在启动期被明确发现。

- **补充 Web 层回归测试**
  - 新增 `WebSupportTest` 4 项：固定窗口限流边界、查询串解码与同名键上限、整数参数范围校验、常数时间字符串比较（含 null）。
  - 测试总数由 26 增至 30，全部通过。

## 【其他】

- **版本统一**：`pom.xml`、`plugin.yml`、`settings.yml`（文件头）、`README.md`、`WEB-API.md`、本地控制台 `index.html` 全部统一为 **2.1.1**；Java 代码仍通过 `getDescription().getVersion()` 动态读取，无硬编码版本。
- **配置与数据库兼容**：`config-version` 仍为 1，数据库 schema 版本仍为 2，本次无结构变更，升级 2.1.0 → 2.1.1 直接替换 JAR 即可，无需迁移配置或数据库。
- **行为兼容**：登录、注册、验证码、绑定、2FA、AuthMe 导入与 REST API 路由未改变；仅修正错误分支、并发与调度实现。
- **构建校验**：`mvn clean test` 30 项测试全部通过（AuthMeSourceReaderTest × 2、Base32Test × 3、FieldEncryptionServiceTest × 7、PasswordServiceTest × 8、DatabaseMigrationTest × 1、TOTPManagerTest × 5、WebSupportTest × 4）；`mvn clean package` BUILD SUCCESS，产物 `target/PluxLogin-2.1.1.jar`。
- **真实服务端 / Folia / MySQL 外部实例 / 浏览器 UI**：本次修复通过了单元测试与编译验证，但未在真实 Spigot/Paper/Folia 服务器上实机运行，也未对 MySQL 外部实例或浏览器端做冒烟测试；发布前建议在测试服回归：Folia 延迟任务、找回密码并发、2FA 关闭、`/regdel`、GUI 确认窗口与 AuthMe 导入全链路。
