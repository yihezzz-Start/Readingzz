package com.localcomic.reader.data

import android.content.Context
import org.json.JSONArray
import java.io.File

/**
 * 书架数据仓库：内存列表 + JSON 文件持久化。
 */
object BookRepository {

    private const val INDEX_FILE = "library.json"

    private val books = mutableListOf<Book>()
    private val lock = Any()
    private var indexFile: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            val dir = File(context.filesDir, "library")
            if (!dir.exists()) dir.mkdirs()
            indexFile = File(dir, INDEX_FILE)
            loadLocked()
        }
    }

    fun all(): List<Book> = synchronized(lock) { books.toList() }

    fun find(id: String): Book? = synchronized(lock) { books.firstOrNull { it.id == id } }

    fun add(book: Book) {
        synchronized(lock) {
            books.removeAll { it.id == book.id }
            books.add(book)
            persistLocked()
        }
    }

    fun remove(id: String) {
        synchronized(lock) {
            books.removeAll { it.id == id }
            persistLocked()
        }
    }

    fun updateProgress(id: String, page: Int, offset: Int? = null) {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.lastPage = page.coerceAtLeast(0)
            if (offset != null) book.lastOffset = offset.coerceAtLeast(0)
            book.lastReadAt = System.currentTimeMillis()
            book.updatedAt = System.currentTimeMillis()
            persistLocked()
        }
    }

    fun setGroup(id: String, groupId: String) {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.groupId = groupId
            persistLocked()
        }
    }

    /** 把某个分组下的所有书整体移到另一个分组，用于删除分组。 */
    fun reassignGroup(fromGroupId: String, toGroupId: String) {
        synchronized(lock) {
            var changed = false
            books.forEach { book ->
                if (book.groupId == fromGroupId) {
                    book.groupId = toGroupId
                    changed = true
                }
            }
            if (changed) persistLocked()
        }
    }

    fun updateCustomCover(id: String, path: String?) {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.customCoverPath = path
            persistLocked()
        }
    }

    /** 累加一次阅读会话的时长，并记录该次会话时长。 */
    fun addReadDuration(id: String, millis: Long) {
        if (millis <= 0L) return
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.readMillis += millis
            book.lastSessionMillis = millis
            persistLocked()
        }
    }

    /** 清除某本书的阅读记录（最后阅读时间、累计时长与上次时长）。 */
    fun clearHistory(id: String) {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.lastReadAt = 0L
            book.readMillis = 0L
            book.lastSessionMillis = 0L
            persistLocked()
        }
    }

    fun updateSource(id: String, sourceUri: String) {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.sourceUri = sourceUri
            persistLocked()
        }
    }

    fun updateTitle(id: String, title: String) {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.title = title
            persistLocked()
        }
    }

    /** 切回"缓存位置"后更新书籍的源文件引用（逐本落盘，失败不影响其它书）。 */
    fun updateStorage(
        id: String,
        sourceUri: String?,
        zipPath: String,
        sourceFile: String,
        fileMissing: Boolean,
        sourceSize: Long
    ) {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.sourceUri = sourceUri
            book.zipPath = zipPath
            book.sourceFile = sourceFile
            book.fileMissing = fileMissing
            if (sourceSize > 0L) book.sourceSize = sourceSize
            persistLocked()
        }
    }

    /** 外部存储模式下未匹配到原文件的书籍标记，仅作提示，不删除私有副本。 */
    fun setFileMissing(id: String, missing: Boolean) {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return
            book.fileMissing = missing
            persistLocked()
        }
    }

    /** 恢复备份时整体替换书架。 */
    fun replaceAll(newBooks: List<Book>) {
        synchronized(lock) {
            books.clear()
            books.addAll(newBooks)
            persistLocked()
        }
    }

    /**
     * 切换书签，返回切换后是否为“已添加”状态。
     */
    fun toggleBookmark(id: String, page: Int): Boolean {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return false
            val marked = if (book.bookmarks.contains(page)) {
                book.bookmarks.remove(page)
                false
            } else {
                book.bookmarks.add(page)
                book.bookmarks.sort()
                true
            }
            persistLocked()
            return marked
        }
    }

    /**
     * 切换收藏状态，返回切换后是否已收藏。
     */
    fun toggleFavorite(id: String): Boolean {
        synchronized(lock) {
            val book = books.firstOrNull { it.id == id } ?: return false
            book.favorite = !book.favorite
            persistLocked()
            return book.favorite
        }
    }

    private fun loadLocked() {
        books.clear()
        val file = indexFile ?: return
        if (!file.exists()) return
        try {
            val text = file.readText()
            val array = JSONArray(text)
            for (i in 0 until array.length()) {
                val json = array.optJSONObject(i) ?: continue
                val book = Book.fromJson(json)
                if (book.id.isNotEmpty() &&
                    (book.zipPath.isNotEmpty() || !book.sourceUri.isNullOrEmpty())
                ) {
                    books.add(book)
                }
            }
        } catch (e: Exception) {
            // 索引损坏时从空书架开始，避免直接崩溃
            books.clear()
        }
    }

    private fun persistLocked() {
        val file = indexFile ?: return
        val array = JSONArray()
        books.forEach { array.put(it.toJson()) }
        try {
            val temp = File(file.parentFile, "$INDEX_FILE.tmp")
            temp.writeText(array.toString())
            if (!temp.renameTo(file)) {
                file.writeText(array.toString())
                temp.delete()
            }
        } catch (e: Exception) {
            // 磁盘异常时忽略，内存数据仍然可用
        }
    }
}
