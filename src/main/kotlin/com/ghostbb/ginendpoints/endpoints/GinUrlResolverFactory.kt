package com.ghostbb.ginendpoints.endpoints

import com.ghostbb.ginendpoints.analysis.GinRouteService
import com.intellij.microservices.url.HTTP_SCHEMES
import com.intellij.microservices.url.UrlResolveRequest
import com.intellij.microservices.url.UrlResolver
import com.intellij.microservices.url.UrlResolverFactory
import com.intellij.microservices.url.UrlTargetInfo
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.project.Project

/**
 * 讓平台的 URL 解析也認得帶完整前綴的 gin 路由，例如：
 *   - Search Everywhere 的「URLs」分頁
 *   - HTTP Client 的 .http 檔中，在 URL 上 Cmd+Click 跳到 handler
 *   - 程式碼字串裡的 URL 參照
 */
class GinUrlResolverFactory : UrlResolverFactory {
    override fun forProject(project: Project): UrlResolver = GinUrlResolver(project)
}

private class GinUrlResolver(private val project: Project) : UrlResolver {
    override val supportedSchemes: List<String> get() = HTTP_SCHEMES

    /** 所有路由（平台用來做自動完成）。 */
    override fun getVariants(): Iterable<UrlTargetInfo> =
        runReadActionBlocking {
            GinRouteService.getInstance(project).getRoutes().map { GinUrlTargetInfo(it) }
        }

    /** 找出跟請求的路徑 / method 相容的路由；ANY 路由（methods 為空）接受任何 method。 */
    override fun resolve(request: UrlResolveRequest): Iterable<UrlTargetInfo> {
        val method = request.method?.uppercase()
        return getVariants().filter { info ->
            info.path.isCompatibleWith(request.path) &&
                (method == null || info.methods.isEmpty() || method in info.methods)
        }
    }
}
