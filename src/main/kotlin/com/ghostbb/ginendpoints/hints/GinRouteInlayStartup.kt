package com.ghostbb.ginendpoints.hints

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 專案開啟後（或外掛被動態載入時）由 IDE 自動呼叫，啟動行尾路由提示。
 * 在 plugin.xml 以 `<postStartupActivity>` 註冊。
 *
 * `suspend` / `withContext(Dispatchers.EDT)` 是 Kotlin 協程寫法：
 * 這裡的意思是「切到 UI 執行緒去執行 start()」，因為 start() 會操作編輯器。
 */
class GinRouteInlayStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        withContext(Dispatchers.EDT) {
            GinRouteInlayManager.getInstance(project).start()
        }
    }
}
