package com.localcomic.reader.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.SpannableString
import android.text.Spanned
import android.text.format.Formatter
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.localcomic.reader.R
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.databinding.ActivityFileManagerBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class FileManagerActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "library_prefs"
        private const val KEY_TREES = "tree_uris"
        private const val KEY_BOUND_TREE = "bound_tree_uri"
    }

    private class FileEntry(
        val uri: Uri,
        val name: String,
        val size: Long,
        val folder: String
    )

    private class ScanResult(
        val entries: List<FileEntry>,
        val errors: List<String>,
        val boundLabel: String?
    )

    private lateinit var binding: ActivityFileManagerBinding
    private var activeWindowPopup: PopupWindow? = null

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) rebindFolder(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityFileManagerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.inflateMenu(R.menu.file_manager_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_rebind) {
                pickFolder.launch(null)
                true
            } else {
                false
            }
        }

        applyTheme()
        loadFiles()
    }

    override fun onResume() {
        super.onResume()
        applyTheme()
    }

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    private fun applyTheme() {
        val background = ThemeStore.background(this)
        binding.root.setBackgroundColor(background)
        val toolbar = ThemeStore.toolbar(this)
        binding.toolbar.setBackgroundColor(toolbar)
        val contrast = ThemeStore.contrastColor(toolbar)
        binding.toolbar.setTitleTextColor(contrast)
        binding.toolbar.navigationIcon?.setTint(contrast)

        val rebind = binding.toolbar.menu.findItem(R.id.action_rebind)
        if (rebind != null) {
            val label = SpannableString(getString(R.string.rebind_folder))
            label.setSpan(
                ForegroundColorSpan(contrast),
                0,
                label.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            rebind.title = label
        }

        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = ThemeStore.isLight(toolbar)
            isAppearanceLightNavigationBars = ThemeStore.isLight(background)
        }
    }

    // ---------------- 文件列表 ----------------

    private fun loadFiles() {
        binding.fileError.isVisible = false
        binding.fileEmpty.isVisible = false
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { scanAll() }
            binding.folderHint.text = if (result.boundLabel != null) {
                getString(R.string.bound_folder, result.boundLabel)
            } else {
                getString(R.string.no_bound_folder)
            }
            binding.fileError.isVisible = result.errors.isNotEmpty()
            binding.fileError.text = result.errors.joinToString("\n")
            binding.fileList.removeAllViews()
            result.entries.forEach { entry ->
                val row = buildFileRow(entry)
                binding.fileList.addView(
                    row,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                )
            }
            binding.fileEmpty.isVisible = result.entries.isEmpty() && result.errors.isEmpty()
        }
    }

    private fun scanAll(): ScanResult {
        val bound = prefs().getString(KEY_BOUND_TREE, null)
        val trees = linkedSetOf<String>()
        if (!bound.isNullOrEmpty()) trees.add(bound)
        prefs().getStringSet(KEY_TREES, emptySet())?.let { trees.addAll(it) }
        contentResolver.persistedUriPermissions.forEach { permission ->
            if (permission.isReadPermission && DocumentsContract.isTreeUri(permission.uri)) {
                trees.add(permission.uri.toString())
            }
        }

        val entries = mutableListOf<FileEntry>()
        val errors = mutableListOf<String>()
        var boundLabel: String? = null

        trees.forEach { treeString ->
            val tree = Uri.parse(treeString)
            val label = treeDisplayName(tree)
            if (treeString == bound) boundLabel = label
            try {
                val treeDocumentId = DocumentsContract.getTreeDocumentId(tree)
                val childrenUri =
                    DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocumentId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                )
                var readable = false
                contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    readable = true
                    val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    while (cursor.moveToNext()) {
                        val id = if (idIndex >= 0) cursor.getString(idIndex) else null
                        val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
                        val mime = if (mimeIndex >= 0) cursor.getString(mimeIndex) else null
                        if (id == null || name == null) continue
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                        val lower = name.lowercase()
                        if (!lower.endsWith(".zip") && !lower.endsWith(".epub") &&
                            !lower.endsWith(".txt")
                        ) continue
                        val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                            cursor.getLong(sizeIndex)
                        } else {
                            -1L
                        }
                        entries.add(
                            FileEntry(
                                DocumentsContract.buildDocumentUriUsingTree(tree, id),
                                name,
                                size,
                                label
                            )
                        )
                    }
                }
                if (!readable) {
                    errors.add(
                        getString(R.string.file_scan_error, label, getString(R.string.file_list_failed))
                    )
                }
            } catch (t: Throwable) {
                val reason = t.message?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.file_list_failed)
                errors.add(getString(R.string.file_scan_error, label, reason))
            }
        }

        return ScanResult(entries.sortedBy { it.name.lowercase() }, errors, boundLabel)
    }

    private fun treeDisplayName(tree: Uri): String {
        return try {
            val documentUri = DocumentsContract.buildDocumentUriUsingTree(
                tree,
                DocumentsContract.getTreeDocumentId(tree)
            )
            val name = contentResolver.query(
                documentUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
            name?.takeIf { it.isNotBlank() } ?: tree.lastPathSegment ?: tree.toString()
        } catch (t: Throwable) {
            tree.lastPathSegment ?: tree.toString()
        }
    }

    private fun buildFileRow(entry: FileEntry): LinearLayout {
        val card = ContextCompat.getDrawable(this, R.drawable.bg_settings_card)
        val ripple = RippleDrawable(ColorStateList.valueOf(0x1A000000), card, null)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ripple
            setPadding(dp(14), dp(11), dp(14), dp(11))
            isClickable = true
            isFocusable = true
        }
        row.addView(
            TextView(this).apply {
                text = entry.name
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ContextCompat.getColor(this@FileManagerActivity, R.color.text_primary))
                maxLines = 2
            }
        )
        val sizeText = if (entry.size >= 0L) {
            Formatter.formatShortFileSize(this, entry.size)
        } else {
            ""
        }
        val subtitle = if (sizeText.isEmpty()) entry.folder else "$sizeText · ${entry.folder}"
        row.addView(
            TextView(this).apply {
                text = subtitle
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(this@FileManagerActivity, R.color.text_secondary)
                )
                setPadding(0, dp(4), 0, 0)
            }
        )
        row.setOnClickListener { view ->
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            showFileMenu(
                (location[0] + view.width).toFloat(),
                (location[1] + view.height).toFloat(),
                row,
                entry
            )
        }
        AnchoredMenu.setFingerLongPress(row) { x, y -> showFileMenu(x, y, row, entry) }
        return row
    }

    private fun showFileMenu(x: Float, y: Float, anchor: View, entry: FileEntry) {
        AnchoredMenu.showItems(
            this,
            binding.root,
            x,
            y,
            listOf(getString(R.string.file_rename_title), getString(R.string.delete))
        ) { index ->
            if (index == 0) {
                showRenamePopup(anchor, entry)
            } else {
                confirmDeletePopup(anchor, entry)
            }
        }
    }

    // ---------------- 弹层（从触发控件位置展开） ----------------

    private fun popupCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(
            this@FileManagerActivity,
            R.drawable.bg_settings_card
        )
        setPadding(dp(16), dp(14), dp(16), dp(10))
    }

    private fun actionRow(confirmText: String, confirmColor: Int, onConfirm: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }
        fun action(label: String, color: Int, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(color)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = RippleDrawable(ColorStateList.valueOf(0x1A000000), null, null)
            isClickable = true
            setOnClickListener {
                activeWindowPopup?.dismiss()
                onClick()
            }
        }
        row.addView(
            action(getString(android.R.string.cancel), ContextCompat.getColor(this, R.color.text_secondary)) {}
        )
        row.addView(action(confirmText, confirmColor, onConfirm))
        return row
    }

    /** 优先从控件右下方展开；空间不足时翻转到上方，并保证不越出屏幕。 */
    private fun showAnchoredPopup(anchor: View, content: View) {
        val popup = PopupWindow(
            content,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            isFocusable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(8).toFloat()
            animationStyle = R.style.Animation_Dialog_Fade
        }

        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val margin = dp(8)
        val width = dp(288).coerceAtMost(screenWidth - margin * 2)
        content.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val height = content.measuredHeight
        val location = IntArray(2)
        anchor.getLocationOnScreen(location)
        var left = location[0] + anchor.width - width
        var top = location[1] + anchor.height + dp(6)
        if (top + height + margin > screenHeight) {
            top = location[1] - height - dp(6)
        }
        left = left.coerceIn(margin, (screenWidth - width - margin).coerceAtLeast(margin))
        top = top.coerceIn(margin, (screenHeight - height - margin).coerceAtLeast(margin))

        activeWindowPopup?.dismiss()
        activeWindowPopup = popup
        popup.setOnDismissListener { if (activeWindowPopup === popup) activeWindowPopup = null }
        popup.width = width
        popup.showAtLocation(binding.root, Gravity.TOP or Gravity.START, left, top)
    }

    private fun popupTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(ContextCompat.getColor(this@FileManagerActivity, R.color.text_primary))
        maxLines = 2
    }

    // ---------------- 重命名 / 删除 ----------------

    private fun showRenamePopup(anchor: View, entry: FileEntry) {
        val input = EditText(this).apply {
            setText(entry.name)
            setSelection(text.length)
            isSingleLine = true
        }
        val card = popupCard()
        card.addView(popupTitle(getString(R.string.file_rename_title)))
        card.addView(
            input,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )
        card.addView(
            actionRow(getString(R.string.save), ContextCompat.getColor(this, R.color.brand)) {
                renameFile(entry, input.text.toString().trim())
            }
        )
        showAnchoredPopup(anchor, card)
    }

    private fun renameFile(entry: FileEntry, newName: String) {
        if (newName.isEmpty()) {
            Toast.makeText(this, R.string.file_rename_empty, Toast.LENGTH_SHORT).show()
            return
        }
        if (newName == entry.name) return
        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    val newUri = DocumentsContract.renameDocument(
                        contentResolver,
                        entry.uri,
                        newName
                    )
                    if (newUri == null) {
                        getString(R.string.file_rename_unsupported)
                    } else {
                        val oldUri = entry.uri.toString()
                        val newUriString = newUri.toString()
                        val newTitle = newName.substringBeforeLast('.').ifEmpty { newName }
                        BookRepository.all()
                            .filter { it.sourceUri == oldUri }
                            .forEach { book ->
                                BookRepository.updateSource(book.id, newUriString)
                                BookRepository.updateTitle(book.id, newTitle)
                            }
                        null
                    }
                } catch (t: Throwable) {
                    getString(
                        R.string.file_rename_failed,
                        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    )
                }
            }
            if (error == null) {
                Toast.makeText(this@FileManagerActivity, R.string.file_renamed, Toast.LENGTH_SHORT)
                    .show()
                loadFiles()
            } else {
                Toast.makeText(this@FileManagerActivity, error, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmDeletePopup(anchor: View, entry: FileEntry) {
        val card = popupCard()
        card.addView(popupTitle(getString(R.string.file_delete_title, entry.name)))
        card.addView(
            TextView(this).apply {
                text = getString(R.string.file_delete_message)
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(this@FileManagerActivity, R.color.text_secondary)
                )
                setPadding(0, dp(8), 0, 0)
            }
        )
        card.addView(
            actionRow(getString(R.string.delete), ContextCompat.getColor(this, R.color.warning)) {
                deleteFile(entry)
            }
        )
        showAnchoredPopup(anchor, card)
    }

    private fun deleteFile(entry: FileEntry) {
        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    if (DocumentsContract.deleteDocument(contentResolver, entry.uri)) {
                        null
                    } else {
                        getString(R.string.file_delete_unsupported)
                    }
                } catch (t: Throwable) {
                    getString(
                        R.string.file_delete_failed,
                        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    )
                }
            }
            if (error == null) {
                Toast.makeText(this@FileManagerActivity, R.string.delete_done, Toast.LENGTH_SHORT)
                    .show()
                loadFiles()
            } else {
                Toast.makeText(this@FileManagerActivity, error, Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------- 换绑文件夹 ----------------

    private fun rebindFolder(uri: Uri) {
        val permissionError = persistTreePermission(uri)
        if (permissionError != null) {
            Toast.makeText(
                this,
                getString(R.string.rebind_permission_failed, permissionError),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        prefs().edit()
            .putString(KEY_BOUND_TREE, uri.toString())
            .putStringSet(KEY_TREES, setOf(uri.toString()))
            .apply()
        Toast.makeText(
            this,
            getString(R.string.rebind_done, treeDisplayName(uri)),
            Toast.LENGTH_LONG
        ).show()
        loadFiles()
    }

    private fun persistTreePermission(uri: Uri): String? {
        return try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            null
        } catch (first: Throwable) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                null
            } catch (second: Throwable) {
                second.message?.takeIf { it.isNotBlank() }
                    ?: first.message?.takeIf { it.isNotBlank() }
                    ?: second.javaClass.simpleName
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
