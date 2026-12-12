# 安卓记账残余清理（1.7.41）

起点 main faecba3e（1.7.40 收尾）。铁律：只修毛病不改已定型样子，行为不变。

## 1. Lint NewApi baseline 11 条（app/lint-baseline.xml）
全部是 API 23/24 调用，逐条修到 baseline 清空：
- CrashLog.kt `XXX` 时区模式（API 24）：改 `Z` 模式或 API 守卫双格式，日志时间格式观感不变。
- getSystemService(Class)（API 23）×5（DialerReceiver、ProxyScheduler×4）：改字符串版 `getSystemService(Context.XXX_SERVICE) as T`，行为一致。
- isIgnoringBatteryOptimizations（API 23）：API<23 无 Doze 白名单概念，守卫返回与现行语义一致的值（先看调用方怎么用再定 true/false）。
- setExactAndAllowWhileIdle/setAndAllowWhileIdle（API 23）×3：API<23 回落 setExact/set（API 19+），定时语义不变。
- SelfUpdate contentLengthLong（API 24）×2：改解析 Content-Length 头（与低危三批同口径）。
修完删 baseline 文件或留空 baseline；lintOptions 里 baseline 引用同步处理，CI lint 门仍 abortOnError。

## 2. security-crypto 1.1.0 弃用迁移（:service 模块）
评估存量用途（EncryptedSharedPreferences/MasterKey 等）与存量数据（应用锁秘密等）。
目标：迁 Keystore 直用 AES-GCM（与 #71 SourceCrypto 同口径）。
硬约束：旧数据必须能读、迁移不锁死用户；API 21/22 无 Keystore AES 密钥的边界如实声明。
风险大则第一步：新写走新路、旧读兼容双读，依赖暂留只读旧数据；做到哪如实汇报。
若本批能完整迁移并删依赖，升依赖记得重跑 verification-metadata。

## 3. dataBinding 记账
根 build.gradle.kts 对除 hideapi 外全模块开 dataBinding；core/build.gradle.kts 借 `android.databinding.tool.ext.capitalizeUS`。
核实：有没有布局真用 `<layout>` 数据绑定、有没有生成 Binding 类被引用。
能关就关：capitalizeUS 换 Kotlin 标准写法（replaceFirstChar uppercase），dataBinding 全关，CI 构建验证。
关不了写明哪处真在用、保留原因。
