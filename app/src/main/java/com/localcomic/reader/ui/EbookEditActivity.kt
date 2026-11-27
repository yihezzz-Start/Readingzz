package com.localcomic.reader.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.localcomic.reader.R
import com.localcomic.reader.data.Book
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.EbookEditor
import com.localcomic.reader.databinding.ActivityEbookEditBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 编辑 TXT 正文，保存时覆盖原文件（EPUB 不再开放编辑入口）。 */
class EbookEditActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEbookEditBinding
    private lateinit var book: Book
    private var initialText = ""
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEbookEditBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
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
        if (found.bookType == Book.TYPE_EPUB) {
            finish()
            return
        }
        book = found
        binding.editorTitle.text = book.title
        binding.btnBack.setOnClickListener { finish() }
        setBusy(true)

        binding.btnSave.setOnClickListener { save() }
        binding.btnReset.setOnClickListener {
            binding.editorText.setText(initialText)
            Toast.makeText(this, R.string.ebook_reset, Toast.LENGTH_SHORT).show()
        }
        binding.btnCopy.setOnClickListener {
            val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(
                ClipData.newPlainText(book.title, binding.editorText.text.toString())
            )
            Toast.makeText(this, R.string.ebook_copied, Toast.LENGTH_SHORT).show()
        }

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { EbookEditor.loadText(this@EbookEditActivity, book) }
            }
            result.onSuccess { text ->
                initialText = text
                binding.editorText.setText(text)
                setBusy(false)
            }.onFailure { error ->
                setBusy(false)
                showError(error.message ?: getString(R.string.import_unknown_error))
            }
        }
    }

    private fun save() {
        if (saving) return
        val text = binding.editorText.text.toString()
        saving = true
        setBusy(true)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { EbookEditor.saveText(this@EbookEditActivity, book, text) }
            }
            saving = false
            setBusy(false)
            result.onSuccess {
                Toast.makeText(this@EbookEditActivity, R.string.ebook_saved, Toast.LENGTH_SHORT).show()
                setResult(RESULT_OK)
                finish()
            }.onFailure { error ->
                showError(
                    getString(
                        R.string.ebook_save_failed,
                        error.message ?: getString(R.string.import_unknown_error)
                    )
                )
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        binding.btnSave.isEnabled = !busy
        binding.btnReset.isEnabled = !busy
        binding.btnCopy.isEnabled = !busy
        binding.editorText.isEnabled = !busy
        binding.editorText.alpha = if (busy) 0.6f else 1f
        if (busy) binding.editorText.hint = getString(R.string.ebook_processing)
    }

    private fun showError(message: String) {
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.ebook_edit_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
