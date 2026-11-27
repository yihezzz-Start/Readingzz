package com.localcomic.reader.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.localcomic.reader.R
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.databinding.ActivityHistoryBinding

/** 阅读记录独立页面。 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        binding.toolbar.setNavigationOnClickListener { finish() }
        applyTheme()
    }

    override fun onResume() {
        super.onResume()
        renderHistory()
        applyTheme()
    }

    private fun renderHistory() {
        val books = BookRepository.all()
            .filter { it.lastReadAt > 0L }
            .sortedByDescending { it.lastReadAt }
        val total = BookRepository.all().sumOf { it.readMillis }
        binding.totalRead.text = getString(R.string.total_read_duration, formatDuration(total))

        val container = binding.historyList
        container.removeAllViews()
        binding.historyEmpty.isVisible = books.isEmpty()
        books.forEach { book ->
            val row = buildRow(
                title = book.title,
                subtitle = if (book.isEbook) {
                    getString(
                        R.string.read_duration_detail_percent,
                        formatDuration(book.readMillis),
                        formatDuration(book.lastSessionMillis),
                        (book.lastPage / 10).coerceIn(0, 100)
                    )
                } else {
                    getString(
                        R.string.read_duration_detail,
                        formatDuration(book.readMillis),
                        formatDuration(book.lastSessionMillis)
                    )
                }
            )
            row.setOnClickListener { openReader(book) }
            AnchoredMenu.setFingerLongPress(row) { x, y ->
                AnchoredMenu.showItems(
                    this,
                    binding.root,
                    x,
                    y,
                    listOf(getString(R.string.clear))
                ) {
                    BookRepository.clearHistory(book.id)
                    renderHistory()
                }
            }
            container.addView(row, rowParams())
        }
    }

    private fun buildRow(title: String, subtitle: String): LinearLayout {
        val card = ContextCompat.getDrawable(this, R.drawable.bg_settings_card)
        val background = RippleDrawable(ColorStateList.valueOf(0x1A000000), card, null)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            this.background = background
            setPadding(dp(14), dp(11), dp(14), dp(11))
            isClickable = true
            isFocusable = true
        }
        row.addView(
            TextView(this).apply {
                text = title
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@HistoryActivity, R.color.text_primary))
                maxLines = 2
            }
        )
        row.addView(
            TextView(this).apply {
                text = subtitle
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(this@HistoryActivity, R.color.text_secondary)
                )
                setPadding(0, dp(4), 0, 0)
            }
        )
        return row
    }

    private fun rowParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }

    private fun openReader(book: com.localcomic.reader.data.Book) {
        val target = if (book.isEbook) {
            EbookReaderActivity::class.java
        } else {
            ReaderActivity::class.java
        }
        startActivity(
            Intent(this, target)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .putExtra(ReaderActivity.EXTRA_START_PAGE, book.lastPage)
        )
    }

    private fun formatDuration(millis: Long): String {
        if (millis <= 0L) return getString(R.string.duration_zero)
        if (millis < 60_000L) return getString(R.string.duration_under_minute)
        val minutes = millis / 60_000L
        return if (minutes < 60L) {
            getString(R.string.duration_minutes, minutes.toInt())
        } else {
            getString(
                R.string.duration_hours_minutes,
                (minutes / 60L).toInt(),
                (minutes % 60L).toInt()
            )
        }
    }

    private fun applyTheme() {
        val background = ThemeStore.background(this)
        binding.root.setBackgroundColor(background)
        val toolbar = ThemeStore.toolbar(this)
        binding.toolbar.setBackgroundColor(toolbar)
        val contrast = ThemeStore.contrastColor(toolbar)
        binding.toolbar.setTitleTextColor(contrast)
        binding.toolbar.navigationIcon?.setTint(contrast)
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = ThemeStore.isLight(toolbar)
            isAppearanceLightNavigationBars = ThemeStore.isLight(background)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
