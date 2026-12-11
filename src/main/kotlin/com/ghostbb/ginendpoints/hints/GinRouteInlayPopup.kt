package com.ghostbb.ginendpoints.hints

import com.ghostbb.ginendpoints.GinBundle
import com.ghostbb.ginendpoints.GinIcons
import com.ghostbb.ginendpoints.analysis.GinRoute
import com.ghostbb.ginendpoints.analysis.GinRouteService
import com.ghostbb.ginendpoints.ui.GinRoutesToolWindowFactory
import com.ghostbb.ginendpoints.ui.GinUi
import com.goide.psi.GoCallExpr
import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.StatusBar
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.concurrency.AppExecutorUtil
import java.awt.datatransfer.StringSelection
import javax.swing.Icon

/**
 * 點擊行尾路由提示後彈出的選單：
 *
 *   ┌ GET /api/v1/users/:id ─────┐
 *   │ Copy Path                  │
 *   │ Copy URL                   │
 *   │ Copy as cURL               │
 *   │ Show in Gin Routes         │
 *   │ Go to Handler              │
 *   ├────────────────────────────┤
 *   │ Hide Route Hints           │
 *   │ Base URL: http://...       │
 *   └────────────────────────────┘
 *
 * 一行註冊出多條路由時，每條路由各自一個區塊。
 */
object GinRouteInlayPopup {
    private const val BASE_URL_KEY = "gin.endpoints.baseUrl"
    private const val DEFAULT_BASE_URL = "http://localhost:8080"

    /**
     * 先在背景查出這個註冊呼叫對應的路由，再回到 UI 執行緒顯示選單。
     * （查索引需要 read action，可能要等分析完成，不能卡住 UI。）
     */
    fun show(project: Project, editor: Editor, pointer: SmartPsiElementPointer<GoCallExpr>, point: RelativePoint) {
        ReadAction.nonBlocking<List<GinRoute>> {
            val call = pointer.element ?: return@nonBlocking emptyList()
            GinRouteService.getInstance(project).getIndex().routesFor(call).distinctBy { it.method to it.path }
        }
            .inSmartMode(project)
            .finishOnUiThread(ModalityState.defaultModalityState()) { routes ->
                if (routes.isEmpty()) return@finishOnUiThread
                val title = if (routes.size == 1) "${routes[0].method} ${routes[0].path}" else GinBundle.message("inlay.popup.title")
                JBPopupFactory.getInstance()
                    .createActionGroupPopup(
                        title,
                        buildGroup(project, routes),
                        DataManager.getInstance().getDataContext(editor.contentComponent),
                        JBPopupFactory.ActionSelectionAid.SPEEDSEARCH, // 選單開著時直接打字可過濾
                        true,
                    )
                    .show(point)
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun buildGroup(project: Project, routes: List<GinRoute>): DefaultActionGroup {
        val group = DefaultActionGroup()
        for (route in routes) {
            if (routes.size > 1) group.add(Separator.create("${route.method} ${route.path}"))
            group.add(action(GinBundle.message("inlay.action.copy.path"), AllIcons.Actions.Copy) {
                copy(project, route.path)
            })
            group.add(action(GinBundle.message("inlay.action.copy.url"), GinIcons.Gin) {
                copy(project, baseUrl(project) + route.path)
            })
            group.add(action(GinBundle.message("inlay.action.copy.curl"), AllIcons.Nodes.Console) {
                copy(project, curl(route, baseUrl(project)))
            })
            group.add(action(GinBundle.message("inlay.action.show.toolwindow"), GinIcons.Gin) {
                GinRoutesToolWindowFactory.reveal(project, route.path)
            })
            if (route.handler != null) {
                group.add(action(GinBundle.message("action.goto.handler"), AllIcons.Nodes.Function) {
                    GinUi.navigate(project, route.handler)
                })
            }
        }
        group.add(Separator.create())
        group.add(action(GinBundle.message("inlay.action.hide"), AllIcons.Actions.Cancel) {
            GinRouteInlayManager.setEnabled(false)
        })
        group.add(action(GinBundle.message("inlay.action.base.url", baseUrl(project)), AllIcons.General.Settings) {
            editBaseUrl(project)
        })
        return group
    }

    /** 建立一個選單項目；DumbAware 表示索引建立中也能點。 */
    private fun action(text: String, icon: Icon?, perform: () -> Unit) = object : DumbAwareAction(text, null, icon) {
        override fun actionPerformed(e: AnActionEvent) = perform()
    }

    /** 複製到剪貼簿，並在狀態列顯示已複製的內容。 */
    private fun copy(project: Project, text: String) {
        CopyPasteManager.getInstance().setContents(StringSelection(text))
        StatusBar.Info.set(GinBundle.message("inlay.copied", text), project)
    }

    private fun editBaseUrl(project: Project) {
        val input = Messages.showInputDialog(
            project,
            GinBundle.message("inlay.base.url.prompt"),
            GinBundle.message("inlay.base.url.title"),
            null,
            baseUrl(project),
            null,
        )
        if (!input.isNullOrBlank()) PropertiesComponent.getInstance(project).setValue(BASE_URL_KEY, input.trim().trimEnd('/'))
    }

    /** Copy URL / cURL 使用的 base URL（每個專案各自保存）。 */
    fun baseUrl(project: Project): String =
        PropertiesComponent.getInstance(project).getValue(BASE_URL_KEY, DEFAULT_BASE_URL)

    /**
     * 產生 curl 指令：
     *   GET    → curl 'http://localhost:8080/api/users'
     *   POST   → curl -X POST -H 'Content-Type: application/json' -d '{}' 'http://...'
     */
    fun curl(route: GinRoute, baseUrl: String): String {
        val method = if (route.method == "ANY") "GET" else route.method
        val parts = mutableListOf("curl")
        if (method != "GET") parts += "-X $method"
        if (method in setOf("POST", "PUT", "PATCH")) parts += "-H 'Content-Type: application/json' -d '{}'"
        parts += "'$baseUrl${route.path}'"
        return parts.joinToString(" ")
    }
}
