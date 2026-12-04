# 审计高危第五批：校验与静默失败（1.7.11）

来源：`~/workspace/your_files/TuxunDL-1.7.3-代码检查表.md` #14、#15、#13（高危）。
现状核对：2026-12-05 在 main（1.7.10，a06397d）上逐条重读，3 条全部属实、行号以现状为准（审计表按 1.7.3 写的行号已漂移，见下）。
范围：只动这 3 条相关的代码，不加新功能，不动付费墙／引导／双变体，不动中低条目（#39／#40／#41／#42／#67／#109／#110 见末尾“明确不在本批”）。

## 先定死的三个结论

1. **#14 网桥校验：在 `TorManager.launchAttempt()` 的 CUSTOM 分支里、启动任何传输／写 torrc 之前，逐行全量校验**（不是保存时、不是连接按钮处——`launchAttempt` 是唯一 choke 点，TorActivity 的保存与连接都走它）；**任何一行不合格 → 整个尝试当场拒绝、不启动**，校验错误要一次列全（不只报第一行），原因只写行号＋缺的字段名，绝不回显桥行原文／`cert=`／指纹值。
2. **#15 桥行全空：同一校验的特例——可用行数为 0 时直接拒绝启动**，文案见 #15 节；不写 `UseBridges 0`、不启动 tor。
3. **#13 注入失败：两层，不二选一**——(a) 硬失败（设置文件损坏／解析异常／读写异常）→ 注入函数返回失败，`ConfigurationModule` 抛错走现有首载停服／重载保旧配置＋toast 的机器（#7 的语义，一个正在跑的隧道在重载失败时**不会**被打断）；(b) 设置页标红“未生效”→ 注入结果写进状态 sidecar 文件，设置页打开时读它、失败或跳过时在开关下方标红并写清原因，成功或关掉功能时清掉。流式写法跳过（`dns:`／`rules:` 是 flow-style）算软跳过：不抛错、只写 sidecar＋日志，配置照常加载。

三条之间没有落地顺序依赖，可以同版一起做；#14 与 #15 是同一处校验函数的前后两步，先写 #14 的校验、#15 自然就是“可用行数为 0”的分支。

## UI／交互

用户能感知到的变化（release notes 口径）：

- 以前：自定义网桥里贴一行残的桥（比如单独一个 `webtunnel`、缺 `cert=` 的 obfs4），点连接后页面卡在 bootstrap 百分比上，120 秒才报“没连上”；现在：点连接立刻停下，页面直接写清第几行缺什么（比如“第 2 行：obfs4 缺 cert=”），一行都不用等。以前：自定义框空着点连接，Tor 会按直连去跑，用户以为在试自己的桥；现在：空着点连接直接拒绝，写明“没有可用的网桥行”。
- 以前：自定义 DNS／规则的设置文件坏了、或者订阅是流式写法插不进去，隧道照常启动，设置页开关还显示“已启用”；现在：文件坏了会在启动／重载时直接说清原因（首次启动起不来、重载失败则旧隧道继续跑并弹提示）；流式写法插不进去时，打开设置页会在开关下面看到红字“未生效：该订阅用了流式 dns／rules 写法，自定义内容插不进去”，修好订阅或关掉功能后红字消失。

交互与动画：不新增动效、不新增提示样式。Tor 的报错复用现有的底部状态行＋日志页（文案只变内容，不变样式）；DNS／规则的“未生效”用现有设置页的文字行样式标红（`MaterialTheme.colorScheme.error` 的文字，不新增组件）；重载失败的 toast 复用现有的 `sendProfileLoadFailed` → `BaseActivity.onProfileLoadFailed` 那条路。

## #14 — 自定义网桥不校验：逐行校验规则（定死）

现状（`app/src/tor/java/com/tuxundl/android/tor/TorManager.kt`，审计表写的 `:446-497`，现为 `:483-501`）：

- CUSTOM 分支（`:483-501`）：每行只取 `line.substringBefore(" ")` 当首词（`:486`），`transportConstant()`（`:185-193`）认得 `obfs4`／`snowflake`／`meek_lite`／`meek`／`webtunnel`／`dnstt`，认得就直接把整行原样放进 `usable`（`:500`），**一个字段都不验**；snowflake 还会调 `configureSnowflake()`（`:170-180`，`:498`），缺 key 时只填 `""` 或空 fronts，不报错。
- 首词不认得时（`:491-496`）：含 `.` 或 `:` 就当“普通网桥（plain relay）”放行（`:492-493`），否则只写一行日志 `[PT] 不认识的传输方式「$token」，跳过该行`（`:496`）——用户在页面上看不到，只在日志页里。
- 所以审计表说的四种残行今天全都放行：`webtunnel` 单独一个词、缺地址／缺 `url=`／缺 `cert=` 的行、含 `.` 或 `:` 的任意乱串（比如 `abc.def`、`1.2.3.4:99999`）都会被写进 torrc（`:531` `Bridge $line`），tor 要么解析失败、要么卡 bootstrap，直到 45 秒卡住提示／120 秒超时（1.7.9 #16）才暴露。
- 各传输今天的校验逻辑（逐个核过，全是“没有”）：
  - obfs4：只认首词，不验地址、不验指纹、不验 `cert=`。
  - webtunnel：只认首词，不验地址、不验 `url=`。仓库里没有内置 webtunnel 行（`TorManager.kt:120-123` 注释写明无公开内置行，只能走自定义）。
  - snowflake：只认首词，`configureSnowflake()` 用 `bridgePiece()`（`:166-168`）按 `key=` 取值，缺 `url=`／`fronts=`／`ice=` 时静默填 `""`。
  - meek／meek_lite：只认首词，没有任何 `configureMeek`，`url=`／`front=` 全不验。
  - dnstt：只认首词进 `IPtProxy.Dnstt`，`doh=`／`pubkey=`／`domain=` 全不验。
  - 普通网桥：只看首词含 `.` 或 `:`，地址形状、端口范围全不验。
- 调用链（核过，校验点只能放一处）：TorActivity 连接按钮（`TorActivity.kt:528-545`）→ `TorEgress.connect()`（`TorEgress.kt:91`，`:113` 调 `TorManager.start`）→ `TorManager.start()`（`:241`）→ `supervise()`（`:282`）→ `launchAttempt()`（`:450`）。保存桥行那步（`TorActivity.kt:531-534` `TorLocalStore.addBridges`）不校验——`TorLocalStore.kt:75-81` 只去重、截断到 50 行；**保存时不拦**，拦的点只放在 `launchAttempt`（下次粘贴、换行、改行都走同一处，不会漏）。
- 智能模式不受影响：`autoChain`（`:61`）只有 SNOWFLAKE／OBFS4／MEEK 三档，`launchAttempt` 永远收不到 CUSTOM（`:265` 注释写明），校验只跑在 CUSTOM 分支里。

各行格式的依据（不是凭印象）：内置行就是现成样板——obfs4（`:130-135`）、snowflake（`:124-127`）、meek_lite（`:137-139`）；webtunnel 行形是 BridgeDB 发出来的标准形（`webtunnel 地址 指纹 url=https://…`，Tor 社区文档与 Tor Browser 的校验口径一致）；dnstt 行形是 Tor 论坛 Orbot 帖给出的标准形（`dnstt 地址 指纹 doh=https://… pubkey=… domain=…`）。

### 校验规则表（实现时逐项照抄）

先做通用切分：按 `customText.lines()` 逐行，`trim()` 后空行跳过（**行号按粘贴框里的实际行号算，空行也计**，报错时用户能对上）；每行按空白切 token，`token[0]` 是首词。

| 首词 | 必需（缺一律报错） | 可选／容忍 | 报错文案里的缺字段名 |
|---|---|---|---|
| `obfs4` | 地址（`host:端口`，端口 1–65535）＋第 3 个位置的指纹（40 位 hex，不分大小写）＋`cert=`（值非空） | `iat-mode=` 若出现必须是 0／1／2，否则报错；其余 `k=v` 不管 | 缺地址／缺指纹／指纹不是 40 位 hex／缺 `cert=`／`iat-mode` 非法 |
| `webtunnel` | 地址（同上）＋`url=`（值以 `https://` 开头） | 指纹若出现必须是 40 位 hex；**缺指纹不报错**（审计表只要求地址＋`url=`）；`ver=` 不管 | 缺地址／缺 `url=`／`url=` 不是 https |
| `snowflake` | 地址（同上，占位地址 `192.0.2.x:80` 也算合格——内置行就是这么写的）＋`url=`（`https://` 开头）＋`front=` 或 `fronts=` 至少一个非空＋`ice=` 非空 | `fingerprint=`／第 3 位置指纹若出现必须是 40 位 hex；`utls-imitate=` 不管 | 缺 `url=`／缺 `front(s)=`／缺 `ice=` |
| `meek_lite`／`meek` | 地址（同上）＋`url=`（`https://` 开头） | `front=` 缺失**只警告不拦**（meek 的 `front` 在传输实现里是可选参数，内置行带它只是因为默认走域名前置；警告写进日志和校验汇总，不阻止启动）；`front=`／`utls=` 若出现只验非空 | 缺地址／缺 `url=` |
| `dnstt` | 地址（同上）＋第 3 位置指纹（40 位 hex）＋`doh=`（`https://` 开头）或 `dot=`（`host:端口`）至少一个＋`pubkey=`（64 位 hex）＋`domain=`（非空） | 其余 `k=v` 不管 | 缺指纹／缺 `doh=/dot=`／缺 `pubkey=`／`pubkey` 不是 64 位 hex／缺 `domain=` |
| 其他首词（普通网桥） | 首词本身必须是 `host:端口` 形状（端口 1–65535）；第 2 个位置若是指纹必须是 40 位 hex | 其余 token 不管 | 不是 `host:端口`／端口越界／指纹不是 40 位 hex |
| 不认得的首词（不含 `.`／`:`） | —— | —— | 直接报错（不再是只记日志跳过，见下） |

地址形状：`IPv4:端口`、`[IPv6]:端口`、域名`:端口`都算合格；**裸域名／裸 IP（无端口）、端口 0 或 ＞65535、端口不是数字，一律报错**。这条就是审计表里“含 `.` 或 `:` 的任意乱串都被当成普通网桥放行”的修法：`abc.def`（无端口）现在报错，`1.2.3.4:99999` 现在报错。

### 报错与不启动的流程（定死）

- 在 CUSTOM 分支开头、**启动任何传输（`controller.start`）之前、写 torrc 之前**，跑一次全量校验：把所有行的错误都收集起来（不只报第一行，最多列前 5 行，超出写“等 N 行也有问题”），再统一拒绝。
- 拒绝方式：`launchAttempt()` 里抛 `IllegalArgumentException`，消息只含行号＋缺字段名（例如 `第 2 行 obfs4 缺 cert=`），**绝不含桥行原文、不含 `cert=`／指纹／`pubkey=` 的值**（新报错路径不许制造新的秘密泄露；日志脱敏见 #110，本批不动它，但新代码不许往日志里写桥行原文）。
- 抛错后的现有接线不用改：`supervise()` 的 catch（`:300-308`）本来就会接住 `launchAttempt` 的异常、记 `[错误] … 启动失败`、非智能模式下置 `running=false`、停传输、返回。但今天它只把状态写成光秃秃的 `"启动失败"`（`:304`），原因只在日志里——**本批要改这一处**：状态行写成 `"启动失败：<首条原因>"`（只取第一条，状态行放不下全文；全文在日志页）。TorActivity 底部状态行在 egress OFF 时直接显示 `state.status`（`TorActivity.kt:489-499`），所以用户点连接后立刻在页面上看到原因，不用翻日志、不用等 120 秒。
- 多行 snowflake 的旧行为不变（#109 是低危，不在本批）：`configureSnowflake()` 今天是每行调一次、最后一次覆盖——校验只负责“每行合不合格”，不改“只用最后一行配置”这个现状；实现时不要顺手“修”它。

## #15 — 桥行全空还按直连跑：拒绝启动（定死）

现状（`TorManager.kt:521-533`，审计表写的 `:485-497`，现为 torrc 生成段）：

- `if (bridgeLines.isNotEmpty())` 写 `UseBridges 1`＋`Bridge …`，`else` 直接写 `UseBridges 0`（`:533`）然后照常启动 tor（`:541-552`）。CUSTOM 模式下 `bridgeLines` 为空有三种来源，全都走这条 else 分支：输入框全空／全是空白行；每行都被当成“不认识的传输方式”跳过（`:496` 的日志分支）；输入只有 `#` 注释行之类被 `filter { it.isNotEmpty() }` 后剩不下东西的行。三种情况今天**都不报错、不提示**，tor 按直连跑，用户以为在试自己的桥。
- 注意：#14 落地后，“每行都不合格”已经会在校验那步先抛错，所以 #15 剩下的独立情形其实只有**输入全空／全是空白行**（以及校验通过 0 行的理论情形）；但文案要分开写，因为用户看到的原因不一样。

修法（定死）：

- CUSTOM 分支里，校验跑完后若 `usable` 为空 → 抛 `IllegalArgumentException`，**不写 torrc、不启动任何传输、不启动 tor**。拒绝走 #14 同一条抛错接线（`supervise` catch → 状态行＋日志）。
- 文案分两种（实现时按实际情况选）：
  - 输入全空／全是空白行：`没有可用的网桥行：自定义网桥是空的。请粘贴至少一行完整的网桥（obfs4／webtunnel／snowflake），再点连接。`
  - 输入非空但每行都不合格：不单独用 #15 的文案，直接用 #14 的逐行错误汇总（第一行写 `N 行都不合格：` 再列前 5 行的原因）。
- DIRECT／SNOWFLAKE／OBFS4／MEEK／AUTO 模式不受影响——只有 CUSTOM 模式才要求桥行非空；DIRECT 本来就是直连，`UseBridges 0` 是它正确的写法。

## #13 — 自定义 DNS／自定义规则注入失败只写日志：抛错＋标红（定死）

现状（两处行号都没漂移，审计表写的就是现状）：

- `CustomDns.kt:87-121` `injectCustomDns()`：整个函数包在 `try` 里，结尾 `catch (e: Exception) { Log.w("Inject custom DNS failed: $e", e) }`（`:119`）；文件头注释（`:78-86`）自己写明“Must never break profile loading: every failure is logged and the original file is loaded as-is”——今天的行为就是按这句注释做的，注释本身要随修法一起改。
- `CustomRules.kt:123-161` `injectCustomRules()`：同款，`catch` 在 `:159`，`Log.w("Inject custom rules for $uuid failed: $e", e)`，注释（`:113-122`）同款“Must never break profile loading”。
- `loadCustomDns()`（`CustomDns.kt:27-44`）：文件损坏／JSON 解析异常时 `catch`（`:39`）只 `Log.w`，返回 `CustomDnsSettings()`（`enabled=false`）；`loadCustomRules()`（`CustomRules.kt:68-90`）：`catch`（`:86`）只 `Log.w`，返回空列表。也就是说文件坏了，功能是静默地“没开”，不是报错。
- 还有两条同样只写日志的“没生效”路径（不是抛错能解决的，见修法 (b)）：流式 `dns: {...}` 时 `insertDnsBlock()` 在 `CustomDns.kt:199` 只 `Log.w("Custom DNS skipped: profile uses a flow-style dns section")` 就返回；流式 `rules: [...]` 时 `insertRulesBlock()` 在 `CustomRules.kt:205` 只 `Log.w("Custom rules skipped: profile uses a flow-style rules list")`。订阅本身没坏，只是插不进去。
- 开关状态的来源（这就是“开关显示已启用、实际没生效”的根因）：DNS 开关读的是设置文件本身——`DnsSettingsActivity.kt:41` 打开页时 `loadCustomDns(customDnsFile())`，`DnsSettingsScreen.kt:87-94` 的 `SwitchRow` 直接绑 `state.enabled`；规则页每条规则的启用态同样读 `custom-rules/<uuid>.json`（`RulesActivity.kt:92`）。**开关只代表“用户想要开”，从来不代表“注入成功了”**——注入跑在 `:background` 进程（`ConfigurationModule.kt:94,98` 在 `Clash.load` 之前调两次注入），两个进程之间今天没有任何“生效状态”通道，全仓搜过 `effective`／`未生效`，零命中。
- 调用链（核过，抛错后有现成的机器接）：`ConfigurationModule.kt:94`（rules）／`:98`（DNS）在 `try` 里、`Clash.load` 之前调；`catch (e: Exception)`（`:135-150`）：**首次加载失败**（`loaded == null`）→ `enqueueEvent(ConfigEvent.LoadFailed(reason))`（`:140`）→ `ClashService.kt:56-60`／`TunService.kt:65-69` 收到后停服务，原因经 `sendClashStopped` 到用户眼前（`ConfigurationModule.kt:136-139` 的注释写明这条路）；**重载失败**（已有旧配置在跑）→ 保留旧配置继续跑，`service.sendProfileLoadFailed(reason)`（`:148`）→ `BaseActivity.onProfileLoadFailed()`（`BaseActivity.kt:204-210`）弹异常 toast。`reason` 过一遍 `scrubUrl()`（`:138`，1.7.10 #12 的脱敏）。

### 两种修法的取舍（都核实过影响，才定的“两层都要”）

| | (a) 阻止启动并明说原因（抛错） | (b) 只弹提示＋设置页标红“未生效”（不抛错） |
|---|---|---|
| 适用情形 | 硬失败：设置文件损坏／读不出、JSON 解析异常、config.yaml 读写／拼接异常 | 软跳过：流式写法插不进去；以及硬失败发生后，用户下次打开设置页时还要能看到红字（toast 是 transient 的） |
| 正在跑的隧道会不会被打断 | **不会**。重载失败走 #7 的旧语义：旧配置继续跑，只弹 toast 说“这次改动没生效”；只有首次加载失败才会停服务——那时本来就还没跑起来，没有东西可打断 | 不会（本来就不抛错） |
| 要新造的东西 | 不用。`ConfigurationModule` 的 `try`／`catch`、`LoadFailed`、`sendProfileLoadFailed` 全是现成的，只需注入函数把失败交出来而不是吞掉 | 要新造一个跨进程状态通道（见下）：注入跑在 `:background` 进程，设置页在 app 进程，广播只能管“当时开着页”的情形，持久的“未生效”必须落盘 |
| 缺点 | 只有 toast，没有持久痕迹：用户没看到 toast、第二天打开设置页，开关照样显示“已启用” | 光标红不拦：文件损坏时隧道照常启动，用户以为 DNS／规则在保护自己，实际没生效 |

**定案：两层都要，分工如下。**

(a) 硬失败 → 抛错（阻止启动／重载保旧配置＋toast）：

- `injectCustomDns()`／`injectCustomRules()` 改返回结果，不再 `catch` 后吞掉。新增共用类型（新文件 `service/.../util/InjectResult.kt`，两处共用，不各写一份）：
  - `InjectResult.Applied`——注入成功（含“功能关着／没内容可注入，本来就不用动”的 no-op 成功）；
  - `InjectResult.Skipped(reason: String)`——软跳过（只用于流式写法，见 (b)）；
  - `InjectResult.Failed(reason: String)`——硬失败，`reason` 是人话原因（不含文件内容、不含订阅链接，`ConfigurationModule` 现成的 `scrubUrl()` 再过一遍）。
- 注入内部的 `catch` 改成返回 `Failed(...)`；`loadCustomDns`／`loadCustomRules` 在注入路径上改走严格读：文件存在但 JSON 解析失败 → `Failed("自定义 DNS 设置文件损坏，读不出来")`／`Failed("自定义规则文件损坏，读不出来")`，**不再静默回落成“没开／没规则”**。设置页自己读文件时仍用今天的 tolerant `loadCustomDns`／`loadCustomRules`（不动 UI 的读路径；文件坏了 UI 上开关显示关着，同时 sidecar 里的 Failed 原因会让横幅写清“设置文件损坏”——两者合起来才是完整真相）。
- `ConfigurationModule.kt:94,98`：拿到 `Failed` 就 `throw IllegalStateException(reason)`，直接落进现成的 `catch`（`:135-150`）：首次加载 → 停服务＋原因；重载 → 旧配置继续跑＋`sendProfileLoadFailed` toast。**实现时不许另起一套停服／toast 机器。**
- DNS 开着但两个地址列表都空：今天 `CustomDns.kt:113` 的条件使它静默 no-op。算软跳过：`Skipped("已启用，但一个地址都没填")`，走 (b) 的横幅，不抛错（用户可能正在编辑的中途状态，拦启动太重）。

(b) 设置页标红“未生效”（状态 sidecar 文件＋横幅）：

- 注入每次跑完都写状态文件（与设置文件同目录、同跨进程文件机制，不新增 IPC）：
  - DNS：`filesDir/custom-dns-status.json`，字段 `state`（`applied`／`skipped`／`failed`）、`reason`、`updatedAt`（毫秒时间戳）；
  - 规则：`filesDir/custom-rules/<uuid>.status.json`，同款字段（按 profile 分文件，今天规则文件本身就是按 `<uuid>.json` 分的）。
  - 写状态文件的动作放在注入函数内部、返回结果之前：`Failed` 和 `Skipped` 都要写；`Applied` 或功能关着（DNS `enabled=false`、规则列表为空且文件不存在）时**删掉状态文件**（无红字就是正常态，不留“已生效”的正面标记）。
- 设置页读状态文件并标红：
  - DNS 页：`DnsSettingsActivity` 打开时读一次；`SwitchRow` 下方加一行红字（`MaterialTheme.colorScheme.error`，现有文字样式，不新增组件）：`未生效：<reason>`。`main()` 里的 `events.onReceive {}` 今天是空分支（`DnsSettingsActivity.kt:44-46`）——接上它：收到 `ProfileChanged` 后重读状态文件（自己保存触发的重载 round-trip 回来后，横幅一秒内出现，不用退出重进）。
  - 规则页：`RulesActivity.loadActiveProfile()` 读规则文件时一起读状态文件；列表顶部加同款红字横幅（有未生效的规则时才出现）；`Event.ProfileChanged` 已有重读逻辑（`RulesActivity.kt:48-58`），状态文件随它一起重读。
  - 横幅只在 `state` 是 `skipped`／`failed` 时出现；`reason` 原样显示（注入侧写的人话原因，不含订阅链接、不含文件内容）。
- 流式跳过不抛错的理由（写明，免得以后有人“顺手”改成抛错）：订阅本身没坏、配置能正常加载，拦启动等于因为一个附加功能去断用户的网；横幅＋日志就是足够的反馈。反过来文件损坏必须抛错：文件损坏意味着用户以为存好的设置根本没读到，静默跑等于在用户不知情时降级。

## 新增字符串（定死）

- Tor 的报错沿用现有惯例：`TorManager.kt` 里今天就是中文硬编码（`"启动失败"`、`"Tor 没连上：120 秒都没连通…"`），不进 `strings.xml`，本批的新文案也照此办（#14／#15 的行错误与状态行）。
- #13 的横幅要进 `strings.xml`（设置页是双语 UI）：`values/`、`values-zh/`、`values-zh-rTW/` 三处一起加（#86 繁体缺 key 的教训：新串三处同加，不许只加两处）：
  - `custom_dns_not_effective`：`Custom DNS is not in effect: %1$s`／`自定义 DNS 未生效：%1$s`／`自訂 DNS 未生效：%1$s`
  - `custom_rules_not_effective`：`Custom rules are not in effect: %1$s`／`自定义规则未生效：%1$s`／`自訂規則未生效：%1$s`

## 明确不在本批（实现时不许顺手做）

- #109（低）：多行 snowflake 只用最后一行配置——校验只验每行合不合格，不改这个行为。
- #110（低）：日志脱敏——本批只保证**新写的报错路径**不回显桥行原文／`cert=`／指纹／`pubkey=` 值；既有日志的脱敏不动。
- #39／#40（中）：流式写法本身的支持——本批只给它一个“未生效”横幅，不做流式 dns／rules 的注入实现。
- #41／#42／#67（中）：保存时校验 DNS 地址／规则合法性——本批只做**启动时**的注入失败反馈与**连接时**的网桥校验；设置页保存时的逐行校验是另一批的事，`dns_saved`／`rules_saved` 那句“已保存”文案不动。
- #56／#57（中）：网桥明文存放——校验不改变存储方式。
- 不动 `allowBackup`、不动加密存储、不动付费墙／引导／双变体。

## 实现自查清单（写代码的人逐项打勾）

- [ ] CUSTOM 校验在 `controller.start`／torrc 写盘之前跑；AUTO／DIRECT／SNOWFLAKE／OBFS4／MEEK 模式不跑校验；`UseBridges 0` 只剩 DIRECT 等非 CUSTOM 模式会写。
- [ ] 每行错误都收集、全列出（最多前 5 行＋“等 N 行”）；报错只含行号＋字段名，日志与状态行里都没有桥行原文、`cert=` 值、指纹、`pubkey=` 值。
- [ ] `webtunnel` 单独一个词、`obfs4 1.2.3.4:443`（缺指纹＋缺 `cert=`）、`snowflake 192.0.2.3:80`（缺 `url=`／`fronts=`／`ice=`）、`abc.def`、`1.2.3.4:99999` 这五种残行逐个试过，全部当场拒绝、不启动；内置三行 obfs4／两行 snowflake／一行 meek_lite 原样粘贴能通过校验（回归样板）。
- [ ] CUSTOM 空输入点连接 → 拒绝文案是 #15 那句，不启动 tor；DIRECT 空输入不受影响。
- [ ] `supervise` catch 的状态行带上首条原因（`"启动失败：…"`），不是光秃秃的 `"启动失败"`；TorActivity 底部状态行能看到它。
- [ ] 注入失败：首次加载停服务＋原因、重载旧配置继续跑＋toast——两条路都按 `ConfigurationModule` 现成机器走，没另起炉灶；重载失败时正在跑的隧道不断。
- [ ] 状态 sidecar 在 `Failed`／`Skipped` 时写、`Applied`／功能关时删；设置页打开能看到红字、修好后重进红字消失；流式订阅只标红不拦启动。
- [ ] 新串三处 `strings.xml` 都有；`CustomDns.kt`／`CustomRules.kt` 头注释里“Must never break profile loading”那句已按新语义改掉，不留过时注释。
- [ ] 全量 diff 读过一遍，括号平衡，`git diff --check` 干净；本地 Gradle 起不来，编译靠 CI（历代教训）。
