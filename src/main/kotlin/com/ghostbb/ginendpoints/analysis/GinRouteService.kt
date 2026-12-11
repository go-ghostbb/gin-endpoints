package com.ghostbb.ginendpoints.analysis

import com.intellij.lang.Language
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.ModificationTracker
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker

/**
 * 路由索引的唯一入口（每個專案一個實例），所有功能都從這裡取路由。
 *
 * 快取策略：
 *   分析整個專案很花時間，所以結果會被快取起來，直到「任何 Go 程式碼有變動」才失效；
 *   失效後不會立刻重算，而是等下一次有人來要資料時才算（lazy）。
 *   只追蹤 Go 檔的變動：改 yaml、md 等其他檔案不會讓快取失效。
 *
 * 注意：必須在 read action 中呼叫（IDE 的規定：讀取程式碼結構時要持有讀取鎖）。
 * 索引建立中（dumb mode）時無法分析，回傳空結果。
 */
@Service(Service.Level.PROJECT)
class GinRouteService(private val project: Project) {

    /** 只在 Go 程式碼變動時遞增的計數器；拿不到 Go 語言時退回「任何程式碼變動」。 */
    val goModificationTracker: ModificationTracker
        get() {
            val tracker = PsiModificationTracker.getInstance(project)
            val go = Language.findLanguageByID(GO_LANGUAGE_ID) ?: return tracker
            return tracker.forLanguage(go)
        }

    fun getIndex(): GinRouteIndex {
        if (DumbService.isDumb(project)) return GinRouteIndex.EMPTY
        return CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(GinRouteCollector(project).collect(), goModificationTracker)
        }
    }

    fun getRoutes(): List<GinRoute> = getIndex().routes

    companion object {
        private const val GO_LANGUAGE_ID = "go"

        fun getInstance(project: Project): GinRouteService = project.service()
    }
}
