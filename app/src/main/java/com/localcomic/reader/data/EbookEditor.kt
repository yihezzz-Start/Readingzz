package com.localcomic.reader.data

import android.content.Context
import android.net.Uri
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 电子书正文读写：
 * - TXT 按原编码写回；
 * - EPUB 重新打包，保留其余条目，仅替换 spine 为重新分段后的章节文档；
 * - 一律先写临时文件，备份原文件后再覆盖，失败时尽力恢复。
 */
object EbookEditor {

    fun loadText(context: Context, book: Book): String {
        return when (book.bookType) {
            Book.TYPE_EPUB -> EbookParser.parseEpub(context, Uri.parse(book.sourceUri ?: "")).text
            Book.TYPE_TXT -> EbookParser.parseTxt(context, Uri.parse(book.sourceUri ?: "")).text
            else -> throw IOException("不是电子书")
        }
    }

    fun saveText(context: Context, book: Book, text: String) {
        val uri = Uri.parse(book.sourceUri ?: "")
        if (uri.toString().isEmpty()) throw IOException("文件地址无效")
        val temp = when (book.bookType) {
            Book.TYPE_EPUB -> repackEpub(context, book, text)
            Book.TYPE_TXT -> writeTxtTemp(context, uri, text)
            else -> throw IOException("不是电子书")
        }
        try {
            rewriteOriginal(context, uri, temp)
        } finally {
            temp.delete()
            invalidateWebCache(context, book)
        }
    }

    fun invalidateWebCache(context: Context, book: Book) {
        File(context.cacheDir, "epub_web/${book.id}").deleteRecursively()
    }

    /** 删除重复的章节标题行（同名标题只保留第一次）。 */
    fun removeDuplicateTitles(text: String): String {
        val seen = HashSet<String>()
        val kept = ArrayList<String>()
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && EbookParser.isHeadingLine(trimmed)) {
                if (!seen.add(trimmed)) continue
            }
            kept.add(line)
        }
        return kept.joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    /** 把硬换行合并成段落：以句末标点为界，空行也视为段落分隔。 */
    fun reparagraph(text: String): String {
        val paragraphs = ArrayList<String>()
        val buffer = StringBuilder()
        fun flush() {
            if (buffer.isNotEmpty()) {
                paragraphs.add(buffer.toString())
                buffer.clear()
            }
        }
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                flush()
                continue
            }
            if (EbookParser.isHeadingLine(trimmed)) {
                flush()
                paragraphs.add(trimmed)
                continue
            }
            if (trimmed.startsWith("　") || trimmed.startsWith("  ")) flush()
            if (buffer.isEmpty()) {
                buffer.append(trimmed)
            } else if (endsSentence(buffer.last()) || buffer.length > 800) {
                flush()
                buffer.append(trimmed)
            } else {
                val last = buffer.last()
                val first = trimmed.first()
                if (last.isAsciiLetter() && first.isAsciiLetter()) buffer.append(' ')
                buffer.append(trimmed)
            }
        }
        flush()
        return paragraphs.joinToString("\n\n").trim()
    }

    private fun endsSentence(ch: Char): Boolean =
        ch in "。！？!?…；;：:”’」』）】》>"

    private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

    // ---------------- TXT ----------------

    private fun writeTxtTemp(context: Context, uri: Uri, text: String): File {
        val original = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IOException("无法读取原文件")
        val encoding = detectEncoding(original)
        val temp = File(
            File(context.cacheDir, "ebook_rewrite").apply { mkdirs() },
            "txt_${System.nanoTime()}.tmp"
        )
        val body = text.toByteArray(encoding.charset)
        temp.outputStream().use { out ->
            if (encoding.bom.isNotEmpty()) out.write(encoding.bom)
            out.write(body)
        }
        return temp
    }

    private class TextEncoding(val charset: Charset, val bom: ByteArray)

    private fun detectEncoding(bytes: ByteArray): TextEncoding {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return TextEncoding(Charsets.UTF_8, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return TextEncoding(Charsets.UTF_16LE, byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return TextEncoding(Charsets.UTF_16BE, byteArrayOf(0xFE.toByte(), 0xFF.toByte()))
        }
        val utf8 = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
            true
        } catch (e: CharacterCodingException) {
            false
        }
        return if (utf8) {
            TextEncoding(Charsets.UTF_8, ByteArray(0))
        } else {
            TextEncoding(Charset.forName("GB18030"), ByteArray(0))
        }
    }

    // ---------------- EPUB ----------------

    private class GeneratedDoc(val id: String, val name: String, val xhtml: String)

    private fun repackEpub(context: Context, book: Book, text: String): File {
        val root = File(context.cacheDir, "epub_web/${book.id}")
        if (!File(root, "index.html").exists()) {
            EpubWebRenderer.prepare(context, book)
        }
        val container = File(root, "META-INF/container.xml")
        if (!container.exists()) throw IOException("EPUB 缺少 container.xml")
        val opfPath = Regex("full-path\\s*=\\s*\"([^\"]+)\"")
            .find(container.readText())?.groupValues?.get(1)
            ?: throw IOException("EPUB 无法定位 OPF")
        val opfFile = File(root, opfPath)
        if (!opfFile.exists()) throw IOException("EPUB 无法读取 OPF")
        val opfText = opfFile.readText()
        val opfDir = opfFile.parentFile ?: root
        val opfRelativeDir = opfFile.parentFile?.relativeTo(root)?.invariantSeparatorsPath ?: ""

        val chapters = EbookParser.splitChapters(text)
        val docs = chapters.mapIndexed { index, chapter ->
            val id = "ebook-edited-${index + 1}"
            val name = "$id.xhtml"
            val raw = text.substring(chapter.start, chapter.end)
            val lines = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            val bodyLines = if (lines.firstOrNull() == chapter.title.trim()) lines.drop(1) else lines
            val bodyText = if (bodyLines.isEmpty()) {
                "<p>${escape(chapter.title)}</p>"
            } else {
                bodyLines.joinToString("") { "<p>${escape(it)}</p>" }
            }
            val xhtml = """
                <?xml version="1.0" encoding="utf-8"?>
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><meta charset="utf-8"/><title>${escape(chapter.title)}</title>
                <style>body{padding:16px;line-height:1.6;}h2{margin:1.2em 0 0.6em;}p{margin:0 0 0.8em;}</style>
                </head>
                <body><h2>${escape(chapter.title)}</h2>$bodyText</body>
                </html>
            """.trimIndent()
            GeneratedDoc(id, name, xhtml)
        }

        val manifestAdds = docs.joinToString("") {
            "<item id=\"${it.id}\" href=\"${it.name}\" media-type=\"application/xhtml+xml\"/>"
        }
        var newOpf = opfText.replaceFirst("</manifest>", "$manifestAdds</manifest>")
        val itemRefs = docs.joinToString("") { "<itemref idref=\"${it.id}\"/>" }
        val spineRegex = Regex("<spine([^>]*)>.*?</spine>", RegexOption.DOT_MATCHES_ALL)
        newOpf = if (spineRegex.containsMatchIn(newOpf)) {
            spineRegex.replace(newOpf) { match ->
                "<spine${match.groupValues[1]}>$itemRefs</spine>"
            }
        } else {
            newOpf.replaceFirst("</package>", "<spine>$itemRefs</spine></package>")
        }
        if (!newOpf.contains("ebook-edited-1")) throw IOException("EPUB OPF 结构不受支持")

        val temp = File(
            File(context.cacheDir, "ebook_rewrite").apply { mkdirs() },
            "epub_${System.nanoTime()}.tmp"
        )
        ZipOutputStream(temp.outputStream()).use { zip ->
            zip.setLevel(Deflater.DEFAULT_COMPRESSION)
            val mimetype = File(root, "mimetype")
            if (mimetype.exists()) {
                val bytes = mimetype.readBytes()
                val entry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    compressedSize = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
            val files = root.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
                .toList()
            files.forEach { file ->
                val relative = file.relativeTo(root).invariantSeparatorsPath
                if (relative == "mimetype") return@forEach
                if (relative == opfPath) return@forEach
                if (relative.substringAfterLast('/').startsWith("ebook-edited-")) return@forEach
                addEntry(zip, relative, file.readBytes())
            }
            docs.forEach { doc ->
                val name = if (opfRelativeDir.isEmpty()) doc.name else "$opfRelativeDir/${doc.name}"
                addEntry(zip, name, doc.xhtml.toByteArray(Charsets.UTF_8))
            }
            addEntry(zip, opfPath, newOpf.toByteArray(Charsets.UTF_8))
        }
        return temp
    }

    private fun addEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name)
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun escape(text: String): String = buildString {
        text.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(ch)
            }
        }
    }

    // ---------------- 安全覆盖 ----------------

    private fun rewriteOriginal(context: Context, uri: Uri, newFile: File) {
        val workDir = File(context.cacheDir, "ebook_rewrite").apply { mkdirs() }
        val backup = File(workDir, "backup_${System.nanoTime()}.tmp")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                backup.outputStream().use { output -> input.copyTo(output) }
            } ?: throw IOException("无法读取原文件")
        } catch (t: Throwable) {
            backup.delete()
            throw IOException("无法备份原文件：${t.message}", t)
        }
        try {
            writeAll(context, uri, newFile)
        } catch (t: Throwable) {
            val restored = runCatching { writeAll(context, uri, backup) }.isSuccess
            val message = if (restored) {
                "写入失败，已恢复原文件：${t.message}"
            } else {
                "写入失败且恢复失败：${t.message}"
            }
            throw IOException(message, t)
        } finally {
            backup.delete()
        }
    }

    private fun writeAll(context: Context, uri: Uri, source: File) {
        val resolver = context.contentResolver
        val output = try {
            resolver.openOutputStream(uri, "wt")
        } catch (e: Exception) {
            null
        } ?: resolver.openOutputStream(uri, "w")
        ?: throw IOException("文件提供方不允许写入")
        output.use { out ->
            source.inputStream().use { input -> input.copyTo(out) }
        }
    }
}
