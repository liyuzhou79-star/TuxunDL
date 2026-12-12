# 安卓审计低危第三批设计卡（1.7.38）

基线：main c666cea8（1.7.37 节点页模式同步代码已落地；本批避开节点页相关文件）。
范围：审计表 #207–#235 共 29 条 + 附带 PairInputDialog 不可滚动（低危第二批发现的同款）。
铁律：只修毛病，不改已定型样子（组件长相/布局/样式不动；widget 尺寸声明与 maxLines 属防裁切修复，不改视觉设计）。
记账跳过：Tor #116–#122（用户令）；改样子 #108/#131/#132/#135/#156/#158（等用户点头）。

## A 棒：更新链（#207 #208 #209 #210 #211 #213 #214 #215）
文件：SelfUpdate.kt、UpdateCheck.kt、UpdateScreen.kt（及必要字符串 7 语言）。
- #207 校验绑定 longVersionCode>已装且 versionName 与 info.version 一致；签名比对纳入 signingCertificateHistory。
- #208 扫完整列表取版本号最大者；窗口挤出也走 Atom 兜底。
- #209 资产候选先过滤 .apk；变体回退仅全列表无变体标记时启用；legacy 带变体。
- #210 启动/下载前清旧版本与残留 .part；Range 续传或复用已校验文件；Ready 落盘恢复。
- #211 install 前复核文件与签名、runCatching 失败回落；Ready 点击先查 canInstall；自动拉起只限本次会话刚下载完成。
- #213 版本段解析后缀/超大段不按 0 误判；能比 versionCode 时同时比。
- #214 304 回放解析失败清缓存无条件重拉一次；304 无缓存体按网络错误重试。
- #215 限长读取（Content-Length 预判+流式上限）；ETag/body 缓存改文件不放 SharedPreferences。

## B 棒：QR/磁贴/widget/弹窗（#212 #216 #217 #218 #219 #220 #230 + PairInputDialog）
文件：QrDecode.kt、TileService.kt、widget xml/layout/provider、PairInputDialog 所在文件（及必要字符串 7 语言）。
- #212 client use/finally 关闭、原图回收、遍历取第一条非空 rawValue。
- #216 ImageDecoder setTargetSize / inSampleSize 预采样再解码。
- #217 Tasks.await 超时 10 秒返回 null。
- #218 磁贴无 VPN 授权时 unlockAndRun 拉授权页（复用既有入口），不静默。
- #219 点击后中间态防重入；PROFILE_LOADED 置 running；SERVICE_RECREATED 回查状态。
- #220 widget minHeight/minResize 与布局匹配、按高度切 compact，防 1 格裁切。
- #230 widget_rates maxLines=1+ellipsize+match_parent。
- PairInputDialog 内容可滚动（verticalScroll），样子不变。

## C 棒：util（#221–#229）
文件：Application.kt、ExitInfo.kt、UrlScrubber.kt、Net.kt（core+service）、Ticker.kt、Content.kt、Patterns.kt/Validator.kt、Parcelizer.kt。
- #221 ZipFile.use；sources=base+splits。
- #222 限长读取 64KB。
- #223 脱敏补裸域名+路径、query 参数；host 只留注册域或打码。
- #224 host null/端口非法明确抛错；CIDR 校验地址族与前缀范围。
- #225 finally 关 channel、取消 rethrow、节拍对齐。
- #226 返回集合副本；started/stopped 同步；attach 防重；回调多播或明确单注册。
- #227 先拷临时文件成功再替换；同 Uri 拒绝/保护。
- #228 拒绝 ./../首尾空白/控制字符。
- #229 decodeString 判空抛 SerializationException；集合大小上限；模块对齐实际注册。

## D 棒：构建（#231–#235）
文件：workflows、proguard-rules.pro、build.gradle.kts、app/design build、gradle.properties、wrapper properties。
- #231 删 cat signing.properties；secret 一律 env 传入，不内联 run 脚本/命令行。
- #232 -dontobfuscate：能安全去掉并有 keep 规则覆盖 JNI/序列化/反射才去；否则在文件写明保留原因并记账（不拿真机回归赌）。
- #233 flavor：安全子集优先（meta 进 CI 构建验证或手机向依赖 flavor 限定、x86 标注）；alpha 改包名属大事不做、记账等用户。
- #234 扫码栈/kapt/dataBinding/Jetifier：只做可验证的安全子集（如关 Jetifier 前核 IPtProxy、dataBinding 用量为零才关），其余记账说明。
- #235 wrapper 写死官方 distributionSha256Sum 并删有 bug 的 doLast；update-dependencies @latest 钉版本、PR 前构建验证。

## 收尾
版号 1.7.38/107038；CHANGELOG 只加 1.7.38 入口（并行 1.7.37 入口若已在不重复加）；release-notes-v1.7.38.md 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2。推 main + CI 绿停，发版主代理。
真机待验：更新检查/下载/安装全链、扫码选图、磁贴授权与连点、widget 1 格与大字体、PairInputDialog 小屏滚动。

## 扩围（2026-12-13 00:51 用户新令：剩余 42 条全修完，一版 1.7.38 出齐）
Tor 先放着令本次解除（仅 #116–#122）；改样子 6 条用户本人点头，改动克制、贴合现有设计语言。
#132 延迟分档口径用户亲定不许偏离：绿≤200/黄201–400/橙401–600/红>600，只补文字档位/无障碍语义，不改分档与色相口径。

## E 棒：Tor（#116–#122）
文件：app/src/tor/**（TorManager/TorActivity/TorLogTranslate/TorLocalStore）及必要字符串 7 语言。
- #116 多行 snowflake 只取第一行配置并提示，或明确报错只支持一行。
- #117 日志展示与复制前统一脱敏 IP:端口/指纹/cert=/出口 IP 为 ***（人话版同样）。
- #118 出口定位只用 https 一家、显式 disconnect、响应体限长。
- #119 内置桥过期提醒；智能全败给一键填入已存 WebTunnel 桥重试。
- #120 桥校验通过后再保存；删桥同步从输入框移除。
- #121 cert 查长度/字符集、url 解析主机、重复 kv 参数判不合格。
- #122 日志线程 try/finally 置 processExited；心跳以进程存活为准。

## F 棒：改样子 6 条（#108 #131 #132 #135 #156 #158）
文件：MainScreen/AppearanceScreen/ProxyScreen/ProvidersScreen/Components 及必要字符串 7 语言。不动 UpdateCheck.kt（A 棒在改）。
- #108 首页注明上次自动检查时间（读既有 checkedAt 持久化值，无则不显示；小字克制）。
- #131 渐变滑块拇指主题色或描边，浅色下可见。
- #132 延迟补文字档位/语义，分档与颜色口径不变。
- #135 电源圆盘 Connecting/Stopping 可点取消（复用既有停止路径），样子不变。
- #156 服务商页空状态文案，加载中与为空分开，同步按钮有反馈。
- #158 分段条 selectable(selected, Role.Tab) 语义、48dp 触控、长译文不截断（保留 1.7.34 两行缩字行为不回退，视觉语言不变）。
