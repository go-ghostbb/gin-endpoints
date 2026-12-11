package com.ghostbb.ginendpoints.analysis

import com.goide.psi.GoCallExpr
import com.goide.psi.GoExpression
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer

/**
 * 一條已推導出完整路徑的 gin 路由。
 *
 * 注意「一個註冊呼叫」可能產生「多條路由」：
 *   func registerCommon(g *gin.RouterGroup) { g.GET("/version", h) }
 *   registerCommon(v1); registerCommon(v2)
 * 這行 g.GET 會產生 /api/v1/version 與 /api/v2/version 兩個 GinRoute，
 * 兩者的 [registration] 指向同一個呼叫。
 *
 * 欄位中的 SmartPsiElementPointer 是「聰明指標」：程式碼被編輯後仍能追到對應的元素，
 * 元素被刪除時 `.element` 回傳 null。
 */
data class GinRoute(
    /** HTTP method：GET / POST / ... ；`r.Any()` 為 ANY。 */
    val method: String,
    /** 含所有 group 前綴的完整路徑，例如 `/api/v1/users/:id`。 */
    val path: String,
    /** 是否所有部分都能靜態推導；false 表示路徑中有 `{...}` 佔位。 */
    val complete: Boolean,
    /** handler 的原始碼文字，例如 `userHandler.Create`（顯示用）。 */
    val handlerText: String,
    /** 註冊呼叫本身，例如 `v1.GET("/users", h.List)`。 */
    val registration: SmartPsiElementPointer<GoCallExpr>,
    /** 路徑引數 `"/users"`，行尾提示用它決定放在哪一行。 */
    val pathArgument: SmartPsiElementPointer<GoExpression>?,
    /** handler 解析到的宣告（函式 / 方法）；解析不到時是 handler 運算式本身。 */
    val handler: SmartPsiElementPointer<PsiElement>?,
    /** 註冊呼叫所在的檔案。 */
    val file: VirtualFile,
    /** 註冊呼叫所在的行（從 0 開始算）。 */
    val line: Int,
) {
    /** 顯示用的位置，例如 `routes.go:12`（行號從 1 開始）。 */
    val location: String get() = "${file.name}:${line + 1}"
}

/**
 * 一次完整分析的結果快照，除了全部路由的清單，另外建兩個查詢用的索引：
 * - byCall：某個註冊呼叫產生了哪些路由（行尾提示用）
 * - byFile：某個檔案裡有哪些路由（Endpoints 視窗依檔案分組用）
 */
class GinRouteIndex(
    val routes: List<GinRoute>,
    private val byCall: Map<PsiElement, List<GinRoute>>,
    /** 這次分析的效能統計。 */
    val stats: GinStats = GinStats.EMPTY,
) {
    private val byFile: Map<VirtualFile, List<GinRoute>> = routes.groupBy { it.file }

    fun routesFor(call: PsiElement): List<GinRoute> = byCall[call].orEmpty()

    fun routesIn(file: VirtualFile): List<GinRoute> = byFile[file].orEmpty()

    val files: Set<VirtualFile> get() = byFile.keys

    companion object {
        val EMPTY = GinRouteIndex(emptyList(), emptyMap())
    }
}

/**
 * 一次完整分析的效能統計，會寫進 idea.log（Help → Show Log in Finder），
 * 也顯示在 Gin Routes 工具視窗狀態列的 tooltip。
 *
 * @property totalMillis 整次分析耗時
 * @property scanMillis 找候選檔案 + 掃描呼叫 + 判斷是否為 gin 路由的耗時
 * @property candidateFiles 文字索引篩出的候選檔案數（含 GET / POST... 字樣）
 * @property callsScanned 候選檔案中的函式呼叫總數
 * @property registrations 確認是 gin 路由註冊的呼叫數
 * @property routes 產生的路由數（一個註冊可能產生多條）
 * @property resolverSteps 推導前綴 / 字串的總步數（上限見 GinResolver.MAX_STEPS）
 * @property searches Find Usages + implements 搜尋的次數（最貴的操作）
 * @property searchMillis 上述搜尋的累計耗時
 * @property searchBreakdown 依搜尋種類分開的次數 / 耗時，例如 `function=120/850ms`
 * @property memoEntries 推導結果快取的筆數
 */
data class GinStats(
    val totalMillis: Long,
    val scanMillis: Long,
    val candidateFiles: Int,
    val callsScanned: Int,
    val registrations: Int,
    val routes: Int,
    val resolverSteps: Int,
    val searches: Int,
    val searchMillis: Long,
    val searchBreakdown: Map<String, String>,
    val memoEntries: Int,
) {
    override fun toString(): String =
        "$routes routes from $registrations registrations in ${totalMillis}ms " +
            "(scan ${scanMillis}ms: $candidateFiles files, $callsScanned calls; " +
            "resolve: $resolverSteps steps, $searches searches ${searchMillis}ms $searchBreakdown, " +
            "$memoEntries memo entries)"

    companion object {
        val EMPTY = GinStats(0, 0, 0, 0, 0, 0, 0, 0, 0, emptyMap(), 0)
    }
}

/** HTTP method 的固定排序（GET 在前、ANY 在後），列表排序時使用。 */
object HttpMethodOrder {
    private val ORDER = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "ANY")

    fun of(method: String): Int = ORDER.indexOf(method).let { if (it < 0) ORDER.size else it }

    val comparator: Comparator<String> = Comparator { a, b -> of(a).compareTo(of(b)) }
}
