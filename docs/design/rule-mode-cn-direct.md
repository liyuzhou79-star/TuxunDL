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
