# 审计高危第四批：密钥与备份（1.7.10）

来源：`~/workspace/your_files/TuxunDL-1.7.3-代码检查表.md` #20、#21、#12（高危）。
现状核对：2026-12-05 在 main（1.7.9，6fe4b9e）上逐条重读，3 条全部属实、行号以现状为准（审计表按 1.7.3 写的行号已漂移，见下）。
范围：只动这 3 条相关的代码，不加新功能，不动付费墙／引导／双变体，不动中低条目，不动 #21 以外的加密存储（付费墙 `paidUnlocked` 的加密迁移见 #21 末尾，明确不在本批）。

## 先定死的三个结论

1. **#20 备份：`allowBackup` 直接改 `false`，不走 exclude 清单**（理由见 #20 节；`full_backup_content.xml` 随之删除，不留死文件）。
2. **#21 加密存储：只迁 Age 密钥，只用 `EncryptedSharedPreferences`**，不用 SQLCipher（理由见 #21 节）；`source`（订阅链接）留在 Room 明文，靠 #20（不再上云）＋#12（不再打印）兜底，这是写明的残留边界，不是疏忽。
3. **#12 脱敏：统一规则是“用户可见处最多只显示 `scheme://host/…`”**；二维码那处没有“脱敏后仍可用”的做法——分享二维码整项移除（理由见 #12 节）。

三条之间没有落地顺序依赖，可以同版一起做；但 #21 的迁移必须在 #20 的 `allowBackup=false` 同版生效的前提下才完整（否则旧版备份文件里仍有明文 Age 密钥在流通——那是用户旧版已产生的备份，本版管不了，卡里写明）。

## UI／交互

用户能感知到的变化（release notes 口径）：

- 以前：换手机登录同账号，谷歌云备份会把订阅链接、节点密码、Age 密钥、应用锁哈希、私人 Tor 网桥一起恢复过来（#20）；现在：云备份整个关掉，换手机用 App 内自己的备份文件迁移（设置 → 备份与恢复，早就有的功能），Age 密钥按老规矩要重新填一次（应用内备份从来不导出 Age 密钥，见 #21 节）。
- 以前：Age 密钥以明文存在数据库里（#21）；现在：存在加密存储里。正常用毫无变化；只有一种情况用户会注意到——手机的密钥库被清掉（比如锁屏方式被移除）导致加密存储读不出来时，带 Age 密钥的订阅会像“没填密钥”一样更新失败，报错里只显示订阅的 host，用户去订阅编辑页把密钥重新填一次就好。
- 以前：订阅链接非法／拉取失败时，报错、通知里会出现完整订阅链接（含 token），订阅页还有个“分享二维码”会把完整链接编进二维码（#12）；现在：所有这些地方最多只显示 `https://example.com/…` 这种样子，token 再也不会出现在屏幕、通知和日志里；分享二维码入口没有了（它要么泄露完整链接、要么扫出来是个没法用的残链接，两种都不对）。

交互与动画：不新增动效、不新增提示样式。脱敏后的报错复用现有的 snackbar／通知（文案只变内容，不变样式）；二维码入口移除后订阅页的菜单少一项，不补替代入口。

## #20 — 云备份把密码也备上去：allowBackup 改 false

现状（`app/src/main/AndroidManifest.xml:49,51`、`app/src/main/res/xml/full_backup_content.xml:3-17`，审计表写的 `:49`／`:3-16`，文件实际到 17 行）：

- `android:allowBackup="true"`，`fullBackupContent="@xml/full_backup_content"`。全仓没有 `dataExtractionRules`，没有别的备份配置。
- `full_backup_content.xml` 的实际包含清单（逐行读过）：
  - `sharedpref "."`——**全部** SharedPreferences 文件，逐个核过，含密钥的文件是：
    - `"ui"`（`UiStore.kt:503`，`PREFERENCE_NAME = "ui"`）：`appLockSalt`（`:427`）、`appLockHash`（`:433`，加盐 SHA-256）、`paidUnlocked`（`:469`）、`paidOrderHash`（`:484`）、`pendingOrderCode`（`:497`，订单号本身）——应用锁哈希＋付费解锁标志都在里面；
    - `"tor_local_store"`（`TorLocalStore.kt:46`，`PREFS = "tor_local_store"`）：`bridges`（`:48`）——用户自己贴的私人 Tor 网桥行，文件头注释（`:40-44`）自己就写了“桥地址敏感、只留本机、绝不外传”，云备份正在外传；
    - 其余三个无密钥：`"service"`（`PreferenceProvider.kt:15`，`ServiceStore`：当前订阅 UUID、代理模式、分流包名等，无密码无 token）、`"app"`（`AppStore.kt:20`，只有 `updated_at`）、`"tips"`（`TipsStore.kt:27`，打赏提示开关）、`"update_check"`（`UpdateCheck.kt:161,629`，更新检查缓存）。
  - `database "."`——整个 Room 数据库，文件名 `"profiles"`（`Database.kt:38`）：`imported`／`pending` 两表，每行都有 `source`（完整订阅链接，含 token）和 `ageSecretKey`（见 #21）。
  - `file "imported"`、`file "pending"`——`filesDir/imported`、`filesDir/pending`（`service/.../util/Files.kt:6-10`），里面是每个订阅的 `config.yaml`（完整 Clash 配置，含全部节点密码）＋`providers/`。
  - `file "clash/override.json"`——Clash 持久 override 补丁（Go 侧 `core/src/main/golang/native/config/override.go:22-23,50`，`WriteOverride` 写整个补丁 JSON）。读过写入内容：模式、Tor 出口标记这类开关补丁，**不含密码和 token**，是清单里唯一无害的文件。
  - 没在清单里、因而本来就不备份：`filesDir/processing`（`Files.kt:12`，临时处理目录），不用管。

修法（定死，改 false，不走 exclude）：

- `AndroidManifest.xml`：`android:allowBackup="true"` 改 `"false"`，删掉 `android:fullBackupContent="@xml/full_backup_content"` 这一行。
- 删除 `app/src/main/res/xml/full_backup_content.xml`——不留死文件，避免以后有人以为备份还在配。
- 不选 exclude 清单的理由（逐项核过才定的，不是图省事）：
  1. Android 的备份规则只能按文件 exclude，不能按 key exclude；外观设置和密钥在同一个 `"ui"` 文件里（主题、卡片开关和 `appLockHash`、`paidUnlocked` 同文件），exclude `"ui"` 就等于外观设置也不恢复——exclude 清单保不住真正想保的东西；
  2. exclude 后还剩的 `"app"`／`"tips"`／`"update_check"`／`"service"`／`clash/override.json` 都是“丢了也不心疼、恢复了也没多大用”的东西（更新检查时间戳、打赏提示开关、服务开关），为它们留着整套云备份不值；
  3. exclude 清单是“默认全备、逐个拉黑”，以后每新增一个 SharedPreferences 文件或数据目录都要记得来这里补 exclude，漏一次就又是一条 #20；`allowBackup=false` 是“默认不备”，新文件天然安全。

接受的代价（写明，不藏着）：

- 云备份恢复整个没了：换手机后主题、卡片顺序、服务开关这些都要重设一次。迁移路径是 App 内自己的备份（设置 → 备份与恢复，走系统文件选择器导出 `.json`，用户自己选放哪）：`Backup.kt` 的文件头注释和 `buildBackupJson()` 已核实——导出内容是订阅（`source` 含链接，文件里带警告）、自定义规则／DNS、收藏节点、外观与服务设置，**Age 密钥从来不导出**，恢复后带 Age 密钥的订阅要用户重新填一次（这是既有行为，本批不改）。
- `paidUnlocked`／`trialUntilMillis` 也不再随云恢复：付费用户换手机后要走已有的订单复核流程（`pendingOrderCode`＋下次打开 App 再查，`PaywallOrders.kt`）；试用期是按设备算的，本来就不该跟着账号走。以上是 `allowBackup=false` 的直接后果，1.7.10 的 release notes 里要写一句，免得用户以为是 bug。

## #21 — Age 密钥明文存 Room：迁到 EncryptedSharedPreferences（大项）

现状（审计表写的 `Imported.kt:22`、`Pending.kt:22`、`Database.kt:14-17`，三处行号都没漂移）：

- `Imported.ageSecretKey`（`service/.../data/Imported.kt:22`）、`Pending.ageSecretKey`（`Pending.kt:22`），都是 `String? = null` 的 Room 列；`Database` 是 `version = 2`（`Database.kt:15`），实体就是 `Imported`／`Pending`／`Selection` 三张表，数据库文件名 `"profiles"`（`:38`），建库用 `Room.databaseBuilder(...).addMigrations(*MIGRATIONS)`（`:34-40`）；已有的迁移先例是 `MIGRATION_1_2`（`migrations/Migrations.kt:7-12`，1→2 加了这两列 `ageSecretKey TEXT`）。
- 全仓搜过：**没有 SQLCipher、没有 EncryptedSharedPreferences、没有任何 KeyStore 用法**——审计表这句属实，唯一的提及是 `UiStore.kt:463-466` 的注释（付费墙 `paidUnlocked` 明文存、加密存储“移到第二个版本做”，见本节末尾）。
- Age 密钥的全部读写点（全仓搜 `ageSecretKey` 逐个核过）：
  - 写：`ProfileManager.create()`（`:36-63`，新建 Pending 行）、`patch()`（`:91-129`，改 Pending 行或从 Imported 克隆出 Pending 行）、`clone()`（`:65-89`，复制 Imported 行到新 Pending 行）；
  - 读并拼进内存模型：`ProfileManager.resolveProfile()`（`:189-215`，`pending` 优先于 `imported`，`:206`）；
  - 读并交给核心解密：`ProfileProcessor.apply()`（`:48`，`Clash.setAgeSecretKey(...)`）、`update()`（`:108`，同款）、`ConfigurationModule.kt:76`（加载配置时 `active.ageSecretKey`）；
  - 复制：`Picker.cloneToPending()`（`document/Picker.kt:138`，把 Imported 行的 key 抄到新 Pending 行）；
  - 界面：`PropertiesScreen.kt:148,205-214` 和 `PropertiesDesign.kt:126-136`（订阅编辑页的密钥输入框，读 `profile.ageSecretKey` 显示、改了就 `profile.copy(ageSecretKey = ...)` 调 `patch()`）。
- 两个边界（先说明白，免得实现时误以为加密了就万事大吉）：
  - `Profile` 模型是 `Parcelable`（`service/.../model/Profile.kt:28`，`ageSecretKey` 是其中一个字段），经 `IProfileManager` 跨 Binder 在应用进程和服务进程之间传——**内存里、Binder 上，密钥一直是明文**，本批只管“落盘加密”，不管内存形态；
  - 应用内备份 `Backup.kt` 已核实：文件头注释写明“Age 密钥永不导出”，`buildBackupJson()` 的 profiles 节只写 `name/type/source/interval/active`，恢复时重建的订阅本来就没有密钥——本批不用碰 `Backup.kt`。

选型（定死，读码后定的，不抄审计表建议）：

- **用 `EncryptedSharedPreferences`，不用 SQLCipher。** 理由：
  1. 审计表的最低要求就是“至少把 Age 密钥从 Room 挪到加密存储”——迁一个字段，没必要把整库加密；
  2. SQLCipher 要给整库配口令，口令本身还得找个地方存（最后还是落到 Keystore 里包一层随机口令），等于把同一个 Keystore 依赖绕一圈再回来，还多一个 native 库的体积和 `SupportFactory` 的接线；本项目对包体积一直有守门意识（见 1.7.5 的 R8 strip 教训），不为一个字段背整库加密；
  3. `EncryptedSharedPreferences`（`androidx.security:security-crypto`，`AES256_GCM`＋Keystore 里的 `MasterKey`）是这个场景的标准件：一个文件、按 key 取值，正好匹配“每个订阅一个密钥”的形状。
- 依赖：`gradle/libs.versions.toml` 加 `security-crypto = "1.1.0-alpha06"`（仓库现行 `room = "2.4.2"`，见 `libs.versions.toml:17`；`security-crypto` 现在全仓没有，版本由实现者在 CI 里核对能解析），`service/build.gradle.kts` 加 `implementation(libs.androidx.security.crypto)`——**只加到 `:service` 模块**，Age 密钥的读写全在 service 侧（见上读写点清单；`app` 模块全仓搜过，没有任何地方直读 `ImportedDao`／`PendingDao`／`Database.database`，订阅一律走 Binder 的 `IProfileManager`），不要扩到别的模块。

迁移方案（定死，按步执行，含失败回退）：

- **存的形状**：新建一个 `EncryptedSharedPreferences` 文件，文件名定死为 `"age_keys"`；key 是订阅的 UUID 字符串（`uuid.toString()`，与 `imported/`／`pending/` 下的目录名同一格式），value 是 Age 密钥原文。`imported` 和 `pending` 两表共用这一个文件（同一个订阅在两表里是同一个 UUID，不会撞）。
- **Room 版本 2→3**：`Database.kt` 的 `version` 改 3；`Migrations.kt` 加 `MIGRATION_2_3`，按 `MIGRATION_1_2` 的同款手写 `Migration(2, 3)`。**注意：`Migration.migrate()` 里没有 `Context`，值迁移不能写在 SQL 迁移里**——SQL 迁移只负责 schema，本批 schema 其实不用变（`ageSecretKey` 列保留、仍是 nullable），`MIGRATION_2_3` 的 `migrate()` 可以是空实现（只走版本号，告诉 Room“2→3 不用动表结构”）。值的搬运在下面一步做。
- **值迁移（一次性的搬运器，跑在 `:service` 模块）**：Room 打开后（`ProfileManager` 初始化路径，IO 线程，已有 `Global.launch(Dispatchers.IO)` 的先例见 `Database.kt` 的 `init` 块）跑一次 `AgeKeyMigration.run(context)`，幂等，步骤定死：
  1. 先判断：加密文件里有保留 key `"__migrated_v3" = "1"` 就直接返回（已迁过）；API < 23（见下）直接返回，不留标记；
  2. 读两表全部 `ageSecretKey` 非空的行（`ImportedDao.queryAllUUIDs()`＋`PendingDao.queryAllUUIDs()` 逐个 `queryByUUID`，DAO 现状只有按 UUID 查，没有批量查 key 的接口，不新增 DAO 方法）；
  3. **全部写进加密存储先，全部成功了才往下走**——任何一个写失败就地停住，Room 里一个字都不动、不留标记，下次启动重跑（原子性按“整批”算，不搞“迁一半、剩一半”的中间态）；
  4. 两表 `UPDATE imported SET ageSecretKey = NULL`／`UPDATE pending SET ageSecretKey = NULL`（直接 SQL，不走实体 `copy()`，免得 `resolveProfile` 之类的读路径中途插进来）；
  5. 尽力 `VACUUM` 一次（把刚腾出来的明文页从库文件里清掉；失败只记日志、不报错——清不掉的残留只在设备本地，且数据库已随 #20 不再上云）；
  6. 写标记 `"__migrated_v3" = "1"`，结束。
- **失败回退（定死）**：
  - 迁移中途任何一步失败：Room 原值原样保留（第 4 步之前没动过 Room），下次启动重跑；用户毫无感知，老版本行为继续。
  - 设备刚重启还没解锁、Keystore 暂时不可用时：加密存储打不开，迁移跳过（不留标记，下次启动再试），已存的密钥读不到——此时带 Age 密钥的订阅按“没填密钥”处理（走现有拉取失败路径，报错已按 #12 脱敏），**不许崩、不许把 Room 的 NULL 误读成“用户删了密钥”**。
  - 密钥库被清掉（用户移除锁屏等）导致以后都读不出来：同上，读不到当没填；恢复办法只有一个——用户去订阅编辑页重新填密钥（`PropertiesScreen` 那个输入框本来就有）。不许为此做“从哪恢复密钥”的旁门（没有备份可恢复，`Backup.kt` 从来不导出它）。
- **API 级别门（定死）**：`EncryptedSharedPreferences` 要求 API 23+，本项目 `minSdk = 21`（根 `build.gradle.kts:85`，`targetSdk = 35`）。API 21／22 的设备：**不迁移、不加密，Age 密钥继续留在 Room 列里（就是现在的行为），记一次日志**。不为这两级 API 另写一套手搓加密。把 `minSdk` 提到 23 能彻底关掉这个口子，但那是“影响老设备用户能不能装”的产品决定，**不在本批做**，等他一句话。
- **读写路径的改动点（定死，逐个列出，不许漏）**：
  - `ProfileManager.create()`／`patch()`／`clone()`：密钥不再写 Room 列（写 `null`），改写加密存储（`patch(uuid, ..., ageSecretKey = null)` 即“用户清空了密钥”时删掉加密存储里那一项）；
  - `ProfileManager.resolveProfile()`：`ageSecretKey` 改从加密存储按 UUID 取（`pending` 优先于 `imported` 的顺序不变——同一个 UUID 在两表里不会各有一份不同的 key，取一次就行）；
  - `ProfileProcessor.apply()`（`:48`）／`update()`（`:108`）：`snapshot` 是直接读的 `Pending`／`Imported` 行，`snapshot.ageSecretKey` 迁移后永远是 `null`——**这两个点必须改成按 `snapshot.uuid` 去加密存储取**，否则迁移一落地、解密就静默失效（这是本批最容易漏的接线，1.7.7 的教训：功能要在调用方真的传值才算落地）；
  - `ConfigurationModule.kt:76`：`active` 是 `resolveProfile()` 拼出来的 `Profile`，`resolveProfile` 改了这里自动跟着对，不另动；
  - `Picker.cloneToPending()`（`:138`）：不再从 `imported.ageSecretKey` 抄 Room 列——同一个 UUID，加密存储里那一项本来就还在，**什么都不用抄**，删掉这一行赋值；
  - `ProfileProcessor.delete()`（`:164-179`）：删订阅时**同时删掉加密存储里该 UUID 的项**，不留孤儿密钥；`release()`（`:181-189`）只删 Pending 行、不删 Imported 行，**不许删密钥**（同一个 UUID 的订阅还在）。
- **不在本批**：`UiStore.kt:463-466` 注释里说的 `paidUnlocked` 迁加密存储——那是 TCPay 的第二期，本批的加密存储 helper 可以给它复用，但**本批不动 `paidUnlocked`**；`source`（订阅链接）继续明文存 Room（见文首结论 2）。

## #12 — 订阅链接明文出现在报错／通知／二维码里

现状（四处全在，行号有漂移）：

- **#12-1 `ProfileProcessor.kt:213-216`**（审计表写 213-214）：`Pending.enforceFieldValid()` 里 `throw IllegalArgumentException("Unsupported url $source")`——完整订阅链接直接拼进异常信息。`enforceFieldValid()` 只在 `apply()`（`:37`）里调一次；异常一路抛回 `PropertiesActivity` 的 `commit()`（`PropertiesActivity.kt:117-121`），在 `:136-139` 的 `catch` 里 `e.message ?: e.toString()` 原样显示在 snackbar 上。属实。
- **#12-2 `core/src/main/golang/native/config/fetch.go:72`**（行号没漂移）：`fetch()` 里 `err = fmt.Errorf("unsupported scheme %s of %s", url.Scheme, url)`——完整 URL 进了 Go 的 error。回 Java 的链已逐段核过：`config.go:27-33`（`fetchAndValid` → `marshalString(err)`）→ `Clash.kt:161-163`（`completeExceptionally(ClashException(error))`）→ 两处用户可见的汇：
  - 后台定时更新：`ProfileWorker.run()` 的 `catch`（`ProfileWorker.kt:94`）调 `failed(uuid, name, e.message)`，`failed()`（`:185-200`）把 `format_update_failure`（`更新 %1$s: %2$s`）写进通知正文（含 `BigTextStyle` 全文）**并** `sendProfileUpdateFailed(uuid, reason)` 发广播 → `ProfilesActivity.onProfileUpdateFailed()`（`:228`）在 `:247` 的 snackbar 里 `toast_profile_updated_failed(name, reason)` 再显示一次——**通知和 snackbar 各漏一次**；
  - 手动保存订阅：同一串 error 经 `ProfileManager.commit()` 回到 `PropertiesActivity.kt:136-139` 的 snackbar（与 #12-1 同一个汇）。
- **#12-3 `PropertiesActivity.kt:136-139`**（审计表写 :137）：`catch (e: Exception)` 里 `showSnackbar(message = e.message ?: e.toString())`——这是 #12-1 和 #12-2 的共同显示汇，本身不是构造点；修法在构造点＋下面定的 scrubber，不改这个 catch 的形状。
- **#12-4 `ProfilesActivity.kt:182-205`**（审计表写 :186）：`showProfileQrCode()` 里 `QRCodeWriter().encode(profile.source, ...)`（`:186-189`）——**完整订阅链接（含 token）直接编进二维码**，`uiState.qrBitmap` 展示出来，任何人扫一下就等于拿到了订阅。入口在 `ProfilesScreen.kt:438-441`（已导入的 Url 订阅行里的“分享二维码”按钮，`ProfilesDesign.Request.ShareQrCode`，`ProfilesDesign.kt:37,149-150`，`ProfilesActivity.kt:135` 接请求）。属实。
- 顺带核实、**不是泄露**的两处（写明，免得实现时误伤）：
  - 拉取进度文案已经是 host：`fetch.go:166` 的 `FetchConfiguration` 状态里 `Args: []string{url.Host}`，`PropertiesActivity.applyStatus()` 的“正在从 %s 下载配置文件”显示的本来就是 host，不用动；
  - 订阅编辑页的链接输入框（`PropertiesScreen.kt:139,193`、`PropertiesDesign.kt:111`）显示完整链接——那是用户自己填的、正在编辑的内容，不是报错／通知／二维码，保持不动。

修法（定死，统一规则＋构造点＋兜底 scrubber＋二维码移除）：

- **统一规则：任何用户可见的地方（报错、日志、通知、snackbar、广播 reason），订阅链接最多只显示 `scheme://host/…`——scheme＋host＋字面 `"/…"`，path、query、fragment、userinfo 一律不出现。** 拿不到 host 时（比如 `content://` 链接）只显示 scheme，例如 `content://…`；连 scheme 都拿不到时显示 `"(链接已隐藏)"`（中文）——不许回落到显示原文。
- **构造点（两个，各改一行，从源头就不产生完整链接）**：
  1. `ProfileProcessor.enforceFieldValid()`：`"Unsupported url $source"` 改成 `"Unsupported url scheme: $scheme"`（`$scheme` 是这函数开头已算好的 `Uri.parse(source)?.scheme?.lowercase(...)`，只吐 scheme 名，不含 host 也不含 path；`content` 本来就是合法 scheme，不会走到这里）。
  2. `fetch.go:72`：`fmt.Errorf("unsupported scheme %s of %s", url.Scheme, url)` 改成 `fmt.Errorf("unsupported scheme %s of %s", url.Scheme, url.Host)`（`url` 已是 `*U.URL`，`Host` 字段现成）。
- **兜底 scrubber（必须有，只修构造点不够）**：`openUrl()`（`fetch.go:41-49`）把 HTTP 层的 error 原样返回，而 Go 的 HTTP error 文本里可能自带完整 URL（例如 `Get "https://host/path?token=...": dial tcp ...`）——构造点修了也盖不住这一路。所以在 Java 侧加一个统一的脱敏函数（放 `:service` 模块，`ProfileWorker` 和 `PropertiesActivity` 都能调到的位置，名字实现时定，行为定死）：把消息里的 `https?://` 开头的 URL 子串统一替换成 `scheme://host/…`（正则只认 `scheme://` 到下一个空白／引号为止，`Uri.parse` 取 host；解析失败的整段替换成 `"(链接已隐藏)"`）。调用点定死两处：`ProfileWorker.run()` 的 `catch`（`:94`，`failed()` 的 reason 入口，通知＋广播一次全盖住）、`PropertiesActivity.kt:136-139` 的 `catch`（snackbar 入口）。日志里打印同一串异常信息时（`ConfigurationModule.kt:126` 的 `Log.e` 等）受益于同一串已脱敏的文本，不另加调用点。
- **二维码（定死：整项移除，不留“脱敏二维码”）**：删 `ProfilesActivity.showProfileQrCode()`（`:182-205`）＋`ProfilesScreen.kt:438-441` 的“分享二维码”按钮＋`ProfilesDesign.Request.ShareQrCode`（`ProfilesDesign.kt:37`）及其发送点（`:149-150`）＋`ProfilesActivity.kt:135` 的接请求分支。理由：二维码的用途就是让别的设备扫一下直接导入订阅——能导入就必须含完整 token 链接；按统一规则脱敏后编进去，扫出来是个打不开的残链接，是个坏功能；留着完整链接是审计点名的泄露。两头都不对，所以移除，不留开关。附带：`share_qr_code`／`qr_code_generation_failed` 两个字符串随之不用——`values/` 和 `values-zh/` 里的删掉，其余语言文件里的残留不管（无害的未用字符串，后续清理时顺手删）。
- **不动的**：扫码导入订阅（`NewProfileActivity` 的 `ScanQRCode`，是“扫别人的码加订阅”的反方向）、付费墙的订单二维码（`PaywallOrders.paywallQrBitmap()`，编的是订单号不是订阅链接）——这两处与 #12 无关。

## 实现后自查清单

- [ ] `AndroidManifest.xml`：`allowBackup="false"`，无 `fullBackupContent` 属性；`full_backup_content.xml` 文件已删（不是只改内容）。
- [ ] 全仓搜 `allowBackup`／`fullBackupContent`，除 Manifest 里那一行 `false` 外无残留。
- [ ] `#21`：`security-crypto` 只在 `:service` 的依赖里；`EncryptedSharedPreferences` 文件名 `"age_keys"`；Room 版本 3，`MIGRATION_2_3` 在 `MIGRATIONS` 里；迁移器幂等（标记 `"__migrated_v3"`）、失败不 NULL 旧值、下次启动重跑；API 21／22 直接跳过。
- [ ] `#21` 接线逐点对过：`create`／`patch`／`clone` 写加密存储不写 Room 列；`resolveProfile` 从加密存储取；`ProfileProcessor.apply()`（`:48`）／`update()`（`:108`）按 UUID 取密钥（不是 `snapshot.ageSecretKey`）；`Picker.cloneToPending()` 不再抄列；`delete()` 删加密项、`release()` 不删；`patch(ageSecretKey = null)` 删加密项。
- [ ] `#21` 回退演练过（读码确认，不用真机也能对）：迁移中途失败 → Room 原值还在、标记未写；Keystore 不可用 → 当没填密钥、不崩；Keystore 被清 → 用户重填密钥能恢复。
- [ ] `#12`：`enforceFieldValid` 只吐 scheme；`fetch.go:72` 只吐 `url.Host`；scrubber 在 `ProfileWorker.run()` 的 catch 和 `PropertiesActivity` 的 catch 两处都接上；全仓搜 `profile.source`／`source` 进 `Snackbar`／`Notification`／`Log.e` 的新调用为 0。
- [ ] `#12`：二维码入口全删（按钮＋`showProfileQrCode`＋`Request.ShareQrCode`＋接请求分支）；扫码导入和订单二维码还在。
- [ ] `#12`：`fetch.go:166` 的 `FetchConfiguration` 仍是 `url.Host`（没被顺手改坏）；订阅编辑页的链接输入框还能正常显示／编辑完整链接。
- [ ] 重读所有改动区、括号平衡、接线核对（对照本文逐条）；本地 Gradle daemon 起不来，构建验证靠 CI。
