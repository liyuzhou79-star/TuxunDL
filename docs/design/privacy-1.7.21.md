# 1.7.21 迷你设计卡（隐私扩容第一组：骨架＋防偷看）

总卡：docs/design/privacy-expansion.md。本版只落能真工作的行，不放死开关：
DNS 防泄漏（1.7.22）、断网保护（1.7.23）、订阅走代理（1.7.22）、
清痕迹组（1.7.24）的行本版不出现，骨架留位、随版长出来。

## 布局
- 设置页隐私栏直显：隐藏图标 → 恢复码入口 → 应用锁 → 指纹解锁
  （条件行，AnimatedVisibility 展开/收起）→ IPv6（用户亲定留在外面）
  → 「更多隐私」入口行（盾牌图标，副标题说明全部隐私设置都在里面，
  含从最近任务隐藏/允许局域网/流量嗅探已移入）。
- 从最近任务隐藏、允许局域网、流量嗅探从设置页移走，只在更多页出现，
  存储键与行为不变。
- 「更多隐私」页：新 Activity＋Screen，Scaffold＋SubTopBar＋单
  verticalScroll，底部安全边距。两组：
  - 防泄漏：允许局域网、IPv6、流量嗅探（与覆写同源，未加载完禁用）。
  - 防偷看：应用锁入口、指纹解锁（条件行）、应用锁超时入口、
    防截屏录屏、通知隐藏细节、隐藏图标、恢复码入口、从最近任务隐藏。
  - 清痕迹组等 1.7.24 有真行了再出现，不摆空组。
- 组件抽共享：SettingsSectionTitle/SettingsEntryCard/SettingsSwitchCard
  从 SettingsScreen.kt 抽到 ui/SettingsCards.kt，两页共用一份。
  开关卡整行可点切换（行点击转发开关），禁用时整行不响应；
  入口卡加 enabled 态（禁用时文字/图标降透明度、不可点）。
- 状态同源：每开关一个存储键；设置页与更多页 onResume 都重读
  （UiStore 字段＋覆写三项），返回即一致。

## 防截屏录屏
- 新键 UiStore.privacy_anti_screenshot（默认关）。
- 唯一判定 AppLockManager.secureFlagEnabled(store) =
  应用锁已配置 || 防截屏开关；Activity 创建与 refreshSecureFlags
  都走它。拨动即 refreshSecureFlags 刷所有存活 Activity。
- 应用锁开着时副标题追加「应用锁开启时始终防截屏」，开关照常可拨
  （存自己的值，关锁后按它生效），不出现假状态。

## 通知隐藏细节
- 新键 ServiceStore.privacy_hide_notification（默认关）：通知在
  :background 进程，ServiceStore 走 MultiProcessPreference，
  是两进程同源的现成路径（与 dynamicNotification 同款）。
- 动态/静态两模块都生效：隐藏时标题只剩「已连接」、无订阅名/
  速率/累计，VISIBILITY_SECRET 锁屏不显示；动态模块隐藏时停
  每秒流量刷新。拨动发 ACTION_PRIVACY_NOTIFICATION_CHANGED 广播，
  服务在跑就立刻重发通知，不用等重连。
- 载入中通知只有「载入中」无细节，不动。断网保护告警通知
  （1.7.23）不受此开关影响，届时单独建。

## 应用锁超时入口
- 已有功能只露入口：右侧显示当前值（立即/N 分钟），点开单选弹窗，
  选项与 AppLockSetup 完全一致（立即、1、5、10、30 分钟），
  写同一个 appLockRelockMinutes 键。应用锁未开时整行禁用，
  副标题「先开启应用锁」。

## 字符串与图标
- 新增 app 字符串 7 语言：privacy_more/_summary、privacy_group_leak、
  privacy_group_peek、privacy_anti_screenshot/_summary/_by_lock、
  privacy_hide_notification/_summary、privacy_relock_need_lock。
  service 模块新增 privacy_notification_connected（8 个 values 目录，
  含 zh-HK，与该模块现有口径一致）。
- 新图标（design 模块，Material 官方路径 24dp）：
  ic_baseline_shield（更多隐私入口）、ic_baseline_notifications_off
  （通知隐藏）；防截屏复用 app 的 ic_baseline_fullscreen。

## 验证
- CI Build Debug 绿；真机清单随交付：隐私栏只剩直显六行、更多页
  两组滚到底、两处拨同一开关一致、防截屏四种组合、通知隐藏
  连接中拨动即时生效＋锁屏不显示、超时入口改值与 AppLockSetup 一致。
