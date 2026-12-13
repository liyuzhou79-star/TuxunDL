# 安卓包体积设计卡（1.7.45）

承接 1.7.44 性能审计记账 C1/C4。铁律：只瘦身不改行为，geo 数据内容一字节不许变（解压后 SHA-256 与现行钉版一致才算数），分流注入顺序用户规则 > 国内直连 > 订阅规则不变。C2（BundleMRS 剔 asn 子集，兼容面收窄）需用户拍板，本批不做，记账保留。

## 实测基线（钉版 commit 9c863de0 的文件本机实测）

geo 三件套原始大小：geoip.metadb 8,447,557 B、geosite.dat 4,373,502 B、ASN.mmdb 9,076,527 B，合计 21,897,586 B。现行 APK 里 aapt 以 DEFLATE 压 assets，三件套占约 10.6 MB（gzip -9 实测合计 10,788,227 B，与 1.7.43 产物盘点吻合）。XZ -9 实测：geoip 2,153,912 B、geosite 834,476 B、ASN 3,409,120 B，合计 6,397,508 B。C1 预期省约 4.39 MB（10,788,227 − 6,397,508，产物实测为准）。

cn-direct 两份与 BundleMRS.7z 内文件逐字节相同（实测哈希）：service assets 的 geosite-cn.mrs（532,882 B）= BundleMRS 内 geo/geosite/cn.mrs，geoip-cn.mrs（24,825 B）= geo/geoip/cn.mrs。两份在 APK 里 DEFLATE 后约 554,610 B（gzip -9 实测 532,661 + 21,949；geosite-cn 本身是 zstd 流，压不动）。C4 预期省约 0.55 MB。

## C1：geo 三件套改 XZ 压缩存储

BundleMRS.7z 的解压路径在 mihomo 子模块的 Go 侧（rules/bundle），Kotlin 侧复用不了（要新加桥接口，与 A2 Go 轻量接口同类，单独验证），所以三件套在 Kotlin 侧用 XZ：

- 构建：downloadGeoFiles 下载钉版文件并验 SHA-256（口径不变），落点改构建目录；新增 compressGeoFiles 用 org.tukaani:xz（buildscript 依赖）以 LZMA2 最高压缩写成 app/src/main/assets/<name>.xz，BundleMRS.7z 仍原样进 assets。clean 同步清理 .xz。androidResources.noCompress 加 "xz"，避免 aapt 对已压缩数据再做无用 DEFLATE。
- 运行时：MainApplication.extractGeoFiles 对三件套改读 .xz 资产、XZInputStream 解压写临时文件，解压同时算 SHA-256，与钉版哈希（经 BuildConfig 字段从构建脚本同一份 geoFiles 表注入，不另抄一份）比对一致才 rename 落地；BundleMRS.7z 仍走原复制路径。临时文件 + rename + 失败保留旧目标 + 下次启动重试的既有语义（#82）原样保留；解压中被杀只留临时文件，目标不受影响，下次启动重做并清掉残留临时文件。
- 升级路径：clashDir 目标文件名不变，mtime 早于本次更新时间才重提取的判定不变；老版本已提取的三件套在覆盖升级后首次打开 App 时被新解压结果原子替换，内容逐字节相同。升级后不打开 App 直接磁贴/开机启动的尾巴与 1.7.44 A11 相同（用旧 geo 文件，内容本就相同，无实际差别）。
- 依赖：org.tukaani:xz 进 app 运行时（解压）与 buildscript（压缩），版本目录登记；verification-metadata 需重跑 GenerateAndroid 并提交新文件。

## C4：cn-direct 去重，改从 BundleMRS 抽取

- Go 侧（core/src/main/golang/native/config/process.go 的 patchCnDirectProviders）：providers/tuxundl-cn/ 下两份 .mrs 缺失或校验不过时，先用 mihomo 自带 bundle.Open 从 clashDir 的 BundleMRS.7z 抽 geo/geosite/cn.mrs、geo/geoip/cn.mrs 原子写到原位置，再走既有 validateCnMrsFile 校验与空 inline provider 降级。抽取失败与今天资产缺失时同等降级（CN 直连关、配置照常加载），不新增失败模式。BundleMRS.7z 本身是构建时钉哈希验过的，抽出内容可信度与今天随包资产相同；新鲜度用 BundleMRS 文件大小+修改时间的 sidecar 记录，BundleMRS 换版（覆盖升级重提取）后下次加载自动重抽，不拿旧数据冒充新版。
- Kotlin 侧：extractCnDirectAssets 不再读资产（资产删除），保留函数与调用点，改为只确保目录存在并返回 true，注入顺序与状态 sidecar 语义不变；真正的就位与校验在 Go 侧完成，失败降级口径与今天一致。
- 删除 service/src/main/assets/cn-direct/ 两份 .mrs。存量用户 providers/tuxundl-cn/ 里已有两份文件时直接沿用校验通过的那份，sidecar 缺失视为需刷新一次（从 BundleMRS 重抽覆盖，内容相同）。

## 顺手：zxing 直依赖删除

app 与 design 的 libs.zxing.core 直依赖核实无代码引用（QrDecode 走 ML Kit，扫码走 quickie-bundled 自带栈），删两处依赖行与版本目录条目；APK 收益预计 0（quickie 传递依赖仍在），只清账。CI 编译是最终核实：若有隐藏引用，编译红即恢复。

## 记账保留

- C2 BundleMRS 剔 asn 子集省约 4.3 MiB：兼容面收窄，需用户拍板。
- B4 探针降频、A2 Go 轻量接口、A8 首页 Column、A10 Baseline Profile：沿 1.7.44 记账。

## 真机待验

覆盖升级后首次打开连接正常（geo 解压落地）、规则模式国内直连照常（抖音等）、全新安装首次连接、清除数据后重连、老机型（armeabi-v7a）冷启动解压耗时体感、包体积与发布页附件大小核对。
