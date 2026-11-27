package com.localcomic.reader.data

import android.content.Context
import android.graphics.Color

/** 文字阅读器样式，所有电子书共用并持久化。 */
object EbookSettingsStore {

    const val WEIGHT_LIGHT = 0
    const val WEIGHT_MEDIUM = 1
    const val WEIGHT_BOLD = 2

    /** 微信读书截图中的浅绿背景。 */
    const val GREEN_BG = 0xFFC2D8AA.toInt()

    private const val PREFS = "ebook_settings"
    private const val KEY_FONT_SIZE = "font_size"
    private const val KEY_FONT_WEIGHT = "font_weight"
    private const val KEY_LETTER_SPACING = "letter_spacing"
    private const val KEY_LINE_SPACING = "line_spacing"
    private const val KEY_PARAGRAPH_SPACING = "paragraph_spacing"
    private const val KEY_BG_COLOR = "bg_color"
    private const val KEY_CUSTOMIZED = "customized"
    private const val KEY_VERSION = "settings_version"

    /**
     * 排版基准取自「阅读.apk」(Legado) 默认主题 readConfig.json：
     * 字距 0、行距 = 字号 1.16 倍 + 10dp、段距 6dp、左右边距 22dp、段首两个全角空格。
     * 本应用字号为 27sp，按比例换算得到行距倍数约 1.4。
     */
    private const val VERSION = 4
    private const val DEFAULT_FONT_SIZE = 27f
    private const val DEFAULT_LETTER_SPACING = 0f
    private const val DEFAULT_LINE_SPACING = 1.4f
    private const val DEFAULT_PARAGRAPH_SPACING = 6

    data class Style(
        val fontSizeSp: Float = DEFAULT_FONT_SIZE,
        val fontWeight: Int = WEIGHT_LIGHT,
        val letterSpacingEm: Float = DEFAULT_LETTER_SPACING,
        val lineSpacing: Float = DEFAULT_LINE_SPACING,
        val paragraphSpacingDp: Int = DEFAULT_PARAGRAPH_SPACING,
        val bgColor: Int = Color.WHITE,
        val customized: Boolean = false
    ) {
        /** 根据背景亮度自动选择深色或浅色文字，保证可读。 */
        val textColor: Int
            get() {
                // 绿色主题沿用截图中的墨绿色文字。
                if (bgColor == GREEN_BG) return 0xFF5A6C44.toInt()
                val luminance = (0.299 * Color.red(bgColor) +
                    0.587 * Color.green(bgColor) +
                    0.114 * Color.blue(bgColor)) / 255.0
                return if (luminance > 0.6) 0xFF1F1F1F.toInt() else 0xFFF2F2F2.toInt()
            }

        /** 粗 / 中 / 细对应 CSS 的 900 / 600 / 300。 */
        val cssFontWeight: Int
            get() = when (fontWeight) {
                WEIGHT_BOLD -> 700
                WEIGHT_MEDIUM -> 500
                else -> 300
            }
    }

    fun load(context: Context): Style {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getInt(KEY_VERSION, 0) < VERSION) {
            // 升级到「阅读.apk」排版基准：保留背景色与自定义标记，排版参数换成新默认值。
            val migrated = Style(
                bgColor = p.getInt(KEY_BG_COLOR, Color.WHITE),
                customized = p.getBoolean(KEY_CUSTOMIZED, false)
            )
            save(context, migrated)
            return migrated
        }
        return Style(
            fontSizeSp = p.getFloat(KEY_FONT_SIZE, DEFAULT_FONT_SIZE).coerceIn(12f, 34f),
            fontWeight = p.getInt(KEY_FONT_WEIGHT, WEIGHT_LIGHT).coerceIn(0, 2),
            letterSpacingEm = p.getFloat(KEY_LETTER_SPACING, DEFAULT_LETTER_SPACING)
                .coerceIn(0f, 0.3f),
            lineSpacing = p.getFloat(KEY_LINE_SPACING, DEFAULT_LINE_SPACING).coerceIn(1f, 2.6f),
            paragraphSpacingDp = p.getInt(KEY_PARAGRAPH_SPACING, DEFAULT_PARAGRAPH_SPACING)
                .coerceIn(0, 40),
            bgColor = p.getInt(KEY_BG_COLOR, Color.WHITE),
            customized = p.getBoolean(KEY_CUSTOMIZED, false)
        )
    }

    fun save(context: Context, style: Style) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_FONT_SIZE, style.fontSizeSp)
            .putInt(KEY_FONT_WEIGHT, style.fontWeight)
            .putFloat(KEY_LETTER_SPACING, style.letterSpacingEm)
            .putFloat(KEY_LINE_SPACING, style.lineSpacing)
            .putInt(KEY_PARAGRAPH_SPACING, style.paragraphSpacingDp)
            .putInt(KEY_BG_COLOR, style.bgColor)
            .putBoolean(KEY_CUSTOMIZED, style.customized)
            .putInt(KEY_VERSION, VERSION)
            .apply()
    }
}
