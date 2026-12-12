# 节点页模式条选中态与主页同步（1.7.37）

用户真机反馈（2026-12-13 00:30）：主页选了规则/全局模式，打开节点选择页，顶部模式条（规则模式/全局模式/直连模式）什么都没选中，还得重新点一下。要求全面排查同类地方。

## 定罪

两个页面读的不是同一个状态：

- 主页模式条读生效模式：`MainActivity` 用 `queryTunnelState().mode` 填 `uiState.mode`（核心当前真正跑的模式，含订阅配置自带的 mode），永远有值。
- 节点页模式条读 Session 覆盖：`ProxyActivity` 用 `queryOverride(OverrideSlot.Session).mode` 填 `uiState.mode`。覆盖槽的 mode 是可空的，null = 「不修改」（跟随配置），节点页溢出菜单里那条「不修改」就是这个语义，`ModeSelector` 对 null 传 `selectedIndex = -1`，即无选中。

所以只要本次会话没人往 Session 覆盖里写过 mode（刚启动、核心重启、订阅重载后覆盖被清、模式来自订阅配置本身），节点页就无选中，而主页照常显示生效模式。用户在主页点过模式时两边写的是同一个 Session 槽，看起来同步；覆盖一清就露馅。这不是某次 UI 改动弄丢的绑定：null 无选中的写法在 1.7.29 #83 之前就存在（#83 只给 Script 加了一档），是上游「覆盖编辑器」语义与主页「生效模式」语义不一致的老问题，这次被真机抓到。

## 修法（样子不动，滑动胶囊原样）

- 节点页模式条显示生效模式，与主页同一口径：Session 覆盖有 mode 用覆盖的，没有就用 `queryTunnelState().mode`。
- 「不修改」语义保留：状态里单独记 `modeOverrideSet`（覆盖槽里有没有 mode），溢出菜单「不修改」的勾选看它，不再看 mode 是否为 null。
- 点选照常写 Session 覆盖并回写状态；点「不修改」清覆盖后重新读生效模式显示，不留无选中。
- 订阅重载（ProfileLoaded）时一并刷新模式，页面开着也不 stale。
- Script 态与主页一致：生效模式为 Script 时多一档「脚本模式」且胶囊停在它上面（#83 既有逻辑，数据源换成生效模式后自然成立）。Tor 不在节点页模式条上（主页口径：Tor 是页面不是隧道模式），不新增。

## 全面排查清单（模式选择器/分段控件/开关/单选，初始选中态 vs 真实状态）

| 控件 | 页面 | 初始来源 | 同步 |
|---|---|---|---|
| 模式条（规则/全局/直连/脚本/洋葱） | 主页 | queryTunnelState 生效模式 | 是 |
| 模式条（规则/全局/直连/脚本） | 节点选择 | Session 覆盖（可空） | **否，本批修** |
| 「不修改」勾选 | 节点选择溢出菜单 | Session 覆盖是否为 null | 是（语义保留，改看 modeOverrideSet） |
| 夜间动作分段 | 主页定时面板 | UiStore.nightAction | 是 |
| 流量周切换分段 | 主页流量卡 | 本地 weekTab（纯视图） | 是（无外部状态） |
| 流量窗口分段 | 流量图页 | state.trafficWindowIndex | 是 |
| 双线/总量/上行/下行分段 | 订阅流量走势 | 本地 mode 默认双线（纯视图） | 是 |
| 分应用模式分段 | 分应用代理 | ServiceStore.accessControlMode 载入 | 是 |
| 震动强度分段 | 震动调校 | UiStore.hapticsStrength | 是 |
| 深浅模式/动画风格选择行 | 外观、应用设置 | UiStore，返回时重读（#81） | 是 |
| 主题色板单选 | 外观 | UiStore.themePalette/customThemeColor | 是 |
| TUN 栈/分应用模式选择行 | 网络设置 | ServiceStore，返回时重读（#81） | 是 |
| 网络设置各开关 | 网络设置 | UiStore/ServiceStore，返回时重读 | 是 |
| 自动重启/动态通知开关 | 应用设置 | Behavior/ServiceStore | 是 |
| 设置页各开关（隐藏图标/应用锁/DNS 防泄漏/断网保护/IPv6/流量提醒/触觉） | 设置 | Activity 载入 UiStore/覆盖，onResume 刷新 | 是 |
| 更多隐私各开关与单选（重锁时间/日志保留） | 更多隐私 | Activity 载入 UiStore/覆盖 | 是 |
| 覆盖设置选择行（日志级别/DNS 增强/fakeip 过滤/找进程等） | 覆盖设置、Meta 特征 | 覆盖字段，选项含全部枚举值+不修改 | 是 |
| **覆盖设置「模式」选择行** | 覆盖设置 | 覆盖字段，选项缺 Script | **否：当前为 Script 时无选中，本批补 Script 选项** |
| 规则类型选择行 | 自定义规则编辑 | 规则 type，indexOf 兜底 0 | 是 |
| 订阅选中单选 | 订阅列表 | profile.active | 是 |
| 语言/震动强度单选弹窗 | 设置 | UiStore 当前值 | 是 |
| 日志级别 FilterChip | 实时日志 | state.levelFilter | 是 |
| 排序/筛选勾选 | 节点选择溢出菜单 | UiStore.proxySort/proxyExcludeNotSelectable | 是 |

结论：同类不同步共 2 处——节点页模式条（本批主修）、覆盖设置模式行缺 Script 选项（一并修）。其余控件初始值都接真实存储或为纯视图状态，无同类问题。

## 影响面

- 改文件：ProxyScreen.kt（状态字段+菜单勾选+注释）、ProxyActivity.kt（生效模式读取/刷新/回写）、OverrideSettingsScreen.kt（模式行补 Script 选项）。
- 不改样子、不改字符串（script_mode 已有 7 语言）、不改写入路径（仍写 Session 覆盖）。
- 版号 1.7.37/107037，CHANGELOG 只加自己入口（1.7.36 补「已发布」由收尾按现状处理），release-notes 下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2。
