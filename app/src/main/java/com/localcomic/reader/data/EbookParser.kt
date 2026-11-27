package com.localcomic.reader.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.text.Html
import org.apache.commons.compress.archivers.zip.ZipFile
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 电子书章节：start/end 为正文中的字符偏移。 */
data class EbookChapter(val title: String, val start: Int, val end: Int)

data class EbookContent(
    val title: String?,
    val text: String,
    val chapters: List<EbookChapter>
)

/**
 * EPUB / TXT 解析：EPUB 按 OPF spine 顺序提取纯文本，TXT 自动识别编码并分章。
 */
object EbookParser {

    private val HEADING = Regex(
        "^\\s*(第[0-9一二三四五六七八九十百千万零两〇]+[章节回卷]\\s*.{0,30}" +
            "|(?:Chapter|CHAPTER|Prologue|PROLOGUE|Epilogue|EPILOGUE)\\b.{0,40}" +
            "|序章.{0,20}|楔子.{0,20}|尾声.{0,20}|后记.{0,20}|番外.{0,20})\\s*$"
    )

    fun parse(context: Context, book: Book): EbookContent {
        return when (book.bookType) {
            Book.TYPE_EPUB -> parseEpub(context, Uri.parse(book.sourceUri ?: ""))
            Book.TYPE_TXT -> parseTxt(context, Uri.parse(book.sourceUri ?: ""))
            else -> throw ImportFailure(ImportFailure.Reason.NOT_BOOK, "不是电子书")
        }
    }

    // ---------------- TXT ----------------

    fun parseTxt(context: Context, uri: Uri): EbookContent {
        if (uri.toString().isEmpty()) {
            throw ImportFailure(ImportFailure.Reason.UNREADABLE, "文件地址无效")
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw ImportFailure(ImportFailure.Reason.UNREADABLE, "无法打开文件")
        if (bytes.isEmpty()) throw ImportFailure(ImportFailure.Reason.NOT_BOOK, "文件内容为空")
        val text = normalizeText(decode(bytes))
        if (text.isBlank()) throw ImportFailure(ImportFailure.Reason.NOT_BOOK, "没有可读文本")
        val chapters = splitChapters(text)
        return EbookContent(null, text, chapters)
    }

    /** 识别 BOM 与 UTF-8/GB18030，失败时用 UTF-8 容错解码。 */
    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        strictDecode(bytes, Charsets.UTF_8)?.let { return it }
        strictDecode(bytes, Charset.forName("GB18030"))?.let { return it }
        return String(bytes, Charsets.UTF_8)
    }

    private fun strictDecode(bytes: ByteArray, charset: Charset): String? {
        return try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }

    // ---------------- 分章 ----------------

    /** 判断一行是否像章节标题。 */
    fun isHeadingLine(text: String): Boolean =
        text.length <= 50 && HEADING.matches(text.trim())

    fun splitChapters(text: String): List<EbookChapter> {        val starts = ArrayList<Pair<Int, String>>()
        var offset = 0
        var lastTitle = ""
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && trimmed.length <= 50 && HEADING.matches(trimmed) &&
                trimmed != lastTitle
            ) {
                starts.add(offset to trimmed)
                lastTitle = trimmed
            }
            offset += line.length + 1
        }
        if (starts.size >= 2) {
            val chapters = ArrayList<EbookChapter>(starts.size)
            if (starts.first().first > 0) {
                chapters.add(EbookChapter("开篇", 0, starts.first().first))
            }
            starts.forEachIndexed { index, pair ->
                val end = if (index + 1 < starts.size) starts[index + 1].first else text.length
                chapters.add(EbookChapter(pair.second, pair.first, end))
            }
            return chapters
        }
        return fallbackChapters(text)
    }

    /** 找不到章节标题时按约 8000 字一块，尽量切在换行处。 */
    private fun fallbackChapters(text: String): List<EbookChapter> {
        val chapters = ArrayList<EbookChapter>()
        val block = 8000
        var start = 0
        var index = 0
        while (start < text.length) {
            var end = (start + block).coerceAtMost(text.length)
            if (end < text.length) {
                val newline = text.indexOf('\n', end)
                if (newline in end until (end + 400).coerceAtMost(text.length)) end = newline + 1
            }
            index++
            chapters.add(EbookChapter("第 $index 节", start, end))
            start = end
        }
        if (chapters.isEmpty()) chapters.add(EbookChapter("正文", 0, text.length))
        return chapters
    }

    private fun normalizeText(raw: String): String {
        return raw.replace("\r\n", "\n").replace('\r', '\n')
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    // ---------------- EPUB ----------------

    fun parseEpub(context: Context, uri: Uri): EbookContent {
        if (uri.toString().isEmpty()) {
            throw ImportFailure(ImportFailure.Reason.UNREADABLE, "文件地址无效")
        }
        return openZip(context, uri) { zip ->
            val container = zip.read("META-INF/container.xml")
                ?: throw ImportFailure(ImportFailure.Reason.NOT_BOOK, "EPUB 缺少 container.xml")
            val opfPath = Regex("full-path\\s*=\\s*\"([^\"]+)\"")
                .find(String(container, Charsets.UTF_8))?.groupValues?.get(1)
                ?: throw ImportFailure(ImportFailure.Reason.NOT_BOOK, "EPUB 无法定位 OPF")
            val opfBytes = zip.read(opfPath)
                ?: throw ImportFailure(ImportFailure.Reason.NOT_BOOK, "EPUB 无法读取 OPF")
            val opf = parseOpf(opfBytes)
            val opfDir = opfPath.substringBeforeLast('/', "")

            val builder = StringBuilder()
            val chapters = ArrayList<EbookChapter>()
            var chapterIndex = 0
            opf.spine.forEach { id ->
                val item = opf.items[id] ?: return@forEach
                val path = resolve(opfDir, item.href)
                val bytes = zip.read(path) ?: return@forEach
                val html = String(bytes, Charsets.UTF_8)
                val body = normalizeText(
                    Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString()
                )
                if (body.isBlank()) return@forEach
                chapterIndex++
                val title = docTitle(html) ?: "第 $chapterIndex 章"
                if (builder.isNotEmpty()) builder.append("\n\n")
                val start = builder.length
                builder.append(body)
                chapters.add(EbookChapter(title, start, builder.length))
            }
            if (builder.isBlank()) {
                throw ImportFailure(ImportFailure.Reason.NOT_BOOK, "EPUB 内没有可读文本")
            }
            val text = builder.toString()
            val finalChapters = if (chapters.size >= 2) chapters else splitChapters(text)
            EbookContent(opf.title?.takeIf { it.isNotBlank() }, text, finalChapters)
        }
    }

    /** 取 EPUB 内嵌封面，失败返回 null（由调用方使用占位图）。 */
    fun extractEpubCover(context: Context, uri: Uri): Bitmap? {
        return try {
            openZip(context, uri) { zip ->
                val container = zip.read("META-INF/container.xml") ?: return@openZip null
                val opfPath = Regex("full-path\\s*=\\s*\"([^\"]+)\"")
                    .find(String(container, Charsets.UTF_8))?.groupValues?.get(1)
                    ?: return@openZip null
                val opfBytes = zip.read(opfPath) ?: return@openZip null
                val opf = parseOpf(opfBytes)
                val href = opf.coverHref ?: return@openZip null
                val bytes = zip.read(resolve(opfPath.substringBeforeLast('/', ""), href))
                    ?: return@openZip null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@openZip null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 480 && sample < 8) sample *= 2
                BitmapFactory.decodeByteArray(
                    bytes,
                    0,
                    bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                )
            }
        } catch (t: Throwable) {
            null
        }
    }

    private class Opf(
        val title: String?,
        val items: Map<String, OpfItem>,
        val spine: List<String>,
        val coverHref: String?
    )

    private class OpfItem(val href: String, val mediaType: String, val properties: String)

    private fun parseOpf(bytes: ByteArray): Opf {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), null)
        val items = LinkedHashMap<String, OpfItem>()
        val spine = ArrayList<String>()
        var title: String? = null
        var coverId: String? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name.substringAfter(':')) {
                    "title" -> if (title.isNullOrBlank()) {
                        title = parser.nextText()?.trim()
                    }
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id") ?: ""
                        val href = parser.getAttributeValue(null, "href") ?: ""
                        val media = parser.getAttributeValue(null, "media-type") ?: ""
                        val props = parser.getAttributeValue(null, "properties") ?: ""
                        if (id.isNotEmpty() && href.isNotEmpty()) {
                            items[id] = OpfItem(href, media, props)
                        }
                    }
                    "itemref" -> {
                        val idref = parser.getAttributeValue(null, "idref")
                        if (!idref.isNullOrEmpty()) spine.add(idref)
                    }
                    "meta" -> {
                        if (parser.getAttributeValue(null, "name") == "cover") {
                            coverId = parser.getAttributeValue(null, "content")
                        }
                    }
                }
            }
            event = parser.next()
        }
        val coverHref = (coverId?.let { items[it] }?.href)
            ?: items.values.firstOrNull {
                it.properties.contains("cover-image", ignoreCase = true)
            }?.href
            ?: items.values.firstOrNull { it.mediaType.startsWith("image/") }?.href
        val textSpine = spine.filter { id ->
            val item = items[id]
            item != null && (
                item.mediaType.contains("html", ignoreCase = true) ||
                    item.href.endsWith(".xhtml", true) ||
                    item.href.endsWith(".html", true) ||
                    item.href.endsWith(".htm", true)
                )
        }
        val finalSpine = if (textSpine.isNotEmpty()) textSpine else items.values
            .filter {
                it.mediaType.contains("html", ignoreCase = true) ||
                    it.href.endsWith(".xhtml", true) ||
                    it.href.endsWith(".html", true)
            }
            .map { items.entries.first { entry -> entry.value === it }.key }
        return Opf(title, items, finalSpine, coverHref)
    }

    private fun docTitle(html: String): String? {
        val raw = Regex("<h[1-3][^>]*>(.*?)</h[1-3]>", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1)
            ?: Regex("<title[^>]*>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.get(1)
            ?: return null
        val text = Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString().trim()
        return text.takeIf { it.isNotEmpty() && it.length <= 60 }
    }

    private fun resolve(baseDir: String, href: String): String {
        val decoded = try {
            URLDecoder.decode(href.substringBefore('#'), "UTF-8")
        } catch (e: Exception) {
            href.substringBefore('#')
        }
        val parts = (if (baseDir.isEmpty()) decoded else "$baseDir/$decoded").split('/')
        val stack = ArrayDeque<String>()
        parts.forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }

    private inline fun <T> openZip(context: Context, uri: Uri, block: (ZipHandle) -> T): T {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw ImportFailure(
                ImportFailure.Reason.UNREADABLE, "无法打开 EPUB（可能已被移动或删除）"
            )
        val input = FileInputStream(descriptor.fileDescriptor)
        val zip = try {
            ZipFile(input.channel)
        } catch (e: Exception) {
            runCatching { input.close() }
            runCatching { descriptor.close() }
            val reason = if (ZipMagic.looksLikeZip(context, uri) == false) {
                ImportFailure.Reason.NOT_BOOK
            } else {
                ImportFailure.Reason.CORRUPT
            }
            throw ImportFailure(reason, "不是有效的 EPUB 文件", e)
        }
        return try {
            block(ZipHandle(zip))
        } finally {
            runCatching { zip.close() }
            runCatching { input.close() }
            runCatching { descriptor.close() }
        }
    }

    private class ZipHandle(private val zip: ZipFile) {
        fun read(name: String): ByteArray? {
            val entry = synchronized(zip) { zip.getEntry(name) } ?: return null
            if (entry.isDirectory) return null
            return synchronized(zip) {
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }
    }
}
