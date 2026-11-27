package com.localcomic.reader.data

import android.content.Context
import android.net.Uri
import org.apache.commons.compress.archivers.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.URLDecoder

data class WebChapter(val title: String, val anchor: String)

data class WebBook(
    val htmlFile: File,
    val chapters: List<WebChapter>,
    val title: String?
)

/**
 * 把 EPUB 解压到缓存目录并合并 spine 文档为一个 HTML。
 * 图片/CSS 使用绝对 file:// 地址，WebView 关闭网络后只读本地资源。
 */
object EpubWebRenderer {

    private class Item(val href: String, val mediaType: String, val properties: String)

    fun prepare(context: Context, book: Book): WebBook {
        val source = Uri.parse(book.sourceUri ?: "")
        if (source.toString().isEmpty()) throw IOException("文件地址无效")
        val root = File(context.cacheDir, "epub_web/${book.id}")
        val htmlFile = File(root, "index.html")
        val metaFile = File(root, "book.json")
        if (htmlFile.exists()) {
            // 缓存命中：直接读章节索引。旧实现会把所有 spine 文档重新读一遍再拼 HTML，
            // 大书进书时白等几百毫秒；章节信息与正文无关，单独落盘即可秒开。
            readMeta(metaFile)?.let { (chapters, title) ->
                return WebBook(htmlFile, chapters, title)
            }
        }
        if (root.exists()) root.deleteRecursively()
        root.mkdirs()
        extract(source, context, root)
        val generated = buildHtml(context, root)
        htmlFile.writeText(generated.html, Charsets.UTF_8)
        writeMeta(metaFile, generated)
        return WebBook(htmlFile, generated.chapters, generated.title)
    }

    private fun readMeta(file: File): Pair<List<WebChapter>, String?>? = runCatching {
        if (!file.exists()) return null
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val array = json.optJSONArray("chapters") ?: return null
        val chapters = ArrayList<WebChapter>(array.length())
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            chapters.add(WebChapter(item.optString("title"), item.optString("anchor")))
        }
        if (chapters.isEmpty()) return null
        chapters to json.optString("title").takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun writeMeta(file: File, built: Built) {
        runCatching {
            val json = JSONObject()
            built.title?.let { json.put("title", it) }
            val array = JSONArray()
            built.chapters.forEach { chapter ->
                array.put(JSONObject().put("title", chapter.title).put("anchor", chapter.anchor))
            }
            json.put("chapters", array)
            file.writeText(json.toString(), Charsets.UTF_8)
        }
    }

    private class Built(
        val html: String,
        val chapters: List<WebChapter>,
        val title: String?
    )

    private fun extract(uri: Uri, context: Context, root: File) {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("无法打开 EPUB（可能已被移动或删除）")
        val input = FileInputStream(descriptor.fileDescriptor)
        try {
            ZipFile(input.channel).use { zip ->
                val entries = zip.entries
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val name = entry.name
                    if (name.contains("..")) continue
                    val target = File(root, name)
                    if (!target.canonicalPath.startsWith(root.canonicalPath)) continue
                    target.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { stream ->
                        target.outputStream().use { out -> stream.copyTo(out) }
                    }
                }
            }
        } finally {
            runCatching { input.close() }
            runCatching { descriptor.close() }
        }
    }

    private fun buildHtml(context: Context, root: File): Built {
        val container = File(root, "META-INF/container.xml")
        if (!container.exists()) throw IOException("EPUB 缺少 container.xml")
        val opfPath = Regex("full-path\\s*=\\s*\"([^\"]+)\"")
            .find(container.readText())?.groupValues?.get(1)
            ?: throw IOException("EPUB 无法定位 OPF")
        val opfFile = File(root, opfPath)
        if (!opfFile.exists()) throw IOException("EPUB 无法读取 OPF")
        val opf = parseOpf(opfFile.readBytes())
        val opfDir = opfFile.parentFile ?: root

        val styles = StringBuilder()
        val body = StringBuilder()
        val chapters = ArrayList<WebChapter>()
        var index = 0
        opf.spine.forEach { id ->
            val item = opf.items[id] ?: return@forEach
            val doc = File(resolve(opfDir, item.href))
            if (!doc.exists()) return@forEach
            val html = EbookParser.decode(doc.readBytes())
            val title = docTitle(html) ?: "第 ${index + 1} 章"
            val docDir = doc.parentFile ?: root
            val absolute = absolutize(html, docDir, root)
                .replace(
                    Regex(
                        "<script[^>]*>.*?</script>",
                        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                    ),
                    ""
                )
            Regex("<link[^>]*>", RegexOption.IGNORE_CASE).findAll(absolute).forEach {
                styles.append(it.value).append('\n')
            }
            val inner = Regex("<body[^>]*>(.*)</body>", setOf(
                RegexOption.IGNORE_CASE,
                RegexOption.DOT_MATCHES_ALL
            )).find(absolute)?.groupValues?.get(1)
                ?: absolute
            if (inner.isBlank()) return@forEach
            index++
            val anchor = "chapter-$index"
            chapters.add(WebChapter(title, anchor))
            body.append("<section id=\"").append(anchor).append("\">")
            body.append(inner)
            body.append("</section>\n")
        }
        if (chapters.isEmpty()) throw IOException("EPUB 内没有可读内容")

        val html = buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
            append(styles)
            append("<style id=\"reader-base\">")
            append("html,body{margin:0;padding:0;}")
            append("body{padding:16px;box-sizing:border-box;word-wrap:break-word;}")
            append("img,video,svg{max-width:100%!important;height:auto!important;}")
            append("section{max-width:100%;}")
            append("</style>")
            append("<style id=\"reader-style\"></style>")
            append("</head><body>")
            append(body)
            append("</body></html>")
        }
        return Built(html, chapters, opf.title)
    }

    private fun absolutize(html: String, docDir: File, root: File): String {
        val regex = Regex("(src|href|poster)\\s*=\\s*([\"'])(.*?)\\2", RegexOption.IGNORE_CASE)
        return regex.replace(html) { match ->
            val attr = match.groupValues[1]
            val quote = match.groupValues[2]
            val raw = match.groupValues[3]
            val lower = raw.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://") ||
                lower.startsWith("data:") || lower.startsWith("javascript:") ||
                raw.startsWith("#")
            ) {
                "$attr=$quote$raw$quote"
            } else {
                val fragment = if (raw.contains('#')) "#" + raw.substringAfter('#') else ""
                val clean = raw.substringBefore('#').substringBefore('?')
                val decoded = try {
                    URLDecoder.decode(clean, "UTF-8")
                } catch (e: Exception) {
                    clean
                }
                val file = File(docDir, decoded)
                if (!file.exists()) return@replace "$attr=$quote$raw$quote"
                "$attr=$quote${Uri.fromFile(file)}$fragment$quote"
            }
        }
    }

    private class Opf(
        val title: String?,
        val items: Map<String, Item>,
        val spine: List<String>
    )

    private fun parseOpf(bytes: ByteArray): Opf {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), null)
        val items = LinkedHashMap<String, Item>()
        val spine = ArrayList<String>()
        var title: String? = null
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (parser.name.substringAfter(':')) {
                    "title" -> if (title.isNullOrBlank()) title = parser.nextText()?.trim()
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id") ?: ""
                        val href = parser.getAttributeValue(null, "href") ?: ""
                        if (id.isNotEmpty() && href.isNotEmpty()) {
                            items[id] = Item(
                                href,
                                parser.getAttributeValue(null, "media-type") ?: "",
                                parser.getAttributeValue(null, "properties") ?: ""
                            )
                        }
                    }
                    "itemref" -> parser.getAttributeValue(null, "idref")
                        ?.takeIf { it.isNotEmpty() }?.let { spine.add(it) }
                }
            }
            event = parser.next()
        }
        val contentSpine = spine.filter { id ->
            val item = items[id]
            item != null && (
                item.mediaType.contains("html", true) ||
                    item.href.endsWith(".xhtml", true) ||
                    item.href.endsWith(".html", true) ||
                    item.href.endsWith(".htm", true)
                )
        }
        return Opf(title, items, contentSpine)
    }

    private fun docTitle(html: String): String? {
        val raw = Regex("<h[1-3][^>]*>(.*?)</h[1-3]>", setOf(
            RegexOption.IGNORE_CASE,
            RegexOption.DOT_MATCHES_ALL
        )).find(html)?.groupValues?.get(1)
            ?: Regex("<title[^>]*>(.*?)</title>", setOf(
                RegexOption.IGNORE_CASE,
                RegexOption.DOT_MATCHES_ALL
            )).find(html)?.groupValues?.get(1)
            ?: return null
        val text = android.text.Html.fromHtml(
            raw,
            android.text.Html.FROM_HTML_MODE_LEGACY
        ).toString().trim()
        return text.takeIf { it.isNotEmpty() && it.length <= 60 }
    }

    private fun resolve(baseDir: File, href: String): String {
        val decoded = try {
            URLDecoder.decode(href.substringBefore('#'), "UTF-8")
        } catch (e: Exception) {
            href.substringBefore('#')
        }
        val base = baseDir.absolutePath
        val parts = (base + "/" + decoded).split('/', '\\')
        val stack = ArrayList<String>()
        parts.forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                else -> stack.add(part)
            }
        }
        return stack.joinToString("/")
    }
}

/**
 * 按书缓存 EPUB 分栏页数。
 *
 * 页数不是只看列宽：它等于"正文总高度 / 列高"，还取决于 WebView 宽高（列宽/列高）、
 * 字号字重字距行距段距、页边距、书内 CSS 与图片尺寸。所以缓存值必须和一份排版指纹绑定，
 * 只有指纹完全一致（同一台设备、同一排版设置、同一份合成 HTML）时才敢直接复用。
 */
object EpubPageCountCache {

    private const val PREFS = "epub_page_count"

    fun load(context: Context, bookId: String, fingerprint: String): Int? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(bookId, null) ?: return null
        val separator = raw.indexOf('|')
        if (separator <= 0) return null
        val pages = raw.substring(0, separator).toIntOrNull() ?: return null
        if (pages <= 1) return null
        val saved = raw.substring(separator + 1)
        if (saved != fingerprint) return null
        return pages
    }

    fun save(context: Context, bookId: String, fingerprint: String, pages: Int) {
        if (pages <= 1) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(bookId, "$pages|$fingerprint")
            .apply()
    }
}
