# 设计卡：1.7.17 订阅页底部菜单分隔

## 用户原话（2026-12-05 10:32，附截图）

订阅页（設定檔）底部菜单（取消置頂／更新／編輯／複製／刪除）五项挤在一起、
看着别扭，加分隔隔开。截图里是底部弹出菜单（ModalBottomSheet），五项竖排、
没有分隔。

## 现状核实（当前 main 45586a7，动手前实读代码）

- 唯一实现：`app/src/main/java/com/tuxundl/android/ui/ProfilesScreen.kt`
  `ProfileMenuSheet`（:378–425），调用点 :217–231，同一文件内唯一调用。
- 结构：`ModalBottomSheet(onDismissRequest = onDismiss)` 里一个
  `Column(modifier = Modifier.padding(bottom = 24.dp))`，五项全是私有的
  `MenuItem`（:428–445）：满宽 `TextButton`＋`padding(horizontal = 8.dp)`，
  里面 `Row` 左对齐放 `bodyLarge` 文字。五项之间没有任何分隔、没有任何
  纵向间距，文字行高就是按钮高度，视觉上连成一整块。
- 五项顺序与显隐（固定顺序，条件只决定显不显）：
  1. 取消置頂／置頂——恒显示，文字随 `pinned` 切换
     （`R.string.unpin_profile`／`R.string.pin_profile`）
  2. 更新——只在 `profile.imported && profile.type != Profile.Type.File`
  3. 編輯——恒显示
  4. 複製——只在 `profile.imported`
  5. 刪除——恒显示
  所以可见项最少 3 项（置頂／編輯／刪除），最多 5 项，分隔必须跟着显隐走，
  不能写死 4 条、不能出现连续两条、不能出现在首项之前或末项之后。
- 状态由调用方 `ProfilesScreen` 的 `state.menuProfile`（:80）驱动：
  点卡片上的 ⋮ → `menuProfile = profile` 弹出；点任意一项先
  `menuProfile = null` 再执行动作（:224、:228）；点遮罩／下滑关闭走
  `onDismissRequest` 同样清掉。分隔是纯展示，不新增任何状态。

## 设计

### 布局／层级

- 不动容器：`ModalBottomSheet`＋`Column`＋`bottom = 24.dp` 全部保留，
  不动 `MenuItem` 的按钮、文字、字号、颜色、点击区域。
- 只在相邻两项之间插一条分隔线：每条线上下各留 4.dp 空白，
  线本身 1.dp 粗、满宽（不缩进，与 `MenuItem` 的满宽按钮同宽；
  文字从 16.dp 起，线满宽是 M3 底部菜单里分隔的常规做法）。
- 数量跟着显隐走：可见 N 项就恰好 N−1 条线。实现上不重构列表——
  在现有五个 `MenuItem` 调用之间按条件插线：
  - 更新项前插线：只在更新项显示时（与更新项同一个 `if` 里）
  - 編輯项前插线：无条件（編輯前面恒有置頂项，恒需一条线）
  - 複製项前插线：只在複製项显示时（与複製项同一个 `if` 里）
  - 刪除项前插线：无条件（刪除前面恒有編輯项，恒需一条线）
  这样任意显隐组合下线数都恰好是 N−1，无双线、无首尾多余线。

### 分隔的 M3 规范（实核，不手画）

- 用官方 `androidx.compose.material3.HorizontalDivider`，不是自己画
  `Box`／`Spacer`＋背景色。仓库已有三处先例：
  `PaywallDialog.kt:195,322`（`HorizontalDivider(color = outlineVariant)`）、
  `MainScreen.kt:1410`（无参）、`NewProfileScreen.kt:231`
  （`ImportDivider`，带 `start = 56.dp` 缩进＋`outlineVariant.copy(alpha = 0.6f)`）。
- 本菜单用满宽无缩进：`HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp),
  color = MaterialTheme.colorScheme.outlineVariant)`。
  - 颜色：`outlineVariant` 是 M3 的 Divider 默认色（`DividerDefaults.color`），
    这里显式写出，与 PaywallDialog 的先例一致；深色／浅色主题自动跟随，
    不写死色值。
  - 粗细：不传 `thickness`，用默认 1.dp（`DividerDefaults.Thickness`）。
  - 间距：`vertical = 4.dp` 是本菜单的留白（上下各 4.dp），不碰 M3 的线本身；
    `MainScreen.kt:1677` 有 `HorizontalDivider(Modifier.padding(vertical = 10.dp))`
    的同款先例。
- 版本核实：`gradle/libs.versions.toml:25` Compose BOM `2025.01.00`
  （material3 1.3.x），`HorizontalDivider(thickness: Dp = DividerDefaults.Thickness,
  color: Color = DividerDefaults.color)` 是当前 API；旧 `Divider` 已废弃，
  不用。

### 交互与反馈

- 不变：点任意一项仍是先关底单再执行动作（调用方 :224、:228 的
  `menuProfile = null` 不动）；点遮罩／下滑关闭不变；无障碍语义不变——
  分隔线不响应点击、不占焦点顺序，读屏不会把它当成菜单项。
- 视觉反馈不变：`TextButton` 自带的涟漪按压效果照旧，分隔线不参与按压。

### 动画

- 不变：`ModalBottomSheet` 自带的 M3 官方进出场动效（底单上滑＋遮罩淡入、
  关闭时反向）照旧；分隔线是底单内容的一部分，随底单一起进出，
  不加任何自定义动画、不加 `animate*`。

### 各状态

- 五项全显（导入的订阅）：4 条线。
- 文件型订阅（无更新项）：3 条线（置頂／編輯／複製／刪除）。
- 未导入（无更新、无複製）：2 条线（置頂／編輯／刪除）。
- 浅色／深色主题：线色跟随 `outlineVariant`，无需另写。
- 横竖屏：底单满宽，线满宽跟随，无需另处理。

## 改动清单（只改这一处）

- `ProfilesScreen.kt` 一处文件：
  1. import `androidx.compose.material3.HorizontalDivider`（按现有
     import 字母序插在 `FloatingActionButton` 与 `Icon` 之间）。
  2. `ProfileMenuSheet` 的 `Column` 里，在五个 `MenuItem` 调用之间按上面
     的规则插 `MenuDivider()`（新建一个私有小函数，与 `MenuItem` 并列，
     只包 `HorizontalDivider` 这一行）。
- 不动：`MenuItem`、调用方、五项的文案／顺序／显隐条件／点击行为、
  底单容器、`bottom = 24.dp`、其他任何文件。

## 验收（对照本卡逐项核）

- 全显 5 项时 4 条线、缺更新 3 条、缺複製 3 条、两者都缺 2 条，无双线、
  无首尾多余线（代码上按条件核对，不依赖真机截图）。
- 线是 `HorizontalDivider`＋`outlineVariant`＋默认 1.dp＋上下 4.dp，
  不是手画的 Box/Spacer。
- 重读改动区、括号平衡、import 位置正确；其余文件零改动。
- 本地 Gradle 起不来，编译靠 CI（发版那步验）。
