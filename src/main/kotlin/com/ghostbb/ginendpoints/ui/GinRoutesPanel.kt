package com.ghostbb.ginendpoints.ui

import com.ghostbb.ginendpoints.GinBundle
import com.ghostbb.ginendpoints.GinIcons
import com.ghostbb.ginendpoints.analysis.GinRoute
import com.ghostbb.ginendpoints.analysis.GinRouteIndex
import com.ghostbb.ginendpoints.analysis.GinRouteService
import com.ghostbb.ginendpoints.analysis.HttpMethodOrder
import com.ghostbb.ginendpoints.hints.GinRouteInlayManager
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.HierarchyEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.RowFilter
import javax.swing.RowSorter
import javax.swing.SortOrder
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter

/**
 * 右側「Gin Routes」工具視窗的內容：
 *
 *   [⟳][📋][→][👁] [ 搜尋框............ ]  42 routes
 *   ┌────────┬──────────────────────┬──────────────┬──────────────┐
 *   │ Method │ Path                 │ Handler      │ Location     │
 *   ├────────┼──────────────────────┼──────────────┼──────────────┤
 *   │ GET    │ /api/v1/users/:id    │ h.GetUser    │ routes.go:12 │
 *
 * 更新時機：
 *   - Go 程式碼有變動 → 等 1.5 秒沒有新變動再重算（debounce，避免每打一個字就重算）
 *   - 視窗被隱藏時不重算，只記下「資料過期了」，下次顯示時再算
 *   - 索引建立完成（離開 dumb mode）時
 *
 * Disposable：IDE 在關閉視窗時會呼叫 dispose()，
 * 用 `this` 當 parent 註冊的監聽器、Alarm 都會跟著自動清掉。
 */
class GinRoutesPanel(private val project: Project) : SimpleToolWindowPanel(true, true), Disposable {

    private val model = RoutesTableModel()
    private val table = JBTable(model)
    private val sorter = TableRowSorter(model)
    private val search = SearchTextField(false)
    private val status = JBLabel()

    /** 延遲執行器；在 UI 執行緒執行，因為裡面要讀 Swing 的 isShowing。 */
    private val refreshAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)

    /** 上次看到的 Go 變動計數，用來忽略非 Go 檔的變動。 */
    private var lastGoModificationCount = -1L

    /** 視窗隱藏期間有變動，等顯示時再重算。 */
    private var stale = false

    init {
        setupTable()
        setupSearch()
        setupToolbar()
        setContent(ScrollPaneFactory.createScrollPane(table))
        subscribeToChanges()
        refresh()
    }

    // ------------------------------------------------------------ 介面組裝

    private fun setupTable() {
        table.rowSorter = sorter
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.setShowGrid(false)
        table.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        table.emptyText.text = GinBundle.message("toolwindow.empty")

        // 點 Method 欄標題排序時，用 GET → POST → PUT ... 的順序而不是字母順序
        sorter.setComparator(COL_METHOD, HttpMethodOrder.comparator)
        sorter.sortKeys = listOf(RowSorter.SortKey(COL_PATH, SortOrder.ASCENDING))

        table.columnModel.getColumn(COL_METHOD).apply {
            preferredWidth = JBUI.scale(70)
            maxWidth = JBUI.scale(90)
            cellRenderer = MethodRenderer()
        }
        table.columnModel.getColumn(COL_PATH).apply {
            preferredWidth = JBUI.scale(380)
            cellRenderer = PathRenderer()
        }
        table.columnModel.getColumn(COL_HANDLER).preferredWidth = JBUI.scale(260)
        table.columnModel.getColumn(COL_LOCATION).preferredWidth = JBUI.scale(160)

        // 雙擊或按 Enter → 跳到註冊路由的那一行
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1) {
                    GinUi.navigate(project, selectedRoute()?.registration)
                }
            }
        })
        table.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    GinUi.navigate(project, selectedRoute()?.registration)
                    e.consume()
                }
            }
        })

        // 右鍵選單
        PopupHandler.installPopupMenu(
            table,
            DefaultActionGroup(GoToRegistrationAction(), GoToHandlerAction(), CopyPathAction()),
            "GinRoutesPopup",
        )
    }

    private fun setupSearch() {
        search.textEditor.emptyText.text = GinBundle.message("toolwindow.search.placeholder")
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = applyFilter()
        })
    }

    private fun setupToolbar() {
        val actions = DefaultActionGroup(RefreshAction(), CopyPathAction(), GoToHandlerAction(), ToggleInlayAction())
        val toolbar = ActionManager.getInstance().createActionToolbar("GinRoutesToolbar", actions, true)
        toolbar.targetComponent = table

        val top = JPanel(BorderLayout()).apply {
            add(toolbar.component, BorderLayout.WEST)
            add(search, BorderLayout.CENTER)
            add(status.apply { border = JBUI.Borders.empty(0, 8) }, BorderLayout.EAST)
        }
        setToolbar(top)
    }

    /** 訂閱「程式碼變動」與「索引完成」事件；connect(this) 讓訂閱隨面板關閉自動取消。 */
    private fun subscribeToChanges() {
        val connection = project.messageBus.connect(this)
        connection.subscribe(PsiModificationTracker.TOPIC, PsiModificationTracker.Listener { onPsiChanged() })
        connection.subscribe(DumbService.DUMB_MODE, object : DumbService.DumbModeListener {
            override fun exitDumbMode() = scheduleRefresh()
        })

        // 視窗從隱藏變成顯示時，若期間資料過期就補算
        addHierarchyListener { e ->
            val showingChanged = e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L
            if (showingChanged && isShowing && stale) refresh()
        }
    }

    // ------------------------------------------------------------ 資料更新

    /** 任何程式碼變動都會觸發；只有 Go 計數真的變了才排程重算。 */
    private fun onPsiChanged() {
        val count = GinRouteService.getInstance(project).goModificationTracker.modificationCount
        if (count == lastGoModificationCount) return
        lastGoModificationCount = count
        scheduleRefresh()
    }

    private fun scheduleRefresh() {
        refreshAlarm.cancelAllRequests()
        refreshAlarm.addRequest({ if (isShowing) refresh() else stale = true }, REFRESH_DELAY_MS)
    }

    /**
     * 在背景執行緒取路由（可能要分析整個專案），完成後回 UI 執行緒更新表格。
     *   - inSmartMode：等索引建好才執行
     *   - expireWith(this)：面板關掉了就放棄
     *   - coalesceBy(this)：短時間內重複呼叫只保留最後一次
     */
    fun refresh() {
        stale = false
        status.text = GinBundle.message("toolwindow.status.analyzing")
        ReadAction.nonBlocking<GinRouteIndex> { GinRouteService.getInstance(project).getIndex() }
            .inSmartMode(project)
            .expireWith(this)
            .coalesceBy(this)
            .finishOnUiThread(ModalityState.any()) { index ->
                showRoutes(index.routes)
                status.toolTipText = index.stats.toString() // 滑鼠移到「42 routes」上可看分析耗時
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    /** 換上新資料，並盡量保留使用者原本選取的那一列。 */
    private fun showRoutes(routes: List<GinRoute>) {
        val selected = selectedRoute()
        model.setRoutes(routes)
        applyFilter()
        if (selected == null) return
        val modelIndex = routes.indexOfFirst { it.method == selected.method && it.path == selected.path }
        if (modelIndex < 0) return
        val viewIndex = table.convertRowIndexToView(modelIndex)
        if (viewIndex >= 0) table.selectionModel.setSelectionInterval(viewIndex, viewIndex)
    }

    /** 由外部（行尾提示選單的「Show in Gin Routes」）呼叫：用路徑過濾並選取第一筆。 */
    fun reveal(path: String) {
        search.text = path
        if (table.rowCount > 0) {
            table.selectionModel.setSelectionInterval(0, 0)
            table.scrollRectToVisible(table.getCellRect(0, 0, true))
        }
        table.requestFocusInWindow()
    }

    /** 依搜尋框過濾：以空白分隔的每個字都要出現在 method / path / handler / 位置其中之一。 */
    private fun applyFilter() {
        val words = search.text.trim().lowercase().split(WHITESPACE).filter { it.isNotEmpty() }
        sorter.rowFilter = if (words.isEmpty()) null else object : RowFilter<RoutesTableModel, Int>() {
            override fun include(entry: Entry<out RoutesTableModel, out Int>): Boolean {
                val r = model.routes[entry.identifier]
                val haystack = "${r.method} ${r.path} ${r.handlerText} ${r.location}".lowercase()
                return words.all { haystack.contains(it) }
            }
        }
        val total = model.routes.size
        val shown = table.rowCount
        status.text = if (shown == total) {
            GinBundle.message("toolwindow.status.count", total)
        } else {
            GinBundle.message("toolwindow.status.filtered", shown, total)
        }
    }

    /** 表格排序 / 過濾後「畫面上的列號」和「資料列號」不同，要先轉換。 */
    private fun selectedRoute(): GinRoute? {
        val viewRow = table.selectedRow
        if (viewRow < 0) return null
        return model.routes.getOrNull(table.convertRowIndexToModel(viewRow))
    }

    override fun dispose() {
        // 監聽器與 Alarm 都以 this 為 parent，平台會自動清除，這裡不需要做事
    }

    // ------------------------------------------------------------ 工具列 / 右鍵動作

    private inner class RefreshAction : DumbAwareAction(
        GinBundle.message("action.refresh"), null, AllIcons.Actions.Refresh,
    ) {
        override fun actionPerformed(e: AnActionEvent) = refresh()
    }

    /** 開關行尾路由提示（全域設定）。 */
    private class ToggleInlayAction : DumbAwareToggleAction(
        GinBundle.message("action.toggle.inlay"), null, GinIcons.Gin,
    ) {
        override fun getActionUpdateThread() = ActionUpdateThread.BGT
        override fun isSelected(e: AnActionEvent) = GinRouteInlayManager.isEnabled()
        override fun setSelected(e: AnActionEvent, state: Boolean) = GinRouteInlayManager.setEnabled(state)
    }

    /** 需要「有選取一列」才能用的動作；沒選取時按鈕自動變灰。 */
    private abstract inner class RouteAction(text: String, icon: Icon?) : DumbAwareAction(text, null, icon) {
        // update() 會讀表格選取狀態（Swing 元件），所以要在 UI 執行緒跑
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selectedRoute() != null
        }
    }

    private inner class CopyPathAction : RouteAction(GinBundle.message("action.copy.path"), AllIcons.Actions.Copy) {
        override fun actionPerformed(e: AnActionEvent) {
            val route = selectedRoute() ?: return
            CopyPasteManager.getInstance().setContents(StringSelection(route.path))
        }
    }

    private inner class GoToHandlerAction : RouteAction(GinBundle.message("action.goto.handler"), AllIcons.Nodes.Function) {
        override fun actionPerformed(e: AnActionEvent) = GinUi.navigate(project, selectedRoute()?.handler)
    }

    private inner class GoToRegistrationAction :
        RouteAction(GinBundle.message("action.goto.registration"), AllIcons.Actions.EditSource) {
        override fun actionPerformed(e: AnActionEvent) = GinUi.navigate(project, selectedRoute()?.registration)
    }

    // ------------------------------------------------------------ 表格資料與繪製

    /** 表格的資料來源：Swing 的 JTable 透過這個介面問「第幾列第幾欄要顯示什麼」。 */
    private class RoutesTableModel : AbstractTableModel() {
        var routes: List<GinRoute> = emptyList()
            private set

        fun setRoutes(newRoutes: List<GinRoute>) {
            routes = newRoutes
            fireTableDataChanged() // 通知表格重畫
        }

        override fun getRowCount() = routes.size
        override fun getColumnCount() = 4

        override fun getColumnName(column: Int): String = when (column) {
            COL_METHOD -> GinBundle.message("column.method")
            COL_PATH -> GinBundle.message("column.path")
            COL_HANDLER -> GinBundle.message("column.handler")
            else -> GinBundle.message("column.location")
        }

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val r = routes[rowIndex]
            return when (columnIndex) {
                COL_METHOD -> r.method
                COL_PATH -> r.path
                COL_HANDLER -> r.handlerText
                else -> r.location
            }
        }

        fun isComplete(row: Int) = routes.getOrNull(row)?.complete ?: true
    }

    /** Method 欄：粗體 + 依 method 上色。 */
    private class MethodRenderer : ColoredTableCellRenderer() {
        override fun customizeCellRenderer(
            table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ) {
            val method = value as? String ?: return
            append(method, SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, GinUi.methodColor(method)))
        }
    }

    /** Path 欄：路徑參數（:id、*path）上紫色；推導不出來的 {..} 用灰色波浪底線標示。 */
    private inner class PathRenderer : ColoredTableCellRenderer() {
        override fun customizeCellRenderer(
            table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ) {
            val path = value as? String ?: return
            for ((i, segment) in path.split('/').withIndex()) {
                if (i > 0) append("/")
                when {
                    segment.startsWith(":") || segment.startsWith("*") -> append(segment, PARAM_ATTRS)
                    segment.contains("{") -> append(segment, UNKNOWN_ATTRS)
                    else -> append(segment)
                }
            }
            val complete = model.isComplete(table.convertRowIndexToModel(row))
            toolTipText = if (complete) null else GinBundle.message("toolwindow.incomplete.tooltip")
        }
    }

    companion object {
        private const val COL_METHOD = 0
        private const val COL_PATH = 1
        private const val COL_HANDLER = 2
        private const val COL_LOCATION = 3

        private const val REFRESH_DELAY_MS = 1500
        private val WHITESPACE = Regex("\\s+")

        private val PARAM_ATTRS = SimpleTextAttributes(SimpleTextAttributes.STYLE_PLAIN, JBColor(0x871094, 0xC77DBB))
        private val UNKNOWN_ATTRS = SimpleTextAttributes(
            SimpleTextAttributes.STYLE_ITALIC or SimpleTextAttributes.STYLE_WAVED,
            JBColor.GRAY,
            JBColor.ORANGE,
        )
    }
}
