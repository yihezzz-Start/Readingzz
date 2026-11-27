package com.localcomic.reader.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class ComicGroup(
    val id: String,
    var name: String,
    var alias: String,
    var visible: Boolean
) {
    /** 列表展示：名称（别名），没有别名时只显示名称。 */
    fun displayName(): String = if (alias.isBlank()) name else "$name（$alias）"
}

/**
 * 分组：内存列表 + groups.json 持久化。至少保留一个「全部」分组。
 */
object GroupRepository {

    const val DEFAULT_ID = "all"

    private val groups = mutableListOf<ComicGroup>()
    private val lock = Any()
    private var file: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            val dir = File(context.filesDir, "library")
            if (!dir.exists()) dir.mkdirs()
            file = File(dir, "groups.json")
            loadLocked()
        }
    }

    fun all(): List<ComicGroup> = synchronized(lock) { groups.toList() }

    /** 顶部可见分组，「全部」始终可见。 */
    fun visible(): List<ComicGroup> = synchronized(lock) {
        groups.filter { it.visible || it.id == DEFAULT_ID }
    }

    fun find(id: String): ComicGroup? = synchronized(lock) { groups.firstOrNull { it.id == id } }

    fun add(name: String, alias: String): ComicGroup {
        synchronized(lock) {
            val group = ComicGroup(
                UUID.randomUUID().toString().replace("-", ""),
                name,
                alias,
                true
            )
            groups.add(group)
            persistLocked()
            return group
        }
    }

    fun update(id: String, name: String, alias: String) {
        synchronized(lock) {
            val group = groups.firstOrNull { it.id == id } ?: return
            group.name = name
            group.alias = alias
            persistLocked()
        }
    }

    fun setVisible(id: String, visible: Boolean) {
        synchronized(lock) {
            if (id == DEFAULT_ID) return
            val group = groups.firstOrNull { it.id == id } ?: return
            group.visible = visible
            persistLocked()
        }
    }

    /** 删除分组；「全部」不可删除。 */
    fun remove(id: String) {
        synchronized(lock) {
            if (id == DEFAULT_ID) return
            groups.removeAll { it.id == id }
            persistLocked()
        }
    }

    /** 恢复备份时整体替换分组定义。 */
    fun replaceAll(newGroups: List<ComicGroup>) {
        synchronized(lock) {
            groups.clear()
            newGroups.forEach {
                groups.add(ComicGroup(it.id, it.name, it.alias, it.visible))
            }
            if (groups.none { it.id == DEFAULT_ID }) {
                groups.add(0, ComicGroup(DEFAULT_ID, "全部", "", true))
            }
            persistLocked()
        }
    }

    private fun loadLocked() {
        groups.clear()
        val f = file
        if (f != null && f.exists()) {
            try {
                val array = JSONArray(f.readText())
                for (i in 0 until array.length()) {
                    val json = array.optJSONObject(i) ?: continue
                    val id = json.optString("id")
                    if (id.isEmpty()) continue
                    groups.add(
                        ComicGroup(
                            id = id,
                            name = json.optString("name", "未命名"),
                            alias = json.optString("alias", ""),
                            visible = json.optBoolean("visible", true)
                        )
                    )
                }
            } catch (e: Exception) {
                groups.clear()
            }
        }
        if (groups.none { it.id == DEFAULT_ID }) {
            groups.add(0, ComicGroup(DEFAULT_ID, "全部", "", true))
            persistLocked()
        }
    }

    private fun persistLocked() {
        val f = file ?: return
        try {
            val array = JSONArray()
            groups.forEach { group ->
                array.put(JSONObject().apply {
                    put("id", group.id)
                    put("name", group.name)
                    put("alias", group.alias)
                    put("visible", group.visible)
                })
            }
            val temp = File(f.parentFile, "groups.json.tmp")
            temp.writeText(array.toString())
            if (!temp.renameTo(f)) {
                f.writeText(array.toString())
                temp.delete()
            }
        } catch (e: Exception) {
        }
    }
}
