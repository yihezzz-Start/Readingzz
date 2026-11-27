package com.localcomic.reader.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 书架备份与恢复。
 *
 * 备份只包含 JSON 数据（书架清单、分组、排序/视图偏好、主题颜色），
 * 不包含任何封面缩略图或漫画文件；恢复后原文件不可用的书籍会显示为「文件已丢失」，
 * 可通过「更新目录」按文件名重新关联。
 */
object BackupManager {

    private const val FORMAT = "zipcomic-backup"
    private const val PREFS = "library_prefs"

    class Result(val books: Int, val groups: Int)

    fun buildJson(context: Context): String {
        val root = JSONObject()
        root.put("format", FORMAT)
        root.put("version", 1)
        root.put("createdAt", System.currentTimeMillis())

        val groupsArray = JSONArray()
        GroupRepository.all()
            .filter { it.id != GroupRepository.DEFAULT_ID && it.id != "favorites" }
            .forEach { group ->
                groupsArray.put(JSONObject().apply {
                    put("id", group.id)
                    put("name", group.name)
                    put("note", group.alias)
                    put("visible", group.visible)
                })
            }
        root.put("groups", groupsArray)

        val booksArray = JSONArray()
        BookRepository.all().forEach { book ->
            booksArray.put(JSONObject().apply {
                put("id", book.id)
                put("title", book.title)
                put("sourceUri", book.sourceUri ?: JSONObject.NULL)
                put("groupId", book.groupId)
                put("favorite", book.favorite)
                put("lastPage", book.lastPage)
                put("lastOffset", book.lastOffset)
                put("lastReadAt", book.lastReadAt)
                put("readMillis", book.readMillis)
                put("lastSessionMillis", book.lastSessionMillis)
                put("sourceSize", book.sourceSize)
                put("sourceFile", book.sourceFile)
                put("fileMissing", book.fileMissing)
                put("addedAt", book.addedAt)
                put("zipModified", book.zipModified)
                put("pageCount", book.pageCount)
                val marks = JSONArray()
                book.bookmarks.sorted().forEach { marks.put(it) }
                put("bookmarks", marks)
                val ratios = JSONArray()
                book.pageRatios.forEach { ratios.put(it.toDouble()) }
                put("ratios", ratios)
            })
        }
        root.put("books", booksArray)

        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val prefsJson = JSONObject().apply {
            put("viewMode", p.getString("view_mode", "grid:3"))
            put("allVisible", p.getBoolean("all_visible", true))
            put("favoritesVisible", p.getBoolean("favorites_visible", true))
            put("currentGroup", p.getString("current_group", GroupRepository.DEFAULT_ID))
        }

        val groupIds = LinkedHashSet<String>()
        groupIds.add(GroupRepository.DEFAULT_ID)
        groupIds.add("favorites")
        GroupRepository.all().forEach { groupIds.add(it.id) }

        val sortArray = JSONArray()
        val manualArray = JSONArray()
        groupIds.forEach { groupId ->
            sortArray.put(JSONObject().apply {
                put("groupId", groupId)
                put("followAll", p.getBoolean("follow_all_$groupId", true))
                put("key", p.getString("sort_key_$groupId", "ADDED"))
                put("ascending", p.getBoolean("sort_asc_$groupId", false))
                put("favoriteFirst", p.getBoolean("fav_$groupId", false))
            })
            val raw = p.getString("manual_$groupId", "") ?: ""
            if (raw.isNotEmpty()) {
                manualArray.put(JSONObject().apply {
                    put("groupId", groupId)
                    put("ids", JSONArray(raw.split(',').filter { it.isNotEmpty() }))
                })
            }
        }
        prefsJson.put("sortConfigs", sortArray)
        prefsJson.put("manualOrders", manualArray)

        prefsJson.put("theme", JSONObject().apply {
            put("primary", ThemeStore.primary(context))
            put("background", ThemeStore.background(context))
            put("toolbar", ThemeStore.toolbar(context))
            put("toolbarCustom", ThemeStore.isToolbarCustom(context))
        })
        root.put("prefs", prefsJson)

        return root.toString()
    }

    /**
     * 读取备份并重建书架/分组/偏好；失败返回 null。
     */
    fun restore(context: Context, text: String): Result? {
        return try {
            val root = JSONObject(text)
            if (root.optString("format") != FORMAT) return null

            val groups = mutableListOf<ComicGroup>()
            val groupsArray = root.optJSONArray("groups") ?: JSONArray()
            for (i in 0 until groupsArray.length()) {
                val json = groupsArray.optJSONObject(i) ?: continue
                val id = json.optString("id")
                if (id.isEmpty()) continue
                groups.add(
                    ComicGroup(
                        id = id,
                        name = json.optString("name", "未命名"),
                        alias = json.optString("note", json.optString("alias", "")),
                        visible = json.optBoolean("visible", true)
                    )
                )
            }
            GroupRepository.replaceAll(groups)

            val books = mutableListOf<Book>()
            val booksArray = root.optJSONArray("books") ?: JSONArray()
            val now = System.currentTimeMillis()
            for (i in 0 until booksArray.length()) {
                val json = booksArray.optJSONObject(i) ?: continue
                val id = json.optString("id")
                if (id.isEmpty()) continue
                val ratiosJson = json.optJSONArray("ratios")
                val ratios = FloatArray(ratiosJson?.length() ?: 0) { index ->
                    ratiosJson!!.optDouble(index, 0.0).toFloat()
                }
                val book = Book(
                    id = id,
                    title = json.optString("title", "未命名"),
                    zipPath = "",
                    coverPath = null,
                    pageCount = json.optInt("pageCount", 0),
                    pageRatios = ratios,
                    lastPage = json.optInt("lastPage", 0),
                    addedAt = json.optLong("addedAt", now),
                    zipModified = json.optLong("zipModified", 0L),
                    updatedAt = now,
                    sourceUri = if (json.isNull("sourceUri")) {
                        null
                    } else {
                        json.optString("sourceUri").takeIf { it.isNotEmpty() }
                    }
                )
                book.groupId = json.optString("groupId", GroupRepository.DEFAULT_ID)
                    .takeIf { it.isNotEmpty() } ?: GroupRepository.DEFAULT_ID
                book.favorite = json.optBoolean("favorite", false)
                book.lastOffset = json.optInt("lastOffset", 0)
                book.lastReadAt = json.optLong("lastReadAt", 0L)
                book.readMillis = json.optLong("readMillis", 0L)
                book.lastSessionMillis = json.optLong("lastSessionMillis", 0L)
                book.sourceSize = json.optLong("sourceSize", 0L)
                book.sourceFile = json.optString("sourceFile", "")
                book.fileMissing = json.optBoolean("fileMissing", false)
                json.optJSONArray("bookmarks")?.let { marks ->
                    for (index in 0 until marks.length()) {
                        book.bookmarks.add(marks.optInt(index))
                    }
                }
                book.bookmarks.sort()
                books.add(book)
            }
            BookRepository.replaceAll(books)

            val prefsJson = root.optJSONObject("prefs")
            val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (prefsJson != null) {
                prefsJson.optString("viewMode").takeIf { it.isNotEmpty() }
                    ?.let { editor.putString("view_mode", it) }
                editor.putBoolean("all_visible", prefsJson.optBoolean("allVisible", true))
                editor.putBoolean(
                    "favorites_visible",
                    prefsJson.optBoolean("favoritesVisible", true)
                )
                prefsJson.optString("currentGroup").takeIf { it.isNotEmpty() }
                    ?.let { editor.putString("current_group", it) }

                val sortArray = prefsJson.optJSONArray("sortConfigs") ?: JSONArray()
                for (i in 0 until sortArray.length()) {
                    val json = sortArray.optJSONObject(i) ?: continue
                    val groupId = json.optString("groupId")
                    if (groupId.isEmpty()) continue
                    editor.putBoolean(
                        "follow_all_$groupId",
                        json.optBoolean("followAll", true)
                    )
                    editor.putString("sort_key_$groupId", json.optString("key", "ADDED"))
                    editor.putBoolean(
                        "sort_asc_$groupId",
                        json.optBoolean("ascending", false)
                    )
                    editor.putBoolean(
                        "fav_$groupId",
                        json.optBoolean("favoriteFirst", false)
                    )
                }
                val manualArray = prefsJson.optJSONArray("manualOrders") ?: JSONArray()
                for (i in 0 until manualArray.length()) {
                    val json = manualArray.optJSONObject(i) ?: continue
                    val groupId = json.optString("groupId")
                    val ids = json.optJSONArray("ids") ?: continue
                    val list = mutableListOf<String>()
                    for (index in 0 until ids.length()) {
                        list.add(ids.optString(index))
                    }
                    if (groupId.isNotEmpty()) {
                        editor.putString("manual_$groupId", list.joinToString(","))
                    }
                }

                val theme = prefsJson.optJSONObject("theme")
                if (theme != null) {
                    editor.putInt("theme_primary", theme.optInt("primary", ThemeStore.DEFAULT_PRIMARY))
                    editor.putInt(
                        "theme_background",
                        theme.optInt("background", ThemeStore.DEFAULT_BACKGROUND)
                    )
                    editor.putInt("theme_toolbar", theme.optInt("toolbar", ThemeStore.DEFAULT_TOOLBAR))
                    editor.putBoolean(
                        "theme_toolbar_custom",
                        theme.optBoolean("toolbarCustom", false)
                    )
                }
            }
            editor.apply()

            Result(books.size, groups.size)
        } catch (t: Throwable) {
            null
        }
    }
}
