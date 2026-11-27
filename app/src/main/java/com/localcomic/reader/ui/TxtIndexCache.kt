package com.localcomic.reader.ui

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.localcomic.reader.data.Book
import com.localcomic.reader.data.EbookChapter
import com.localcomic.reader.data.EbookContent
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * TXT 排版索引缓存：首次打开把「规范化正文 + 章节 + 段落起始偏移/标记」落盘，
 * 再次打开只做顺序读盘与轻量组装，跳过识别编码、正则分章与逐行分段。
 * 用源文件大小/修改时间校验，源文件换版本时自动失效。
 */
object TxtIndexCache {

    private const val VERSION = 1
    private const val MAX_FILES = 3
    private const val FLAG_HEADING = 1
    private const val FLAG_SEPARATOR = 2

    class Index(val content: EbookContent, val paragraphs: List<EbookParagraph>)

    fun load(context: Context, book: Book): Index? {
        val file = fileFor(context, book)
        if (!file.isFile) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { input ->
                val version = input.readInt()
                val sourceSize = input.readLong()
                val sourceModified = input.readLong()
                if (version != VERSION || sourceSize != book.sourceSize ||
                    (book.zipModified > 0 && sourceModified != book.zipModified)
                ) {
                    file.delete()
                    return null
                }
                val textBytes = ByteArray(input.readInt())
                input.readFully(textBytes)
                val text = String(textBytes, Charsets.UTF_8)
                val chapterCount = input.readInt()
                val chapters = ArrayList<EbookChapter>(chapterCount)
                repeat(chapterCount) {
                    val title = readString(input)
                    chapters.add(EbookChapter(title, input.readInt(), input.readInt()))
                }
                val paragraphCount = input.readInt()
                val paragraphs = ArrayList<EbookParagraph>(paragraphCount)
                for (i in 0 until paragraphCount) {
                    val start = input.readInt()
                    val flags = input.readByte().toInt()
                    val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
                    if (start !in 0..end || end > text.length) continue
                    val line = text.substring(start, end).trim()
                    if (line.isNotEmpty()) {
                        paragraphs.add(
                            EbookParagraph(
                                text = line,
                                startOffset = start,
                                heading = flags and FLAG_HEADING != 0,
                                separator = flags and FLAG_SEPARATOR != 0
                            )
                        )
                    }
                }
                Index(EbookContent(null, text, chapters), paragraphs)
            }
        } catch (t: Throwable) {
            Log.w("TxtOpen", "排版缓存读取失败", t)
            file.delete()
            null
        }
    }

    fun save(
        context: Context,
        book: Book,
        content: EbookContent,
        paragraphs: List<EbookParagraph>
    ) {
        val file = fileFor(context, book)
        val startedAt = SystemClock.uptimeMillis()
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, file.name + ".tmp")
            DataOutputStream(BufferedOutputStream(FileOutputStream(temp), 64 * 1024)).use { output ->
                val textBytes = content.text.toByteArray(Charsets.UTF_8)
                output.writeInt(VERSION)
                output.writeLong(book.sourceSize)
                output.writeLong(book.zipModified)
                output.writeInt(textBytes.size)
                output.write(textBytes)
                output.writeInt(content.chapters.size)
                content.chapters.forEach { chapter ->
                    writeString(output, chapter.title)
                    output.writeInt(chapter.start)
                    output.writeInt(chapter.end)
                }
                output.writeInt(paragraphs.size)
                paragraphs.forEach { paragraph ->
                    output.writeInt(paragraph.startOffset)
                    var flags = 0
                    if (paragraph.heading) flags = flags or FLAG_HEADING
                    if (paragraph.separator) flags = flags or FLAG_SEPARATOR
                    output.writeByte(flags)
                }
            }
            if (!temp.renameTo(file)) {
                temp.delete()
                return
            }
            Log.d(
                "TxtOpen",
                "排版缓存写入 ${file.name} ${file.length() / 1024}KB " +
                    "耗时=${SystemClock.uptimeMillis() - startedAt}ms"
            )
            trim(file)
        } catch (t: Throwable) {
            Log.w("TxtOpen", "排版缓存写入失败", t)
        }
    }

    /** 只保留最近使用的几本，避免多本长篇把缓存目录撑大。 */
    private fun trim(keep: File) {
        val dir = keep.parentFile ?: return
        val files = dir.listFiles()?.filter { it.isFile && it.extension == "bin" } ?: return
        if (files.size <= MAX_FILES) return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_FILES)
            .forEach { it.delete() }
    }

    private fun fileFor(context: Context, book: Book): File =
        File(File(context.cacheDir, "txt_index"), "${book.id}.bin")

    private fun readString(input: DataInputStream): String {
        val bytes = ByteArray(input.readInt())
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun writeString(output: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        output.writeInt(bytes.size)
        output.write(bytes)
    }
}
