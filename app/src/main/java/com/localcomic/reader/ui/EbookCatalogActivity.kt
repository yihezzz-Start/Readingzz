package com.localcomic.reader.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.localcomic.reader.R
import com.localcomic.reader.data.Book
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.EbookChapter
import com.localcomic.reader.data.EbookParser
import com.localcomic.reader.data.EpubWebRenderer
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.databinding.ActivityEbookCatalogBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 独立目录页：章节跳转、书签目录、标题/正文搜索、反转显示。 */
class EbookCatalogActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TYPE = "result_type"
        const val TYPE_CHAPTER = "chapter"
        const val TYPE_PROGRESS = "progress"
        const val EXTRA_INDEX = "chapter_index"
        const val EXTRA_OFFSET = "chapter_offset"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_QUERY = "query"
        const val EXTRA_HIT_INDEX = "hit_index"
    }

    private lateinit var binding: ActivityEbookCatalogBinding
    private lateinit var book: Book
    private lateinit var adapter: ChapterAdapter

    private var bookText = ""
    private var titles = emptyList<String>()
    private var txtChapters: List<EbookChapter> = emptyList()
    private var epubChapterCount = 0
    private var reversed = false
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEbookCatalogBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val bookId = intent.getStringExtra(ReaderActivity.EXTRA_BOOK_ID)
        val found = bookId?.let { BookRepository.find(it) }
        if (found == null || !found.isEbook) {
            Toast.makeText(this, R.string.book_not_found, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        book = found
        binding.catalogTitle.text = book.title
        binding.btnBack.setOnClickListener { finish() }
        applyTheme()
        setupList()

        binding.btnBookmarks.setOnClickListener { showBookmarks() }
        binding.btnSearch.setOnClickListener { chooseSearchScope() }
        binding.btnReverse.setOnClickListener { toggleReverse() }

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { loadData() }
            }
            result.onSuccess { data ->
                bookText = data.text
                titles = data.titles
                txtChapters = data.chapters
                epubChapterCount = data.titles.size
                loaded = true
                binding.catalogEmpty.isVisible = false
                render()
            }.onFailure { error ->
                binding.catalogEmpty.text =
                    error.message ?: getString(R.string.import_unknown_error)
                Toast.makeText(
                    this@EbookCatalogActivity,
                    error.message ?: getString(R.string.import_unknown_error),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setupList() {
        binding.catalogList.layoutManager = LinearLayoutManager(this)
        adapter = ChapterAdapter(emptyList()) { position ->
            val display = if (reversed) titles.size - 1 - position else position
            finishWithChapter(display)
        }
        binding.catalogList.adapter = adapter
    }

    private fun render() {
        val displayTitles = if (reversed) titles.reversed() else titles
        binding.catalogList.adapter = ChapterAdapter(displayTitles) { position ->
            val display = if (reversed) titles.size - 1 - position else position
            finishWithChapter(display)
        }
        binding.btnReverse.text = getString(
            if (reversed) R.string.ebook_restore_catalog else R.string.ebook_reverse_catalog
        )
    }

    private fun toggleReverse() {
        if (!loaded) return
        reversed = !reversed
        render()
    }

    private class CatalogData(
        val text: String,
        val titles: List<String>,
        val chapters: List<EbookChapter>
    )

    private fun loadData(): CatalogData {
        val parsed = EbookParser.parse(this, book)
        if (book.bookType == Book.TYPE_EPUB) {
            val web = EpubWebRenderer.prepare(this, book)
            return CatalogData(
                parsed.text,
                web.chapters.map { it.title },
                parsed.chapters
            )
        }
        return CatalogData(
            parsed.text,
            parsed.chapters.map { it.title },
            parsed.chapters
        )
    }

    // ---------------- 书签 ----------------

    private fun showBookmarks() {
        val marks = book.bookmarks.sorted()
        if (marks.isEmpty()) {
            Toast.makeText(this, R.string.ebook_no_bookmarks, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = marks.map {
            getString(R.string.bookmark_position, (it / 10).coerceIn(0, 100))
        }.toTypedArray()
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.ebook_bookmark_catalog)
            .setItems(labels) { _, which ->
                finishWithProgress(marks[which], null)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------- 搜索 ----------------

    private fun chooseSearchScope() {
        if (!loaded) return
        val options = arrayOf(getString(R.string.ebook_search_title), getString(R.string.ebook_search_body))
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.ebook_search_scope)
            .setSingleChoiceItems(options, 0) { dialog, which ->
                dialog.dismiss()
                askQuery(which == 0)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun askQuery(searchTitle: Boolean) {
        val edit = EditText(this).apply {
            hint = getString(R.string.ebook_search_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        val container = LinearLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(edit)
        }
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.ebook_search)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val query = edit.text.toString().trim()
                if (query.isNotEmpty()) performSearch(searchTitle, query)
            }
            .show()
    }

    private fun performSearch(searchTitle: Boolean, query: String) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                if (searchTitle) {
                    titles.mapIndexedNotNull { index, title ->
                        if (title.contains(query, ignoreCase = true)) index to title else null
                    }
                } else {
                    val hits = ArrayList<Pair<Int, String>>()
                    if (bookText.isNotEmpty()) {
                        var from = 0
                        while (hits.size < 100) {
                            val index = bookText.indexOf(query, from, ignoreCase = true)
                            if (index < 0) break
                            val start = (index - 18).coerceAtLeast(0)
                            val end = (index + query.length + 18).coerceAtMost(bookText.length)
                            val snippet = bookText.substring(start, end)
                                .replace('\n', ' ')
                                .trim()
                            hits.add(index to snippet)
                            from = index + query.length.coerceAtLeast(1)
                        }
                    }
                    hits
                }
            }
            if (result.isEmpty()) {
                Toast.makeText(
                    this@EbookCatalogActivity,
                    R.string.ebook_search_empty,
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            val labels = if (searchTitle) {
                (result as List<Pair<Int, String>>).map { it.second }.toTypedArray()
            } else {
                (result as List<Pair<Int, String>>).map { "…${it.second}…" }.toTypedArray()
            }
            MaterialAlertDialogBuilder(
                this@EbookCatalogActivity,
                R.style.ThemeOverlay_ComicReader_Dialog
            )
                .setTitle(getString(R.string.ebook_search_results, result.size))
                .setItems(labels) { _, which ->
                    if (searchTitle) {
                        finishWithChapter(result[which].first)
                    } else {
                        val index = result[which].first
                        val progress = if (bookText.isNotEmpty()) {
                            (index.toLong() * 1000 / bookText.length).toInt().coerceIn(0, 1000)
                        } else {
                            0
                        }
                        finishWithProgress(progress, query, which)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    // ---------------- 结果 ----------------

    private fun finishWithChapter(index: Int) {
        val intent = Intent()
            .putExtra(EXTRA_TYPE, TYPE_CHAPTER)
            .putExtra(EXTRA_INDEX, index)
        // TXT 直接传章节首字偏移，避免换算成千分比时被取整到 0 而跳回开头。
        if (book.bookType != Book.TYPE_EPUB) {
            txtChapters.getOrNull(index)?.let { intent.putExtra(EXTRA_OFFSET, it.start) }
        }
        setResult(RESULT_OK, intent)
        finish()
    }

    private fun finishWithProgress(progress: Int, query: String?, hitIndex: Int = -1) {
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_TYPE, TYPE_PROGRESS)
                .putExtra(EXTRA_PROGRESS, progress)
                .putExtra(EXTRA_QUERY, query)
                .putExtra(EXTRA_HIT_INDEX, hitIndex)
        )
        finish()
    }

    private fun applyTheme() {
        val toolbar = ThemeStore.toolbar(this)
        val contrast = ThemeStore.contrastColor(toolbar)
        binding.topBar.setBackgroundColor(toolbar)
        binding.catalogTitle.setTextColor(contrast)
        binding.btnBack.imageTintList = ColorStateList.valueOf(contrast)
        listOf(binding.btnBookmarks, binding.btnSearch, binding.btnReverse).forEach {
            it.setTextColor(contrast)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
