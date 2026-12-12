# security-crypto 删除步（1.7.43）设计卡

## 背景
- 1.7.41：AgeKeyStore 新写迁 Keystore AES-GCM（`age_keys_v2`，`enc:v1:`），旧 EncryptedSharedPreferences 文件 `age_keys` 双读排水，依赖因排水读旧库保留。
- 1.7.42：TorLocalStore 同法迁（`tor_bridges_v2`），旧 `tor_bridges_encrypted` 双读排水，依赖仍保留。
- 本版（1.7.43）：两处存量已有一整版排水窗口，整件删除旧组件。

## 删除清单（逐项核对过远端 main 2885abd4）
1. 依赖：`service/build.gradle.kts` 的 `implementation(libs.androidx.security.crypto)` 整行（含上方迁移注释）；`gradle/libs.versions.toml` 的 `security-crypto` 版本行与 `androidx-security-crypto` 库行（含注释）。
2. overrideLibrary 两处：`app/src/main/AndroidManifest.xml` 的 uses-sdk 行只去掉 `androidx.security.crypto`（`org.torproject.jni, go.IPtProxy.gojni` 保留，Tor 仍需）；`service/src/main/AndroidManifest.xml` 的 uses-sdk 行连同注释整段删（该模块再无 minSdk 23 声明库）。
3. Age 旧店读者（AgeKeyStore.kt）：删 `EncryptedSharedPreferences`/`MasterKey` import、`openLegacy`/`LegacyOpen`/`removeLegacyEntryLocked`/`migrateLegacy`/`migrateLegacyLocked`/`migrateEntryLocked`/`legacyDrained`/`FILE_NAME`；`readLocked` 只读新店（无条目=Empty，墓碑=Empty，解密失败=Unreadable）；`put`/`deleteLocked` 只动新店（删除直接 remove，不再需要墓碑防复活——但存量墓碑值读时仍认作 Empty，不清理不误读）；`isMigrated` 只看新店 marker；`AgeKeyMigration` 删 `migrateLegacy` 调用与相关注释。
4. Tor 旧店读者（TorLocalStore.kt）：删反射打开旧 ESP 的 `legacyPrefs()` 及 `legacyPrefs`/`legacyUnavailable`/`legacyDrained` 字段、`ENCRYPTED_PREFS` 常量、`java.io.File` import；`loadBridgesLocked` 保留新店读 + 明文遗留（pre-1.7.28 普通 prefs）排水——明文排水不依赖旧组件，保留不删；`saveBridges` 删旧店清理行，明文清理与新店 stale 清理保留。

## 不动
- 新店格式、Keystore 别名、API 21/22 边界（Age 密钥留 Room 列、Tor 桥接明文 prefs）、Keystore 不可用时的既有回落口径、UI 样子。
- 明文遗留排水（Tor pre-1.7.28、Age Room 列搬运）全部保留。

## 跳版尾巴（如实写进 release-notes + CHANGELOG，醒目）
- 从 1.7.40 及以前直升 1.7.43：旧 ESP 里的 Age 密钥与 Tor 桥接读不出（本版已无旧组件）。请先升 1.7.41 或 1.7.42 打开一次 App（自动排水到新存储）再升本版。
- 已在 1.7.41/1.7.42 打开过 App 的用户不受影响；全新安装不受影响。

## verification-metadata
- 删依赖后重跑 generate-verification-metadata 的 GenerateAndroid job，审 diff（应只少 security-crypto 及其独占传递依赖如 tink），提交新 `gradle/verification-metadata.xml`。CI 校验开启状态下绿才算完。

## 验证
- 全仓 grep 无 `androidx.security.crypto` / `EncryptedSharedPreferences` / `MasterKey` 残留（历史文档/CHANGELOG 除外）。
- CI 三路绿（Build Debug 含 lint NewApi、Pre-Release、Publish）。
- 真机待验：1.7.42 覆盖装后 Age 密钥订阅照常拉取、Tor 桥接还在能连、新增/删除桥接重启还在、清除 Age 密钥不复活。
