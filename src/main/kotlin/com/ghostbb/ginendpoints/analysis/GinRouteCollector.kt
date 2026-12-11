package com.ghostbb.ginendpoints.analysis

import com.goide.psi.GoCallExpr
import com.goide.psi.GoCompositeLit
import com.goide.psi.GoExpression
import com.goide.psi.GoFile
import com.goide.psi.GoFunctionLit
import com.goide.psi.GoReferenceExpression
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.util.PsiTreeUtil

/**
 * 掃描整個專案，找出所有 gin 路由註冊並組成 [GinRouteIndex]。
 *
 * 流程：
 *   1. 用 IDE 的文字索引找出「含有 GET / POST / Handle ... 字樣」的 Go 檔（不用逐檔讀取）
 *   2. 在這些檔案中找出所有函式呼叫，篩出真正的 gin 路由註冊（[GinPsi.isRouteRegistration]）
 *   3. 每個註冊呼叫：推導 receiver 的前綴 × 路徑參數 × HTTP method，組成一或多條 [GinRoute]
 *
 * 所有推導共用同一個 [GinResolver]，所以同一個 group 被很多路由使用時只會算一次。
 */
class GinRouteCollector(private val project: Project) {
    private val resolver = GinResolver(project)
    private val pointers = SmartPointerManager.getInstance(project)

    fun collect(): GinRouteIndex {
        val start = System.nanoTime()
        var resolveNanos = 0L // 花在推導前綴 / 路徑上的時間，其餘算掃描
        var callsScanned = 0
        var registrations = 0

        val routes = ArrayList<GinRoute>()
        val byCall = HashMap<PsiElement, List<GinRoute>>()
        val files = candidateFiles()
        for (file in files) {
            ProgressManager.checkCanceled()
            for (call in PsiTreeUtil.findChildrenOfType(file, GoCallExpr::class.java)) {
                callsScanned++
                if (!GinPsi.isRouteRegistration(call)) continue
                registrations++
                val resolveStart = System.nanoTime()
                val found = routesFor(call, file)
                resolveNanos += System.nanoTime() - resolveStart
                if (found.isNotEmpty()) {
                    routes += found
                    byCall[call] = found
                }
            }
        }
        // 依路徑 → method → 檔案 → 行號排序
        routes.sortWith(compareBy<GinRoute>({ it.path }, { HttpMethodOrder.of(it.method) }, { it.file.path }, { it.line }))

        val totalNanos = System.nanoTime() - start
        val stats = GinStats(
            totalMillis = totalNanos / 1_000_000,
            scanMillis = (totalNanos - resolveNanos) / 1_000_000,
            candidateFiles = files.size,
            callsScanned = callsScanned,
            registrations = registrations,
            routes = routes.size,
            resolverSteps = resolver.stepCount,
            searches = resolver.searchCount,
            searchMillis = resolver.searchMillis,
            searchBreakdown = resolver.searchBreakdown,
            memoEntries = resolver.memoSize,
        )
        LOG.info("Gin routes analysed: $stats")
        return GinRouteIndex(routes, byCall, stats)
    }

    /** 含有任一路由方法名稱的 Go 檔（排除 _test.go 與 vendor/）。 */
    private fun candidateFiles(): Collection<GoFile> {
        val scope = GlobalSearchScope.projectScope(project)
        val helper = PsiSearchHelper.getInstance(project)
        val files = LinkedHashSet<GoFile>()
        for (word in GinPsi.ROUTE_FUNCS) {
            helper.processAllFilesWithWord(word, scope, { psiFile ->
                val vf = psiFile.virtualFile
                if (psiFile is GoFile && !GinPsi.isTestFile(vf) && !GinPsi.isVendored(vf)) files += psiFile
                true
            }, true)
        }
        return files
    }

    /** 一個註冊呼叫 → 一或多條路由。 */
    private fun routesFor(call: GoCallExpr, file: GoFile): List<GinRoute> {
        val ref = call.expression as? GoReferenceExpression ?: return emptyList()
        val receiver = ref.qualifier as? GoExpression ?: return emptyList()
        val vf = file.virtualFile ?: return emptyList()
        val name = ref.identifier.text
        val args = call.argumentList.expressionList

        // Handle / Match 的第 0 個參數是 method，路徑在第 1 個；其他都在第 0 個
        val pathIndex = if (name == GinPsi.HANDLE || name == GinPsi.MATCH) 1 else 0
        val pathArg = args.getOrNull(pathIndex)

        val methods = methodsOf(name, args)
        val prefixes = resolver.prefixes(receiver, null)
        val relatives = resolver.strings(pathArg, null).map {
            // r.Static("/assets", dir) 實際註冊的是 /assets/*filepath
            if (name in GinPsi.STATIC_DIR_FUNCS) it.copy(value = GinPaths.join(it.value, "/*filepath")) else it
        }

        // handler 是最後一個參數（前面的是 middleware）
        val handlerExpr = if (args.size > pathIndex + 1) args.last() else null
        val handlerText = handlerText(name, handlerExpr)
        val handlerTarget: PsiElement? = when (handlerExpr) {
            is GoReferenceExpression -> handlerExpr.resolve() ?: handlerExpr // 能 resolve 就指向宣告
            else -> handlerExpr
        }

        val line = PsiDocumentManager.getInstance(project).getDocument(file)?.getLineNumber(call.textOffset) ?: 0
        val callPointer = pointers.createSmartPsiElementPointer(call)
        val pathPointer = pathArg?.let { pointers.createSmartPsiElementPointer(it) }
        val handlerPointer = handlerTarget?.let { pointers.createSmartPsiElementPointer(it) }

        // 前綴 × 路徑 × method 的所有組合，以 (method, path) 去重
        val result = LinkedHashMap<Pair<String, String>, GinRoute>()
        for (prefix in prefixes) for (rel in relatives) for (method in methods) {
            val path = GinPaths.join(prefix.value, rel.value)
            result.getOrPut(method.value to path) {
                GinRoute(
                    method = method.value,
                    path = path,
                    complete = prefix.complete && rel.complete && method.complete,
                    handlerText = handlerText,
                    registration = callPointer,
                    pathArgument = pathPointer,
                    handler = handlerPointer,
                    file = vf,
                    line = line,
                )
            }
        }
        return result.values.toList()
    }

    /** 依註冊方法決定 HTTP method。 */
    private fun methodsOf(name: String, args: List<GoExpression>): List<Resolved> = when (name) {
        in GinPsi.HTTP_METHOD_FUNCS -> listOf(Resolved(GinPsi.HTTP_METHOD_FUNCS.getValue(name), true))
        GinPsi.HANDLE -> resolver.strings(args.getOrNull(0), null).map { it.copy(value = it.value.uppercase()) }
        GinPsi.MATCH -> matchMethods(args.getOrNull(0))
        else -> listOf(Resolved("GET", true), Resolved("HEAD", true)) // Static 系列同時註冊 GET 與 HEAD
    }

    /** `r.Match([]string{http.MethodGet, "POST"}, "/x", h)` 的 method 清單。 */
    private fun matchMethods(expr: GoExpression?): List<Resolved> {
        val lit = expr?.unwrapParentheses() as? GoCompositeLit
            ?: return resolver.strings(expr, null) // 不是 []string{...} 寫法，就當一般字串推導
        return lit.literalValue?.elementList.orEmpty()
            .flatMap { resolver.strings(it.value?.expression, null) }
            .map { it.copy(value = it.value.uppercase()) }
    }

    private fun handlerText(name: String, handlerExpr: GoExpression?): String = when {
        name in GinPsi.STATIC_DIR_FUNCS || name in GinPsi.STATIC_FILE_FUNCS ->
            handlerExpr?.let { "static: " + shortText(it) } ?: "static"
        handlerExpr is GoFunctionLit -> "func(c *gin.Context) {...}"
        handlerExpr != null -> shortText(handlerExpr)
        else -> ""
    }

    private fun shortText(e: PsiElement): String {
        val text = e.text.replace(WHITESPACE, " ")
        return if (text.length > 80) text.take(77) + "..." else text
    }

    companion object {
        private val LOG = logger<GinRouteCollector>()
        private val WHITESPACE = Regex("\\s+")
    }
}
