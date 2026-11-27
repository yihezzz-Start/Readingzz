package com.localcomic.reader.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import org.apache.commons.compress.archivers.zip.UnsupportedZipFeatureException
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream

/**
 * 以随机访问方式读取一个 zip 漫画包，按需解码单页。
 *
 * 新版书籍直接引用用户通过 SAF 选择的原文件：通过 ParcelFileDescriptor 取得
 * FileChannel，再交给 Commons Compress 的 ZipFile 做随机访问（java.util.zip.ZipFile
 * 只接受真实路径或文件名，拿不到 SAF 的稳定路径）。老版本已经复制进应用私有目录的
 * 书籍继续走 FileInputStream 通道，保证旧数据可用。
 */
class ComicArchive private constructor(
    private val zip: ZipFile,
    private val entries: List<ZipArchiveEntry>,
    private val resources: List<Closeable>
) : Closeable {

    val pageCount: Int get() = entries.size

    /** 读取图片尺寸，宽高均大于 0 时返回 (宽, 高)。 */
    fun readSize(index: Int): Pair<Int, Int>? {
        return try {
            synchronized(zip) {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BufferedInputStream(zip.getInputStream(entries[index])).use { stream ->
                    BitmapFactory.decodeStream(stream, null, options)
                }
                val width = options.outWidth
                val height = options.outHeight
                if (width > 0 && height > 0) width to height else null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 按需解码一页，通过 inSampleSize 采样，避免大图 OOM。 */
    fun decodePage(index: Int, targetWidth: Int): Bitmap? {
        return try {
            synchronized(zip) {
                val bytes = zip.getInputStream(entries[index]).use { it.readBytes() }
                if (bytes.isEmpty()) return@synchronized null

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val width = bounds.outWidth
                val height = bounds.outHeight
                if (width <= 0 || height <= 0) return@synchronized null

                val wanted = targetWidth.coerceAtLeast(1)
                var sample = 1
                while (width / (sample * 2) >= wanted && sample < 16) {
                    sample *= 2
                }
                val maxPixels = 12_000_000L
                while ((width / sample).toLong() * (height / sample).toLong() > maxPixels && sample < 16) {
                    sample *= 2
                }

                val options = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            }
        } catch (e: Exception) {
            null
        }
    }

    override fun close() {
        try {
            zip.close()
        } catch (ignored: Exception) {
        }
        resources.forEach {
            try {
                it.close()
            } catch (ignored: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "ComicArchive"
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

        private val PAGE_COMPARATOR = object : Comparator<ZipArchiveEntry> {
            override fun compare(left: ZipArchiveEntry, right: ZipArchiveEntry): Int =
                naturalCompare(left.name, right.name)
        }

        fun open(context: Context, book: Book): ComicArchive {
            val uri = book.sourceUri
            if (!uri.isNullOrEmpty()) return open(context, Uri.parse(uri))
            return open(File(book.zipPath))
        }

        /**
         * 打开 SAF 文档：只读，不复制文件。
         */
        fun open(context: Context, uri: Uri): ComicArchive {
            val descriptor = try {
                context.contentResolver.openFileDescriptor(uri, "r")
            } catch (e: SecurityException) {
                throw ImportFailure(
                    ImportFailure.Reason.UNREADABLE, "没有该文件的读取权限", e
                )
            } ?: throw ImportFailure(
                ImportFailure.Reason.UNREADABLE, "无法打开原文件（可能已被移动或删除）"
            )

            val input = try {
                FileInputStream(descriptor.fileDescriptor)
            } catch (e: Exception) {
                runCatching { descriptor.close() }
                throw ImportFailure(ImportFailure.Reason.UNREADABLE, "无法读取原文件", e)
            }
            val zip = try {
                ZipFile(input.channel)
            } catch (e: Exception) {
                // 记下底层原因（非 ZIP / 截断 / 中央目录损坏 / 句柄不可 seek 等），便于按用户样本定位。
                Log.w(TAG, "打开 ZIP 失败 uri=$uri", e)
                runCatching { input.close() }
                runCatching { descriptor.close() }
                throw zipOpenFailure(context, uri, e)
            }
            return create(zip, listOf(descriptor, input))
        }

        /** 兼容旧数据：读取应用私有目录里已复制的 zip。 */
        fun open(file: File): ComicArchive {
            if (!file.exists()) throw ImportFailure(ImportFailure.Reason.UNREADABLE, "文件已丢失")
            val input = try {
                FileInputStream(file)
            } catch (e: Exception) {
                throw ImportFailure(ImportFailure.Reason.UNREADABLE, "无法读取文件", e)
            }
            val zip = try {
                ZipFile(input.channel)
            } catch (e: Exception) {
                Log.w(TAG, "打开 ZIP 失败 file=${file.absolutePath}", e)
                runCatching { input.close() }
                throw zipOpenFailure(null, null, e, file)
            }
            return create(zip, listOf(input))
        }

        /**
         * ZIP 打开失败的原因分类：
         * - 文件头不是 PK → 不是书本（常见于把 RAR/7z 改名成 .zip，或根本不是压缩包）；
         * - 是 PK 但中央目录读不出来 → 压缩包损坏（截断、分卷缺片、传输损坏）；
         * - 明确不支持的 ZIP 特性（如 Zip64 解析失败）→ 不支持的格式。
         */
        private fun zipOpenFailure(
            context: Context?,
            uri: Uri?,
            e: Exception,
            file: File? = null
        ): ImportFailure {
            if (e is UnsupportedZipFeatureException) {
                return ImportFailure(
                    ImportFailure.Reason.UNSUPPORTED, "不支持的 ZIP 特性", e
                )
            }
            return when (
                if (context != null && uri != null) {
                    ZipMagic.looksLikeZip(context, uri)
                } else {
                    ZipMagic.looksLikeZip(file!!)
                }
            ) {
                false -> ImportFailure(
                    ImportFailure.Reason.NOT_BOOK,
                    "不是有效的 ZIP 压缩包，或该文件不支持随机读取",
                    e
                )

                else -> ImportFailure(
                    ImportFailure.Reason.CORRUPT,
                    "压缩包损坏（无法读取 ZIP 中央目录）",
                    e
                )
            }
        }

        private fun create(zip: ZipFile, resources: List<Closeable>): ComicArchive {
            val all = ArrayList<ZipArchiveEntry>()
            val enumeration = zip.entries
            while (enumeration.hasMoreElements()) {
                all.add(enumeration.nextElement())
            }
            val pages = all.filter { isImageEntry(it) }.sortedWith(PAGE_COMPARATOR)
            return ComicArchive(zip, pages, resources)
        }

        private fun isImageEntry(entry: ZipArchiveEntry): Boolean {
            if (entry.isDirectory) return false
            val name = entry.name
            if (name.isEmpty()) return false
            if (name.contains("__MACOSX")) return false
            val base = name.substringAfterLast('/')
            if (base.isEmpty()) return false
            if (base.startsWith(".")) return false
            if (base.equals("thumbs.db", ignoreCase = true)) return false
            val dot = base.lastIndexOf('.')
            if (dot <= 0 || dot == base.length - 1) return false
            return base.substring(dot + 1).lowercase() in IMAGE_EXTENSIONS
        }

        /**
         * 自然排序：把连续的阿拉伯数字当作整数比较，避免 "10" 排在 "2" 前面。
         */
        fun naturalCompare(left: String, right: String): Int {
            var i = 0
            var j = 0
            while (i < left.length && j < right.length) {
                val a = left[i]
                val b = right[j]
                if (a in '0'..'9' && b in '0'..'9') {
                    var iEnd = i
                    while (iEnd < left.length && left[iEnd] in '0'..'9') iEnd++
                    var jEnd = j
                    while (jEnd < right.length && right[jEnd] in '0'..'9') jEnd++

                    val numA = left.substring(i, iEnd).trimStart('0').ifEmpty { "0" }
                    val numB = right.substring(j, jEnd).trimStart('0').ifEmpty { "0" }
                    if (numA.length != numB.length) return numA.length - numB.length
                    val cmp = numA.compareTo(numB)
                    if (cmp != 0) return cmp
                    if (iEnd - i != jEnd - j) return (iEnd - i) - (jEnd - j)
                    i = iEnd
                    j = jEnd
                } else {
                    val cmp = a.lowercaseChar().compareTo(b.lowercaseChar())
                    if (cmp != 0) return cmp
                    i++
                    j++
                }
            }
            return (left.length - i) - (right.length - j)
        }
    }
}
