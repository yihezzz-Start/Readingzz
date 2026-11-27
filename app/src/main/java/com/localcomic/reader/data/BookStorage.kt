package com.localcomic.reader.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File

/**
 * 书籍源文件的可用性检查与删除。
 * 新书引用 SAF 原文件；旧书引用应用私有目录中的副本。
 */
object BookStorage {

    fun exists(context: Context, book: Book): Boolean {
        val uriString = book.sourceUri
        if (!uriString.isNullOrEmpty()) {
            if (uriString.startsWith("file://")) {
                val path = Uri.parse(uriString).path ?: return false
                return File(path).exists()
            }
            return try {
                context.contentResolver.openFileDescriptor(Uri.parse(uriString), "r")?.use {
                    true
                } ?: false
            } catch (e: Exception) {
                false
            }
        }
        val path = book.zipPath
        return path.isNotEmpty() && File(path).exists()
    }

    /**
     * 删除书籍源文件。成功（或文件本来就不存在）返回 null，失败返回错误说明。
     * 仅在用户明确勾选「同时删除 ZIP 文件」时调用。
     */
    fun deleteSource(context: Context, book: Book): String? {
        val uriString = book.sourceUri
        if (!uriString.isNullOrEmpty()) {
            if (!exists(context, book)) return null
            if (uriString.startsWith("file://")) {
                val file = File(Uri.parse(uriString).path ?: return null)
                return try {
                    if (file.delete()) null else "删除应用内文件失败"
                } catch (e: Exception) {
                    e.localizedMessage ?: "删除文件失败"
                }
            }
            return try {
                val deleted = DocumentsContract.deleteDocument(
                    context.contentResolver,
                    Uri.parse(uriString)
                )
                if (deleted) null else "系统文件提供方未确认删除（可能不支持删除）"
            } catch (e: SecurityException) {
                "没有删除该文件的权限"
            } catch (e: Exception) {
                e.localizedMessage ?: "删除文件失败"
            }
        }

        val file = File(book.zipPath)
        if (!file.exists()) return null
        return try {
            if (file.delete()) null else "删除应用内文件失败"
        } catch (e: SecurityException) {
            "没有删除该文件的权限"
        } catch (e: Exception) {
            e.localizedMessage ?: "删除文件失败"
        }
    }
}
