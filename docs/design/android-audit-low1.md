# 安卓审计低危第一批（1.7.35）设计卡

基线：main 176daaf0（1.7.34 收尾）。审计表：TuxunDL-Android-1.7.25-代码检查表.md 低危段。
本批修 30 条：#101–115、#123–130、#133、#134、#136–141。
记账跳过：Tor #116–122（用户令 Tor 先放着）；#108（首页加「上次检查时间」可见文字）、#131（渐变滑块拇指颜色）、#132（延迟分档颜色，用户 1.7.19 亲定）、#135（电源键连接中可点取消，改已定型交互）——四条涉及改样子/改交互，按铁律等用户点头，本批不动。

铁律：只修毛病，不改已定型视觉设计（组件长相/布局/样式/颜色/动画观感）。动画类只停「看不见还在算」的工作，观感不变。

## A 棒 服务核心（service/ + core Go）
- #101 Module.kt finally 注销接收器逐个 try/catch。
- #102 SuspendModule 假挂起：删模块与 Go Suspend 空函数及接线（先核实引用面，含 JNI 声明；删不干净则保留空实现但删死分支并注明）。行为不变（本来就是空操作）。
- #103 listenHttp 失败记错误日志并写入 reason/状态提示，不静默。
- #104 ClashRuntime modules 列表无人读：删列表（保留模块启动逻辑）。
- #109 resolveDns 死代码删除（核实全仓无调用）。
- #110 ProfileReceiver intent-filter 占位符 `{applicationId}` 改 `${applicationId}`。
- #113 ClashManager 日志观察者 finally 里 unsubscribeLogcat 并清 logSubscription。
- #115 TimeZoneModule 传 getOffset(now)（含 DST）而非 rawOffset。

## B 棒 订阅/配置（service/ + app ProfilesActivity）
- #105 定时更新：RTC→RTC_WAKEUP；锚点改 DB 上次成功更新时间（无记录时用 exists() 判空，不再 lastModified==0 误触发）。
- #106 未导入订阅 update 给可见提示（新串 7 语言）；patch 编辑保留原 upload/download/total/expire，不清零。
- #107 全部更新中途失败也出汇总（已发出 N、未发出 M，新串 7 语言），不清掉已发出的 updatingUuids 状态。
- #111 directOnce 真走直连时才消费；waiting/directOnce 集合改加锁串行化读-改-写。
- #112 删订阅：清 activeProfile（删活跃时自动切到其他订阅或置空并提示）、删 custom-rules/<uuid>.json 与状态边车、清 waiting/directOnce。
- #114 CnDirect/CustomRules 块剥除循环处理所有块；END 缺失的残块按规则行特征整段清理，不留孤儿。

## C 棒 隐私/备份（app util + design Clipboard）
- #123 恢复订阅时 patch 写回 interval 再 commit。
- #124 导出选择器回调前保持 working=true 防重复点；待导出字节先落临时文件，选择器回调从文件复制，转屏不丢。
- #125 所有复制点统一走 copySensitive（含 SettingsScreen Windows 链接直拷）；设置文案改如实边界（改现有串 7 语言：通过复制按钮复制的内容 60 秒后清除，进程被杀时不清）。文案是说明文字修正，不改布局。
- #126 日志保留期：按行内时间戳截断当前日志文件超期行（或按天轮转，二选一取改动小者）；崩溃记录「最新一条保留」例外写进文案（改现有串 7 语言）；清扫先删后写时间戳，删失败下次重试。
- #127 导入信封校验：iterations ≥100,000、salt ≥16 字节、iv ==12 字节，不合格拒绝并提示（新串 7 语言）；导出密码下限 6→8 位并提示（改现有串/新串 7 语言）。注意：旧版导出的合法备份（210k/16/12）必须仍能导入。
- #128 network_security_config 移除 user CA 信任（核实订阅拉取走 Go 核心不吃此配置；更新检查/WebView 只信系统 CA）。
- #129 指纹解锁绑定 Keystore 密钥 + CryptoObject，setInvalidatedByBiometricEnrollment(true)；指纹集合变化后要求输秘密重新绑定（新串 7 语言）。输秘密解锁路径不变。

## D 棒 UI 行为/无障碍（app ui/，不动样子）
- #130 OverrideRows 五处 current!! 改 ?.let/smart cast。
- #133 搜索 forceExpand 时分组头禁用折叠切换（箭头不假装可点；不改样式）。
- #134 流量阈值弹窗空输入禁用确定按钮（或提示 1–999，新串 7 语言，二选一取禁用+原有范围校验）。
- #136 电源圆环无限动画仅在需要阶段/动画风格开启时创建；停机/精简模式不跑。观感不变。
- #137 首页砖块摇摆动画仅编辑模式创建。
- #138 吉祥物 sway 仅 motion 开启时创建。
- #139 IconButton 内图标补 contentDescription（复用现有串优先，新串 7 语言）；纯装饰图标保持 null。
- #140 BaseActivity ActivityManager 安全调用，拿不到降级跳过不崩。
- #141 通知权限只首次请求一次，记拒绝状态不再反复 launch。

## 收尾
版号 1.7.35/107035；CHANGELOG 新增 1.7.35 入口、1.7.34 补「（已发布）」、1.7.33 注明随 1.7.34 发布；release-notes-v1.7.35.md 公开文风简体中文，下载节 Win 1.6.23/Linux 1.1.2/Mac 1.0.2。CI 绿停发版前。
