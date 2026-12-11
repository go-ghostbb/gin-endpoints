package com.ghostbb.ginendpoints.hints

import com.ghostbb.ginendpoints.GinIcons
import com.goide.psi.GoCallExpr
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.JBColor
import com.intellij.util.IconUtil
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import javax.swing.Icon

/**
 * 負責「畫出」行尾的路由提示，版面如下：
 *
 *   程式碼……  │←間距→│[🍸]│←→│GET /api/v1/users/:id│
 *              LEFT_MARGIN  圖標 ICON_GAP   文字
 *
 * 編輯器的 inlay 是插在文字中間或行尾、但不屬於檔案內容的小元件。
 * 平台只問兩件事：
 *   - [calcWidthInPixels]：你要佔多寬？（編輯器據此排版）
 *   - [paint]：在這個矩形範圍裡把自己畫出來
 * 滑鼠互動不在這裡處理，由 [GinRouteInlayManager] 監聽滑鼠後改 [hovered] 再要求重畫；
 * 但「滑鼠有沒有點在圖標或文字上」由這裡的 [isClickable] 判斷，因為只有這裡知道版面。
 *
 * @property label 顯示的文字，例如 `GET /api/v1/users/:id  (+1)`
 * @property pointer 對應的註冊呼叫，點擊時用來查出完整的路由清單
 */
class GinRouteInlayRenderer(
    val label: String,
    val pointer: SmartPsiElementPointer<GoCallExpr>,
) : EditorCustomElementRenderer {

    /** 滑鼠是否停在上面；為 true 時文字改用連結色並加底線。 */
    var hovered: Boolean = false

    /** 縮放後的圖標快取；只有字型大小改變時才重新縮放。 */
    private var cachedIcon: Icon? = null
    private var cachedIconSize = -1

    override fun calcWidthInPixels(inlay: Inlay<*>): Int {
        val metrics = inlay.editor.contentComponent.getFontMetrics(font(inlay))
        return JBUI.scale(LEFT_MARGIN) + iconSize(inlay) + JBUI.scale(ICON_GAP) + metrics.stringWidth(label)
    }

    override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
        // 複製一份畫筆，畫完丟掉，避免改到的字型 / 顏色影響編輯器其他地方
        val g2 = g.create() as Graphics2D
        try {
            // 1. 圖標：垂直置中
            val icon = icon(inlay)
            val iconX = targetRegion.x + JBUI.scale(LEFT_MARGIN)
            val iconY = targetRegion.y + (targetRegion.height - icon.iconHeight) / 2
            icon.paintIcon(inlay.editor.contentComponent, g2, iconX, iconY)

            // 2. 文字：用編輯器文字的 baseline（字的底線位置），小一號的字才會跟程式碼對齊
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.font = font(inlay)
            g2.color = if (hovered) LINK_COLOR else textColor(inlay)
            val textX = iconX + icon.iconWidth + JBUI.scale(ICON_GAP)
            val baseline = targetRegion.y + inlay.editor.ascent
            g2.drawString(label, textX, baseline)

            // 3. hover 時文字加底線（圖標不加）
            if (hovered) {
                val underlineY = baseline + JBUI.scale(2)
                g2.drawLine(textX, underlineY, textX + g2.fontMetrics.stringWidth(label), underlineY)
            }
        } finally {
            g2.dispose()
        }
    }

    /**
     * 滑鼠的 x 座標（編輯器座標）是否落在圖標或文字上。
     * 左邊的間距不算：否則滑過程式碼與提示之間的空白也會出現手指游標。
     */
    fun isClickable(inlay: Inlay<*>, x: Int): Boolean {
        val bounds = inlay.bounds ?: return false
        return x >= bounds.x + JBUI.scale(LEFT_MARGIN) && x < bounds.x + bounds.width
    }

    /** 圖標大小跟著提示文字的字高走（但不超過行高），換字型大小時一起變。 */
    private fun iconSize(inlay: Inlay<*>): Int {
        val metrics = inlay.editor.contentComponent.getFontMetrics(font(inlay))
        return minOf(metrics.ascent + metrics.descent / 2, inlay.editor.lineHeight - JBUI.scale(2))
    }

    private fun icon(inlay: Inlay<*>): Icon {
        val size = iconSize(inlay)
        cachedIcon?.let { if (size == cachedIconSize) return it }
        val base = GinIcons.Gin
        // SVG 圖示是向量的，縮放後依然清晰
        val scaled = IconUtil.scale(base, inlay.editor.contentComponent, size.toFloat() / base.iconHeight)
        cachedIcon = scaled
        cachedIconSize = size
        return scaled
    }

    /** 編輯器字型小 1pt（最小 9pt），跟著使用者的字型設定走。 */
    private fun font(inlay: Inlay<*>): Font {
        val base = inlay.editor.colorsScheme.getFont(EditorFontType.PLAIN)
        return base.deriveFont((base.size2D - 1f).coerceAtLeast(9f))
    }

    /**
     * 使用配色方案中「無背景 inlay 文字」的顏色，
     * 使用者可在 Settings → Editor → Color Scheme → General → Code → Inlay hints 調整。
     */
    private fun textColor(inlay: Inlay<*>): Color =
        inlay.editor.colorsScheme.getAttributes(DefaultLanguageHighlighterColors.INLAY_TEXT_WITHOUT_BACKGROUND)
            ?.foregroundColor ?: JBColor.GRAY

    companion object {
        /** 與程式碼之間的距離（會依螢幕縮放）。 */
        private const val LEFT_MARGIN = 16

        /** 圖標與文字之間的距離。 */
        private const val ICON_GAP = 4

        private val LINK_COLOR: Color = JBUI.CurrentTheme.Link.Foreground.ENABLED
    }
}
