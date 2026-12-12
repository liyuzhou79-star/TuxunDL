# 隐藏图标锁死修复 1.7.20（迷你设计卡）

## Bug

设置里打开「隐藏图标」后桌面图标消失，拨号盘输恢复码 `*#*#8898635#*#*`
打不开 App，人被锁在外面（2026-12-12 用户真机报，魅族 20 / Flyme / Android 16）。

## 现状与根因判断

- 隐藏图标 = `setComponentEnabledSetting` 禁用 `.MainActivityAlias`
  （`SettingsActivity.onHideAppIconChange`），状态存 `uiStore.hideAppIcon`。
- `DialerReceiver`（manifest 注册，`SECRET_CODE` host=8898635，exported）
  收到广播后只做一件事：`startActivity(MainActivity)`，不恢复图标、
  不同步开关状态。
- 嫌疑①：Flyme 拨号盘不转发第三方 secret code，广播根本没到。
  App 侧修不了，只能靠事前告知别的恢复路径兜底。
- 嫌疑②：广播到了，但 Android 10 起后台拉起界面受限（Android 16 严格执行），
  接收器里直接 `startActivity` 被系统默默丢掉——没有豁免条件时必现。
  这一条只要广播能到就成立，是主嫌疑。
- 两条嫌疑的共同点：旧修法把「打开 App」全押在一次后台 `startActivity` 上，
  且失败时什么都不留（图标不恢复、没通知、开关状态还停在「已隐藏」），
  用户没有任何第二条路。

## 修法

### DialerReceiver 重写（三件事，互为兜底）

1. **先恢复图标**：把 `.MainActivityAlias` 设回 ENABLED，
   `uiStore.hideAppIcon = false` 同步开关状态。哪怕通知权限被拒、
   界面拉不起来，用户也能从桌面图标重新进 App，不再锁死。
   代价：输码即取消隐藏，想再藏要回设置里重新开——锁死 bug 面前安全优先。
2. **弹高优先级通知**：渠道 `dialer_recovery`（IMPORTANCE_HIGH），
   点通知（或通知上的「打开」按钮）进 MainActivity，auto-cancel。
   通知点击是用户真实操作，不受后台拉起限制拦——
   同 `ProxyScheduler.notifyStartFailed` 已验证的路子，照抄其形状
   （渠道现建、PendingIntent IMMUTABLE、SecurityException 兜底）。
3. **保留尽力而为的直接拉起**：豁免场景（App 在前台等）下秒开；
   被系统丢掉也无害，通知和图标还在。

### 打开隐藏开关前先弹窗

- 开关从关→开时先弹 M3 AlertDialog，写明三件事：图标会从桌面消失；
  恢复码 `*#*#8898635#*#*` 在拨号盘输入，输完图标恢复并弹通知点开；
  拨号盘没反应时走「设置 → 应用 → TuxunDL → 打开」。
- 点「隐藏」才真隐藏；点「取消」或划掉弹窗，开关保持关。
- 关→开以外的方向（取消隐藏）不弹窗，直接生效。

## 交互与状态

- 弹窗是设置页现有 AlertDialog 形状（同语言/应用锁弹窗），无新组件。
- 输码恢复后设置页开关显示为关（uiStore 已同步），与桌面图标一致。
- 通知文案不含订阅/节点信息，只说图标已恢复、点开 App。
- 新字符串进 app 模块，7 语言齐（en/zh/zh-TW/ja/ko/ru/vi）。

## 验证

- CI：push main 触发 Build Debug，三端桌面构建不受影响（只动安卓文件）。
- 真机待验：隐藏图标 → 拨号盘输码 → 通知弹出、图标恢复、点通知进 App、
  设置开关已变回关；弹窗取消时图标不消失；通知权限拒绝时输码仍恢复图标。
  若 Flyme 拨号盘确实不转发（嫌疑①），真机这一步会暴露，
  届时靠弹窗里写的设置路径恢复，并再想别的入口。
