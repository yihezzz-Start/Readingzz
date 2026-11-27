package com.localcomic.reader.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils

/** 无封面电子书的文字封面：纸张底色 + 书名，排版成书本样式。 */
object TextCoverRenderer {

    private const val WIDTH = 360
    private const val HEIGHT = 480

    fun render(title: String, typeLabel: String): Bitmap {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val width = WIDTH.toFloat()
        val height = HEIGHT.toFloat()

        val background = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, width, height,
                intArrayOf(0xFFF8F3E8.toInt(), 0xFFE7DCC4.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, width, height, background)

        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = 0x55343F24
        }
        canvas.drawRect(16f, 16f, width - 16f, height - 16f, border)

        val textWidth = WIDTH - 96
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF2E3A24.toInt()
            textSize = 38f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        }
        val layout = StaticLayout.Builder
            .obtain(title, 0, title.length, titlePaint, textWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(8f, 1f)
            .setMaxLines(6)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        canvas.save()
        canvas.translate((WIDTH - textWidth) / 2f, (HEIGHT - layout.height) / 2f - 24f)
        layout.draw(canvas)
        canvas.restore()

        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x88343F24.toInt()
            textSize = 22f
            textAlign = Paint.Align.CENTER
            letterSpacing = 0.12f
        }
        canvas.drawText(typeLabel, width / 2f, height - 46f, labelPaint)
        return bitmap
    }
}
