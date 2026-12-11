package com.ghostbb.ginendpoints.search

import com.ghostbb.ginendpoints.analysis.GinRoute
import com.intellij.psi.codeStyle.MinusculeMatcher
import com.intellij.psi.codeStyle.NameUtil

/**
 * Search Everywhere 的比對規則（純邏輯，不碰 UI，方便寫單元測試）：
 *   - 可加 HTTP method 前綴：`POST /users` 只找 POST（ANY 路由一律算符合）
 *   - 可貼實際 URL：`http://host/api/v1/users/123?x=1` 會比對到 `/api/v1/users/:id`
 *   - 其餘走 IDE 內建的模糊比對（`apiusr`、`users id` 都能找到 `/api/users/:id`）
 *
 * 權重越大排越前面：
 *   10000 完全相同 > 9000 實際 URL 符合 > 1000+ 路徑模糊符合 > 100+ 含 handler 的模糊符合
 */
object GinRouteMatcher {
    private val METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "ANY")

    private const val WEIGHT_EXACT = 10_000
    private const val WEIGHT_CONCRETE_URL = 9_000
    private const val WEIGHT_PATH_FUZZY = 1_000
    private const val WEIGHT_OTHER_FUZZY = 100

    /**
     * 解析後的搜尋條件。
     * @property method 指定的 HTTP method（大寫），沒指定為 null
     * @property text 剩下的搜尋文字
     */
    data class Query(val method: String?, val text: String) {
        /** 去掉 scheme / host / query string 後的路徑。寫在類別本體內，不參與 equals 比較。 */
        internal val pathText: String by lazy { stripUrl(text) }

        /** 模糊比對器只建一次，重複用在每條路由上（建立的成本比比對高）。 */
        internal val matcher: MinusculeMatcher by lazy { NameUtil.buildMatcher("*$pathText").build() }
    }

    /** 把使用者輸入拆成「method 前綴」與「其餘文字」。 */
    fun parse(pattern: String): Query {
        val trimmed = pattern.trim()
        val first = trimmed.substringBefore(' ')
        val isMethodWord = first.uppercase() in METHODS &&
            (trimmed.length == first.length || trimmed[first.length] == ' ')
        return if (isMethodWord) {
            Query(first.uppercase(), trimmed.substring(first.length).trim())
        } else {
            Query(null, trimmed)
        }
    }

    /** 回傳比對權重；不符合回傳 null。 */
    fun weight(route: GinRoute, query: Query): Int? {
        if (query.method != null && route.method != query.method && route.method != "ANY") return null
        val text = query.pathText
        if (text.isEmpty()) return 1 // 只輸入 method 或什麼都沒輸入：全部列出

        if (text.startsWith("/")) {
            if (route.path.equals(text, ignoreCase = true)) return WEIGHT_EXACT
            if (matchesConcrete(route.path, text)) return WEIGHT_CONCRETE_URL
        }

        val matcher = query.matcher
        if (matcher.matches(route.path)) return WEIGHT_PATH_FUZZY + matcher.matchingDegree(route.path)

        val haystack = "${route.method} ${route.path} ${route.handlerText}"
        if (matcher.matches(haystack)) return WEIGHT_OTHER_FUZZY + matcher.matchingDegree(haystack) / 10
        return null
    }

    /** 去掉 scheme / host / query / fragment，只留 path：`http://a:8080/x?y=1` → `/x`。 */
    private fun stripUrl(text: String): String {
        var result = text
        val scheme = result.indexOf("://")
        if (scheme >= 0) {
            val slash = result.indexOf('/', scheme + 3)
            result = if (slash >= 0) result.substring(slash) else "/"
        }
        return result.substringBefore('?').substringBefore('#')
    }

    /**
     * 實際 URL 是否符合路由樣式，逐段比對：
     *   `:id`   → 任何非空值都符合
     *   `*path` → 後面全部符合
     *   `{?}`   → 推導不出來的段，視為符合
     *   其他    → 要完全相同（不分大小寫）
     */
    fun matchesConcrete(routePath: String, url: String): Boolean {
        val routeSegments = routePath.trim('/').split('/')
        val urlSegments = url.trim('/').split('/')
        for ((i, segment) in routeSegments.withIndex()) {
            if (segment.startsWith("*")) return true
            val value = urlSegments.getOrNull(i) ?: return false
            when {
                segment.startsWith(":") -> if (value.isEmpty()) return false
                segment.contains("{") -> Unit
                !segment.equals(value, ignoreCase = true) -> return false
            }
        }
        return routeSegments.size == urlSegments.size
    }
}
