# 订阅导入兼容设计卡（安卓 1.7.50）

用户真机反馈（2026-12-23）：很多代理软件能导入的链接，我们导入老弹报错；刚买的机场导入报错，以前也出现过。要求查清导入链为什么比别家挑食，一次修到主流机场链接都能导。

## 定罪（代码证据，main 92d56579 / 1.7.49）

导入链只有一种目标格式：下载正文原样落盘 `config.yaml`，直送 mihomo YAML 解析 + 全量校验，无任何格式识别/转换层。挑食点：

1. **只吃 Clash YAML**（`core/src/main/golang/native/config/fetch.go:FetchAndValid` → `load.go:UnmarshalAndPatch` → mihomo `UnmarshalRawConfig`）。base64 节点串、节点 URI 列表、sing-box JSON、Surge/Quantumult 配置全部导不进，报错是 YAML 英文错误或 `profile does not contain 'proxies' or 'proxy-providers'`。mihomo 自带 `common/convert.ConvertsV2Ray` 只在 proxy-provider 内容解析失败时被调用，顶层订阅用不上——别家能导的 base64 订阅我们必挂，这是主因。
2. **UA 单一且不改写 URL**：UA `ClashMetaForAndroid/<版本>`，不识别 `?flag=clash`/`&target=clash` 形态也不自动补。只认 `clash.meta` 等新 UA、对其余默认下发 base64 的面板，拿到 base64 后必挂（与第 1 条叠加）。
3. **直连下载不查 HTTP 状态码**（fetch.go 直连分支）：401/403/404/500 错误页正文当配置写盘，落到解析阶段报看不懂的错；经代理分支反而查了。HTML 登录页/错误页无专门提示。
4. **一个坏节点整单陪葬**：mihomo `parseProxies` 顺序解析首错即返回；重名直接整单失败（无自动改名）；组/规则/provider/DNS 任一处坏全单失败。别家口径是坏节点跳过保其余。字段层面其实不过严（未知字段忽略、弱类型转换、新协议 reality-opts/xhttp/hysteria2 obfs/anytls/tuic 钉版 mihomo 都支持），严的是语义校验 + 无降级。
5. **报错全是英文原文直达用户**：无分类翻译层，Snackbar 直接弹 Go/mihomo 错误串；引导页导入失败原因全吞，只显示「添加失败，请检查链接」。
6. 入口边角：扫码拿到 `clash://install-config?url=...` 或单个 `ss://` 节点链接会原样当订阅 URL，随后被 scheme 校验拒绝；文件导入拷贝无格式检查、文件名不是 config.yaml 时保存必失败且不提示原因；不支持 br 压缩（服务器强回 br 必挂）。

必须保留的既有语义/防线：校验失败旧 profile 原封不动、Pending 保留可重试；process.go 防护顺序（清 external-controller、强制 tun 关、剔 tproxy/redir/tun listeners、provider path 钳制在 profile 目录内）；私网 IP 字面量强制直连（防泄漏设计，不是拦截）；走代理拉取失败不回退直连；32/64MiB 上限；URL 脱敏。桌面版独立实现（UA clash.meta、10MB、无转换），本批只记录不改。

## 修法

### Go 侧：格式嗅探与转换（fetch/load）
- 下载后、落盘校验前做格式嗅探：Clash YAML（有 proxies/proxy-providers）原样走旧链；否则依次试 base64 节点串、明文节点 URI 列表（vmess/vless/trojan/ss/ssr/hysteria/hysteria2/tuic/anytls/socks/http 等，走 mihomo `ConvertsV2Ray`）、sing-box JSON（outbounds 常见类型转 mihomo proxies）、Surge `[Proxy]` / Quantumult X `server_local` 常见行。转换产物是标准块式 YAML（proxies + 自动 proxy-groups：手动选择组 + 自动测速组 + rules MATCH 兜底），写回 config.yaml，更新时重新下载重新转换；块式 `rules:` 保持可拼接（自定义规则/CN 直连注入不失效）。
- HTML 嗅探：正文像网页（`<html`/`<!DOCTYPE` 等）直接报人话：「服务器返回的是网页，不是订阅内容。链接可能已过期、需要登录，或流量已用完，请到机场后台重新复制订阅链接。」
- 直连分支补 HTTP 状态码检查，与经代理一致，报「下载失败：HTTP 403（服务器拒绝，链接可能已过期或被重置）」类人话，403/404/5xx 分开说。
- UA 改为机场普遍认的 clash.meta 系标识（与桌面一致方向），同时保留可识别的版本信息；不改写用户 URL（flag/target 参数原样透传，服务器返回什么格式都靠嗅探兜底）。
- 明确请求 `Accept-Encoding: gzip`，避免服务器强回 br/deflate 压缩体。
- 报错人话化：YAML 语法错、无节点、超时、证书、DNS、连接失败分类翻译，保留关键细节（行号/HTTP 码）但先说人话、再说怎么办；URL 继续脱敏。

### Go 侧：坏节点跳过（process/校验）
- 校验前逐节点试解析（`adapter.ParseProxy`）：语义坏的、未知 type 的节点跳过并计数，不整单失败；重名自动加后缀改名（组引用指向首个同名节点不变）。
- 组内引用被跳过节点的成员剔除；组变空时剔组或回落 DIRECT，不让整单陪葬；规则引用不存在的节点/组时剔除该规则并计数（CN 直连注入块不受影响）。
- provider 文件同口径：YAML proxies 逐个试解析剔坏节点；provider 拉取失败维持整单失败（旧配置保留语义不变），但报错带底层原因（脱敏）。
- 跳过计数经 FetchStatus 告知用户（「已跳过 N 个无法识别的节点，其余正常导入」），不静默吞。
- 全部节点都坏/转换出 0 个节点时才整单失败，报人话说明格式可能不支持。

### Kotlin 侧：入口与报错
- 扫码/粘贴识别 `clash://`/`clashmeta://`/`tuxundl://install-config?url=` 深链并解包内层 URL；单个节点 URI（ss://、vmess:// 等）识别为节点串导入，不再被 scheme 校验打回。
- 引导页导入失败显示真实原因（脱敏后），不再全吞。
- 属性页 URL 校验文案与实现对齐。

## 合成样本验证（不用真机场链接）
自造样本逐形态验证转换/嗅探逻辑：Clash YAML 完整配置、仅 proxies、base64 节点串（多协议混合）、明文 URI 列表、sing-box JSON、Surge [Proxy]、HTML 错误页、含坏节点+重名节点的 YAML、emoji/逗号节点名、reality/xhttp/hysteria2 obfs 新字段节点。记录每种形态修前必挂/修后结果。Go 逻辑用单元测试或等价的本地可运行验证；跑不了的如实标注，CI 绿不等于真机验收。

## 版号与收尾
安卓 1.7.50/107050（TV 1.0.0 不动），CHANGELOG 只加自己的入口，release-notes 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.4/Mac 1.0.3。停在发版前。
