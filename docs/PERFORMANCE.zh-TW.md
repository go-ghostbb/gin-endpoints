# 效能分析

[English](PERFORMANCE.md) | 繁體中文

> 量測日期：2026-12-11。環境：GoLand 2026.3.1 測試框架、macOS、JBR 25。
> 數字會因機器而異，請看「趨勢」和「比例」，不要看絕對值。

## 1. 量測方式

`GinPerformanceTest` 會產生一個合成專案：N 個 package，每個 package 有 12 條路由，
而且刻意採用最花時間的寫法：

```go
// main.go：每個 package 的 group 都從 main 傳進去，再透過 interface 註冊 controller
api := r.Group("/api")
m0.Register(api)            // 跨 package 傳參數 → 要找呼叫點
...
for _, c := range []Controller{m0.Controller{}, ...} {
    c.Register(api.Group("/ctl"))   // 透過 interface 呼叫 → 要找 implements
}

// modN/routes.go
func Register(g *gin.RouterGroup) {      // 每個 package 都有同名的 Register
    grp := g.Group("/modN")
    grp.GET("/r0", h.List) ... grp.GET("/r9", h.List)
    registerSub(grp.Group("/sub"))       // 再往下傳，參數型別是 gin.IRouter
}
```

每個規模量三種情況：

| 情況 | 說明 |
|---|---|
| 冷啟動 | 程式碼剛變動過，整份重新分析 |
| 快取命中 | 程式碼沒變，直接拿快取 |
| 編輯後 | 改了一個檔案（模擬打字後停下來），整份重新分析 |

重現：`./gradlew test --tests '*GinPerformanceTest*' -PginPerfScaling=true`

## 2. 結果

### 2.1 優化前後

| package 數 | 路由數 | 冷啟動（前） | 冷啟動（後） | 編輯後（前） | 編輯後（後） |
|---:|---:|---:|---:|---:|---:|
| 25 | 300 | 1.2 s | 0.76 s | 0.65 s | 0.50 s |
| 50 | 600 | 2.5 s | 1.3 s | 1.7 s | 0.84 s |
| 100 | 1,200 | 3.6 s | 1.9 s | 3.5 s | 1.4 s |
| 200 | 2,400 | 10.4 s | 3.0 s | 7.2 s | 2.2 s |
| 400 | 4,800 | **20.3 s** | **4.7 s** | **21.7 s** | **3.4 s** |

快取命中在所有規模都是 **0.01～0.08 ms**（只是讀取記憶體中的結果）。

優化前，規模加倍、時間大約變成 2～3 倍（接近 N²）；優化後，規模加倍、時間大約變成 1.5 倍（接近線性）。

### 2.2 優化前，時間花在哪裡（N = 400，冷啟動 18.7 s）

（原始版本沒有分項統計；這組數字是加上分項統計與第 3 節第二項小優化後量的，跟原始版本只差約 8%。）

| 項目 | 次數 | 耗時 | 佔比 |
|---|---:|---:|---:|
| Find Usages：方法（`Controller.Register`） | 400 | 8.4 s | 45% |
| Find Usages：函式（`Register`、`registerSub`） | 800 | 6.2 s | 33% |
| implements 搜尋 | 400 | 0.65 s | 3% |
| Find Usages：區域變數 | 401 | 0.28 s | 1% |
| 掃描候選檔案、確認是否為 gin 呼叫 | | 1.5 s | 8% |
| 其他（型別推斷、字串推導） | | 1.7 s | 9% |

**問題根源**：Find Usages 一次只找一個宣告，每次都要掃過「所有含這個名稱的檔案」。
大型專案裡 `Register`、`RegisterRoutes`、`Setup` 這類名稱非常普遍，
400 個同名宣告 × 400 個含這個字的檔案 = 16 萬次檔案掃描。

### 2.3 優化後，時間花在哪裡（N = 400，冷啟動 4.7 s）

| 項目 | 次數 | 耗時 | 佔比 |
|---|---:|---:|---:|
| 掃描候選檔案、確認是否為 gin 呼叫 | | 1.5 s | 32% |
| implements 搜尋 | 400 | 0.65 s | 14% |
| Find Usages：區域變數 | 401 | 0.32 s | 7% |
| 依名稱找呼叫點（取代原本的 1,200 次 Find Usages） | **2** | 0.27 s | 6% |
| 其他（型別推斷、字串推導，共 17,185 步） | | 1.9 s | 41% |

## 3. 做了哪些優化

| 優化 | 效果 |
|---|---|
| **同一個名稱只掃一次**（`GinResolver.callsNamed`）：找出所有呼叫 `Register(...)` 的位置，各 resolve 一次並快取，之後每個宣告只挑出「resolve 到自己」的那些 | 1,200 次 Find Usages → 2 次名稱掃描；從 N² 降為線性。是最主要的改善 |
| Find Usages 結果快取，並把搜尋範圍限制在宣告的 use scope 內 | 小幅改善（變數、欄位） |
| 快取只在「Go 程式碼」變動時失效（改 yaml、md 不會重算） | 避免無意義的重算 |
| interface 改用型別比對（`GoSuperMethodSearch`） | 主要是正確性；成本 0.65 s / 400 個實作，可接受 |

## 4. 實際使用時的影響

**什麼時候會分析**：每次 Go 程式碼變動後，下列任一個需要資料時就會重算整份：

- 行尾提示：停止打字 0.6 秒後，針對開著的編輯器更新
- Gin Routes 工具視窗：停止打字 1.5 秒後，且視窗有顯示時
- Search Everywhere / Endpoints 視窗：打開時

分析在背景執行緒進行，而且是「寫入優先」：使用者一打字，進行中的分析就會被取消並重新排程，
**不會卡住編輯器**。成本只是背景 CPU 用量，以及提示更新的延遲。

**估算**：以 400 個 package、4,800 條路由這種很大的專案，每次停下來約 3～5 秒背景計算後提示更新；
一般專案（< 100 個 package）在 2 秒內。

## 5. 還可以做的優化（尚未實作）

| 想法 | 預期效果 | 成本 / 風險 |
|---|---|---|
| **增量分析**：只重算受影響的檔案 | 編輯後從「整份」變成「幾個檔案」，大型專案差最多 | 高。前綴會跨檔案傳遞，要追蹤依賴關係；改錯會導致路由錯誤 |
| 掃描階段先用語法判斷（例如檔案沒有 import gin 且沒有呼叫參數型別為 router 的函式就跳過） | 掃描階段（32%）可能減半 | 中。要小心型別推斷出來的 router（沒 import gin 也能拿到 group） |
| `receiverKind` 型別推斷結果快取 | 「其他」項目（41%）中的一部分 | 低 |
| 編輯的檔案跟路由無關時不重算 | 多數編輯不觸發分析 | 中。很難判斷「無關」；例如改常數也會影響路徑 |

目前的數字對一般專案已經足夠，建議等實際遇到大型專案變慢再做增量分析。

## 6. 怎麼看自己專案的數字

每次分析完都會寫一行到 idea.log（*Help → Show Log in Finder*）：

```
Gin routes analysed: 22 routes from 18 registrations in 1189ms (scan 601ms: 3 files, 49 calls;
resolve: 94 steps, 16 searches 393ms {...}, 73 memo entries)
```

也可以把滑鼠移到 Gin Routes 工具視窗右上角的「N routes」上，tooltip 會顯示同樣的內容。
