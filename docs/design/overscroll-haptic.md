# 1.7.39 设计卡：滚动撞边震动 + 待核实 14 条

## 一、滚动撞边震动（用户点名）

### 需求口径
- 所有可滚动页面滑到顶/底撞边时轻震一次；持续推着不重复震；离开边缘再撞才再震。
- 强度轻（CLOCK_TICK 级），跟随系统触觉开关与 App 内触觉设置；不改任何视觉样子。

### 覆盖面（以代码盘点为准，逐容器接线或统一封装）
- LazyColumn / LazyRow（横向同理撞左右边）、verticalScroll / horizontalScroll 的 Column/Row、
  LazyVerticalGrid、Pager 若有、嵌套滚动容器各自判定。
- 内容不满一屏（不可滚动）不震；程序化滚动（scrollToItem/animateScroll）不震，只认用户手势拖动/甩动撞边。

### 判定与防重复
- 统一封装：基于 NestedScrollConnection 的 onPreScroll/onPostScroll 剩余量判定，或
  ScrollState/LazyListState 的 canScrollForward/Backward 边沿检测；二选一以盘点后最少侵入为准，写清理由。
- 每边一个闩锁：进入撞边状态震一次并上闩，离开边缘（可再向该方向滚动）解闩。
- 甩动（fling）撞边同样震一次；快速来回撞两边各震一次，不连震成串（加最小间隔兜底）。

### 触觉通道
- 复用现有 Haptics 工具与 UiStore 触觉设置；系统触觉关时不震（走 View.performHapticFeedback
  或既有通道的系统开关语义，盘点后定）。顺带修 #238：自定义振幅 coerceIn 钳制。

## 二、待核实 14 条处置原则
- 逐条先核实当前 main 现状（部分可能已被前批顺带修）：成立的修，不成立的写证据销账，
  需真机定罪/需用户拍板的记账汇报，不硬改。
- #165 cn.mrs：查发布 APK 资产与仓库 assets、构建任务，三方对账。
- #239 预发布签名：查 workflow 现状与最近 run 红绿、产物证书指纹（不打印任何密钥/密码）。
- Tor 三条（#169/#170/#171）：核实证据优先；非视觉、明确安全的修法可修，改文案/加警告类记账等用户点头。

## 三、收尾
- 版号 1.7.39/107039；CHANGELOG 只加自己入口（1.7.38/1.7.37 补「已发布」）；
  release-notes 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2。CI 绿停发版前。
