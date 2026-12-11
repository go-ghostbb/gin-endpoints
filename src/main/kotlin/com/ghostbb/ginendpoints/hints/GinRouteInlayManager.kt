package com.ghostbb.ginendpoints.hints

import com.ghostbb.ginendpoints.analysis.GinPsi
import com.ghostbb.ginendpoints.analysis.GinRouteService
import com.goide.psi.GoCallExpr
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.InlayProperties
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import java.awt.Cursor
import java.awt.event.MouseEvent

/**
 * 管理 Go 編輯器行尾的路由提示：什麼時候更新、怎麼放到編輯器上、滑鼠互動。
 *
 * 為什麼不用平台的 inlay hints API？
 *   - 新版（declarative）規定點擊時必須按住 ⌘/Ctrl
 *   - 舊版已不建議新外掛使用
 * 所以直接用 [GinRouteInlayRenderer] 自己畫「行尾 inlay」，並自己監聽滑鼠。
 *
 * 更新流程（[update]）：
 *   觸發（開檔 / 改程式 / 索引完成）
 *     → 背景執行緒：從路由索引取出這個檔案的路由，算出每個提示「放在哪一行、顯示什麼字」
 *     → UI 執行緒：跟目前畫面上的提示比較，有變才移除舊的、加上新的
 *
 * 執行緒規則（IDE 的硬性規定）：
 *   - 讀程式碼結構要在 read action（可以在背景執行緒）
 *   - 改編輯器畫面（新增 / 移除 inlay）只能在 UI 執行緒（EDT）
 */
@Service(Service.Level.PROJECT)
class GinRouteInlayManager(private val project: Project) : Disposable {

    /** 延遲執行器：連續打字時不斷重設計時器，停下來一段時間後才真的更新（debounce）。 */
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)

    /** 上次看到的 Go 程式碼變動計數，用來忽略非 Go 檔的變動。 */
    private var lastGoModificationCount = -1L

    /** 目前滑鼠停在哪個提示上。 */
    private var hoveredInlay: Inlay<GinRouteInlayRenderer>? = null

    @Volatile private var started = false

    /** 由 [GinRouteInlayStartup] 在專案開啟時呼叫；重複呼叫不會重複註冊。 */
    fun start() {
        if (started) return
        started = true

        val editorFactory = EditorFactory.getInstance()

        // 有新的編輯器被開啟 → 更新它
        editorFactory.addEditorFactoryListener(object : EditorFactoryListener {
            override fun editorCreated(event: EditorFactoryEvent) {
                if (isTarget(event.editor)) update(event.editor)
            }
        }, this)

        // 監聽「所有編輯器」的滑鼠事件（multicaster 會把事件轉發給我們），再自行判斷是不是點在我們的提示上
        val multicaster = editorFactory.eventMulticaster
        multicaster.addEditorMouseMotionListener(MotionListener(), this)
        multicaster.addEditorMouseListener(ClickListener(), this)

        // 程式碼變動 / 索引完成 → 延遲後更新所有開著的 Go 編輯器
        val connection = project.messageBus.connect(this)
        connection.subscribe(PsiModificationTracker.TOPIC, PsiModificationTracker.Listener { onPsiChanged() })
        connection.subscribe(DumbService.DUMB_MODE, object : DumbService.DumbModeListener {
            override fun exitDumbMode() = scheduleUpdateAll()
        })

        scheduleUpdateAll(0)
    }

    private fun onPsiChanged() {
        val count = GinRouteService.getInstance(project).goModificationTracker.modificationCount
        if (count == lastGoModificationCount) return // 改的不是 Go 檔
        lastGoModificationCount = count
        scheduleUpdateAll()
    }

    /** 延遲 [delayMs] 毫秒後更新所有開著的 Go 編輯器；期間再被呼叫會重新計時。 */
    fun scheduleUpdateAll(delayMs: Int = UPDATE_DELAY_MS) {
        alarm.cancelAllRequests()
        alarm.addRequest({ targetEditors().forEach(::update) }, delayMs)
    }

    private fun targetEditors(): List<Editor> = EditorFactory.getInstance().allEditors.filter(::isTarget)

    /** 只處理本專案、一般編輯分頁（不含 diff / 預覽）中的非測試 Go 檔。 */
    private fun isTarget(editor: Editor): Boolean {
        if (editor.isDisposed || editor.project != project) return false
        if (editor.editorKind != EditorKind.MAIN_EDITOR) return false
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return false
        return file.extension == "go" && !GinPsi.isTestFile(file)
    }

    // ============================================================ 更新

    /** 一個要顯示的提示：放在哪個位置、顯示什麼字、對應哪個註冊呼叫。 */
    private data class Spec(val offset: Int, val label: String, val call: GoCallExpr)

    private fun update(editor: Editor) {
        if (!isEnabled()) {
            clear(editor)
            return
        }
        val document = editor.document
        val file = FileDocumentManager.getInstance().getFile(document) ?: return

        // nonBlocking：在背景執行緒跑 read action；若期間有人改程式碼，會自動中止並重跑
        ReadAction.nonBlocking<Pair<Long, List<Spec>>> {
            val stamp = document.modificationStamp
            stamp to computeSpecs(file, document)
        }
            .inSmartMode(project) // 等索引建完才跑
            .withDocumentsCommitted(project) // 確保 PSI 與編輯器文字同步
            .expireWhen { editor.isDisposed } // 編輯器關了就取消
            .coalesceBy(editor, this) // 同一個編輯器的多次請求合併成一次
            .finishOnUiThread(ModalityState.any()) { (stamp, specs) ->
                // 計算期間文件又被改了：算出的位置可能已經不對，丟掉，等下一輪
                if (stamp != document.modificationStamp) return@finishOnUiThread
                apply(editor, specs)
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    /**
     * 從路由索引取出這個檔案的路由，依「註冊呼叫」分組：
     * 一個呼叫只放一個提示；同一個呼叫有多條路由時顯示第一條加上 (+N)。
     */
    private fun computeSpecs(file: VirtualFile, document: Document): List<Spec> {
        val routes = GinRouteService.getInstance(project).getIndex().routesIn(file)
        return routes.groupBy { it.registration }.mapNotNull { (pointer, group) ->
            val call = pointer.element ?: return@mapNotNull null
            val first = group.first()
            // 放在「路徑參數所在那一行」的行尾（handler 是多行匿名函式時，才不會跑到最後一行）
            val anchor = first.pathArgument?.element?.textRange?.startOffset ?: call.textOffset
            if (anchor > document.textLength) return@mapNotNull null
            val lineEnd = document.getLineEndOffset(document.getLineNumber(anchor))

            val count = group.distinctBy { it.method to it.path }.size
            val label = buildString {
                append(first.method).append(' ').append(first.path)
                if (count > 1) append("  (+").append(count - 1).append(')')
            }
            Spec(lineEnd, label, call)
        }.sortedBy { it.offset }
    }

    /** 在 UI 執行緒把計算結果套用到編輯器；內容沒變就不動，避免閃爍。 */
    private fun apply(editor: Editor, specs: List<Spec>) {
        if (editor.isDisposed) return
        val current = editor.getUserData(INLAYS_KEY).orEmpty().filter { it.isValid }
        val unchanged = current.size == specs.size && current.zip(specs).all { (inlay, spec) ->
            inlay.offset == spec.offset && inlay.renderer.label == spec.label
        }
        if (unchanged) return

        current.forEach { it.dispose() }
        val pointers = SmartPointerManager.getInstance(project)
        // relatesToPrecedingText：在這行尾端打字時，提示跟著往後移
        val props = InlayProperties().relatesToPrecedingText(true).disableSoftWrapping(true)
        val created = specs.mapNotNull { spec ->
            val renderer = GinRouteInlayRenderer(spec.label, pointers.createSmartPsiElementPointer(spec.call))
            editor.inlayModel.addAfterLineEndElement(spec.offset, props, renderer)
        }
        // 把「這個編輯器上有哪些是我們的提示」記在編輯器身上，下次比對 / 清除時使用
        editor.putUserData(INLAYS_KEY, created)
    }

    private fun clear(editor: Editor) {
        editor.getUserData(INLAYS_KEY)?.forEach { if (it.isValid) it.dispose() }
        editor.putUserData(INLAYS_KEY, null)
    }

    /** 專案關閉或外掛卸載時：移除所有提示，避免殘留引用本外掛類別的物件。 */
    override fun dispose() {
        val cleanup = {
            hoveredInlay = null
            EditorFactory.getInstance().allEditors.filter { it.project == project }.forEach(::clear)
        }
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) cleanup() else app.invokeLater(cleanup)
    }

    // ============================================================ 滑鼠

    /**
     * 滑鼠事件若落在「本專案、我們的提示的圖標或文字」上，回傳該提示；否則 null。
     * 提示左邊的空白間距雖然也屬於 inlay，但不算（見 [GinRouteInlayRenderer.isClickable]）。
     */
    private fun ourInlay(e: EditorMouseEvent): Inlay<GinRouteInlayRenderer>? {
        if (e.editor.project != project || e.area != EditorMouseEventArea.EDITING_AREA) return null
        val inlay = e.inlay ?: return null
        val renderer = inlay.renderer as? GinRouteInlayRenderer ?: return null
        if (!renderer.isClickable(inlay, e.mouseEvent.x)) return null
        @Suppress("UNCHECKED_CAST")
        return inlay as Inlay<GinRouteInlayRenderer>
    }

    /** 切換 hover 狀態：舊的取消底線、新的加上底線，並切換手指游標。 */
    private fun setHovered(editor: Editor, inlay: Inlay<GinRouteInlayRenderer>?) {
        if (inlay === hoveredInlay) return
        hoveredInlay?.let { old ->
            old.renderer.hovered = false
            if (old.isValid) old.repaint()
            (old.editor as? EditorEx)?.setCustomCursor(this, null)
        }
        hoveredInlay = inlay
        if (inlay != null) {
            inlay.renderer.hovered = true
            inlay.repaint()
            (editor as? EditorEx)?.setCustomCursor(this, Cursor.getPredefinedCursor(Cursor.HAND_CURSOR))
        }
    }

    private inner class MotionListener : EditorMouseMotionListener {
        override fun mouseMoved(e: EditorMouseEvent) = setHovered(e.editor, ourInlay(e))
    }

    private inner class ClickListener : EditorMouseListener {
        /**
         * 在「按下」而不是「放開」時處理，並 consume（吃掉）事件，
         * 這樣編輯器就不會把游標（caret）移到行尾。
         */
        override fun mousePressed(e: EditorMouseEvent) {
            if (e.mouseEvent.button != MouseEvent.BUTTON1 || e.mouseEvent.isPopupTrigger) return
            val inlay = ourInlay(e) ?: return
            e.consume()
            GinRouteInlayPopup.show(project, e.editor, inlay.renderer.pointer, RelativePoint(e.mouseEvent))
        }

        /** 滑鼠移出編輯器時，取消 hover 狀態，避免底線殘留。 */
        override fun mouseExited(e: EditorMouseEvent) {
            if (e.editor.project == project) setHovered(e.editor, null)
        }
    }

    companion object {
        private const val UPDATE_DELAY_MS = 600
        private const val ENABLED_KEY = "gin.endpoints.inlay.enabled"

        /** 存放在每個編輯器身上的「我們放的提示清單」。 */
        private val INLAYS_KEY = Key.create<List<Inlay<GinRouteInlayRenderer>>>("gin.endpoints.route.inlays")

        fun getInstance(project: Project): GinRouteInlayManager = project.service()

        /** 行尾提示的開關（全域設定，所有專案共用，預設開啟）。 */
        fun isEnabled(): Boolean = PropertiesComponent.getInstance().getBoolean(ENABLED_KEY, true)

        fun setEnabled(enabled: Boolean) {
            PropertiesComponent.getInstance().setValue(ENABLED_KEY, enabled, true)
            for (p in ProjectManager.getInstance().openProjects) {
                if (!p.isDisposed) getInstance(p).scheduleUpdateAll(0)
            }
        }
    }
}
