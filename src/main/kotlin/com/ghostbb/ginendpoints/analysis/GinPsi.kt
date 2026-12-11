package com.ghostbb.ginendpoints.analysis

import com.goide.psi.GoCallExpr
import com.goide.psi.GoExpression
import com.goide.psi.GoFile
import com.goide.psi.GoMethodDeclaration
import com.goide.psi.GoMethodSpec
import com.goide.psi.GoPointerType
import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoType
import com.goide.psi.GoTypeSpec
import com.intellij.openapi.diagnostic.ControlFlowException
import com.intellij.openapi.diagnostic.logger
import java.util.concurrent.CancellationException
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement

/**
 * 與 gin 相關的判斷工具：「這是不是 gin 的東西」、「這是哪種 router」。
 *
 * 背景知識——PSI：
 * IDE 會把每個 Go 檔解析成一棵語法樹，樹上每個節點叫 PSI 元素。例如 `v1.GET("/x", h)` 是
 *   GoCallExpr（函式呼叫）
 *   ├─ GoReferenceExpression `v1.GET`（被呼叫的東西；qualifier 是 `v1`、identifier 是 `GET`）
 *   └─ GoArgumentList `("/x", h)`
 * 對 GoReferenceExpression 呼叫 resolve()，IDE 會回傳它「指向的宣告」——
 * 就是你在 GoLand 按 ⌘+點擊 會跳到的那個地方。本外掛的分析全都建立在這兩個能力上。
 */
object GinPsi {
    const val IMPORT_PATH = "github.com/gin-gonic/gin"

    /** 方法名稱 → 對應的 HTTP method。 */
    val HTTP_METHOD_FUNCS: Map<String, String> = mapOf(
        "GET" to "GET",
        "POST" to "POST",
        "PUT" to "PUT",
        "DELETE" to "DELETE",
        "PATCH" to "PATCH",
        "HEAD" to "HEAD",
        "OPTIONS" to "OPTIONS",
        "Any" to "ANY",
    )

    /** `Handle("POST", "/path", h)`：method 放在第 1 個參數。 */
    const val HANDLE = "Handle"

    /** `Match([]string{"GET","POST"}, "/path", h)`：多個 method。 */
    const val MATCH = "Match"

    // 靜態目錄：實際路由是 path 後面再接 /*filepath
    // （這裡不能用 /** */ 文件註解：Kotlin 的註解可以巢狀，內文出現斜線星號會被當成新的註解開頭）
    val STATIC_DIR_FUNCS = setOf("Static", "StaticFS")

    /** 靜態單一檔案。 */
    val STATIC_FILE_FUNCS = setOf("StaticFile", "StaticFileFS")

    /** 所有會「註冊路由」的方法名稱。 */
    val ROUTE_FUNCS: Set<String> = HTTP_METHOD_FUNCS.keys + setOf(HANDLE, MATCH) + STATIC_DIR_FUNCS + STATIC_FILE_FUNCS

    /**
     * 回傳值和 receiver 屬於同一個 group 的方法，可以串接，例如
     * `r.Group("/x").Use(mw).GET(...)`：GET 的前綴等於 Use 的 receiver 的前綴。
     */
    val CHAINABLE_FUNCS: Set<String> = ROUTE_FUNCS + "Use"

    /** `gin.Default()` / `gin.New()`：產生 Engine，也就是根路徑。 */
    val ENGINE_FACTORIES = setOf("Default", "New")

    private val ENGINE_TYPES = setOf("Engine")
    private val GROUP_TYPES = setOf("RouterGroup", "IRouter", "IRoutes")

    /** 一個運算式的型別屬於哪一類 router。 */
    enum class ReceiverKind {
        /** `*gin.Engine`：一定是根路徑 `/`。 */
        ENGINE,

        /** `*gin.RouterGroup` / `gin.IRouter` / `gin.IRoutes`：要往回追前綴。 */
        GROUP,

        /** 不是 gin 的型別，例如自訂 struct 內嵌了 `*gin.Engine`。 */
        OTHER,

        /** 型別推斷不出來。 */
        UNKNOWN,
    }

    /**
     * 這個宣告是否來自 gin 套件。
     * 判斷方式：所在檔案的 package 名稱是 gin，且 import path 是 github.com/gin-gonic/gin
     * （也接受 vendor 目錄或 module cache 的路徑）。
     */
    fun isGin(element: PsiElement?): Boolean {
        val file = element?.containingFile as? GoFile ?: return false
        if (file.packageName != "gin") return false
        val importPath = safely { file.getImportPath(false) }
        if (importPath != null && (importPath == IMPORT_PATH || importPath.endsWith("/$IMPORT_PATH"))) return true
        return file.virtualFile?.path?.contains("gin-gonic/gin") == true
    }

    /** 被呼叫的方法名稱：`x.GET(...)` → `"GET"`；不是 `x.y()` 形式則回傳 null。 */
    fun calleeName(call: GoCallExpr): String? =
        (call.expression as? GoReferenceExpression)?.identifier?.text

    /**
     * 是否為 gin 的路由註冊呼叫。
     *
     * 只比對名稱不夠（自己的程式也可能有叫 GET 的方法），
     * 所以會 resolve 到宣告，確認它真的是 gin 套件裡 RouterGroup / IRoutes 的方法。
     * 先比名稱再 resolve，是因為 resolve 比較貴，名稱不符就不必做。
     */
    fun isRouteRegistration(call: GoCallExpr): Boolean {
        val ref = call.expression as? GoReferenceExpression ?: return false
        if (ref.identifier.text !in ROUTE_FUNCS) return false
        if (ref.qualifier !is GoExpression) return false
        val target = ref.resolve() ?: return false
        // GoMethodDeclaration = struct 方法（RouterGroup.GET）；GoMethodSpec = interface 方法（IRoutes.GET）
        return (target is GoMethodDeclaration || target is GoMethodSpec) && isGin(target)
    }

    /** 用 Go plugin 的型別推斷，判斷運算式是 Engine、Group 還是其他。 */
    fun receiverKind(expr: GoExpression): ReceiverKind {
        val type = safely { expr.getGoType(null) } ?: return ReceiverKind.UNKNOWN
        val spec = resolveTypeSpec(type) ?: return ReceiverKind.UNKNOWN
        if (!isGin(spec)) return ReceiverKind.OTHER
        return when (spec.name) {
            in ENGINE_TYPES -> ReceiverKind.ENGINE
            in GROUP_TYPES -> ReceiverKind.GROUP
            else -> ReceiverKind.OTHER
        }
    }

    /** 把 `*gin.Engine`、`**T` 之類的指標型別剝掉，找到型別宣告 `type Engine struct {...}`。 */
    private fun resolveTypeSpec(type: GoType): GoTypeSpec? {
        var t: GoType = type
        repeat(4) {
            val cur = t
            if (cur is GoPointerType) t = cur.type ?: return null
        }
        return t.typeReferenceExpression?.reference?.resolve() as? GoTypeSpec
    }

    fun isTestFile(file: VirtualFile?): Boolean = file?.name?.endsWith("_test.go") == true

    fun isVendored(file: VirtualFile?): Boolean = file?.path?.contains("/vendor/") == true

    /**
     * 執行可能因程式碼不完整而丟例外的 Go plugin API；失敗時回傳 null。
     *
     * 控制流程用的例外必須往外丟、不能吞掉：
     *   - ProcessCanceledException、IndexNotReadyException（都是 ControlFlowException）
     *   - CancellationException（新版平台以 coroutine 取消時丟出）
     * 吞掉的話，這一步會被誤當成「推導不出來」，而且殘缺的結果會被快取，
     * 直到程式碼再次變動才會更正。往外丟則讓這次分析整個放棄、之後重算。
     */
    inline fun <T> safely(block: () -> T?): T? = try {
        block()
    } catch (e: Exception) {
        if (e is ControlFlowException || e is CancellationException) throw e
        LOG.debug("Go plugin API failed", e)
        null
    }

    @PublishedApi
    internal val LOG = logger<GinPsi>()
}
