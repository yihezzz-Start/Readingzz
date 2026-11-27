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
import com.localcomic.reader.databinding.ActivityBookmarksBinding

/** 全部书签独立页面。 */
class BookmarksActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBookmarksBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityBookmarksBinding.inflate(layoutInflater)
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
        renderBookmarks()
        applyTheme()
    }

    private fun renderBookmarks() {
        val container = binding.bookmarkList
        container.removeAllViews()
        val entries = BookRepository.all()
            .sortedByDescending { it.lastReadAt }
            .flatMap { book ->
                book.bookmarks.sorted().map { page -> book to page }
            }
        binding.bookmarkEmpty.isVisible = entries.isEmpty()
        entries.forEach { (book, page) ->
            val subtitle = if (book.isEbook) {
                getString(R.string.bookmark_position, (page / 10).coerceIn(0, 100))
            } else {
                getString(R.string.bookmark_page, page + 1)
            }
            val row = buildRow(title = book.title, subtitle = subtitle)
            row.setOnClickListener { openReader(book, page) }
            AnchoredMenu.setFingerLongPress(row) { x, y ->
                AnchoredMenu.showItems(
                    this,
                    binding.root,
                    x,
                    y,
                    listOf(getString(R.string.clear))
                ) {
                    BookRepository.toggleBookmark(book.id, page)
                    renderBookmarks()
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
                setTextColor(ContextCompat.getColor(this@BookmarksActivity, R.color.text_primary))
                maxLines = 2
            }
        )
        row.addView(
            TextView(this).apply {
                text = subtitle
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(this@BookmarksActivity, R.color.text_secondary)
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

    private fun openReader(book: com.localcomic.reader.data.Book, page: Int) {
        val target = if (book.isEbook) {
            EbookReaderActivity::class.java
        } else {
            ReaderActivity::class.java
        }
        startActivity(
            Intent(this, target)
                .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                .putExtra(ReaderActivity.EXTRA_START_PAGE, page)
        )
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
