package com.ghostbb.ginendpoints.analysis

/**
 * 路徑拼接規則，刻意做成與 gin 原始碼完全一致，否則推導出的路徑會和實際跑起來的不同。
 *
 * gin 的 `RouterGroup.Group("/v1")` 與 `GET("/users")` 內部都呼叫 `joinPaths(base, relative)`：
 *   - relative 為空字串 → 直接回傳 base（所以 `g.GET("", h)` 等於 group 本身的路徑）
 *   - 否則用 Go 的 `path.Join` 拼起來（會清掉多餘的 `/`、處理 `.` `..`）
 *   - 若 relative 結尾有 `/`，結果也保留結尾的 `/`（`/users/` 與 `/users` 在 gin 是不同路由）
 */
object GinPaths {
    /** `*gin.Engine` 的 base path。 */
    const val ROOT = "/"

    /** 前綴完全推導不出來時，用來佔位的路徑片段。 */
    const val UNKNOWN_SEGMENT = "{?}"

    /** 對應 gin 的 `joinPaths(absolutePath, relativePath)`。 */
    fun join(absolute: String, relative: String): String {
        if (relative.isEmpty()) return absolute.ifEmpty { ROOT }
        val joined = clean("$absolute/$relative")
        return if (relative.endsWith("/") && !joined.endsWith("/")) "$joined/" else joined
    }

    /** 對應 Go 的 `path.Join(a, b, c...)`：空字串的片段會被忽略。 */
    fun joinAll(parts: List<String>): String {
        val nonEmpty = parts.filter { it.isNotEmpty() }
        if (nonEmpty.isEmpty()) return ""
        return clean(nonEmpty.joinToString("/"))
    }

    /**
     * 對應 Go 的 `path.Clean`：
     *   `/a//b/./c/..` → `/a/b`
     */
    fun clean(path: String): String {
        if (path.isEmpty()) return "."
        val rooted = path.startsWith("/")
        val out = ArrayList<String>()
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> {} // 多餘的斜線與 "." 直接略過
                ".." -> when {
                    out.isNotEmpty() && out.last() != ".." -> out.removeAt(out.lastIndex) // 回上一層
                    !rooted -> out.add("..") // 相對路徑才保留開頭的 ".."
                }
                else -> out.add(seg)
            }
        }
        val body = out.joinToString("/")
        return when {
            rooted -> "/$body"
            body.isEmpty() -> "."
            else -> body
        }
    }
}
