package com.ghostbb.ginendpoints

import com.intellij.DynamicBundle
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.PropertyKey

/** 文字資源檔的位置：src/main/resources/messages/GinBundle.properties */
private const val BUNDLE = "messages.GinBundle"

/**
 * 介面文字（多語系）的讀取入口。
 *
 * 所有顯示給使用者的字串都放在 GinBundle.properties，程式裡用 key 取用，例如：
 *     GinBundle.message("column.path")              → "Path"
 *     GinBundle.message("toolwindow.status.count", 12) → "12 routes"（{0} 會被參數取代）
 *
 * 好處是之後要加繁中翻譯，只要新增 GinBundle_zh_TW.properties，程式不用改。
 * `@PropertyKey` 讓 IDE 能檢查 key 是否存在、打錯會標紅。
 */
internal object GinBundle {
    private val instance = DynamicBundle(GinBundle::class.java, BUNDLE)

    @JvmStatic
    fun message(key: @PropertyKey(resourceBundle = BUNDLE) String, vararg params: Any?): @Nls String =
        instance.getMessage(key, *params)
}
