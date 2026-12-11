package com.ghostbb.ginendpoints.endpoints

import com.ghostbb.ginendpoints.GinBundle
import com.ghostbb.ginendpoints.GinIcons
import com.ghostbb.ginendpoints.analysis.GinRoute
import com.ghostbb.ginendpoints.analysis.GinRouteService
import com.goide.psi.GoFile
import com.intellij.microservices.endpoints.EndpointType
import com.intellij.microservices.endpoints.EndpointsFilter
import com.intellij.microservices.endpoints.EndpointsProvider
import com.intellij.microservices.endpoints.EndpointsUrlTargetProvider
import com.intellij.microservices.endpoints.FrameworkPresentation
import com.intellij.microservices.endpoints.HTTP_SERVER_TYPE
import com.intellij.microservices.endpoints.SearchScopeEndpointsFilter
import com.intellij.microservices.endpoints.presentation.HttpUrlPresentation
import com.intellij.microservices.url.UrlTargetInfo
import com.intellij.navigation.ItemPresentation
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ModificationTracker
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager

/**
 * 把 gin 路由（含所有 Group 前綴）提供給 IDE 內建的「Endpoints」工具視窗。
 * 在那裡會以框架名稱「Gin」出現，可與 GoLand 內建的 Go 提供者並存。
 *
 * 只在有 Microservices 外掛（Ultimate 版 IDE 內建）時才會載入，
 * 由 plugin.xml 的 optional depends + gin-endpoints-microservices.xml 註冊。
 *
 * 平台的資料模型是兩層：「群組」→「端點」。這裡群組 = 一個 Go 檔，端點 = 一條路由。
 * 泛型 `<GoFile, GinRoute>` 就是在告訴平台這兩層各是什麼型別。
 */
class GinEndpointsProvider : EndpointsUrlTargetProvider<GoFile, GinRoute> {

    override val endpointType: EndpointType = HTTP_SERVER_TYPE

    override val presentation: FrameworkPresentation =
        FrameworkPresentation("gin", GinBundle.message("endpoints.framework"), GinIcons.Gin)

    /** 索引建立中先回報「可用」，避免平台在 dumb mode 來要資料。 */
    override fun getStatus(project: Project): EndpointsProvider.Status =
        if (DumbService.isDumb(project)) EndpointsProvider.Status.AVAILABLE
        else EndpointsProvider.Status.HAS_ENDPOINTS

    /** 平台用這個判斷要不要重新來拿資料；跟我們的快取用同一個「Go 程式碼變動」計數器。 */
    override fun getModificationTracker(project: Project): ModificationTracker =
        GinRouteService.getInstance(project).goModificationTracker

    override fun getEndpointGroups(project: Project, filter: EndpointsFilter): Iterable<GoFile> {
        val index = GinRouteService.getInstance(project).getIndex()
        // 使用者可在 Endpoints 視窗切換範圍（例如只看某個模組）
        val scope = (filter as? SearchScopeEndpointsFilter)?.contentSearchScope
        val psiManager = PsiManager.getInstance(project)
        return index.files
            .filter { scope == null || scope.contains(it) }
            .mapNotNull { psiManager.findFile(it) as? GoFile }
    }

    override fun getEndpoints(group: GoFile): Iterable<GinRoute> {
        val file = group.virtualFile ?: return emptyList()
        return GinRouteService.getInstance(group.project).getIndex().routesIn(file)
    }

    override fun isValidEndpoint(group: GoFile, endpoint: GinRoute): Boolean =
        group.isValid && endpoint.registration.element != null

    /** 清單中的一列：主文字是路徑，旁邊灰字顯示 handler 與位置。 */
    override fun getEndpointPresentation(group: GoFile, endpoint: GinRoute): ItemPresentation =
        HttpUrlPresentation(endpoint.path, "${endpoint.handlerText}  ${endpoint.location}", GinIcons.Gin)

    /** 雙擊時跳到哪裡：註冊路由的那一行。 */
    override fun getNavigationElement(group: GoFile, endpoint: GinRoute): PsiElement? =
        endpoint.registration.element

    /** 文件預覽顯示 handler 函式；找不到 handler 就顯示註冊呼叫。 */
    override fun getDocumentationElement(group: GoFile, endpoint: GinRoute): PsiElement? =
        endpoint.handler?.element ?: endpoint.registration.element

    /** 提供 URL 結構（method、路徑參數），平台的 HTTP Client 等功能會用到。 */
    override fun getUrlTargetInfo(group: GoFile, endpoint: GinRoute): Iterable<UrlTargetInfo> =
        listOf(GinUrlTargetInfo(endpoint))
}
