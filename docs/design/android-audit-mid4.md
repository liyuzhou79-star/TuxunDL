# 安卓审计中危第四批设计卡（1.7.33）

基线：main 03aa5e4a（1.7.32 收尾 + README/隐私政策文档）。范围：补扫中危 #176–#197（22 条）+ #71 订阅 source 加密残余，共 23 条。
用户令：Tor 先放着。本批无纯 Tor 条目；#195 的 Tor 入口守卫、#71 的 Tor 网桥（已在 1.7.28 加密）不碰，#195 只做非 Tor 部分（加密存储守卫 + CI lint），Tor 页守卫记账等用户再令。

## 分工（文件不重叠）

- A 棒 流量 #176–#182：TrafficSampler.kt / DailyTraffic.kt / MonthlyTraffic.kt（+ bridge_helper.c 如需）。
- B 棒 更新/磁贴/widget/util #183–#191：SelfUpdate.kt / UpdateCheck.kt / TileService.kt / TuxunWidgetProvider.kt / ProxyScheduler.kt / ScheduleReceiver.kt / SavedConnections.kt。
- C 棒 构建 #192–#197：settings.gradle.kts / build.gradle.kts / gradle/libs.versions.toml / .github/workflows/* / service/build.gradle.kts。
- D 棒 #71 source 加密：service data 层（Imported.kt / Pending.kt / ProfileProcessor / ProfileManager 等拉取路径）+ 备份兼容。
- 收尾（总控）：新字符串 7 语言、版号 1.7.33/107033、CHANGELOG ## 1.7.33（翻 1.7.32 与 1.7.30「已发布」）、release-notes-v1.7.33.md、盯 CI。

## 逐条修法

### A 流量
- #176 量化步长：#174 已改原始 int64 记账，先核实现状——记账/速率是否还走打包解码；残留走打包的路径（展示速率等）切原始值或窗口累计判定停滞，type0 编解码不一致一并修。已全修则汇报证据不改码。
- #177 迟到 tick 归属：onDeltas 按 tick 起止墙钟在小时/日/月边界按比例拆分（复用曲线摊分逻辑），连接时长同理。
- #178 跨进程覆盖：小部件速率已随 1.7.31 搬 ServiceStore（复核）；残余是延迟探测参数（测速地址/排序）读 :background 启动时旧缓存——每探前重读多进程存储或迁移。
- #179 被杀丢 60 秒：日/月 flush 间隔缩到 10 秒，或未落盘增量随 live 每 tick 持久化、重启先并入。选实现简单且不伤电的，写明。
- #180 清记录竞态复活：探测代次号，清除/reset 递增、append 校验；tmp 名带随机后缀。
- #181 原子写：tmp 写后 fd.sync() 再 rename + 同步目录；解析失败隔离坏文件（改名 .corrupt）并尝试 .bak 恢复，禁止零值覆盖；去掉原地截断回退。
- #182 采样器不重绑：onServiceDisconnected/unwrap 失败清 bound；bindService 返回 false 不置位、下一 tick 重试。

### B 更新/磁贴/widget/util
- #183 更新下载竞态：start() 同步置 Downloading；cancel disconnect + join 旧 job 后才许新下载（或唯一临时名）；验证/落盘前 ensureActive，写状态前确认仍是当前 job。
- #184 解析异常逃逸：parseListBody/pickAsset 全程收敛 FetchOutcome.Error(Parse)；runCheck try-finally 复位 checking。
- #185 检查并发覆盖：检查序号，只许最新启动份写状态/落盘；peek 在 checking 时不回填。
- #186 磁贴锁：onClick 判 isLocked 走 unlockAndRun；应用锁开启且锁定时拒绝（或拉解锁页，二选一写明）。
- #187 小部件过期：服务侧启停/进黑洞时 requestUpdate（广播或直调，选不引入新权限的）；可加 30 分钟 updatePeriod 兜底。
- #188 调度同分钟丢事件：execute 时把已到期未执行事件按序补跑；reschedule 前 reconcile 全部规则应然状态。
- #189 restoreNight：确认撤销成功后才清标志，失败保留等下次 reconcile；settingsChanged launch 加 catch。
- #190 goAsync 超时：广播里先 reschedule 再干活，或转交前台服务；goAsync 只做短活，绑定等待移出广播。
- #191 SavedConnections：tmp+rename 原子写；解析失败保留原文件并报错、禁止随后覆盖；条数上限 + readText 大小上限。

### C 构建
- #192 依赖校验：安卓生成 verification-metadata（strict）——注意本地无 Gradle，靠 CI workflow 生成或手写？先核 desktop 的 generate-verification-metadata.yaml 能否扩到安卓；去掉 mavenLocal；raw 仓库钉 commit（查 MetaCubeX/maven-backup 当前 commit 并钉 SHA 路径，若插件坐标解析不支持则写明替代）。做不到的部分如实记账，不许假装。
- #193 release 静默 debug 签名：缺签名配置直接抛错；build-debug workflow 改用 debug 构建类型或改名并注明产物签名身份。注意别弄红现有 CI（build-debug 靠回落跑）——改法须让 build-debug 仍绿。
- #194 action 钉 SHA：第三方 action 全钉 commit SHA（经 GitHub API 查 tag 对应 SHA）；各 workflow 显式最小 permissions。签名/发布拆 job 若风险大可只做钉 SHA + permissions，拆 job 记账。
- #195 minSdk/lint：CI 加 lint（NewApi error 起步，先看会不会大面积红——红了就收敛到能过的配置并记账）；加密存储入口 SDK_INT>=23 守卫核查（Age 已声明边界）；Tor 页守卫按用户令跳过记账。不抬 minSdk（等用户拍板）。
- #196 security-crypto：升 1.1.0 正式版脱离 alpha，核 API 兼容与存量 keyset 读取；大迁移（Keystore 直用）记账不做。
- #197 工具链：compileSdk 与 targetSdk 解耦（compileSdk 独立写当前值）；升 compileSdk 36 前先核 AGP 8.8 是否支持，不支持就只解耦记账。targetSdk 不动。

### D #71 source 加密
- 现状：订阅 source（链接含 token）在 Room Imported/Pending 明文列；config.yaml 节点密码明文（难以加密，隐私说明已写边界，1.7.28 更多隐私页有说明）；Tor 网桥已加密（1.7.28）；恢复码/应用锁哈希在 UiStore（1.7.31 后主进程独写）。
- 设计：source 列改存密文（与 Age 密钥同一 EncryptedSharedPreferences 体系或 Keystore AES-GCM，选与现有 AgeKeyStore 一致的）；实体层加解密收敛一处，ProfileProcessor/ProfileManager 拉取路径拿到明文；旧明文数据首次读时迁移加密（标记前缀区分明密文，迁移失败不丢数据）；备份导出仍导出明文 source（备份本身可加密，兼容旧备份导入明文）；API 21/22 无加密存储时保持明文（已声明边界，写明）。
- 风险：拉取/更新/备份/恢复/走势图按 source 匹配（1.7.30 traffic_history 按 source 匹配合并）全要拿到明文，漏一处即功能坏；迁移中途被杀不能丢订阅。逐调用点清单写进汇报。

## 影响面
- 新字符串：预计少量（磁贴锁定提示、收藏损坏提示等），收尾统一加 7 语言。
- 行为变化：磁贴锁屏点按需解锁；更新取消后不再弹安装器；构建缺签名直接失败。
- 真机待验：见总控汇报清单。
