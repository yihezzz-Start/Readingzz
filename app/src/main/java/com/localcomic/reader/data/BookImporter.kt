package com.localcomic.reader.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * 把用户通过 SAF 选择的 zip / epub / txt 加入书架。
 *
 * 不再复制原文件到应用私有目录：书直接引用原文件（持久化 URI 授权），
 * 只把封面缩略图缓存到 filesDir/covers。
 */
object BookImporter {

    private class ArchiveInfo(
        val pageCount: Int,
        val ratios: FloatArray,
        val coverPath: String?
    )

    fun import(
        context: Context,
        uri: Uri,
        displayName: String? = null,
        zipModified: Long = 0L,
        sourceSize: Long = 0L
    ): Book {
        val id = UUID.randomUUID().toString().replace("-", "")
        val rawName = queryDisplayName(context, uri) ?: displayName
            ?: uri.lastPathSegment ?: "未命名"
        val extension = rawName.substringAfterLast('.', "").lowercase()
        val baseName = rawName.substringBeforeLast('.').trim().ifEmpty { "未命名" }
        // ZIP/EPUB 需要随机读取：如果提供方只给了管道句柄（云端盘、部分文件管理器的 SAF 实现），
        // 直接打开必然报「不是有效的 ZIP 压缩包，或该文件不支持随机读取」。
        // 这里先落一份应用内副本再解析，并让这本书长期引用副本，否则阅读时还会失败。
        // TXT 是顺序读取，不受影响。
        var seekableCopy: File? = null
        val sourceUri = if (extension != "txt" &&
            !StorageLocation.supportsRandomAccess(context, uri)
        ) {
            Log.w("BookImporter", "提供方只支持顺序读取，改为应用内副本 name=$rawName")
            val copy = StorageLocation.copyToApp(context, id, uri.toString(), rawName)
                ?: throw ImportFailure(
                    ImportFailure.Reason.UNREADABLE,
                    "无法读取该文件（提供方只支持顺序读取）"
                )
            seekableCopy = copy
            Uri.fromFile(copy)
        } else {
            uri
        }
        val effectiveSize = seekableCopy?.length()?.takeIf { it > 0L } ?: sourceSize
        return try {
            val book = when (extension) {
                "epub" -> importEpub(context, sourceUri, id, baseName, zipModified, effectiveSize)
                "txt" -> importTxt(context, sourceUri, id, baseName, zipModified, effectiveSize)
                else -> importComic(context, sourceUri, id, baseName, zipModified, effectiveSize)
            }
            if (seekableCopy != null) {
                // 副本本身就是应用内文件，直接引用，避免 applyToNewImport 再复制一次。
                book.sourceUri = Uri.fromFile(seekableCopy).toString()
                book.zipPath = seekableCopy.absolutePath
                book.sourceFile = rawName
                book.fileMissing = false
            } else {
                // 新导入的书按当前「缓存位置」处理：应用程序模式复制副本，外部存储直接引用原文件。
                StorageLocation.applyToNewImport(context, book, rawName)
            }
            book
        } catch (t: Throwable) {
            File(File(context.filesDir, "covers"), "$id.jpg").delete()
            throw t
        }
    }

    private fun importComic(
        context: Context,
        uri: Uri,
        id: String,
        baseName: String,
        modified: Long,
        size: Long
    ): Book {
        val info = ComicArchive.open(context, uri).use { comic ->
            readArchiveInfo(context, comic, id)
        }
        return Book(
            id = id,
            title = baseName.ifEmpty { "未命名漫画" },
            zipPath = "",
            coverPath = info.coverPath,
            pageCount = info.pageCount,
            pageRatios = info.ratios,
            lastPage = 0,
            addedAt = System.currentTimeMillis(),
            zipModified = modified,
            updatedAt = System.currentTimeMillis(),
            sourceUri = uri.toString()
        ).apply {
            sourceSize = size
            sourceName = baseName
            bookType = Book.TYPE_COMIC
        }
    }

    private fun importEpub(
        context: Context,
        uri: Uri,
        id: String,
        baseName: String,
        modified: Long,
        size: Long
    ): Book {
        val content = EbookParser.parseEpub(context, uri)
        val cover = EbookParser.extractEpubCover(context, uri)
        val coverPath = saveCover(context, id, cover)
        return Book(
            id = id,
            title = content.title?.takeIf { it.isNotBlank() } ?: baseName,
            zipPath = "",
            coverPath = coverPath,
            pageCount = 0,
            pageRatios = FloatArray(0),
            lastPage = 0,
            addedAt = System.currentTimeMillis(),
            zipModified = modified,
            updatedAt = System.currentTimeMillis(),
            sourceUri = uri.toString()
        ).apply {
            sourceSize = size
            sourceName = baseName
            bookType = Book.TYPE_EPUB
            charCount = content.text.length
        }
    }

    private fun importTxt(
        context: Context,
        uri: Uri,
        id: String,
        baseName: String,
        modified: Long,
        size: Long
    ): Book {
        val content = EbookParser.parseTxt(context, uri)
        return Book(
            id = id,
            title = baseName,
            zipPath = "",
            coverPath = null,
            pageCount = 0,
            pageRatios = FloatArray(0),
            lastPage = 0,
            addedAt = System.currentTimeMillis(),
            zipModified = modified,
            updatedAt = System.currentTimeMillis(),
            sourceUri = uri.toString()
        ).apply {
            sourceSize = size
            sourceName = baseName
            bookType = Book.TYPE_TXT
            charCount = content.text.length
        }
    }

    private fun saveCover(context: Context, id: String, cover: Bitmap?): String? {
        if (cover == null) return null
        val coversDir = File(context.filesDir, "covers")
        if (!coversDir.exists()) coversDir.mkdirs()
        val coverFile = File(coversDir, "$id.jpg")
        val saved = try {
            FileOutputStream(coverFile).use { out ->
                cover.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
        } catch (e: Exception) {
            false
        }
        cover.recycle()
        if (saved) return coverFile.absolutePath
        coverFile.delete()
        return null
    }

    private fun readArchiveInfo(context: Context, comic: ComicArchive, id: String): ArchiveInfo {
        val pageCount = comic.pageCount
        if (pageCount == 0) throw ImportFailure(ImportFailure.Reason.NOT_BOOK, "压缩包内没有图片")

        val ratios = FloatArray(pageCount) { index ->
            val size = comic.readSize(index)
            if (size == null) {
                0f
            } else {
                (size.second.toFloat() / size.first.toFloat()).coerceIn(0.05f, 60f)
            }
        }
        // 有图片条目但一页都读不出来：加密、PPMd/LZMA 等不支持的压缩方式、或数据已损坏。
        // 与其导入一本全是空白的书，不如直接按「不支持的格式」失败。
        if (ratios.all { it <= 0f }) {
            throw ImportFailure(
                ImportFailure.Reason.UNSUPPORTED,
                "压缩包内的图片无法读取（可能已加密或使用了不支持的压缩方式）"
            )
        }
        val coverPath = saveCover(context, id, comic.decodePage(0, 480))
        return ArchiveInfo(pageCount, ratios, coverPath)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            null
        }
    }
}
