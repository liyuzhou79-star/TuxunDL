# Win 1.6.19 设计卡 — 中危最后一组 #74（Gradle 依赖校验）

审计表：`~/workspace/your_files/TuxunDL-Win-1.6.12-代码检查表.md` #74。
#73（MSI/EXE 代码签名）要证书、可能花钱，只记录现状、等用户拍板，本版不动。

## #74 现状（对远端 main 3ba77e1c 核实过）

- `desktop/` 及仓库根均无 `verification-metadata.xml`，Gradle 下载依赖不校验
  校验和。fetchCore 的 mihomo/wintun 哈希防线（#30）拦不住这一路：仓库被
  投毒或中间人替换依赖 jar，会直接打进安装包。
- desktop 是独立构建：根 wrapper `gradlew -p desktop`（Gradle 8.10.2），
  `desktop/` 下无 `gradle/` 目录、无 `gradle.properties`。校验文件应放
  `desktop/gradle/verification-metadata.xml`（`-p desktop` 时根项目目录是
  desktop/）。
- 直引依赖：`compose.desktop.currentOs`、`compose.material3`、
  coroutines 1.10.1、serialization-json 1.8.0、jna 5.14.0；插件
  kotlin 2.1.0（jvm/compose/serialization）＋compose 1.7.3。版本全部写死，
  无动态版本，strict 校验不会因上游发新版无故变红。
- `compose.desktop.currentOs` 按构建机平台解析不同原生包
  （desktop-jvm-windows-x64 / linux-x64 / macos-arm64、skiko-awt-runtime-*），
  所以校验和清单必须覆盖三端各自解析的集合，单机生成一份不够。
- 四条桌面 workflow（build-windows / build-linux / build-mac /
  preview-windows-ui）都是 `gradlew -p desktop ... --no-daemon`，
  push `desktop/**` 触发；preview 在 ubuntu 跑 `previewHome`。

## 改法

本地生成不了：VM 里 Gradle daemon 起不来，且 Win/Mac 平台包本地解析不到。
走 CI 生成，三端各一份再合并：

1. 新增 `.github/workflows/generate-verification-metadata.yaml`
   （仅 `workflow_dispatch`，不随 push 跑）：
   - 3 OS 矩阵（windows-latest / ubuntu-latest / macos-latest），
     不用 setup-gradle（无缓存，每个依赖都现下载现算哈希）；
   - 跑之前删掉已有的 `desktop/gradle/verification-metadata.xml`，
     保证每份都是该平台当天解析集合的干净快照；
   - 单次 Gradle 调用跑齐该平台 CI 的全部任务
     （compileKotlin + createDistributable + package*，ubuntu 另加
     previewHome 并装 CJK 字体与 preview workflow 对齐），
     附 `--write-verification-metadata sha256`；
   - 上传生成的 XML 为 artifact。
   - 这条 workflow 长期保留：今后升任何桌面依赖，先跑它重新生成、
     合并、提交，否则 CI 会红——红是故意的绊线。合并前人工看 diff，
     尤其留意意外的版本变化（生成时的信任基础是 HTTPS＋官方仓库＋
     人工审 diff）。
2. 三份 XML 下载后合并取并集（component/artifact/sha256 全并，
   configuration 取一份），提交为 `desktop/gradle/verification-metadata.xml`。
3. 四条桌面 workflow 的 gradle 命令加 `--dependency-verification=strict`
   （文件存在时默认就是 strict，显式写死防日后有人改宽松）。

## 怎么验

只看绿证明不了校验在工作（文件放错位置、Gradle 没读到，CI 照样绿）。
所以分两推：

1. 先推一份故意改错一个全平台共用依赖校验和的 metadata＋strict 旗：
   四条 workflow 应全红、报校验失败——证明文件位置对、校验真生效；
   若同时有缺项，错误里一并暴露。
2. 再推正确版：四条全绿，证明三端解析集合覆盖齐、校验全过。

## #73 现状（只记录）

build-windows.yaml 无 signtool 步骤、desktop/build.gradle.kts 无签名
配置，MSI/EXE 仍未签名，SmartScreen 会拦。接 Azure Trusted Signing 或
代码签名证书都要花钱/办证，等用户拍板，本版未动手。

## 本版不做（记录待议）

- 根 wrapper 的 `distributionSha256Sum`：根 wrapper 与安卓共用，
  动它牵连安卓线，留待两线协调。
- 安卓根构建的 dependency verification：安卓线的事，不在本组范围。
- WiX 工具集等 Compose 插件自行下载的东西不在 Gradle 依赖校验覆盖内，
  是既有状态，本版不处理。

## 收尾

版号 Win 1.6.18 → 1.6.19（build.gradle.kts else 分支＋注释、
UpdateCheck.kt WINDOWS_VERSION；Linux 1.1.2 / Mac 1.0.2 不动）；
CHANGELOG 顶部加 Windows 1.6.19 入口并把 1.6.18 标题补「（已发布）」；
release-notes-win-v1.6.19.md 公开文风。本版对用户无功能变化，
发布说明如实写构建供应链加固，不夸大。

## 实测发现（2026-12-12 执行记录）

生成 workflow 三端跑通（run 48934207702），合并后 127 个组件、238 个
artifact 校验和，三端平台包（desktop-jvm-*/skiko-awt-runtime-*）齐全。
负向测试踩到两个坑，都已处理：

1. **缓存命中不复验**：setup-gradle 缓存命中时依赖不下载，改错的校验和
   也拦不住（四条 workflow 全绿）。校验发生在下载时；缓存里的文件是
   当初下载时验过的（本版起）。负向测试必须加 `--refresh-dependencies`
   强制重下载才有意义，测完已撤掉该旗（常驻会让每次 CI 重下全部依赖）。
2. **插件 marker POM 两仓字节不同**：四个插件 marker（kotlin jvm /
   compose / serialization、org.jetbrains.compose）的 POM，Maven Central
   与 Gradle Plugin Portal 提供的字节不一样（Central 是完整 POM，
   Portal 是生成的精简版）。生成时冷解析走 Central 记录其校验和，CI
   缓存里记的来源是 Portal，强制重下载即对不上。修法：每个 marker POM
   在 verification-metadata.xml 里同时钉两份官方校验和（多 sha256 条目，
   origin 标明来源），哪个仓库供货都验得过。**今后重新生成校验和时，
   合并后必须把这四条 Portal 校验和补回去**，否则下一次缓存失效/
   强制刷新时构建会红在 marker 上。

负向测试最终形态：双校验和＋故意改错 jna 校验和＋强制重下载，四条
workflow 全红、失败清单只有 jna 一个——证明校验真生效且覆盖完整。
随后恢复正确校验和、撤强制重下载旗，收尾版号 1.6.19。
