package com.ghostbb.ginendpoints

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/**
 * 外掛用到的圖示，SVG 檔放在 src/main/resources/icons/。
 *
 * IconLoader 會自動：
 *   - 暗色主題時改載入同名的 `_dark.svg`
 *   - 依螢幕縮放（HiDPI / Retina）以向量方式繪製，不會糊
 */
object GinIcons {
    /** 路由（Search Everywhere、Endpoints、選單…）使用的彩色圖示：一杯 gin tonic。 */
    @JvmField
    val Gin: Icon = IconLoader.getIcon("/icons/gin.svg", GinIcons::class.java)

    /** 右側工具視窗按鈕的單色圖示（在 plugin.xml 以路徑引用）。 */
    @JvmField
    val ToolWindow: Icon = IconLoader.getIcon("/icons/ginToolWindow.svg", GinIcons::class.java)
}
