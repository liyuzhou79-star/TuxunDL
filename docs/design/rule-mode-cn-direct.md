# 规则模式国内直连（1.7.25）迷你设计卡

用户真机反馈：规则模式下打开抖音数据加载不出来，怀疑抖音流量被路由到了海外。

## 根因（代码证据）

1. **规则完全来自订阅，App 不注入任何国内直连规则。** 订阅拉下来原样写成
   `config.yaml`（`core/.../config/fetch.go` 的 `FetchAndValid`），加载时 Go 侧
   处理器链（`core/.../config/process.go`）只改外部控制器、override、Tor、
   通用、profile、DNS、TUN、监听、provider 路径，**不碰 `rules`**。唯一注入
   规则的是用户自定义规则编辑器（`service/.../util/CustomRules.kt`，注在
   `rules:` 顶部），用户没写就没有。
2. **App 不带任何 geo 数据，也没设下载镜像。** 仓库里没有 geosite.dat /
   geoip.metadb / BundleMRS.7z，也没有 `geox-url` 设置。订阅若用
   `GEOSITE,cn` / `GEOIP,cn`，数据文件要靠核心自己去 GitHub 下载，大陆直连
   常断；订阅若用远程 rule-provider（常见是 raw.githubusercontent.com 上的
   cn 规则集），provider 更新默认直连下载，同样常断。两种情况国内直连规则
   都等于不存在。
3. **兜底是订阅的 `MATCH`**，绝大多数订阅指向代理组。于是国内流量（抖音的
   douyin.com / amemv.com / snssdk.com / byteimg.com 等）一路落到兜底，
   被路由到海外节点，抖音这类强地域服务就加载不出来。
4. 模式切换本身没问题：「规则模式」写 session override 的 `mode: rule`
   并广播，`ConfigurationModule` 收到后重载配置。DNS 在订阅没启用时默认
   fake-ip（`patchDns`），域名能保留给规则匹配；fake-ip-filter 里没有国内
   域名不影响域名规则。App 从不启用 sniffer，纯 IP 连接（应用自带 DoH /
   写死 IP）匹配不了域名规则——没有 GEOIP 兜底时同样落到 `MATCH`。

一句话：**规则模式的国内直连完全押在订阅身上，订阅没写或数据下不下来，
国内流量就全走代理。**

## 修法（对所有订阅通用）

内置一份国内域名/IP 规则集，加载时注入到订阅规则之前：

- 数据：MetaCubeX/meta-rules-dat（meta 分支）的 `geo/geosite/cn.mrs`
  （532,882 B，域名行为）与 `geo/geoip/cn.mrs`（24,825 B，IP 段行为），
  GPL-3.0，与本仓许可证一致。放 `service/src/main/assets/cn-direct/`，
  安装包约 +557 KB，换来零下载依赖——大陆网络下这是关键，不能再押下载。
- 解压：加载配置前（`ConfigurationModule`）和订阅校验前
  （`ProfileProcessor.apply`）把两个 .mrs 解到
  `profileDir/providers/tuxundl-cn/`，大小不一致才重写。
- provider 定义：Go 侧新增处理器 `patchCnDirectProviders`（排在
  `patchProviders` 前，路径照常被改写到 profile 目录下），往
  `rule-providers` 里加 `tuxundl-cn-domain` / `tuxundl-cn-ip` 两个
  `type: file` + `format: mrs` 的 provider。文件不存在时不加（校验路径
  和解压失败时自动降级，绝不因为这组规则挡住加载）。
- 规则注入：Kotlin 侧 `CnDirect.kt` 沿用自定义规则的标记块 splicing，
  把直连块注在**用户自定义规则之后、订阅规则之前**（用户自己写的规则
  永远优先）。块内容顺序：
  1. 显式国内常用域名 `DOMAIN-SUFFIX,<域名>,DIRECT`（抖音/字节系、
     QQ/微信、B站、淘宝/支付宝、京东、百度、网易、小红书、微博、知乎、
     美团、拼多多、快手、爱奇艺、优酷、高德、携程、12306、小米、华为等
     约 45 个）——规则集万一漏了某个应用域名，这层兜住；
  2. `RULE-SET,tuxundl-cn-domain,DIRECT`——geosite cn 全量域名；
  3. `RULE-SET,tuxundl-cn-ip,DIRECT,no-resolve`——纯 IP 连接按国内
     IP 段直连，不触发额外解析。
- 解压失败或 `rules:` 是 flow 样式时整组跳过并记日志，加载照常进行
  （和自定义规则的软跳过同口径）。

## 影响面

- 只影响规则模式（全局/直连模式不看 rules）。规则模式下国内域名和国内
  IP 从此先命中直连，不再依赖订阅写没写 cn 规则、数据下没下下来；
  海外流量照旧走订阅规则和兜底。
- 用户自定义规则优先级不变（注在它后面）。订阅自带的广告拦截等规则若
  排在国内直连之后，国内域名上的广告规则会被直连先命中——这是「国内
  直连优先」的既定取舍，发布说明里写明；想拦的用户可用自定义规则
  （优先级最高）单独处理。
- 不加新设置项、不加新字符串：这是修分流正确性，不是新功能开关。
  数据文件随版本更新，不做在线更新（避免再引入下载失败面）。

## 真机待验

规则模式下：抖音/微信/B站能直连加载；海外站仍走代理；自定义规则仍
优先（给某个国内域名写一条走代理的自定义规则，应生效）；全局模式
不受影响。

## 1.7.49 补强：规则模式抖音/拼多多仍可能绕行（定罪与修法）

用户反馈规则模式下抖音、拼多多仍可能被识别为海外出口。复查 1.7.48
现状注入顺序为：用户自定义规则 ＞ 50 条显式 `DOMAIN-SUFFIX` ＞
`RULE-SET,tuxundl-cn-domain,DIRECT` ＞
`RULE-SET,tuxundl-cn-ip,DIRECT,no-resolve` ＞ 订阅 rules。内置
geosite-cn 数据基本齐全（约 110,177 条；抖音系 12/14、拼多多 4/5
在列，漏 `snssdk.com`、`volcanocdn.com`、`ykdimg.com`，其中
`snssdk.com` 已在显式清单）。真漏洞不在数据量，而在下面五处：

1. **cn-ip 带 `no-resolve`，与 mihomo 官方口径相反。** 官方规则页与
   完整示例里 `GEOIP,CN` / cn_ip 规则集不带 `no-resolve`，故意让
   走到该条的域名连接触发一次解析，解析到国内 IP 就直连；带
   `no-resolve` 的是 lan/private_ip 一类。我们带了之后，域名不在
   geosite-cn 的国内连接（长尾 CDN）不触发解析，落到订阅 `MATCH`
   走代理，出口变海外 IP，抖音/拼多多这类强地域服务即识别异常。
2. **显式清单只有 50 条。** 拼多多 `yangkeduo.com`、`pddpic.com`，
   抖音 `douyinpic.com`、`douyincdn.com`、`zjcdn.com`、
   `volcanocdn.com` 等不在显式层，全押 geosite 规则集；规则集一旦
   降级为空集（.mrs 校验失败时全有或全无）或注入被跳过，长尾全漏。
3. **flow 样式 rules 整块跳过。** 订阅写成非空 `rules: [...]` 时
   Kotlin 侧 CnDirect 整块跳过，国内直连根本不存在（用户自定义
   规则同理被跳过）。
4. **DNS 三处缺口。** 订阅 `dns.enable=true` 时 App 不强制
   enhanced-mode，订阅写 `normal` 则连接不带域名、域名规则全落空
   （未写时 mihomo 默认 redir-host，域名靠映射保留）；无
   `direct-nameserver`，DIRECT 连接的解析可能走订阅的海外
   nameserver，拿到海外 CDN IP、服务器落在海外；无
   `nameserver-policy` 国内域名国内解析。官方 DNS 页示例用
   `nameserver-policy` 的 `'rule-set:cn'` 指向 doh.pub + alidns，
   并有 direct-nameserver 机制专管直连出口解析。
5. **sniffer 默认不开**（订阅说了算），官方完整示例默认开
   （HTTP/TLS/QUIC + override-destination）。应用自带 DoH / 写死
   IP 的纯 IP 连接无域名可救，只能靠 IP 段（即第 1 条的 cn-ip）。

不做的两条及依据：fake-ip-filter 官方不推荐把国内域名整体放进
filter（只有 lan/local 与个别厂商域名），故不做；IPv6 默认不进 TUN
是既有口径，本批不改默认——v6 走物理网络直连、不会变代理出口，但
不受分流管辖，#166 仍待真机抓包确认。

官方来源：规则 <https://wiki.metacubex.one/en/config/rules/>、DNS
<https://wiki.metacubex.one/en/config/dns/>、完整示例
<https://wiki.metacubex.one/en/example/conf/>、规则集
<https://wiki.metacubex.one/en/config/rule-providers/>、嗅探
<https://wiki.metacubex.one/en/config/sniff/>。

### 修法

1. **cn-ip 去掉 `no-resolve`**（Kotlin 注入与 Go 兜底注入同口径）。
   走到该条的域名连接会触发一次解析，这是官方口径；订阅规则排在
   其后不受影响，用户自定义规则仍最高优先。
2. **显式后缀清单扩到国内主流大厂系**（每家主域 + CDN/图片/视频/
   支付子域系）：字节、拼多多、腾讯、阿里、美团、快手、B站、京东、
   网易、百度、小红书、微博/知乎/爱奇艺/豆瓣/高德/携程/12306、
   小米/华为/vivo/oppo（原有保留），补滴滴、哈啰、饿了么、飞猪/
   闲鱼、得物、唯品会、苏宁、携程系 trip.com、同程、马蜂窝、汽车
   之家、懂车帝、链家/贝壳、58、Boss直聘、猎聘、智联、学习强国/
   央视、人民网/新华网、三大运营商、银行支付常见域名。清单来源：
   geosite-cn 上游（MetaCubeX/meta-rules-dat，ChinaMax 系）核对 +
   各厂公开主域逐条核实归属，拿不准的不加；不照抄第三方订阅规则
   集。Kotlin（CnDirect.kt）与 Go（process.go 兜底注入）两处清单
   互注防漂移，条数一致性在交付前逐条核对。
3. **flow 样式兜底（Go 侧）**：`patchCnDirectProviders` 检测
   `cfg.Rule` 里没有 `tuxundl-cn-domain` 规则时，把整块 cn 规则
   （显式后缀 + 两条 RULE-SET，cn-ip 无 no-resolve）注入
   `cfg.Rule` 头部。flow 情况下用户规则同样被 Kotlin 跳过，优先级
   不冲突；正常块样式 Kotlin 已注入则 Go 不重复。附带效果：Kotlin
   因 provider 目录问题跳过时，Go 兜底仍注入显式层（规则集降级为
   空集时显式层照常直连）。
4. **DNS 侧（Go `patchDns`，订阅 dns.enable=true 也生效）**：
   - enhanced-mode 为 `normal`、或订阅未写（mihomo 默认
     redir-host，与订阅显式写 redir-host 靠 config.yaml 原文 +
     override.json 键存在性区分）时设 `fake-ip`，并合并内置
     fake-ip-filter 默认名单（不覆盖订阅已有条目；filter-mode 为
     whitelist/rule 时不合并，避免改语义/写坏规则式 filter）。
     订阅显式 redir-host/fake-ip 保持其选择；用户在 override 里
     显式设的 enhanced-mode 一律尊重、不强改。
   - `direct-nameserver` 为空时填国内解析
     （`https://dns.alidns.com/dns-query` +
     `https://doh.pub/dns-query`，与防泄漏预设同源）；订阅已设则
     不覆盖。CustomDns 在自定义 DNS/防泄漏触发时会注释掉订阅的
     direct-nameserver，Go 侧填回与防泄漏口径不冲突：防泄漏开时
     respect-rules=true 管的是普通 nameserver 的拨号出口，
     direct-nameserver 只管 DIRECT 出口的解析，国内域名直连解析
     正是要的；它不进 anti-leak pin 的钉选范围（pin 只钉
     nameserver/fallback）。Tor 武装时 direct-nameserver 已被 Tor
     重写为 Tor DoH，非空，不会被填回国内解析。
   - `nameserver-policy` **不强加**：与防泄漏「DNS 全走代理」口径
     冲突（anti-leak pin 不钉 policy 服务器，强加国内 policy 会让
     防泄漏开着时国内域名解析直连出去），且 direct-nameserver 已
     覆盖直连出口解析这一实际需求。取舍记此。
5. **sniffer 默认开（官方示例口径）**：Go 新增 `patchSniffer`，
   订阅未配置时启用 enable + HTTP(80,8080-8880,
   override-destination true)/TLS(443,8443)/QUIC(443,8443) +
   skip-domain `Mijia Cloud`、`+.push.apple.com`（与订阅已有
   skip-domain 合并，已有 sniff 配置不覆盖）。尊重显式关闭：
   RawConfig 结构里「未配置」与「只写 enable:false」同形，靠
   config.yaml 的 sniffer 段原文与 override.json 原始键存在性
   区分——任一处显式 `enable: false` 都不启用；用户在 override
   页关掉的同样尊重。边界：config.yaml 里 sniffer 段注释中出现
   `enable: false` 字样会被误判为显式关闭（宁可不开，不误开）；
   只写了 skip-domain 等部分字段、没写 enable 的，按未配置处理
   并保留其字段启用。Tor/global/direct 模式不受影响：sniffer 只
   还原域名，模式语义不变。
6. IPv6 默认不进 TUN 本批不改（见上，#166 待真机抓包）。

### 真机待验（1.7.49）

规则模式下抖音/拼多多能直连加载且出口为国内 IP；海外站仍走代理；
自定义规则仍优先；订阅写 flow 样式 rules 时国内直连仍在；订阅
dns 写 normal 时域名规则生效；防泄漏开着时 DNS 行为不变、国内
直连解析走国内 DoH；订阅显式关 sniffer 时不被强开；全局/直连/Tor
模式不受影响。
