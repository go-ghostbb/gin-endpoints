# Gin Endpoints

[English](README.md) | 繁體中文

GoLand／IntelliJ IDEA Ultimate（需安裝 Go plugin）的 [gin](https://github.com/gin-gonic/gin) 路由外掛：
列出專案中每一條 gin 路由實際對外的路徑，包含所有 `Group()` 前綴。

## 為什麼需要

內建的 Endpoints 只會在**同一個函式內**用區域變數追 `Group()`，所以下面這種最常見的寫法，前綴就會遺失：

```go
// main.go
v1 := r.Group("/api/v1")
user.RegisterRoutes(v1.Group("/users"))

// user/routes.go：內建 Endpoints 只看得到 "/:id"
func RegisterRoutes(g *gin.RouterGroup) {
    g.GET("/:id", h.Get)   // 本外掛：GET /api/v1/users/:id
}
```

本外掛會跨函式、跨 package 追蹤 router group：函式參數、回傳值、struct 欄位、interface 方法、匿名函式都能推導。

## 功能

- **Gin Routes 工具視窗**（右側）：列出 Method、Path、Handler、位置。
  - 可以過濾、排序。
  - 雙擊跳到註冊處。
  - 右鍵可「Go to Handler」或「Copy Path」。
  - 程式碼變動後自動更新。
- **行尾路由提示**：在註冊那一行的行尾以小字顯示 `🍸 GET /api/v1/users/:id`。
  - 滑過出現底線，點擊跳出選單：Copy Path、Copy URL、Copy as cURL、Show in Gin Routes、Go to Handler。
  - Copy URL／cURL 使用的 Base URL 也在同一個選單設定（預設 `http://localhost:8080`，每個專案各自保存）。
  - 可從 Gin Routes 工具列的切換按鈕開關。
- **Search Everywhere**：連按兩下 <kbd>Shift</kbd>，切到「Gin Routes」分頁。
  - 可以用路徑或 handler 模糊搜尋。
  - 可以加 method 前綴，例如 `POST /users`。
  - 也可以直接貼實際 URL，例如 `http://localhost:8080/api/v1/users/42?x=1`，會找到 `/api/v1/users/:id`。
- **內建 Endpoints 整合**：在 Endpoints 工具視窗的 framework 篩選中新增「Gin」。
  內建的 URL 搜尋與 HTTP Client 也能解析到 gin 路由。
  需要內建的 Microservices 外掛，GoLand 與 IntelliJ IDEA Ultimate 都有附。

## 安裝

1. 下載外掛 ZIP，或自行建置（見[開發](#開發)）。
2. 到 *Settings → Plugins → ⚙ → Install Plugin from Disk...* 選擇 ZIP。

需求：GoLand 2025.3 以上，或 IntelliJ IDEA Ultimate 2025.3 以上並安裝 Go plugin。

## 支援的寫法

| 情境 | 範例 |
|---|---|
| 區域變數、巢狀 group、`{}` 區塊 | `v1 := r.Group("/v1"); v1.GET(...)` |
| 透過函式參數跨檔案、跨 package 傳遞 | `user.Register(v1.Group("/users"))` |
| 同一個函式掛在多個 group 下（每個 group 各列一條） | `registerCommon(v1); registerCommon(v2)` |
| 函式回傳 group | `func newOps(e *gin.Engine) *gin.RouterGroup { return e.Group("/ops") }` |
| struct 欄位、constructor | `&AdminRouter{group: g}` → `a.group.GET(...)` |
| 經由 interface 方法呼叫（以型別比對實作） | `for _, c := range ctrls { c.Register(api) }` |
| 匿名函式（立即呼叫、指派給變數） | `func(g *gin.RouterGroup){...}(r.Group("/x"))` |
| 串接、`Use()` | `r.Group("/x").Use(mw).GET(...)` |
| 路徑運算 | 常數、`+` 串接、`fmt.Sprintf`、`path.Join` |
| 註冊方法 | `GET POST PUT PATCH DELETE HEAD OPTIONS Any Handle Match Static StaticFS StaticFile StaticFileFS` |

無法靜態推導的部分（例如從設定檔讀出的前綴）會顯示為 `{cfg.Prefix}` 或 `{?}` 並加上波浪底線，路由仍會列出。
`*gin.Engine` 一律視為根路徑 `/`。`_test.go` 與 `vendor/` 不納入。

## 效能

分析結果會快取，直到 Go 程式碼變動才重算。分析在背景執行，不會卡住編輯器：
100 個 package、1,200 條路由的專案約 2 秒，400 個 package、4,800 條路由約 5 秒。
量測方式、數據，以及怎麼看自己專案的數字，見 [docs/PERFORMANCE.zh-TW.md](docs/PERFORMANCE.zh-TW.md)。

## 開發

需求：JDK 21 以上（可用 GoLand 內附的 JBR）。

```bash
# 用本機 GoLand 建置，免下載（也可以寫在 ~/.gradle/gradle.properties）
./gradlew buildPlugin -PplatformLocalPath="$HOME/Applications/GoLand.app"

# 啟動沙盒 IDE 試用，開啟 samples/gin-demo 驗證
./gradlew runIde -PplatformLocalPath="$HOME/Applications/GoLand.app"
```

產出的外掛 ZIP 在 `build/distributions/`。

改完程式後要重開 `runIde` 才會生效；這個外掛目前無法動態重新載入。
`./gradlew prepareSandbox_runIde` 可以只更新沙盒，不啟動 IDE。

### 測試

```bash
./gradlew test -PplatformLocalPath="$HOME/Applications/GoLand.app"

# 額外跑效能規模曲線（25～400 個 package）
./gradlew test --tests '*GinPerformanceTest*' -PginPerfScaling=true -PplatformLocalPath="$HOME/Applications/GoLand.app"
```

| 測試 | 內容 |
|---|---|
| `GinRouteCollectorTest` | 整合測試：在真的 Go 專案上跑分析。`samples/gin-demo` 本身就是測試資料，註解裡寫的預期路徑都會被驗證 |
| `GinPerformanceTest` | 產生 N 個 package 的合成專案，量測耗時，並驗證每條路由都推導完整 |
| `GinPathsTest`、`GinRouteMatcherTest` | 路徑接法與搜尋比對的單元測試 |

整合測試用 GOPATH 模式解析 import。
`src/test/testData/goroot` 是假的 Go SDK，只有 `fmt`、`net/http`、`path`。
`src/test/testData/gopath` 是 gin 的假套件，只有型別與方法簽章。
範例用到新的 gin API 時，記得補到假套件裡。

### 架構

介面相關的 package 只從 `GinRouteService` 讀資料；`analysis` package 沒有任何介面程式碼。

| 檔案 | 說明 |
|---|---|
| `analysis/GinResolver.kt` | 核心：跨函式的資料流追蹤（參數 ↔ 呼叫點綁定、回傳值、變數、欄位、interface） |
| `analysis/GinRouteCollector.kt` | 用 word index 找出候選檔案並收集路由，同時記錄效能統計 |
| `analysis/GinRouteService.kt` | 專案層級快取，Go 程式碼變動才失效 |
| `analysis/GinRoute.kt`、`GinPaths.kt`、`GinPsi.kt` | 路由資料與索引、與 gin 相同的路徑接法、Go PSI 工具 |
| `ui/GinRoutesPanel.kt`、`GinRoutesToolWindowFactory.kt` | Gin Routes 工具視窗 |
| `hints/GinRouteInlayManager.kt`、`GinRouteInlayRenderer.kt`、`GinRouteInlayPopup.kt` | 行尾路由提示：自繪 inlay、滑鼠處理、點擊選單 |
| `search/GinRouteSearchContributor.kt`、`GinRouteMatcher.kt` | Search Everywhere 分頁。刻意使用舊版 API，原因見檔案開頭註解 |
| `endpoints/` | 內建 Endpoints 與 URL 解析整合（選用相依 `com.intellij.microservices.ui`） |
| `GinIcons.kt`、`ui/GinUi.kt`、`GinBundle.kt` | 圖示、共用介面工具、介面文字 |
