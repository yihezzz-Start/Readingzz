package com.localcomic.reader.data

import android.content.Context

/** 翻页动画全局设置与单本覆盖。 */
object PageTurnStore {

    const val DEFAULT = "default"
    const val COVER = "cover"
    const val SLIDE = "slide"
    const val CURL = "curl"
    const val SCROLL = "scroll"
    const val NONE = "none"

    /** 设置页展示顺序。 */
    val MODES = listOf(DEFAULT, COVER, SLIDE, CURL, SCROLL, NONE)

    private const val PREFS = "reader_page_turn"
    private const val KEY_GLOBAL = "global_mode"

    fun global(context: Context): String {
        val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GLOBAL, SCROLL)
        return if (value in listOf(COVER, SLIDE, CURL, SCROLL, NONE)) value!! else SCROLL
    }

    fun setGlobal(context: Context, mode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_GLOBAL, mode)
            .apply()
    }

    /** 本书选择，返回 default 表示跟随全局。 */
    fun book(context: Context, bookId: String): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(bookKey(bookId), DEFAULT) ?: DEFAULT

    fun setBook(context: Context, bookId: String, mode: String) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (mode == DEFAULT) editor.remove(bookKey(bookId)) else editor.putString(bookKey(bookId), mode)
        editor.apply()
    }

    fun effective(context: Context, bookId: String): String {
        val override = book(context, bookId)
        return if (override == DEFAULT) global(context) else override
    }

    private fun bookKey(bookId: String) = "book_$bookId"
}
