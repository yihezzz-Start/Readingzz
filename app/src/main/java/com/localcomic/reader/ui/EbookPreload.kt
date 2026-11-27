package com.localcomic.reader.ui

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.localcomic.reader.data.Book
import com.localcomic.reader.data.EbookChapter
import com.localcomic.reader.data.EbookContent
import com.localcomic.reader.data.EbookParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * TXT 预载：从书架点开时就在后台解析 + 分段，阅读页直接复用同一份结果，
 * 省掉重复的文件 IO 与两次整本 split。只保留最近一本，避免大文件常驻内存。
 */
object EbookPreload {

    class Ready(
        val bookId: String,
        val content: EbookContent,
        val paragraphs: List<EbookParagraph>,
        val elapsedMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var ready: Ready? = null
    private var pendingBookId: String? = null
    private var pendingJob: Job? = null

    fun start(context: Context, book: Book) {
        if (book.bookType != Book.TYPE_TXT) return
        synchronized(lock) {
            if (pendingBookId == book.id || ready?.bookId == book.id) return
            // 换书时丢弃旧结果：大文件只保留一份。
            ready = null
            pendingBookId = book.id
        }
        val appContext = context.applicationContext
        val startedAt = SystemClock.uptimeMillis()
        pendingJob = scope.launch {
            val startedAt = SystemClock.uptimeMillis()
            val result = runCatching {
                val cached = TxtIndexCache.load(appContext, book)
                if (cached != null) {
                    Log.d(
                        "TxtOpen",
                        "预载命中排版缓存 耗时=${SystemClock.uptimeMillis() - startedAt}ms"
                    )
                    cached
                } else {
                    val parsed = EbookParser.parse(appContext, book)
                    val paragraphs = buildParagraphs(parsed.text, parsed.chapters)
                    TxtIndexCache.save(appContext, book, parsed, paragraphs)
                    TxtIndexCache.Index(parsed, paragraphs)
                }
            }
            val elapsed = SystemClock.uptimeMillis() - startedAt
            Log.d("TxtOpen", "预载完成 book=${book.id} ok=${result.isSuccess} 耗时=${elapsed}ms")
            synchronized(lock) {
                result.onSuccess { index ->
                    ready = Ready(book.id, index.content, index.paragraphs, elapsed)
                }
                if (pendingBookId == book.id) pendingBookId = null
            }
        }
    }

    /** 取走预载结果（只消费一次，阅读页与预载不会同时各持有一份大列表）。 */
    fun take(bookId: String): Ready? = synchronized(lock) {
        val hit = ready?.takeIf { it.bookId == bookId }
        if (hit != null) ready = null
        hit
    }

    /** 预载还没跑完时等它，避免同一个文件被解析两次。 */
    suspend fun await(bookId: String): Ready? {
        val job = synchronized(lock) {
            if (pendingBookId == bookId) pendingJob else null
        }
        job?.join()
        return take(bookId)
    }

    /** 取消并清空（换书/退出时释放内存）。 */
    fun clear() {
        val job = synchronized(lock) {
            pendingBookId = null
            ready = null
            pendingJob
        }
        job?.cancel()
    }

    /** 与阅读页一致的分段规则：跳过空行，记录正文偏移，识别标题与分隔符。 */
    fun buildParagraphs(text: String, chapters: List<EbookChapter>): List<EbookParagraph> {
        val headingStarts = chapters
            .filterNot { it.title == "开篇" && it.start == 0 }
            .map { it.start }
            .toHashSet()
        val paragraphs = ArrayList<EbookParagraph>()
        var offset = 0
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty()) {
                paragraphs.add(
                    EbookParagraph(
                        text = trimmed,
                        startOffset = offset,
                        heading = offset in headingStarts || EbookParser.isHeadingLine(trimmed),
                        separator = isSeparatorLine(trimmed)
                    )
                )
            }
            offset += line.length + 1
        }
        return paragraphs
    }

    private fun isSeparatorLine(text: String): Boolean {
        if (text.length !in 1..16) return false
        if (text.any { it.isLetterOrDigit() }) return false
        return text.any { !it.isWhitespace() }
    }
}
