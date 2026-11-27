package com.localcomic.reader.data

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * 带分类的导入失败：让「更新目录」按真实原因显示（不是书本 / 压缩包损坏 / 无法读取 / 不支持的格式）。
 *
 * message 仍是原来的技术描述，日志与其它调用方（如手动导入的提示）看到的文本不变；
 * 只有需要分类展示的地方才读取 [reason]。
 */
class ImportFailure(
    val reason: Reason,
    message: String,
    cause: Throwable? = null
) : IOException(message, cause) {

    enum class Reason {
        /** 文件本身不是书（不是 ZIP/EPUB、里面没有图片、没有可读文本等）。 */
        NOT_BOOK,

        /** 是 ZIP 但中央目录/数据损坏、被截断、缺分卷。 */
        CORRUPT,

        /** 打不开或没有权限（被移动/删除、SAF 句柄不可用等）。 */
        UNREADABLE,

        /** 压缩方式/加密等不受支持。 */
        UNSUPPORTED
    }

    companion object {
        /** 在异常链里找带分类的失败原因。 */
        fun find(t: Throwable?): ImportFailure? {
            var current = t
            var depth = 0
            while (current != null && depth++ < 8) {
                if (current is ImportFailure) return current
                current = current.cause
            }
            return null
        }
    }
}

/**
 * 只读文件头判断是否 ZIP（本地文件头 / 空包 / 分卷标记）。
 * 用于把「不是书本（RAR/7z 改名、随便改后缀）」与「压缩包损坏」区分开；
 * 读不到文件头时返回 null，由调用方按损坏处理。
 */
object ZipMagic {

    fun looksLikeZip(context: Context, uri: Uri): Boolean? = readHead {
        context.contentResolver.openInputStream(uri)
    }

    fun looksLikeZip(file: File): Boolean? = readHead { file.inputStream() }

    private inline fun readHead(open: () -> InputStream?): Boolean? {
        val head = ByteArray(4)
        val read = try {
            open()?.use { it.read(head) } ?: return null
        } catch (t: Throwable) {
            return null
        }
        if (read < 4) return false
        return head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
            ((head[2].toInt() == 3 && head[3].toInt() == 4) ||
                (head[2].toInt() == 5 && head[3].toInt() == 6) ||
                (head[2].toInt() == 7 && head[3].toInt() == 8))
    }
}
