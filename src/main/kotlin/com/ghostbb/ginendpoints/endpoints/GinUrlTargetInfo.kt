package com.ghostbb.ginendpoints.endpoints

import com.ghostbb.ginendpoints.GinIcons
import com.ghostbb.ginendpoints.analysis.GinRoute
import com.intellij.microservices.url.Authority
import com.intellij.microservices.url.HTTP_SCHEMES
import com.intellij.microservices.url.UrlPath
import com.intellij.microservices.url.UrlTargetInfo
import com.intellij.psi.PsiElement
import javax.swing.Icon

/**
 * 把一條 [GinRoute] 轉成平台看得懂的 URL 描述。
 * [GinEndpointsProvider] 與 [GinUrlResolverFactory] 共用。
 */
internal class GinUrlTargetInfo(private val route: GinRoute) : UrlTargetInfo {
    override val schemes: List<String> get() = HTTP_SCHEMES   // http / https
    override val authorities: List<Authority> get() = emptyList() // 不限定 host
    override val path: UrlPath get() = toUrlPath(route.path)
    override val methods: Set<String> get() = if (route.method == "ANY") emptySet() else setOf(route.method) // 空集合 = 任何 method
    override val icon: Icon get() = GinIcons.Gin
    override val source: String get() = route.location
    override fun resolveToPsiElement(): PsiElement? = route.registration.element
    override val documentationPsiElement: PsiElement? get() = route.handler?.element

    companion object {
        /**
         * gin 路徑 → 平台的 UrlPath（逐段）：
         *   `:id` / `*path` → 變數段（可匹配任何值）
         *   `{...}`         → 未知段（前綴推導不出來）
         *   其他            → 固定文字
         */
        fun toUrlPath(path: String): UrlPath = UrlPath(
            path.split('/').map { segment ->
                when {
                    segment.startsWith(":") || segment.startsWith("*") -> UrlPath.PathSegment.Variable(segment.substring(1))
                    segment.contains("{") -> UrlPath.PathSegment.Undefined
                    else -> UrlPath.PathSegment.Exact(segment)
                }
            },
        )
    }
}
