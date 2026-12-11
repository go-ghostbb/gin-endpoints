package com.ghostbb.ginendpoints.analysis

import com.goide.go.GoSuperMethodSearch
import com.goide.psi.GoAddExpr
import com.goide.psi.GoAssignmentStatement
import com.goide.psi.GoCallExpr
import com.goide.psi.GoCompositeLit
import com.goide.psi.GoConstDefinition
import com.goide.psi.GoElement
import com.goide.psi.GoExpression
import com.goide.psi.GoFieldDefinition
import com.goide.psi.GoFieldName
import com.goide.psi.GoFunctionDeclaration
import com.goide.psi.GoFunctionLit
import com.goide.psi.GoFunctionOrMethodDeclaration
import com.goide.psi.GoKey
import com.goide.psi.GoLeftHandExprList
import com.goide.psi.GoMethodDeclaration
import com.goide.psi.GoMethodSpec
import com.goide.psi.GoParamDefinition
import com.goide.psi.GoRangeClause
import com.goide.psi.GoReferenceExpression
import com.goide.psi.GoReturnStatement
import com.goide.psi.GoSignatureOwner
import com.goide.psi.GoStringLiteral
import com.goide.psi.GoUnaryExpr
import com.goide.psi.GoVarDefinition
import com.goide.psi.GoVarSpec
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiReference
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.DefinitionsScopedSearch
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil

/**
 * 推導出的一個「可能值」。
 * 同一個運算式可能有多個可能值（例如函式從兩個地方被呼叫），所以各函式都回傳 List<Resolved>。
 *
 * @property value 字串值，例如 `/api/v1`
 * @property complete false 代表值裡含有推導不出來的 `{...}` 佔位
 */
data class Resolved(val value: String, val complete: Boolean)

/**
 * 呼叫上下文（call context）。
 *
 * 追進函式內部時，記住「目前是從哪個呼叫點進來的」，這樣函式內的參數才能對應到正確的引數：
 *
 *     func newOps(e *gin.Engine) *gin.RouterGroup { return e.Group("/ops") }
 *     ops := newOps(r)
 *
 * 推導 `ops` 時追進 newOps，建立 CallEnv(function=newOps, args=[r])；
 * 接著在 return 裡遇到參數 `e`，就知道 e = r，而不必去找 newOps 的「所有」呼叫點。
 *
 * @property function 被呼叫的函式
 * @property args 這次呼叫傳入的引數
 * @property callerEnv 呼叫端自己的上下文（引數要在呼叫端的上下文中求值），形成一條鏈
 */
class CallEnv(val function: PsiElement, val args: List<GoExpression>, val callerEnv: CallEnv?)

/**
 * 跨函式推導 gin 路由前綴與路徑字串的引擎。
 *
 * 核心問題：看到 `g.GET("/users", h)` 時，`g` 的前綴是什麼？
 * 做法是沿著資料流「往回追」`g` 的來源，直到遇到確定的東西
 * （`gin.Default()`、型別為 *gin.Engine 的變數、`x.Group("/字串")`）。
 *
 * 往回追的規則（見 [prefixes]）：
 *   - `x.Group("/v1")`       → prefix(x) + "/v1"
 *   - 區域 / 全域變數          → 找出所有指派給它的值，逐一推導
 *   - 函式參數                → 有 CallEnv 就取對應引數；否則找出所有呼叫點的引數（可能多個結果）
 *   - 函式呼叫 `f(...)`       → 追進 f 的所有 return
 *   - struct 欄位 `s.group`   → 找出所有 `s.group = v` 與 `T{group: v}`
 *
 * 防止爆炸的保護：
 *   - memo：同一個運算式（無上下文時）只算一次
 *   - inProgress：偵測循環（A 依賴 B、B 又依賴 A），遇到就回傳「未知」
 *   - MAX_DEPTH / MAX_STEPS / MAX_RESULTS：深度、總步數、每個運算式的結果數量都有上限
 *
 * 一個實例只用於一次完整分析（memo 不會隨程式碼變動失效），用完即丟。
 * 必須在 read action 中、且非索引中（dumb mode）時使用。
 */
class GinResolver(private val project: Project) {
    private val projectScope = GlobalSearchScope.projectScope(project)

    private val prefixMemo = HashMap<PsiElement, List<Resolved>>()
    private val stringMemo = HashMap<PsiElement, List<Resolved>>()
    private val callSitesMemo = HashMap<PsiElement, List<GoCallExpr>>()
    private val varValuesMemo = HashMap<PsiElement, List<Pair<GoExpression, Int>>>()
    private val fieldValuesMemo = HashMap<PsiElement, List<GoExpression>>()
    private val inProgress = HashSet<PsiElement>()
    private var steps = 0

    /** Find Usages 的結果快取（見 [searchReferences]）。 */
    private val referencesMemo = HashMap<PsiElement, Collection<PsiReference>>()

    /** 依名稱找到的呼叫點快取（見 [callsNamed]）。 */
    private val callsByNameMemo = HashMap<String, List<Pair<GoCallExpr, PsiElement?>>>()

    /** 效能統計：Find Usages 與 implements 搜尋是整個分析中最貴的操作，記錄次數與耗時。 */
    private var searches = 0
    private var searchNanos = 0L
    private val searchBreakdownNanos = LinkedHashMap<String, LongArray>() // 種類 → [次數, 奈秒]

    /** 這次分析的統計數字（給 [GinRouteCollector] 彙整到 [GinStats]）。 */
    val stepCount: Int get() = steps
    val searchCount: Int get() = searches
    val searchMillis: Long get() = searchNanos / 1_000_000

    /** 依搜尋種類分開的統計，例如 `function=120/850ms`。 */
    val searchBreakdown: Map<String, String>
        get() = searchBreakdownNanos.mapValues { (_, v) -> "${v[0]}/${v[1] / 1_000_000}ms" }
    val memoSize: Int get() = prefixMemo.size + stringMemo.size

    // ==================================================================== 前綴

    /**
     * 推導一個 router 運算式（Engine / RouterGroup / IRouter）可能的 base path。
     *
     * @param expr 要推導的運算式，例如 `g.GET(...)` 裡的 `g`
     * @param env  目前的呼叫上下文；null 代表「從頂層開始，不知道從哪裡呼叫進來」
     * @param depth 目前遞迴深度
     */
    fun prefixes(expr: GoExpression?, env: CallEnv?, depth: Int = 0): List<Resolved> {
        val e = expr?.unwrapParentheses() ?: return UNKNOWN_PREFIX
        if (depth > MAX_DEPTH || ++steps > MAX_STEPS) return UNKNOWN_PREFIX
        ProgressManager.checkCanceled() // 讓 IDE 能隨時中斷這次計算

        // 捷徑：*gin.Engine 的 base path 永遠是 "/"，不管它從哪裡來都不用再追
        if (GinPsi.receiverKind(e) == GinPsi.ReceiverKind.ENGINE) return ROOT_PREFIX

        // 有上下文時，結果取決於上下文，不能 memo
        if (env != null) return normalize(computePrefixes(e, env, depth), UNKNOWN_PREFIX)

        return memoized(e, prefixMemo, UNKNOWN_PREFIX) {
            normalize(computePrefixes(e, null, depth), UNKNOWN_PREFIX)
        }
    }

    /** 依運算式的種類分派。 */
    private fun computePrefixes(e: GoExpression, env: CallEnv?, depth: Int): List<Resolved> = when (e) {
        is GoCallExpr -> prefixOfCall(e, env, depth, resultIndex = 0)
        is GoReferenceExpression -> prefixOfReference(e, env, depth)
        is GoUnaryExpr -> prefixes(e.expression, env, depth + 1) // `&engine.RouterGroup`、`*group`
        else -> fallbackPrefix(e)
    }

    /**
     * 運算式是函式呼叫時，例如 `r.Group("/v1")`、`gin.Default()`、`newOpsGroup(r)`。
     *
     * @param resultIndex 多回傳值時取第幾個，例如 `g, err := setup()` 的 g 是 0
     */
    private fun prefixOfCall(call: GoCallExpr, env: CallEnv?, depth: Int, resultIndex: Int): List<Resolved> {
        val ref = call.expression as? GoReferenceExpression
        val target = ref?.resolve()

        // 呼叫的是 gin 自己的函式 / 方法
        if (ref != null && GinPsi.isGin(target)) {
            val receiver = ref.qualifier as? GoExpression
            return when (ref.identifier.text) {
                // x.Group("/v1") → x 的前綴 + "/v1"（兩邊都可能有多個值，做排列組合）
                "Group" -> {
                    val base = prefixes(receiver, env, depth + 1)
                    val rel = strings(call.argumentList.expressionList.firstOrNull(), env, depth + 1)
                    combine(base, rel) { b, r -> GinPaths.join(b, r) }
                }
                // gin.Default() / gin.New()
                in GinPsi.ENGINE_FACTORIES -> ROOT_PREFIX
                // x.Use(mw) 或 x.GET(...) 的回傳值仍是 x 這個 group
                in GinPsi.CHAINABLE_FUNCS -> prefixes(receiver, env, depth + 1)
                else -> fallbackPrefix(call)
            }
        }

        // 呼叫的是自己寫的函式：追進函式，看它 return 了什麼
        return followReturns(call, target, env, resultIndex) { value, innerEnv ->
            prefixes(value, innerEnv, depth + 1)
        } ?: fallbackPrefix(call)
    }

    /** 運算式是一個名稱（變數、參數、欄位）時。 */
    private fun prefixOfReference(ref: GoReferenceExpression, env: CallEnv?, depth: Int): List<Resolved> {
        return when (val target = ref.resolve()) {
            // 函式參數：例如 func Register(g *gin.RouterGroup) 裡的 g
            is GoParamDefinition -> {
                val args = argumentsFor(target, env)
                if (args.isEmpty()) fallbackPrefix(ref)
                else args.flatMap { (arg, argEnv) -> prefixes(arg, argEnv, depth + 1) }
            }
            // 變數：例如 v1 := api.Group("/v1")
            is GoVarDefinition -> {
                val values = varValues(target)
                if (values.isEmpty()) fallbackPrefix(ref)
                else values.flatMap { (value, index) -> valuePrefixes(value, index, env, depth) }
            }
            // struct 欄位：例如 a.group
            is GoFieldDefinition -> when {
                // engine.RouterGroup（Engine 內嵌的 RouterGroup）→ 與 engine 相同
                GinPsi.isGin(target) && target.name == "RouterGroup" ->
                    prefixes(ref.qualifier as? GoExpression, env, depth + 1)
                GinPsi.isGin(target) -> fallbackPrefix(ref)
                else -> {
                    val values = fieldValues(target)
                    // 欄位值可能在任何地方被設定，與目前上下文無關，所以 env 傳 null
                    if (values.isEmpty()) fallbackPrefix(ref)
                    else values.flatMap { prefixes(it, null, depth + 1) }
                }
            }
            else -> fallbackPrefix(ref)
        }
    }

    /** 變數的某個來源值；若來自多回傳值函式（`a, b := f()`）要指定取第幾個。 */
    private fun valuePrefixes(value: GoExpression, resultIndex: Int, env: CallEnv?, depth: Int): List<Resolved> {
        val v = value.unwrapParentheses() ?: return UNKNOWN_PREFIX
        return if (resultIndex > 0 && v is GoCallExpr) prefixOfCall(v, env, depth + 1, resultIndex)
        else prefixes(v, env, depth + 1)
    }

    /** 追不到來源時，依型別給出最合理的猜測。 */
    private fun fallbackPrefix(e: GoExpression): List<Resolved> = when (GinPsi.receiverKind(e)) {
        GinPsi.ReceiverKind.ENGINE -> ROOT_PREFIX
        // 自訂 struct 內嵌 *gin.Engine（例如 type Server struct{ *gin.Engine }）：多半是根路徑，但標記為不確定
        GinPsi.ReceiverKind.OTHER -> listOf(Resolved(GinPaths.ROOT, false))
        else -> UNKNOWN_PREFIX
    }

    // ==================================================================== 字串

    /**
     * 推導字串運算式可能的值，用於路徑（`"/users"`、`apiPrefix + "/v1"`）與 HTTP method（`http.MethodPost`）。
     * 推導不出來的部分會變成 `{原始碼}` 佔位，例如 `{cfg.BasePath}`。
     */
    fun strings(expr: GoExpression?, env: CallEnv?, depth: Int = 0): List<Resolved> {
        val e = expr?.unwrapParentheses() ?: return listOf(Resolved("", true))
        if (depth > MAX_DEPTH || ++steps > MAX_STEPS) return placeholder(e)
        ProgressManager.checkCanceled()

        if (env != null) return normalize(computeStrings(e, env, depth), placeholder(e))

        return memoized(e, stringMemo, placeholder(e)) {
            normalize(computeStrings(e, null, depth), placeholder(e))
        }
    }

    private fun computeStrings(e: GoExpression, env: CallEnv?, depth: Int): List<Resolved> {
        // 字串字面值："/users"、`/users`
        if (e is GoStringLiteral) return listOf(Resolved(e.decodedText, true))
        // 常數運算式：Go plugin 能直接算出值的（例如 "a" + "b"）
        constantString(e)?.let { return listOf(Resolved(it, true)) }

        return when (e) {
            // a + b（字串串接）；GoAddExpr 也涵蓋 a - b、a | b，所以要確認運算子是 +
            is GoAddExpr ->
                if (e.plus == null) placeholder(e)
                else combine(strings(e.left, env, depth + 1), strings(e.right, env, depth + 1)) { a, b -> a + b }
            is GoReferenceExpression -> stringOfReference(e, env, depth)
            is GoCallExpr -> stringOfCall(e, env, depth)
            else -> placeholder(e)
        }
    }

    private fun stringOfReference(ref: GoReferenceExpression, env: CallEnv?, depth: Int): List<Resolved> {
        return when (val target = ref.resolve()) {
            // 常數：const apiPrefix = "/api"；也包含 net/http 的 http.MethodPost
            is GoConstDefinition -> {
                val v = GinPsi.safely { target.value?.string }
                if (v != null) listOf(Resolved(v, true))
                else target.findExpression()?.let { strings(it, null, depth + 1) } ?: placeholder(ref)
            }
            is GoParamDefinition -> {
                val args = argumentsFor(target, env)
                if (args.isEmpty()) placeholder(ref)
                else args.flatMap { (arg, argEnv) -> strings(arg, argEnv, depth + 1) }
            }
            is GoVarDefinition -> {
                val values = varValues(target).filter { it.second == 0 }
                if (values.isEmpty()) placeholder(ref)
                else values.flatMap { (value, _) -> strings(value, env, depth + 1) }
            }
            is GoFieldDefinition -> {
                val values = if (GinPsi.isGin(target)) emptyList() else fieldValues(target)
                if (values.isEmpty()) placeholder(ref)
                else values.flatMap { strings(it, null, depth + 1) }
            }
            else -> placeholder(ref)
        }
    }

    private fun stringOfCall(call: GoCallExpr, env: CallEnv?, depth: Int): List<Resolved> {
        val target = (call.expression as? GoReferenceExpression)?.resolve()
        val args = call.argumentList.expressionList

        // 兩個常用的標準函式庫函式，直接模擬它們的行為
        if (target is GoFunctionDeclaration) {
            val pkg = target.containingFile.packageName
            when {
                pkg == "fmt" && target.name == "Sprintf" -> return sprintf(args, env, depth)
                pkg == "path" && target.name == "Join" -> {
                    val parts = args.map { strings(it, env, depth + 1).first() }
                    return listOf(Resolved(GinPaths.joinAll(parts.map { it.value }), parts.all { it.complete }))
                }
            }
        }

        // 其他函式：追進去看 return 什麼
        return followReturns(call, target, env, resultIndex = 0) { value, innerEnv ->
            strings(value, innerEnv, depth + 1)
        } ?: placeholder(call)
    }

    /**
     * 模擬 `fmt.Sprintf("/%s/%s", a, b)`：依序把 %s / %d / %v... 換成各參數的值。
     * 每個參數只取第一個可能值，避免組合數量爆炸。
     */
    private fun sprintf(args: List<GoExpression>, env: CallEnv?, depth: Int): List<Resolved> {
        val format = strings(args.firstOrNull(), env, depth + 1).first()
        var complete = format.complete
        var argIndex = 1
        val result = VERB.replace(format.value) { m ->
            if (m.value == "%%") return@replace "%"
            val arg = args.getOrNull(argIndex++)
            if (arg == null) {
                complete = false
                m.value
            } else {
                val v = strings(arg, env, depth + 1).first()
                complete = complete && v.complete
                v.value
            }
        }
        return listOf(Resolved(result, complete))
    }

    // ==================================================================== 資料流

    /**
     * 追進被呼叫的函式，對它每個 return 的值做推導。
     *
     * 進入函式時建立新的 CallEnv，把「這次呼叫的引數」綁定給函式參數。
     * 只看屬於這個函式本身的 return（排除函式內部匿名函式的 return）。
     *
     * @return 不是可追的函式（例如外部套件、沒有函式本體）時回傳 null，由呼叫端改用後備方案
     */
    private fun followReturns(
        call: GoCallExpr,
        target: PsiElement?,
        env: CallEnv?,
        resultIndex: Int,
        eval: (GoExpression, CallEnv) -> List<Resolved>,
    ): List<Resolved>? {
        val callee = call.expression.unwrapParentheses()
        val function: GoSignatureOwner = when {
            target is GoFunctionOrMethodDeclaration && target.block != null -> target // 具名函式 / 方法
            callee is GoFunctionLit -> callee // 立即呼叫的匿名函式：func() *gin.RouterGroup { ... }()
            else -> return null
        }
        val body = (function as? GoFunctionOrMethodDeclaration)?.block ?: (function as? GoFunctionLit)?.block ?: return null

        val innerEnv = CallEnv(function, call.argumentList.expressionList, env)
        val returnedValues = PsiTreeUtil.findChildrenOfType(body, GoReturnStatement::class.java)
            .filter { PsiTreeUtil.getParentOfType(it, GoSignatureOwner::class.java) == function }
            .mapNotNull { it.expressionList.getOrNull(resultIndex) }
        if (returnedValues.isEmpty()) return null
        return returnedValues.flatMap { eval(it, innerEnv) }
    }

    /**
     * 找出函式參數「可能被傳入什麼」。
     *
     * 1. 往上翻 CallEnv 鏈：如果目前就是從這個函式的某次呼叫追進來的，直接取那次的引數（精確）。
     * 2. 否則找出專案中這個函式的所有呼叫點，取同位置的引數（可能多個 → 產生多條路由）。
     *
     * @return (引數運算式, 該引數要在哪個上下文中求值) 的清單
     */
    private fun argumentsFor(param: GoParamDefinition, env: CallEnv?): List<Pair<GoExpression, CallEnv?>> {
        val function = PsiTreeUtil.getParentOfType(param, GoSignatureOwner::class.java) ?: return emptyList()
        if (param.isVariadic) return emptyList() // ...args 參數無法一對一對應，放棄
        val index = function.signature?.parameters?.definitionList?.indexOf(param) ?: return emptyList()
        if (index < 0) return emptyList()

        var cur = env
        while (cur != null) {
            if (cur.function == function) {
                val arg = cur.args.getOrNull(index) ?: return emptyList()
                return listOf(arg to cur.callerEnv)
            }
            cur = cur.callerEnv
        }

        return callSites(function).mapNotNull { call ->
            call.argumentList.expressionList.getOrNull(index)?.let { it to null }
        }
    }

    /**
     * 找出函式在專案中的所有呼叫點（不含 _test.go）。
     *
     * - 具名函式 / 方法：見 [callsResolvingTo]。
     * - 方法額外加上「透過 interface 呼叫」的情況，見 [interfaceCallSites]。
     * - 匿名函式：見 [functionLiteralCallSites]。
     */
    private fun callSites(function: GoSignatureOwner): List<GoCallExpr> = callSitesMemo.getOrPut(function) {
        val result = LinkedHashSet<GoCallExpr>()
        when (function) {
            is GoFunctionOrMethodDeclaration -> {
                result += callsResolvingTo(function)
                if (function is GoMethodDeclaration) result += interfaceCallSites(function)
            }
            is GoFunctionLit -> result += functionLiteralCallSites(function)
        }
        result.filter { !GinPsi.isTestFile(it.containingFile?.virtualFile) }
    }

    /**
     * 透過 interface 呼叫的情況：
     *
     *     type Controller interface { Register(g *gin.RouterGroup) }
     *     for _, c := range controllers { c.Register(api) }
     *
     * 這裡的 `c.Register` resolve 到的是 interface 的方法宣告（GoMethodSpec），
     * 不是 orderController.Register，所以對 orderController.Register 做 Find Usages 找不到它。
     *
     * 做法：
     *   1. 問 Go plugin「orderController.Register 實作了哪些 interface 方法」
     *      （[GoSuperMethodSearch]，就是 GoLand 行號旁「implements」圖示背後的搜尋，會做完整的型別比對）
     *   2. 對每個 interface 方法做 Find Usages，得到所有透過 interface 的呼叫點
     *
     * 因為有型別比對，`Seeder.Register(name string)` 這種同名但參數型別不同的 interface 不會被誤認。
     * Go 的 interface 是結構式的：只要方法集合相符就算實作，這也是 Go 本身的語意。
     */
    private fun interfaceCallSites(method: GoMethodDeclaration): List<GoCallExpr> {
        val interfaceMethods = superMethods(method) ?: return interfaceCallSitesByName(method)
        val result = ArrayList<GoCallExpr>()
        for (spec in interfaceMethods) result += callsResolvingTo(spec)
        return result
    }

    /**
     * 呼叫目標是 declaration 的所有呼叫點，例如找 `user.RegisterRoutes(...)` 的每一處。
     *
     * 為什麼不直接用 Find Usages（ReferencesSearch）：
     *   Find Usages 一次只找一個宣告，每次都要掃過所有含這個名稱的檔案。
     *   大型專案常有幾百個同名的 `Register` / `RegisterRoutes`，逐一搜尋就變成
     *   「宣告數 × 檔案數」（N 個 package 時約 N² 次檔案掃描）。
     *
     * 改成「同一個名稱只掃一次」（[callsNamed]）：
     *   把所有呼叫 `Register(...)` 的位置找出來、各 resolve 一次並快取，
     *   之後每個宣告只要從清單中挑出「resolve 到自己」的那些。
     */
    private fun callsResolvingTo(declaration: PsiElement): List<GoCallExpr> {
        val name = (declaration as? PsiNamedElement)?.name ?: return emptyList()
        val manager = declaration.manager
        return callsNamed(name).filter { (call, target) ->
            when {
                // 同一個宣告也可能是不同的 PSI 物件（例如 IDE 重建了檔案的 PSI），用「等價」而不是物件身分比對
                target != null -> target == declaration || manager.areElementsEquivalent(target, declaration)
                // 掃描當下沒 resolve 成功（IDE 忙碌時偶爾發生）：此時再試一次，避免漏掉呼叫點
                else -> (call.expression.unwrapParentheses() as? GoReferenceExpression)?.resolve()
                    ?.let { manager.areElementsEquivalent(it, declaration) } == true
            }
        }.map { (call, _) -> call }
    }

    /**
     * 專案中所有「被呼叫的名稱是 name」的呼叫，連同它 resolve 到的宣告。
     * 用 IDE 的文字索引（word index）找出含這個字的位置，不必逐檔讀取。
     */
    private fun callsNamed(name: String): List<Pair<GoCallExpr, PsiElement?>> = callsByNameMemo.getOrPut(name) {
        timedSearch("callsByName") {
            val result = ArrayList<Pair<GoCallExpr, PsiElement?>>()
            PsiSearchHelper.getInstance(project).processElementsWithWord(
                { element, _ ->
                    val ref = element as? GoReferenceExpression ?: element.parent as? GoReferenceExpression
                    if (ref != null && ref.identifier.text == name) {
                        callOf(ref)?.let { call -> result += call to ref.resolve() }
                    }
                    true // 回傳 true = 繼續找下一個
                },
                projectScope, name, UsageSearchContext.IN_CODE, true,
            )
            result
        }
    }

    /** 這個方法實作的所有 interface 方法；Go plugin API 不可用時回傳 null（改用備援做法）。 */
    private fun superMethods(method: GoMethodDeclaration): List<GoMethodSpec>? = GinPsi.safely {
        timedSearch("implements") {
            val found = ArrayList<GoMethodSpec>()
            GoSuperMethodSearch.GO_SUPER_METHOD_SEARCH.execute(
                DefinitionsScopedSearch.SearchParameters(method),
            ) { superMethod ->
                if (superMethod is GoMethodSpec) found += superMethod
                true // 繼續找下一個
            }
            found
        }
    }

    /**
     * 備援：Go plugin 的 API 若在未來版本變動而無法使用，退回「名稱相同 + 參數數量相同 +
     * 呼叫目標是 interface 方法」的比對。可能把不相干但同名同參數數量的 interface 呼叫也算進來。
     */
    private fun interfaceCallSitesByName(method: GoMethodDeclaration): List<GoCallExpr> {
        val name = method.name ?: return emptyList()
        val paramCount = method.signature?.parameters?.definitionList?.size ?: return emptyList()
        return callsNamed(name)
            .filter { (call, target) -> target is GoMethodSpec && call.argumentList.expressionList.size == paramCount }
            .map { (call, _) -> call }
    }

    /** 匿名函式的呼叫點：立即呼叫，或先指派給變數再呼叫。 */
    private fun functionLiteralCallSites(lit: GoFunctionLit): List<GoCallExpr> {
        // func(g *gin.RouterGroup) { ... }(api)
        (lit.parent as? GoCallExpr)?.let { if (it.expression.unwrapParentheses() == lit) return listOf(it) }

        // register := func(g *gin.RouterGroup) { ... }
        // register(api)
        val spec = lit.parent as? GoVarSpec ?: return emptyList()
        val index = spec.rightExpressionsList.indexOf(lit)
        val def = spec.varDefinitionList.getOrNull(index) ?: return emptyList()
        return searchReferences(def).mapNotNull { callOf(it.element) }
    }

    /**
     * Find Usages：找出所有參照到 element 的地方。整個分析裡最貴的操作，所以：
     *
     *   1. 搜尋範圍用 Go plugin 提供的 useScope（再與專案範圍取交集）：
     *      - 小寫開頭（unexported）的函式只可能在同一個 package 被參照 → 只搜那個 package
     *      - 大寫開頭（exported）只可能在 import 了這個 package 的地方被參照 → 只搜那些 package
     *      不必每次都搜整個專案；`Register` 這種常見名稱出現在幾百個檔案裡時差很多。
     *   2. 結果快取起來，同一個宣告只搜一次。
     *   3. 記錄次數與耗時，供效能統計。
     */
    private fun searchReferences(element: PsiElement): Collection<PsiReference> = referencesMemo.getOrPut(element) {
        timedSearch(kindOf(element)) {
            val scope = element.useScope.intersectWith(projectScope)
            ReferencesSearch.search(element, scope).findAll()
        }
    }

    /** 執行一次搜尋並累計次數與耗時。 */
    private inline fun <T> timedSearch(kind: String, search: () -> T): T {
        val start = System.nanoTime()
        try {
            return search()
        } finally {
            val elapsed = System.nanoTime() - start
            searches++
            searchNanos += elapsed
            val entry = searchBreakdownNanos.getOrPut(kind) { LongArray(2) }
            entry[0]++
            entry[1] += elapsed
        }
    }

    /** 搜尋種類名稱，只用於效能統計。 */
    private fun kindOf(element: PsiElement): String = when (element) {
        is GoMethodSpec -> "interfaceMethod"
        is GoMethodDeclaration -> "method"
        is GoFunctionDeclaration -> "function"
        is GoFieldDefinition -> "field"
        is GoVarDefinition -> "variable"
        else -> element.javaClass.simpleName
    }

    /** 若 element 是「被呼叫的那個名稱」（`f(...)` 的 f、`x.M(...)` 的 M），回傳整個呼叫。 */
    private fun callOf(element: PsiElement): GoCallExpr? {
        val ref = element as? GoReferenceExpression ?: element.parent as? GoReferenceExpression ?: return null
        val call = ref.parent as? GoCallExpr ?: return null
        return if (call.expression == ref) call else null
    }

    /**
     * 變數的所有來源值：宣告時的初始值 + 之後所有 `v = ...` 的指派。
     * 回傳 (值, 多回傳值索引)，例如 `a, b := f()` 中 b 的來源是 (f(), 1)。
     */
    private fun varValues(def: GoVarDefinition): List<Pair<GoExpression, Int>> = varValuesMemo.getOrPut(def) {
        val result = ArrayList<Pair<GoExpression, Int>>()

        // 1. 宣告時的值：v := x / var v = x（for range 的變數無法推導，略過）
        val spec = def.parent as? GoVarSpec
        if (spec != null && spec !is GoRangeClause) {
            matchAssignment(spec.varDefinitionList.indexOf(def), spec.varDefinitionList.size, spec.rightExpressionsList)
                ?.let(result::add)
        }

        // 2. 之後的指派：v = x（不含 +=、-= 等）
        for (ref in searchReferences(def)) {
            val el = ref.element as? GoReferenceExpression ?: continue
            val lhs = el.parent as? GoLeftHandExprList ?: continue
            val assign = lhs.parent as? GoAssignmentStatement ?: continue
            if (assign.assignOp.text != "=") continue
            matchAssignment(lhs.expressionList.indexOf(el), lhs.expressionList.size, assign.expressionList)
                ?.let(result::add)
        }
        result
    }

    /**
     * struct 欄位的所有來源值：
     *   - `s.group = g`
     *   - `&AdminRouter{group: g}`（composite literal 的具名欄位）
     * 不支援無欄位名的寫法 `&AdminRouter{g}`。
     */
    private fun fieldValues(field: GoFieldDefinition): List<GoExpression> = fieldValuesMemo.getOrPut(field) {
        val result = ArrayList<GoExpression>()
        for (ref in searchReferences(field)) {
            when (val el = ref.element) {
                is GoReferenceExpression -> {
                    val lhs = el.parent as? GoLeftHandExprList ?: continue
                    val assign = lhs.parent as? GoAssignmentStatement ?: continue
                    if (assign.assignOp.text != "=") continue
                    matchAssignment(lhs.expressionList.indexOf(el), lhs.expressionList.size, assign.expressionList)
                        ?.takeIf { it.second == 0 }
                        ?.let { result += it.first }
                }
                is GoFieldName -> {
                    val element = (el.parent as? GoKey)?.parent as? GoElement
                    element?.value?.expression?.let(result::add)
                }
            }
        }
        result.filter { !GinPsi.isTestFile(it.containingFile?.virtualFile) }
    }

    /**
     * 把指派的左右兩邊對起來：
     *   a, b = x, y   → a 對 x、b 對 y           （回傳 (對應值, 0)）
     *   a, b := f()   → a 是 f() 第 0 個回傳值…  （回傳 (f(), 索引)）
     */
    private fun matchAssignment(index: Int, leftCount: Int, rights: List<GoExpression>): Pair<GoExpression, Int>? {
        if (index < 0) return null
        return when {
            rights.size == leftCount -> rights.getOrNull(index)?.let { it to 0 }
            rights.size == 1 -> rights[0] to index
            else -> null
        }
    }

    // ==================================================================== 小工具

    /**
     * 帶 memo 與循環偵測的計算：
     *   - 算過了 → 直接回傳快取
     *   - 正在算（代表遇到循環依賴）→ 回傳 [onCycle]
     *   - 否則計算並快取
     */
    private inline fun memoized(
        key: PsiElement,
        memo: HashMap<PsiElement, List<Resolved>>,
        onCycle: List<Resolved>,
        compute: () -> List<Resolved>,
    ): List<Resolved> {
        memo[key]?.let { return it }
        if (!inProgress.add(key)) return onCycle
        try {
            return compute().also { memo[key] = it }
        } finally {
            inProgress.remove(key)
        }
    }

    /** 讓 Go plugin 嘗試把運算式當常數求值（名稱、呼叫交給其他分支處理）。 */
    private fun constantString(e: GoExpression): String? {
        if (e is GoReferenceExpression || e is GoCallExpr || e is GoCompositeLit) return null
        return GinPsi.safely { if (e.isConstant) e.value?.string else null }
    }

    /** 推導不出來的值：用 `{原始碼}` 佔位，過長就截斷。 */
    private fun placeholder(e: GoExpression): List<Resolved> {
        val text = e.text.replace(WHITESPACE, " ").let { if (it.length > 40) it.take(37) + "..." else it }
        return listOf(Resolved("{$text}", false))
    }

    /** 去除重複值（同值時保留「完整」的那個），並限制數量。 */
    private fun normalize(values: List<Resolved>, ifEmpty: List<Resolved>): List<Resolved> {
        if (values.isEmpty()) return ifEmpty
        val byValue = LinkedHashMap<String, Resolved>()
        for (v in values) {
            val old = byValue[v.value]
            if (old == null || (!old.complete && v.complete)) byValue[v.value] = v
        }
        return byValue.values.take(MAX_RESULTS)
    }

    /** 兩組可能值做排列組合，例如前綴 [/a, /b] × 路徑 [/x] → [/a/x, /b/x]。 */
    private inline fun combine(
        left: List<Resolved>,
        right: List<Resolved>,
        op: (String, String) -> String,
    ): List<Resolved> {
        val result = ArrayList<Resolved>()
        for (l in left) for (r in right) {
            result += Resolved(op(l.value, r.value), l.complete && r.complete)
            if (result.size >= MAX_RESULTS) return result
        }
        return result
    }

    companion object {
        /** 最多往回追幾層。 */
        private const val MAX_DEPTH = 40

        /** 一次分析最多計算幾步，防止極端專案卡住。 */
        private const val MAX_STEPS = 200_000

        /** 一個運算式最多保留幾個可能值。 */
        private const val MAX_RESULTS = 32

        /** Sprintf 的格式符號：%s、%d、%-10v、%%… */
        private val VERB = Regex("%%|%[-+# 0]*(\\d+|\\*)?(\\.(\\d+|\\*))?[a-zA-Z]")
        private val WHITESPACE = Regex("\\s+")

        val ROOT_PREFIX = listOf(Resolved(GinPaths.ROOT, true))
        val UNKNOWN_PREFIX = listOf(Resolved("/" + GinPaths.UNKNOWN_SEGMENT, false))
    }
}
