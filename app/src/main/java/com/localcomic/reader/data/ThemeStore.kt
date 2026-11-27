package com.localcomic.reader.data

import android.content.Context
import android.graphics.Color
import java.io.File

/**
 * 主题偏好：主色调、背景色、操作栏颜色、书架背景图片。
 * 默认值保持原有视觉；只有用户改过操作栏颜色后，阅读页才跟随。
 */
object ThemeStore {

    private const val PREFS = "library_prefs"
    const val DEFAULT_PRIMARY = 0xFF5B5BD6.toInt()
    const val DEFAULT_BACKGROUND = 0xFFFDFDFF.toInt()
    const val DEFAULT_TOOLBAR = 0xFFFFFFFF.toInt()

    private const val KEY_PRIMARY = "theme_primary"
    private const val KEY_BACKGROUND = "theme_background"
    private const val KEY_TOOLBAR = "theme_toolbar"
    private const val KEY_TOOLBAR_CUSTOM = "theme_toolbar_custom"
    private const val KEY_BACKGROUND_IMAGE = "theme_background_image"

    fun primary(context: Context): Int = prefs(context).getInt(KEY_PRIMARY, DEFAULT_PRIMARY)

    fun background(context: Context): Int = prefs(context).getInt(KEY_BACKGROUND, DEFAULT_BACKGROUND)

    fun toolbar(context: Context): Int = prefs(context).getInt(KEY_TOOLBAR, DEFAULT_TOOLBAR)

    fun isToolbarCustom(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TOOLBAR_CUSTOM, false)

    fun backgroundImagePath(context: Context): String? =
        prefs(context).getString(KEY_BACKGROUND_IMAGE, null)?.takeIf { it.isNotEmpty() }

    fun setPrimary(context: Context, color: Int) {
        prefs(context).edit().putInt(KEY_PRIMARY, color).apply()
    }

    fun setBackground(context: Context, color: Int) {
        prefs(context).edit().putInt(KEY_BACKGROUND, color).apply()
    }

    fun setToolbar(context: Context, color: Int) {
        prefs(context).edit()
            .putInt(KEY_TOOLBAR, color)
            .putBoolean(KEY_TOOLBAR_CUSTOM, true)
            .apply()
    }

    fun setBackgroundImage(context: Context, path: String?) {
        prefs(context).edit().putString(KEY_BACKGROUND_IMAGE, path).apply()
    }

    fun reset(context: Context) {
        File(File(context.filesDir, "theme"), "bg.jpg").delete()
        prefs(context).edit()
            .remove(KEY_PRIMARY)
            .remove(KEY_BACKGROUND)
            .remove(KEY_TOOLBAR)
            .remove(KEY_TOOLBAR_CUSTOM)
            .remove(KEY_BACKGROUND_IMAGE)
            .apply()
    }

    fun isLight(color: Int): Boolean {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        return r * 0.299 + g * 0.587 + b * 0.114 > 160
    }

    fun contrastColor(color: Int): Int = if (isLight(color)) Color.BLACK else Color.WHITE

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
