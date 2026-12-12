# TuxunDL Windows 中危第二组 1.6.15 设计卡（#33–#42）

基底：Windows 1.6.14（远端 main e6e36bac1626）。全批分组见
`docs/design/win-medium-fixes-1.6.14.md`；本组主题：Linux TUN 杀进程、
系统代理通知/快照、API 超时与错误区分、配置键改写。
代码推上 main 且三端 CI 绿后停下，tag/release/挂包由主代理完成。
本组不新增装饰动画；状态变化只做即时、可读的文字/日志反馈。

## 逐条迷你卡

### #33 Linux TUN pkexec 杀进程丢状态/硬编码端口/正则误杀
- 根因：stop 时先把 pkexecKillPattern 置 null 再杀，失败/取消后模式串丢失；
  探活端口硬编码 9090 无视 controllerPort；pkill 退出码丢弃、杀后不复核；
  pkill -f 模式是正则，路径里的 `.` 等元字符成通配符，可能误杀别的 mihomo。
- 改法：start 时记住 controllerPort，探活/pkill 都用它；杀成功且复核确认
  核心已死后才清 pkexecKillPattern，失败保留模式串以便下次 stop 重试并记日志；
  pkill 模式对路径做正则转义（或等价的精确匹配），不误杀。
- 验法：代码核对清模式串只在确认死亡后；Linux 真机 TUN 停/取消授权后重试。

### #34 Windows 代理写注册表不发通知
- 根因：enable()/disable() 只写注册表，不通知 WinINET，已开浏览器可能继续用旧代理。
- 改法：两处成功后经 JNA（1.6.13 已引入）调 WinINet InternetSetOptionW
  广播 SETTINGS_CHANGED + REFRESH；通知失败只记日志、不把已成功的切换报失败。
- 验法：代码核对两条成功路径都广播；真机开着 Chrome 切代理看是否即时生效。

### #35 enable() 中途失败后快照 stale
- 根因：失败分支 restoreSavedProxy() 后 proxySnapshotTaken 仍 true，恢复返回值
  也被丢弃；用户手动改代理再重试，disable() 会恢复成更早的旧值（与 #18 同根）。
- 改法：enable() 失败且恢复成功后清除 proxySnapshotTaken（下次重拍）；
  恢复失败记日志并在返回值/错误信息里明说，不假装干净。
- 验法：失败→手动改→重试→disable 恢复的是手动改的值，不是旧快照。

### #36 pointsAtAppPort() 残留检测盲区
- 根因：只认 127.0.0.1:port 及 http(s)://127.0.0.1:port 精确形式；
  localhost:7890、分协议 http=...;https=... 写法的残留认不出。
- 改法：归一化比对——分号拆协议段、剥 `协议=` 前缀与 scheme 头、trim、
  localhost 与 127.0.0.1 等价；任一段指向本程序端口即判定命中。
- 验法：本地小用例覆盖 localhost/分协议/带 scheme/无关代理四种写法。

### #37 Linux/macOS 系统代理无快照
- 根因：#28 快照修法只覆盖 Windows；GNOME 直接覆盖 mode/host/port，
  macOS 只开关不保存原 server/port，断开后用户原代理恢复不了。
- 改法：GNOME 与 macOS 各加内存快照：enable 前读并存原 mode、各协议
  host/port（macOS 含 enabled 状态与 server/port、能读到的 autoconfig），
  disable() 按快照恢复；读不到原值时保持现有诚实路径（手动提示），不编造。
  快照语义与 Windows 对齐：恢复前不盲目覆盖他人改动（能比对的比对）。
- 验法：代码核对 enable/disable 对称；Linux/macOS 真机原有手动代理断开后恢复。

### #38 组延迟测试 HTTP 超时小于核心实测耗时
- 根因：groupDelay() 用统一 10 秒请求超时，节点多时核心没答完客户端先断，
  恒返回空 map，UI 显示全部无延迟。
- 改法：groupDelay 单独用更长超时（至少 30 秒，并随单节点 timeoutMs 放大，
  上限封顶防无限等）；HTTP 超时与核心返回空在返回值/日志上可区分，
  不把超时伪装成“全部无延迟”。
- 验法：大分组测速不再恒空；超时路径有明确日志/区分。

### #39 waitReady() 名义 10 秒实际可达数百秒
- 根因：50 次循环每次 version() 都可能挂满 10 秒，无总时限、无取消检查。
- 改法：waitReady 加总时限（约 15 秒 deadline），单次 version() 超时缩短
  （1–2 秒量级）；到总时限即失败返回，不再几分钟卡“处理中”。
  注意与 1.6.14 CoreBridge 的 waitReady 失败清理衔接，不改其语义。
- 验法：端口黑洞时启动在总时限内报错；正常核心启动不回归。

### #40 API 零重试、失败与空数据不可区分、流量重复拉取
- 根因：读接口单次请求，瞬时抖动就空白/冻结；null/空被当“没数据”；
  totals() 与 connections() 是同一端点两份全量快照，可能对不上。
- 改法：get() 对连接拒绝/超时做 1–2 次短退避重试（只读接口）；
  totals()/connections() 共享一份带短 TTL 的 /connections 快照；
  失败与空可区分——优先用不破坏现有调用方的办法（如暴露 lastError 状态），
  若调用点收敛可控再上密封结果；做不到的 UI 区分如实记账，不假装。
- 验法：抖动一次不再空白；同一时刻首页总量与连接页数据一致。

### #41 Windows TUN 提权/wintun 检查只在 UI 层
- 根因：CoreBridge.start(tunMode=true) 本身不查 Elevation.isElevated()、
  不查 wintun.dll，绕过 UI 检查的调用方会让 TUN 静默失败。
- 改法：start() 的 TUN 分支在 Windows 下自查已提权且 wintun.dll 存在
  （与 1.6.14 #32 的解包/校验顺序衔接，解包后查），不满足直接 return false
  并填 lastStartError 明说原因。
- 验法：非提权直调 start(tun) 被拒且文案明确；正常提权 TUN 不回归。

### #42 配置生成字符串手术产生歧义 YAML
- 根因：startsWith("$key:") 精确匹配只换第一个；`mixed-port : 7890`、
  `Mixed-Port:`、重复顶层键都识别不到，新键插文件头与旧键并存，
  核心实际用哪个未定义，端口/控制器可能失控。
- 改法：顶层键归一化匹配（trim、大小写不敏感、冒号前可有空格、剥引号），
  受管键的全部重复顶层出现都删掉（含其缩进块值），再写一份规范键；
  不引入 YAML 库（桌面无此依赖），但删除/保留边界必须逐例核对，
  不误删用户其它顶层键与块内容。与 #19 的 secret/tun 处理口径一致。
- 验法：本地用例覆盖空格键/大小写/重复键/带块值重复键/无关键保留。

## 本组文件分工

- A 棒：SystemProxy.kt（#34–#37）。
- B 棒：CoreBridge.kt（#33、#41）。
- C 棒：MihomoApi.kt（#38–#40；确需改调用点先在小结里说明，只动最小范围）。
- D 棒：ConfigFactory.kt（#42）。
- 总控：本设计卡、版号 1.6.15、CHANGELOG、release-notes、检查点与 CI 收口。
