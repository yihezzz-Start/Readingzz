package com.localcomic.reader.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File

/**
 * 缓存位置：书籍源文件的存放策略。
 *
 * - [MODE_EXTERNAL]（默认）：直接引用所选书库文件夹里的原文件，不额外占用空间。
 * - [MODE_APP]：把书（zip / epub / txt）复制到应用私有目录后读副本，原文件被移动/删除也能继续阅读。
 */
object StorageLocation {

    const val MODE_APP = "app"
    const val MODE_EXTERNAL = "external"

    private const val PREFS = "library_prefs"
    private const val KEY_MODE = "storage_mode"
    private const val KEY_TREES = "tree_uris"
    private const val KEY_BOUND_TREE = "bound_tree_uri"
    private const val APP_DIR = "library_files"
    private const val TAG = "StorageLocation"

    data class Failure(val title: String, val reason: String)

    data class MigrationResult(
        val success: Int,
        val failed: List<Failure>,
        val missing: List<Failure>
    )

    fun mode(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MODE, MODE_EXTERNAL)
            ?.takeIf { it == MODE_APP || it == MODE_EXTERNAL }
            ?: MODE_EXTERNAL

    fun setMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode).apply()
    }

    fun isAppCopy(book: Book): Boolean {
        val uri = book.sourceUri
        if (!uri.isNullOrEmpty()) return uri.startsWith("file://")
        return book.zipPath.isNotEmpty()
    }

    private fun appDir(context: Context) = File(context.filesDir, APP_DIR)

    /**
     * 新导入的书：按当前策略处理。APP 模式下复制副本并改为读副本，失败则保留原引用。
     */
    fun applyToNewImport(context: Context, book: Book, fileName: String) {
        book.sourceFile = fileName
        if (mode(context) != MODE_APP) return
        val copy = copyToApp(context, book.id, book.sourceUri, fileName) ?: run {
            Log.w(TAG, "导入复制失败，保留原文件引用：${book.title}")
            return
        }
        book.sourceUri = Uri.fromFile(copy).toString()
        book.zipPath = copy.absolutePath
        book.fileMissing = false
    }

    /**
     * SAF 提供方是否给了可随机读取的句柄。
     *
     * 云端盘、部分第三方文件管理器会把 openFileDescriptor 实现成管道：能顺序读，但不支持 seek。
     * ZIP（漫画包 / EPUB）必须随机读取中央目录，遇到这种句柄就会报「不是有效的 ZIP 压缩包，
     * 或该文件不支持随机读取」。这里用 lseek 探测，失败时由导入方先落一份应用内副本。
     * 打开失败时返回 true，交给正常流程给出更准确的错误。
     */
    fun supportsRandomAccess(context: Context, uri: Uri): Boolean {
        val descriptor = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (t: Throwable) {
            Log.w(TAG, "探测随机读取失败，按可读处理 uri=$uri", t)
            return true
        } ?: return true
        return try {
            descriptor.use {
                Os.lseek(it.fileDescriptor, 0L, OsConstants.SEEK_CUR)
                true
            }
        } catch (e: ErrnoException) {
            Log.w(TAG, "提供方只支持顺序读取 uri=$uri errno=${e.errno}")
            false
        } catch (t: Throwable) {
            true
        }
    }

    /**
     * 复制原文件到私有目录：filesDir/library_files/{id}/{原文件名}。保留原文件名便于切回外部存储时匹配。
     */
    fun copyToApp(context: Context, id: String, sourceUri: String?, fileName: String): File? {
        val source = sourceUri ?: return null
        val safeName = sanitize(fileName)
        val dir = File(appDir(context), id)
        if (!dir.exists() && !dir.mkdirs()) return null
        val target = File(dir, safeName)
        val temp = File(dir, "$safeName.tmp")
        return try {
            val opened = context.contentResolver.openInputStream(Uri.parse(source))
                ?: return null
            opened.use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            if (temp.length() <= 0L) {
                temp.delete()
                return null
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.delete()
                return null
            }
            target
        } catch (t: Throwable) {
            temp.delete()
            Log.w(TAG, "复制失败 id=$id name=$fileName", t)
            null
        }
    }

    /**
     * 迁移全部书籍到目标策略。每本书单独落盘，单本失败不影响书架数据。
     */
    fun migrate(
        context: Context,
        targetMode: String,
        onProgress: (done: Int, total: Int, title: String) -> Unit
    ): MigrationResult {
        val books = BookRepository.all()
        if (books.isEmpty()) return MigrationResult(0, emptyList(), emptyList())
        return if (targetMode == MODE_APP) {
            migrateToApp(context, books, onProgress)
        } else {
            migrateToExternal(context, books, onProgress)
        }
    }

    private fun migrateToApp(
        context: Context,
        books: List<Book>,
        onProgress: (Int, Int, String) -> Unit
    ): MigrationResult {
        var success = 0
        val failed = ArrayList<Failure>()
        books.forEachIndexed { index, book ->
            onProgress(index, books.size, book.title)
            if (isAppCopy(book)) {
                val copyPath = book.sourceUri?.let { Uri.parse(it).path } ?: book.zipPath
                if (copyPath.isNotEmpty() && File(copyPath).exists()) {
                    success++
                    return@forEachIndexed
                }
            }
            val source = book.sourceUri?.takeIf { it.isNotEmpty() } ?: book.zipPath
            if (source.isEmpty() || !BookStorage.exists(context, book)) {
                failed.add(Failure(book.title, "原文件不可用（可能已移动或删除）"))
                return@forEachIndexed
            }
            val name = book.sourceFile.takeIf { it.isNotBlank() }
                ?: book.sourceUri?.let { Uri.parse(it).lastPathSegment }
                ?: "${book.title}.${extensionFor(book)}"
            val copy = copyToApp(context, book.id, source, name)
            if (copy == null) {
                failed.add(Failure(book.title, "复制失败（权限或空间不足）"))
                return@forEachIndexed
            }
            BookRepository.updateStorage(
                id = book.id,
                sourceUri = Uri.fromFile(copy).toString(),
                zipPath = copy.absolutePath,
                sourceFile = name,
                fileMissing = false,
                sourceSize = book.sourceSize.takeIf { it > 0L } ?: copy.length()
            )
            success++
        }
        onProgress(books.size, books.size, "")
        return MigrationResult(success, failed, emptyList())
    }

    private fun migrateToExternal(
        context: Context,
        books: List<Book>,
        onProgress: (Int, Int, String) -> Unit
    ): MigrationResult {
        onProgress(0, books.size, "扫描书库文件夹…")
        val index = buildExternalIndex(context)
        var success = 0
        val failed = ArrayList<Failure>()
        val missing = ArrayList<Failure>()
        books.forEachIndexed { position, book ->
            onProgress(position, books.size, book.title)
            if (!isAppCopy(book)) {
                success++
                return@forEachIndexed
            }
            val copyPath = book.sourceUri?.let { Uri.parse(it).path } ?: book.zipPath
            val copy = File(copyPath)
            val fileName = book.sourceFile.takeIf { it.isNotBlank() } ?: copy.name
            val size = book.sourceSize.takeIf { it > 0L } ?: copy.length()
            val match = findExternal(index, fileName, size)
            if (match == null) {
                BookRepository.setFileMissing(book.id, true)
                missing.add(Failure(book.title, "书库文件夹中未找到同名同大小的 $fileName"))
                return@forEachIndexed
            }
            BookRepository.updateStorage(
                id = book.id,
                sourceUri = match.toString(),
                zipPath = "",
                sourceFile = fileName,
                fileMissing = false,
                sourceSize = size
            )
            success++
        }
        onProgress(books.size, books.size, "")
        return MigrationResult(success, failed, missing)
    }

    private class ExternalFile(val uri: String, val size: Long)

    /** 扫描已绑定的书库目录，建立「文件名 -> 文件」索引。 */
    private fun buildExternalIndex(context: Context): Map<String, List<ExternalFile>> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val trees = LinkedHashSet<String>()
        prefs.getString(KEY_BOUND_TREE, null)?.takeIf { it.isNotEmpty() }?.let { trees.add(it) }
        prefs.getStringSet(KEY_TREES, emptySet())?.let { trees.addAll(it) }
        val index = HashMap<String, MutableList<ExternalFile>>()
        trees.forEach { tree ->
            val treeUri = runCatching { Uri.parse(tree) }.getOrNull() ?: return@forEach
            scanTree(context, treeUri, index)
        }
        return index
    }

    private fun scanTree(
        context: Context,
        treeUri: Uri,
        index: MutableMap<String, MutableList<ExternalFile>>
    ) {
        val resolver = context.contentResolver
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return
        val stack = ArrayDeque<String>()
        stack.addLast(rootId)
        while (stack.isNotEmpty()) {
            val parentId = stack.removeLast()
            val parentUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            try {
                resolver.query(
                    parentUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_SIZE
                    ),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    val idIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    while (cursor.moveToNext()) {
                        val id = if (idIndex >= 0) cursor.getString(idIndex) else continue
                        val name = if (nameIndex >= 0) cursor.getString(nameIndex) ?: "" else ""
                        val mime = if (mimeIndex >= 0) cursor.getString(mimeIndex) ?: "" else ""
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (stack.size < 2000) stack.addLast(id)
                            continue
                        }
                        val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                            cursor.getLong(sizeIndex)
                        } else {
                            0L
                        }
                        if (!isSupported(name)) continue
                        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id).toString()
                        index.getOrPut(name.lowercase()) { ArrayList() }.add(ExternalFile(uri, size))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "扫描目录失败 parent=$parentId", e)
            }
        }
    }

    private fun findExternal(
        index: Map<String, List<ExternalFile>>,
        fileName: String,
        size: Long
    ): String? {
        val candidates = index[fileName.lowercase()] ?: return null
        candidates.firstOrNull { size <= 0L || it.size == size }?.let { return it.uri }
        // 大小未知或与记录不一致时，仅在同名文件唯一时接受，避免误绑。
        return candidates.singleOrNull()?.uri
    }

    private fun isSupported(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in setOf("zip", "epub", "txt")
    }

    private fun extensionFor(book: Book): String = when (book.bookType) {
        Book.TYPE_EPUB -> "epub"
        Book.TYPE_TXT -> "txt"
        else -> "zip"
    }

    private fun sanitize(name: String): String {
        val cleaned = name.replace('\\', '_').replace('/', '_').replace(':', '_').trim()
        return when {
            cleaned.isEmpty() -> "book.bin"
            cleaned.length > 120 -> cleaned.takeLast(120)
            else -> cleaned
        }
    }
}
