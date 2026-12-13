# 安卓去 FREE ＋ 電視版 1.0.0 設計卡

用戶親令（2026-12-13）：把文件里的 FREE 去掉，推出安卓電視版，正式發布 1.0.0 版本。

## 盤點結論（2026-12-13，三棒只讀遠端 main@3517b419）

- 手機版 1.7.47 已推 main（進入動畫觸發批），正式 Release 仍 v1.7.46。本批收尾手機版號 1.7.48/107048。
- flavor 共四個（根 build.gradle.kts，dimension feature）：alpha（默認）、meta（VIP，已下架只剩編譯檢查）、free（現行發行）、tv（0.1.0 Beta 骨架，獨立包名 com.tuxundl.android.tv、IS_TV=true、Leanback 入口/banner 已在主 manifest、build-tv.yaml 已存在、tv-v0.1.0-beta 標籤已發過）。
- alpha 與 free 功能完全等價：同 applicationId com.tuxundl.android、同 PAYWALL/IS_TV/PREMIUM、同 Tor/foss sourceSet、同依賴、manifest 三份逐字相同；BuildConfig.FLAVOR 全倉無讀者。簽名只有 buildType 級一把鑰匙，不分 flavor。
- 產物名 -free- 是 build-release.yaml 改名出來的；AGP 原產物帶 flavor 名。
- 更新檢查 UpdateCheck.pickAsset：只認 ^v\d+\.\d+\.\d+$ 標籤；變體標記 paid/free 子串，有標記必須命中、無標記走純 ABI fallback。去 -free- 後存量舊版靠 fallback 正常選包。紅線：TV 包不得與手機包同 Release 頁（fallback firstOrNull 可能誤挑），電視走獨立標籤 tv-v1.0.0（裸 v1.0.0 已被手機舊版佔用，且電視版號將來超手機會被誤認更新）。
- TV 缺口不在 Manifest，在焦點與大屏：節點頁組行/節點行 indication=null 焦點不可見（頭號必修）；共用行組件（SwitchRow/ValueRow/SelectRow/SettingsEntryCard）ripple 焦點太淡；圖案鎖純拖拽 TV 會鎖死；主頁磚塊長按編輯模式遙控器無法拖、返回直接退 App；無大屏佈局（單欄拉滿 960dp、字號手機規格、邊距 16dp 無 overscan 安全區）；主要頁無初始焦點；掃 QR 入口 TV 還在。導航是主頁磚塊+獨立 Activity、列表全 LazyColumn/verticalScroll、無滑動刪除，D-pad 基礎通路通。

## 方案

### 1. 去 FREE：刪 free flavor，發行切 alpha
- 刪根 build.gradle.kts create("free") 與 getByName("free")、app/build.gradle.kts getByName("free") 與 freeImplementation×2、core/build.gradle.kts golang create("free")、app/src/free/AndroidManifest.xml；提 free 的註釋順手清。
- build-release.yaml：assembleAlphaRelease，產物改名 tuxundl-<版>-<abi>.apk（去 -free-），output-metadata-free.json 改 output-metadata.json。
- UpdateCheck.pickAsset：刪 paid/free 變體邏輯，顯式排除 legacy/tv，按 ABI 選；存量舊版靠無標記 fallback 過渡（已核實）。
- README 中英文件名表同步；歷史 release-notes/CHANGELOG/設計卡/LICENSE 不動（當時事實）。
- meta flavor 不順手刪（.vip 存量與編譯檢查牽動，另一件事）。
- 理由：alpha≡free，刪 free 後發行 variant 變成 CI 三路一直在編的 alpha，覆蓋面變好；同包名同簽名同版本線，覆蓋升級零影響；verification-metadata 無需重生（alpha 任務本就是生成來源）。

### 2. 電視版 1.0.0：沿用 tv flavor 獨立版號線
- tv flavor 四處 bump：versionName 1.0.0、versionCode 10000（>Beta 100，可覆蓋升級保數據）、release_name v1.0.0、release_code 10000。手機版號一行不動。
- build-tv.yaml 文件名去 -beta 改 tuxundl-tv-1.0.0-<abi>.apk，artifact 名同步。電視文件名不含 free/paid/legacy 子串。
- 發布口徑：標籤 tv-v1.0.0 獨立 Release 頁（發版主代理人工建頁掛 2 個電視 APK），不進手機 Release 頁，不用 build-release 發電視（會改寫手機版號）。
- TV Manifest：新建 app/src/tv/AndroidManifest.xml，tools:node="remove" 摘 widget/QS tile/撥號隱藏 receiver 等電視死組件。
- banner 已有 320×180 合規，照 T 圖標深藍底核對視覺，不合再重畫。

### 3. TV 焦點與大屏（全部 IS_TV 門控或「焦點才出現」增量，手機零改動）
- 節點頁組標題行+節點行+DelayCell 加 tvFocusBorder。
- 共用行組件統一 tvFocusBorder：Components.kt SwitchRow/ValueRow/ClickRow/SelectRow 對話框行、SettingsScreen SettingsEntryCard。
- 圖案鎖：IS_TV 隱藏圖案鎖設置入口，已設圖案存量給 PIN 兜底路徑，不許鎖死。
- 主頁編輯模式：IS_TV 長按不進編輯模式。
- 大屏最小適配：共用 wrapper 內容限寬居中（max 約 840dp）+左右安全邊距，IS_TV/寬度條件觸發；TV 字號放大一檔（Theme 層按 IS_TV 切 Typography）。不逐頁改、不重排手機 UI。
- 初始焦點：Proxy/Profiles/Settings/NewProfile 進頁落焦第一個可操作項。
- 手機專屬入口 TV 隱藏：掃 QR、震動調校、生物識別入口。
- 連接/斷開/選節點/測速全程 D-pad 可達：電源圈已有初始焦點+邊框，節點頁測速入口焦點可見核對。

### 4. 發布說明
- release-notes/release-notes-tv-v1.0.0.md：公開文風簡體中文，寫清電視安裝（側載 APK、arm64/v7a 怎麼選）、遙控器操作（方向鍵移動、確認鍵選擇、返回鍵回退、長按）、與手機版可共存、Beta 可覆蓋升級。
- 手機 1.7.48 release-notes/release-notes-v1.7.48.md：寫清文件名去 FREE（內容不變、覆蓋升級照常）、電視版 1.0.0 另頁發布。下載節 Win 1.6.23/Linux 1.1.4/Mac 1.0.3。

## 驗證
- CI 三路（Build Debug/Pre-Release/Publish Package）＋build-tv dispatch 綠；build-release 產物名核對去 FREE。
- 無真電視：焦點落點、BottomSheet/Dropdown 焦點、SAF 缺失、VPN 授權彈窗 D-pad 可達性、overscan 裁切，全部真機待驗，如實寫。
