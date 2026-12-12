# 安卓审计中危第三批 1.7.29 设计卡（UI #73–#96＋国际化 #97–#100，共 28 条）

基线：main 34bcea2a（1.7.28 收尾）。审计表 ~/workspace/your_files/TuxunDL-Android-1.7.25-代码检查表.md #73–#100。
高危 17、中危第一批 29、第二批 27 已修；本批 28 条修完，中危余 23（补扫 #176–#197 共 22＋#71 source 加密残余）。

## 通则（四棒共同）

- 只动安卓文件；不碰桌面。代码远端读（gh_api.py GET contents），push_files.py 推 main，绝不要 git fetch。
- UI 改动用官方 androidx.compose.material3 组件与动效；每页滚动到底、长文字换行不截断；新弹窗用 M3E AlertDialog（标题/正文/确认取消按钮，确认走错误色仅限删除类）；Snackbar 用官方 SnackbarHost，提示不挡底部操作。
- 新字符串：A/B/C 棒只在代码里引用 R.string.<key> 并在汇报里给 key＋中文原文＋英文译文＋格式化参数说明，总控收尾统一加 7 语言（values / values-zh-rTW / values-ja / values-ko / values-ru / values-vi / values-en 以仓库现有目录为准，先核对）。D 棒 Tor 字符串量大，自己写 app 模块 7 语言 strings 并逐语言核对格式化参数（%1$s/%1$d 个数与类型一致）。
- 每棒文件集互不重叠（下表为唯一归属，跨文件条目按文件拆给归属棒）；推前回拉远端核对自己文件未被别人改过，推后回拉逐字节一致。
- Kotlin 坑：本地函数先声明后引用；给带 lambda 参数的函数加参数放 lambda 前；多行命名参数每行逗号；trailing lambda 的 } 独占一行；when 返回 lambda 用 var+if/else；Compose import 包名先查不凭记忆；padding 不混用 horizontal 与 start/top。

## A 棒：事件循环防闪退＋日志（#73 #74 #87 #88 #89 #95 部分）

文件：ProxyActivity、ProfilesActivity、MainActivity、ExternalControlActivity、NewProfileActivity、FilesActivity、LogcatActivity、log/LogcatReader、RulesActivity（仅 #95）。
- #73：各 Activity 事件循环分支与子 launch（healthCheck/patchSelector/fetch/删除/设为当前/复制/Create/外部建配置）统一 runCatching，失败弹 Snackbar（新串 operation_failed 一类，复用已有失败串优先，先 grep）并复位转圈/选中状态；不吞 CancellationException（catch 时重抛）。
- #74：executeUpdateAll 的 finally 只在发起失败时清 allUpdating/updatingUuids；正常路径逐个完成回调清，最后一个回来清 allUpdating。状态：全部更新期间按钮转圈禁用，逐个完成逐个停转。
- #87：importWithName 用 stack.lastOrNull() ?: 根目录；fetch() 内外 runCatching，失败弹提示且不打死循环（失败后保持旧列表）。
- #88：Logcat 服务绑定 as? 判空＋withTimeout（10s），失败弹提示并 finish，不空白挂死。
- #89：LogcatReader 逐行判段数（<3 段跳过或按原文行显示）、级别 runCatching valueOf 失败取默认级别；坏行不拖垮整份。
- #95（Rules/Files 两处）：showSnackbar 放 launch 子协程，不占 select 事件循环；连点操作不再排队。

## B 棒：设置页状态与写回（#75 #76 #77 #78 #79 #80 #81 #86 #92 #94 #95-Dns #93-Dns #100）

文件：ui/NetworkSettingsScreen、NetworkSettingsActivity、ui/ProvidersScreen、ProvidersActivity、SettingsActivity、OverrideSettingsActivity、MetaFeatureSettingsActivity、ui/OverrideRows、ui/DnsSettingsScreen、DnsSettingsActivity、ui/AppearanceScreen、BaseActivity、AccessControlActivity、AppSettingsActivity。
- #75：网络设置页常驻 Snackbar 改固定时长（Long）或加关闭 action；running 变 false 显式 dismiss。布局不变，底部选项不再被常驻遮挡。
- #76：Providers 列表 key=provider.name，updating/updatedAt 状态 map 按名字存；列表重排状态不串位。
- #77：IPv6 开关写失败回滚 uiState 并弹提示（新串）；成功才保持新态。交互：拨动后短暂禁用防连拨（可选，简单优先）。
- #78：Override/MetaFeature 两页退出只写回本页实际改过的字段（记录 dirty 字段集），或写回前重新 query 合并；别处改的 IPv6/DNS 防泄漏字段不被旧快照覆盖。OverrideRows 各行把改动上报 dirty。
- #79：自定义 DNS 保存前逐行校验（IP/域名/DoT tls://、DoH https://、带端口/#fragment 形式以现有注入链路接受的格式为准，先读解析代码）；非法行报错指出行号、不保存、不弹成功。错误态：输入框下方错误色文字（M3E supporting text 风格），长文本换行。
- #80：Geo 导入先判 openInputStream 空、写临时文件、拷完校验大小>0 再改名覆盖；失败弹错、原文件不动。另加大小上限（与 #96 同口径，见 C 棒上限值，两棒用同一常量数值 512MB，写死各自文件并注释）。
- #81：Appearance/NetworkSettings 开关状态 onResume 重读 store（或 remember 带 store 值作 key）；返回本页显示最新值。
- #86：深浅色/外观/语言切换只 recreate 当前可见 Activity，后台页不重建（靠主题/语言状态自然刷新；若语言必须重建才生效，只重建当前页，后台页下次 onResume 时若语言已变再自重建一次——实现简单优先，写清取舍）。
- #92：AccessControl 退出 defer 等待加超时（10s）放行 finish；startClashService 返回的 VPN 授权 Intent 必须处理（startActivityForResult 或明确提示新串），不静默丢弃。
- #94：Network/AppSettings 页 running 改可观察状态传入（广播更新 state），收到 ClashStart/Stop 不再 recreate 整页；滚动位置与弹窗保留，开关行副标题随状态动画切换（AnimatedVisibility/AnimatedContent 官方动效）。
- #95-Dns：DnsSettingsActivity showSnackbar 放 launch。
- #93-Dns：DNS 编辑文本 rememberSaveable，转屏不丢。
- #100：换语言后 :background 进程通知语言同步——换语言时发广播/通知服务进程重读 UiStore.appLanguage 并刷新常驻通知（service 侧接收文件若在 B 范围外，只做 app 侧发送＋在汇报里写清 service 侧需要的接收点，总控收尾补；优先找已有广播通道复用）。

## C 棒：首页/启动/删除确认/输入保存/导入上限/剪贴板（#82 #83 #84 #85 #90 #91 #93 主体 #96 #99 #98-Backup/Properties #95-Properties）

文件：MainApplication、ui/MainScreen、ui/FilesScreen、ui/LogcatScreen、util/SelfUpdate、ui/NewProfileScreen、PropertiesActivity、ui/RulesScreen、ui/ProxyScreen、BackupActivity、design util/Clipboard（及剪贴板副标题字符串引用处）。
- #82：MainApplication Geo 拷贝移后台线程，写临时文件＋改名、校验大小、失败删残文件；启动主线程不再同步拷 4 文件。注意与 B 棒 #80 同为 Geo 文件但不同路径（启动拷贝 vs 手动导入），不重叠。
- #83：模式分段条含 Script 档，或当前为 Script/未知模式时如实显示当前模式名且有选中态；切回 Rule/Global/Direct 正常。分段条用官方 SegmentedButton，四档窄屏文字不截断（必要时缩字号/换行核对）。
- #84：首页订阅卡流量提醒开关/阈值组合时直接读 UiStore 或共享状态，设置页改后回首页即时一致。
- #85：流量总计/今日行去掉 AnimatedContent，普通 Text 每秒刷新不闪烁。
- #90：Files 单删、Logcat 单删前弹 M3E 确认弹窗（标题含文件名/日志名，长名换行截断中间；确认错误色、取消默认焦点）；Logs 删全部已有确认不动。
- #91：SelfUpdate 下载边下边累计，超预期大小（total 已知时）或超 500MB 上限立即中断删临时文件并报错。
- #93 主体：新建订阅链接/名称、订阅属性编辑、规则编辑弹窗、节点搜索词改 rememberSaveable（长文本字段优先）；转屏/分屏不丢。
- #96：备份导入边读边限大小（上限 512MB，与 B 棒 Geo 导入同口径），超限报错中止不 OOM。
- #99：Clipboard clearIfUnchanged 读不回当前剪贴板时不清（或用 ClipDescription 时间戳/标签比对确认仍是本 App 复制的才清）；副标题字符串补实际边界（新串或改现有串——改串要报总控同步 7 语言，优先新增/改写并在汇报给出中英全文）。
- #98 部分：BackupActivity:249、PropertiesActivity:185 写死中文抽 R.string（key 报总控，带 %1$d 参数核对）。
- #95-Properties：PropertiesActivity showSnackbar 放 launch。

## D 棒：国际化（#97 Tor 整页＋#98 service 侧）

文件：app/src/tor/**（TorActivity、TorManager、TorLogTranslate、TorEgress、TorLocalStore）、service ProfileWorker、ProfileProcessor、app 模块 strings 7 语言、service 模块 strings（#98 用）。
- #97：Tor 224 行写死中文全抽 app strings.xml，7 语言齐。状态串在 TorManager 生成：传 Context 或改状态码到 UI 层映射（选改动小且不漏的，写清）；TorLogTranslate 日志人话版、TorEgress 地区名、TorLocalStore 文案全抽。抽完 grep tor 目录含中文非注释行应为 0（专有名词/网桥地址等非文案除外，逐条说明）。格式化参数逐语言核对。
- #98 service 侧：ProfileWorker:243、ProfileProcessor:306/335-336 写死中文抽 service strings 补 7 语言（service 现有语言目录先核对，缺目录按 app 口径补齐或说明）。

## 收尾（总控）

- 汇总 A/B/C 新串加 7 语言；#100 service 侧接收点（如需）；接口对齐。
- 版号 1.7.29/107029、CHANGELOG 顶部 ## 1.7.29（不带「已发布」）＋1.7.28 补「（已发布）」（推前拉远端最新，只加自己入口）、release-notes/release-notes-v1.7.29.md 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2。
- 推 main＋CI 绿停，发版主代理。汇报 28 条逐条、CI、HEAD 全 SHA、真机待验、中危余 23。
