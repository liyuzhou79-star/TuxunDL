# Android 审计低危第二批（1.7.36）设计卡

基线：main 68fe43aa（1.7.35 收尾）。审计表：TuxunDL-Android-1.7.25-代码检查表.md。
铁律：只修毛病，不改已定型样子/布局/组件长相；Tor 条目按用户令跳过。

## 本批 30 条
- A 棒 UI 行为（14）：#142 电源速率轮询、#143 PIN 输错反馈、#144 解锁页滚动、#145 更新页滚动、#146 引导页 rememberSaveable、#147 损坏日志 finish、#148 跳浏览器防闪退、#150 实时日志不 finish 列表页、#151 震动调校快照、#152 彩蛋 effect key、#153 Markdown 递归上限、#154 UpdateAllTracker 计数、#155 空 config 文件列表、#157 Geo 导入扩展名/空名。
- B 棒 design/无障碍/国际化（7）：#149 列表稳定 key、#159 开关行 toggleable 语义+图标描述、#160 design 文案补译、#161 LogFile toLongOrNull、#162 Theme.foreground 索引、#163 TextInputDialog 滚动、#164 ListEdit/MapEdit 删除防连点。
- C 棒 流量/更新（9）：#198 清记录清 live、#199 读端日/月重载、#200 月流量跨月滚动、#201 Daily 时区、#202 core 格式化小流量、#203 健康分段间隔/评级 avg、#204 采样器循环降频、#205 onStop flush 离主线程、#206 更新下载/重定向强制 https。

## 跳过记账（不修）
- Tor：#116–122（用户令，Tor 先放着）。
- 改样子/交互等用户点头：#108、#131、#132、#135（上一批记账）、#156 服务商页空状态（新增 UI）、#158 分段选择条语义/高度/截断（动模式条组件，用户刚点名恢复滑动胶囊，不擅动）。

## 修法要点
- 滚动类（#144/#145/#163）：只给既有容器加 verticalScroll/限高内滚，布局与视觉不变，底部按钮可达。
- #142：速率由采样状态驱动或同值不赋值+降唤醒，不改显示格式。
- #143：输到设定 PIN 长度不对即走既有 fail 反馈（抖动/报错），不新增视觉元素。
- #149/#164：稳定 key 用内容/唯一标识，日志行无唯一 id 时用索引+内容哈希组合且不改变渲染。
- #159：整行 toggleable(Role.Switch)、内层 Switch 不单独聚焦；图标键补本地化描述（新串 7 语言），视觉不变。
- #160：design 模块 ja/ko/ru/zh-rTW/zh-rHK 未译串真翻译（术语保留专名），service zh-rHK 缺串补齐；不删目录。
- #198：清记录同步删/重写 traffic-live.json 并防读端回跳；不记历史路径口径一致。
- #204：隧道停且无待处理时降频/停循环、读端 stale 降频；小部件速率已在 1.7.31 迁 ServiceStore，只核实不重复改。
- #206：下载与每跳重定向强制 https，pageUrl 只接受 https；不加过严 host 白名单以免断自更新（GitHub 重定向到 *.githubusercontent.com 须放行）。

## 分工（文件不重叠）
- A：app UI/Activity/util/UpdateAllTracker（不碰 Components.kt、SettingsCards.kt、TrafficSampler、UpdateCheck/SelfUpdate）。
- B：Components.kt、SettingsCards.kt、LogcatScreen/LogsScreen/NewProfileScreen（仅 key）、design 模块、design/service 字符串。
- C：TrafficSampler/PrivacyCleanup/MonthlyTraffic/DailyTraffic/TrafficHistory/TrafficQuality、core Traffic.kt、MainActivity（仅 flush 一处）、UpdateCheck/SelfUpdate。
- 新字符串：各棒自己加齐 7 语言（app: values/values-zh/values-zh-rTW/values-ja-rJP/values-ko-rKR/values-ru/values-vi；design/service 按既有目录齐）。

## 收尾
版号 1.7.36/107036；CHANGELOG 只加 1.7.36 入口并给 1.7.35 补「（已发布）」；release-notes/release-notes-v1.7.36.md 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2。推 main + CI 绿停，发版主代理。

## 真机待验（预）
横屏解锁/更新页/多行输入弹窗能滚到底；PIN 4/5 位输错有反馈；无浏览器点链接不闪退；日志返回路径；清记录后今日流量不回跳；小流量通知数值正常；自更新下载仍通。
