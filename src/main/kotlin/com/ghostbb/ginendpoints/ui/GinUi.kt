package com.ghostbb.ginendpoints.ui

import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.JBColor

/**
 * 各個介面（工具視窗、Search Everywhere、行尾提示選單）共用的小工具，
 * 集中在這裡避免每個地方各寫一份。
 */
object GinUi {

    /**
     * 每種 HTTP method 的顯示顏色。
     * JBColor(亮色主題顏色, 暗色主題顏色)：IDE 會依目前主題自動挑選。
     */
    fun methodColor(method: String): JBColor = when (method) {
        "GET" -> JBColor(0x2E7D32, 0x6AAB73)
        "POST" -> JBColor(0x1565C0, 0x56A8F5)
        "PUT" -> JBColor(0xE65100, 0xE0A458)
        "PATCH" -> JBColor(0x6A1B9A, 0xB189F5)
        "DELETE" -> JBColor(0xC62828, 0xF75464)
        else -> JBColor(0x546E7A, 0x9DA0A8)
    }

    /**
     * 開啟檔案並把游標移到指定的程式碼元素上。
     *
     * 參數是 SmartPsiElementPointer（「聰明指標」）而不是元素本身：
     * 程式碼被編輯後，舊的元素物件可能已失效，聰明指標會自動追到新位置；
     * 若該段程式碼已被刪除，`pointer.element` 會是 null，這時就什麼都不做。
     */
    fun navigate(project: Project, pointer: SmartPsiElementPointer<out PsiElement>?) {
        val element = pointer?.element ?: return
        val file = element.containingFile?.virtualFile ?: return
        OpenFileDescriptor(project, file, element.textOffset).navigate(true)
    }
}
