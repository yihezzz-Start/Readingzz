package com.localcomic.reader.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 一本书 = 一个 zip 压缩包。
 */
class Book(
    val id: String,
    var title: String,
    var zipPath: String,
    var coverPath: String?,
    var pageCount: Int,
    var pageRatios: FloatArray,
    var lastPage: Int,
    var addedAt: Long,
    var zipModified: Long,
    var updatedAt: Long,
    /** 新版直接引用用户原文件的 SAF 文档 URI；旧数据为 null，使用 zipPath 里的应用内副本。 */
    var sourceUri: String? = null
) {
    val bookmarks: MutableList<Int> = mutableListOf()
    var favorite: Boolean = false
    var groupId: String = GroupRepository.DEFAULT_ID
    var lastReadAt: Long = 0L
    /** 累计阅读时长（毫秒），用于阅读记录页。 */
    var readMillis: Long = 0L
    /** 最近一次阅读会话的时长（毫秒）。 */
    var lastSessionMillis: Long = 0L
    var customCoverPath: String? = null
    /** 来源文件大小（字节），用于导入查重；旧数据为 0。 */
    var sourceSize: Long = 0L
    /** comic / epub / txt；旧数据默认按漫画处理。 */
    var bookType: String = TYPE_COMIC
    /** 电子书的字符总数，用于进度百分比；漫画为 0。 */
    var charCount: Int = 0
    /** TXT 精确阅读位置（字符偏移）。lastPage 只有千分比精度，几百万字的长篇会一直停在 0。 */
    var lastOffset: Int = 0
    /** 导入时的文件名（不含扩展名），用于导入查重；旧数据为空。 */
    var sourceName: String = ""
    /** 导入时的完整文件名（含扩展名），用于切回外部存储时按名称匹配原文件。 */
    var sourceFile: String = ""
    /** 切到外部存储时未在书库文件夹中找到原文件，仅作提示；私有副本仍保留可读。 */
    var fileMissing: Boolean = false

    val isEbook: Boolean
        get() = bookType == TYPE_EPUB || bookType == TYPE_TXT

    fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("id", id)
        json.put("title", title)
        json.put("zipPath", zipPath)
        json.put("sourceUri", sourceUri ?: JSONObject.NULL)
        json.put("coverPath", coverPath ?: JSONObject.NULL)
        json.put("pageCount", pageCount)
        json.put("lastPage", lastPage)
        json.put("favorite", favorite)
        json.put("groupId", groupId)
        json.put("lastReadAt", lastReadAt)
        json.put("readMillis", readMillis)
        json.put("lastSessionMillis", lastSessionMillis)
        json.put("customCoverPath", customCoverPath ?: JSONObject.NULL)
        json.put("sourceSize", sourceSize)
        json.put("bookType", bookType)
        json.put("charCount", charCount)
        json.put("lastOffset", lastOffset)
        json.put("sourceName", sourceName)
        json.put("sourceFile", sourceFile)
        json.put("fileMissing", fileMissing)
        json.put("addedAt", addedAt)
        json.put("zipModified", zipModified)
        json.put("updatedAt", updatedAt)
        val ratios = JSONArray()
        pageRatios.forEach { ratios.put(it.toDouble()) }
        json.put("ratios", ratios)
        val marks = JSONArray()
        bookmarks.sorted().forEach { marks.put(it) }
        json.put("bookmarks", marks)
        return json
    }

    companion object {
        const val TYPE_COMIC = "comic"
        const val TYPE_EPUB = "epub"
        const val TYPE_TXT = "txt"

        fun fromJson(json: JSONObject): Book {
            val ratiosJson = json.optJSONArray("ratios")
            val ratios = FloatArray(ratiosJson?.length() ?: 0) { index ->
                ratiosJson!!.optDouble(index, 0.0).toFloat()
            }
            val cover = if (json.isNull("coverPath")) {
                null
            } else {
                json.optString("coverPath").takeIf { it.isNotEmpty() }
            }
            val book = Book(
                id = json.optString("id"),
                title = json.optString("title", "未命名"),
                zipPath = json.optString("zipPath"),
                coverPath = cover,
                pageCount = json.optInt("pageCount", 0),
                pageRatios = ratios,
                lastPage = json.optInt("lastPage", 0),
                addedAt = json.optLong("addedAt", json.optLong("updatedAt", 0L)),
                zipModified = json.optLong("zipModified", 0L),
                updatedAt = json.optLong("updatedAt", 0L),
                sourceUri = if (json.isNull("sourceUri")) {
                    null
                } else {
                    json.optString("sourceUri").takeIf { it.isNotEmpty() }
                }
            )
            json.optJSONArray("bookmarks")?.let { marks ->
                for (i in 0 until marks.length()) {
                    book.bookmarks.add(marks.optInt(i))
                }
            }
            book.bookmarks.sort()
            book.favorite = json.optBoolean("favorite", false)
            book.groupId = json.optString("groupId", GroupRepository.DEFAULT_ID)
                .takeIf { it.isNotEmpty() } ?: GroupRepository.DEFAULT_ID
            book.lastReadAt = json.optLong("lastReadAt", 0L)
            book.readMillis = json.optLong("readMillis", 0L)
            book.lastSessionMillis = json.optLong("lastSessionMillis", 0L)
            book.customCoverPath = if (json.isNull("customCoverPath")) {
                null
            } else {
                json.optString("customCoverPath").takeIf { it.isNotEmpty() }
            }
            book.sourceSize = json.optLong("sourceSize", 0L)
            book.bookType = json.optString("bookType", TYPE_COMIC)
                .takeIf { it.isNotEmpty() } ?: TYPE_COMIC
            book.charCount = json.optInt("charCount", 0)
            book.lastOffset = json.optInt("lastOffset", 0)
            book.sourceName = json.optString("sourceName", "")
            book.sourceFile = json.optString("sourceFile", "")
            book.fileMissing = json.optBoolean("fileMissing", false)
            return book
        }
    }
}
