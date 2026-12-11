// 這個檔案刻意使用「舊版」Search Everywhere API（平台已標為 deprecated）：
//   - 新版 API（SeItemsProvider / SeItemsProviderFactory）在 2026.3 仍標示 @ApiStatus.Experimental，
//     隨時可能改動，用了反而更容易在 IDE 升級後壞掉。
//   - 平台會自動把舊版 contributor 包裝成新版（SeAdaptedItemsProvider / SeAdaptedTab），
//     所以在新版 Search Everywhere 介面中照常運作。
// 等新版 API 拿掉 Experimental 再遷移；在那之前先關掉 deprecated 警告，讓建置輸出保持乾淨。
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.ghostbb.ginendpoints.search

import com.ghostbb.ginendpoints.GinBundle
import com.ghostbb.ginendpoints.GinIcons
import com.ghostbb.ginendpoints.analysis.GinRoute
import com.ghostbb.ginendpoints.analysis.GinRouteService
import com.ghostbb.ginendpoints.ui.GinUi
import com.intellij.ide.actions.searcheverywhere.FoundItemDescriptor
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributor
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributorFactory
import com.intellij.ide.actions.searcheverywhere.WeightedSearchEverywhereContributor
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.Processor
import javax.swing.JList
import javax.swing.ListCellRenderer

/** IDE 每次打開 Search Everywhere 都會透過這個工廠建立一個新的 contributor。 */
class GinRouteSearchContributorFactory : SearchEverywhereContributorFactory<GinRoute> {
    override fun createContributor(initEvent: AnActionEvent): SearchEverywhereContributor<GinRoute> =
        GinRouteSearchContributor(initEvent.getRequiredData(CommonDataKeys.PROJECT))
}

/**
 * Search Everywhere（連按兩下 Shift）裡的「Gin Routes」分頁。
 *
 * 使用者每打一個字，IDE 就在背景執行緒呼叫 [fetchWeightedElements]，
 * 我們把符合的路由連同權重交給 consumer，IDE 負責排序、顯示。
 * 比對規則在 [GinRouteMatcher]。
 */
class GinRouteSearchContributor(private val project: Project) : WeightedSearchEverywhereContributor<GinRoute> {

    override fun getSearchProviderId(): String = "GinRouteSearchContributor"
    override fun getGroupName(): String = GinBundle.message("search.group")
    override fun getSortWeight(): Int = 250            // 分頁的排列順序
    override fun showInFindResults(): Boolean = false
    override fun isShownInSeparateTab(): Boolean = true // 有自己的分頁
    override fun isEmptyPatternSupported(): Boolean = true // 沒輸入也列出全部
    override fun isDumbAware(): Boolean = false         // 索引建立中不提供結果
    override fun getAdvertisement(): String = GinBundle.message("search.advertisement")

    override fun fetchWeightedElements(
        pattern: String,
        progressIndicator: ProgressIndicator,
        consumer: Processor<in FoundItemDescriptor<GinRoute>>,
    ) {
        if (DumbService.isDumb(project)) return
        val query = GinRouteMatcher.parse(pattern)
        val found = ArrayList<FoundItemDescriptor<GinRoute>>()

        // 「寫入優先」的 read action：使用者若正在打字（需要寫入），這次搜尋會被中斷並自動重來，
        // 避免分析整個專案時把編輯器卡住。
        ProgressManager.getInstance().runInReadActionWithWriteActionPriority({
            for (route in GinRouteService.getInstance(project).getRoutes()) {
                progressIndicator.checkCanceled()
                val weight = GinRouteMatcher.weight(route, query) ?: continue
                found += FoundItemDescriptor(route, weight)
            }
        }, progressIndicator)

        found.sortByDescending { it.weight }
        for (item in found) {
            if (!consumer.process(item)) return // consumer 回傳 false 表示 IDE 已經不需要更多結果
        }
    }

    /** 使用者選了某條路由（Enter / 點擊）：跳到註冊那一行。 */
    override fun processSelectedItem(selected: GinRoute, modifiers: Int, searchText: String): Boolean {
        if (selected.registration.element == null) return false
        GinUi.navigate(project, selected.registration)
        return true
    }

    /** 提供 PSI 元素給 IDE，讓預覽面板等功能可以使用。 */
    override fun getDataForItem(element: GinRoute, dataId: String): Any? =
        if (CommonDataKeys.PSI_ELEMENT.`is`(dataId)) element.registration.element else null

    override fun getItemDescription(element: GinRoute): String = "${element.method} ${element.path}"

    override fun getElementsRenderer(): ListCellRenderer<in GinRoute> = Renderer()

    /** 每一列長這樣：`🌐 GET    /api/v1/users/:id  h.GetUser  routes.go:12` */
    private class Renderer : ColoredListCellRenderer<GinRoute>() {
        override fun customizeCellRenderer(
            list: JList<out GinRoute>, value: GinRoute?, index: Int, selected: Boolean, hasFocus: Boolean,
        ) {
            value ?: return
            icon = GinIcons.Gin
            append(
                value.method.padEnd(7),
                SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, GinUi.methodColor(value.method)),
            )
            // 前綴推導不完整的路由用斜體
            append(
                value.path,
                if (value.complete) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.REGULAR_ITALIC_ATTRIBUTES,
            )
            if (value.handlerText.isNotEmpty()) append("  " + value.handlerText, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            append("  " + value.location, SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
    }
}
