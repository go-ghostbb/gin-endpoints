package com.ghostbb.ginendpoints.ui

import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory

/**
 * 建立「Gin Routes」工具視窗（在 plugin.xml 以 `<toolWindow>` 註冊）。
 * IDE 只會在使用者第一次打開視窗時才呼叫 [createToolWindowContent]，所以不開就不會分析。
 * DumbAware：索引建立中也允許打開視窗（面板內會自己等索引完成）。
 */
class GinRoutesToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = GinRoutesPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, null, false)
        content.setDisposer(panel) // 視窗內容移除時呼叫 panel.dispose()
        toolWindow.contentManager.addContent(content)
    }

    companion object {
        /** 必須與 plugin.xml 中 `<toolWindow id="...">` 相同。 */
        const val ID = "GinRoutes"

        /** 打開 Gin Routes 視窗並定位到指定路徑（視窗啟用完成後才呼叫 reveal）。 */
        fun reveal(project: Project, path: String) {
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(ID) ?: return
            toolWindow.activate {
                toolWindow.contentManager.contents
                    .firstNotNullOfOrNull { it.component as? GinRoutesPanel }
                    ?.reveal(path)
            }
        }
    }
}
