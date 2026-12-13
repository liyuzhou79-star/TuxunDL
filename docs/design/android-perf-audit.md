# 安卓性能审计设计卡（1.7.44）

三棒审计合并去重：高 3 / 中 13 / 低 11。铁律：只修毛病不改已定型样子，性能优化不改行为语义。收益量不出的如实写量不出，不编数字。

## 清单与处置

### 高
- A1 TrafficSampler.init 同步跑在 Application.onCreate，跨进程读 ServiceStore 首帧前拉起 :background 并阻塞主线程。修：init 挪 IO 线程、原子防重入、dailyStore 就绪回调；writer 清历史→restore 顺序不变。
- A2 首屏 fetch() 串行 5+ Binder 查询且冷启动跑两遍，含 providers/逐组节点全量 JSON 解析、订阅解密+Keystore。修：fetch 合并去抖（脏标记补一遍）、独立查询并行；Go 轻量接口（providersCount/mainSelector/activeSummary）记账另批（动桥接口需单独验证）。
- B1 采样写者每秒 fsync 写盘（约 3 次/秒）、息屏照跑。修：live 镜像文件改 tmp+rename 不 fsync（读端已有 stale 判定+.bak 回退）；history/daily/monthly 主文件仍每 10 秒原子写，.bak 复制降频到每分钟一次，账本最多丢 10 秒口径不变。

### 中
- A3 :background 冷启动 rescheduleAll N+1 Room 查询。修：Dao 批量查询。
- A4 UiStore 反复新建（冷启动 ≥10 次），构造时 hideAppIcon 默认值发 PackageManager Binder 调用。修：默认值懒求值（语义不变）；首页 composable 共用实例/单例缓存视改动面决定；Theme colorScheme remember。
- A5 KillSwitchBanner composition 里同步读跨进程 ServiceStore。修：并入 MainUiState，fetch 在 IO 读。
- A6 更新检查主线程读 prefs+notes 文件且读两遍。修：IO 读、复用 snapshot、notes 延迟读。
- B2 UI 进程 readerLoop 永不停、息屏解析 JSON。修：可见性门控，不可见挂起、变可见立即跑一轮。
- B3 隧道关着双进程 3 秒/5 秒空转。修：idle 退避封顶 30 秒 + 隧道启动事件 poke（无 poke 路径则只退避并记账语义延迟）。
- B4 节点探针每 15 秒真实请求息屏不降频。降频改延迟图密度属可见语义，记账等拍板；本批只做参数解析 mtime 缓存。
- B5 Widget 每 5 秒无条件三写+刷新。修：无 widget/hideDetails/息屏跳过，三键合并一次 edit。
- B6 主页在子页面底下仍每秒同步。修：ticker 加 activityStarted 门控，流量告警拆低频 job。
- B7 分应用代理页全量图标驻留。修：行内懒加载 + 有上限 LruCache，样子不变。
- C3 resConfigs 限定 App 实际 8 语言，省约 0.85-0.95MB（arsc 实测）。修：加 resConfigs 并验证 zh-rTW/zh-rHK 不被误剔（CI 产物核查）。
- C5 about_globe.png 转 WebP，省约 114KB（实测）。画质需目检，记真机待验。

### 低（顺手）
- A7 每次 onCreate 重设动态快捷方式：版本+语言+隐藏标记未变跳过。
- A9 maybeAutoBackup 挡事件循环：改异步；fetch 三处 prefs 写值变才写。
- A11 Geo 解压两进程各一份：只在一个进程做。
- B8 Tor 心跳 4→8 秒、看门狗 5→10 秒（20 秒阈值余量内）、心跳只更新 mtime。
- B9 ProfileWorker 人为 delay 占 FGS：看门狗改完成即查；30 秒延迟删或写明理由（核实后定）。
- B10 剪贴板旧定时器不取消：保存引用 post 前 removeCallbacks。
- B11 InstallConfigActivity MainScope 未取消：onDestroy cancel。
- C6 dependenciesInfo includeInApk=false（省约 9.6KB）、META-INF LICENSE 去重留一份（省约 17.8KB）。
- A8 首页 Column 全量 compose：有布局跳动风险，记账可选不做。
- A10 Baseline Profile：需真机/CI 生成流程，记账单独排期（包内已有 baseline.prof 约 7KB，来源待核）。
- C1 geo 三件套 7z 压缩存储省约 4.0MiB：需 Go 桥解压路径，记账另批。
- C2 BundleMRS 剔 asn 子集省约 4.3MiB：兼容面收窄需用户拍板，记账。
- C4 cn-direct 两份 mrs 与 BundleMRS 重复省 554KB：需 7z 抽取路径，与 C1 同批记账。
- C6 zxing 依赖行删除：APK 收益 0 且要重跑 verification-metadata，记账顺手下次升依赖时做。

## 包体积构成（1.7.43 arm64 实测 63,046,305 B）
lib .so 56.1%（libclash 21.7MB、libgojni 8.4MB、libtor 3.1MB、MLKit barhopper 2.1MB）；assets 34.3%（BundleMRS.7z 9.5MB、ASN.mmdb 5.1MB、geoip.metadb 4.2MB、geosite.dat 1.3MB、cn mrs 0.55MB、MLKit 模型 0.88MB）；dex 5.1%；arsc 3.3%；res 0.9%。R8/shrinkResources/ABI splits 均已开对。

## 核实没问题（摘要）
无 WakeLock、无 WorkManager、闹钟克制、通知刷新已感知息屏、Flow 无泄漏、内存各缓存有上限、无静态 Activity 泄漏、Room 无主线程查询、CrashLog/Global init 轻量。

## 真机待验
冷启动体感/TTID、流量图息屏后回前台数据连续、widget 刷新、子页面停留主页状态、图标页滚动、语言回落（繁体/港版）、关于页地球图画质、Tor 心跳、订阅定时更新。
