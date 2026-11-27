package com.localcomic.reader.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.app.NotificationCompat
import com.localcomic.reader.R
import com.localcomic.reader.data.BookImporter
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.BookStorage
import com.localcomic.reader.data.GroupRepository
import com.localcomic.reader.data.ImportFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.zip.UnsupportedZipFeatureException
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 后台目录更新：以前台服务运行，通知栏展示扫描/导入进度，
 * 退出应用后仍继续执行，完成后把通知更新为结果摘要。
 */
class SyncService : Service() {

    companion object {
        const val ACTION_SYNC_DONE = "com.localcomic.reader.action.SYNC_DONE"
        const val EXTRA_SCANNED = "extra_scanned"
        const val EXTRA_FOUND_COUNT = "extra_found_count"
        const val EXTRA_IMPORTED_COUNT = "extra_imported_count"
        const val EXTRA_SKIPPED_COUNT = "extra_skipped_count"
        const val EXTRA_FOUND_LIST = "extra_found_list"
        const val EXTRA_IMPORTED_LIST = "extra_imported_list"
        const val EXTRA_SKIPPED_LIST = "extra_skipped_list"

        private const val CHANNEL_ID = "catalog_sync_v2"
        const val NOTIFICATION_ID = 1001
        private const val TAG = "SyncService"
        private const val PROGRESS_INTERVAL_MS = 1000L
        private const val MAX_LIST_EXTRA = 2000
        private const val PREFS = "library_prefs"
        private const val KEY_TREES = "tree_uris"
        private const val KEY_BOUND_TREE = "bound_tree_uri"
        private const val KEY_LAST_NORMAL_GROUP = "last_normal_group"

        @Volatile
        var running = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var notificationManager: NotificationManager

    // 计数与通知共用同一份线程安全快照。
    private val scannedCount = AtomicInteger(0)
    private val importedCount = AtomicInteger(0)
    private val skippedCount = AtomicInteger(0)
    private val lastNotifyAt = AtomicLong(0L)
    private val notifyLock = Any()

    @Volatile
    private var currentName = ""

    @Volatile
    private var progressTotal = -1

    private class ImportItem(
        val name: String,
        val uri: Uri,
        val modified: Long,
        val size: Long,
        val displayPath: String = name
    )

    private class ChildEntry(
        val documentId: String,
        val name: String,
        val mimeType: String?,
        val modified: Long,
        val size: Long
    )

    private class SyncResult(
        val scanned: Int,
        val found: List<String>,
        val imported: List<String>,
        val skipped: List<String>
    )

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        running = true
        scannedCount.set(0)
        importedCount.set(0)
        skippedCount.set(0)
        lastNotifyAt.set(0L)
        currentName = ""
        progressTotal = -1
        startForegroundCompat(buildProgressNotification())
        scope.launch { runSync() }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.sync_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = getString(R.string.sync_channel_desc)
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildProgressNotification(): Notification {
        val scanned = scannedCount.get()
        val imported = importedCount.get()
        val skipped = skippedCount.get()
        val name = currentName
        val content = if (name.isNotEmpty()) {
            getString(
                R.string.sync_progress_current,
                scanned,
                imported,
                skipped,
                name.take(48)
            )
        } else {
            getString(R.string.sync_progress_count, scanned, imported, skipped)
        }
        val total = progressTotal
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_list)
            .setContentTitle(getString(R.string.sync_title))
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent())
        if (total > 0) {
            builder.setProgress(total, scanned.coerceAtMost(total), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun buildResultNotification(content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_list)
            .setContentTitle(getString(R.string.sync_done_title))
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(false)
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setProgress(0, 0, false)
            .setContentIntent(openAppIntent())
            .build()
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        0,
        Intent(this, SyncNotificationReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** 最多每秒刷新一次；每次都用最新快照重建通知，保证界面显示当前值。 */
    private fun updateProgress(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        synchronized(notifyLock) {
            val last = lastNotifyAt.get()
            if (!force && last != 0L && now - last < PROGRESS_INTERVAL_MS) return
            lastNotifyAt.set(now)
            val notification = buildProgressNotification()
            // 两个通道分开捕获：即使 startForeground 被系统限制，notify 仍能刷新内容。
            try {
                startForegroundCompat(notification)
            } catch (t: Throwable) {
                Log.w(TAG, "startForeground failed id=$NOTIFICATION_ID", t)
            }
            try {
                notificationManager.notify(NOTIFICATION_ID, notification)
                Log.d(
                    TAG,
                    "notify id=$NOTIFICATION_ID scanned=${scannedCount.get()} " +
                        "imported=${importedCount.get()} skipped=${skippedCount.get()} " +
                        "file=${currentName}"
                )
            } catch (t: Throwable) {
                Log.w(TAG, "notify failed id=$NOTIFICATION_ID", t)
            }
        }
    }

    private suspend fun runSync() {
        val result = try {
            syncAll()
        } catch (t: Throwable) {
            SyncResult(0, emptyList(), emptyList(), emptyList())
        }
        val content = getString(
            R.string.sync_done_content,
            result.scanned,
            result.imported.size,
            result.skipped.size
        )
        val finalNotification = buildResultNotification(content)
        withContext(Dispatchers.Main) {
            currentName = ""
            progressTotal = -1
            try {
                // 结束前强制发一次最终快照，确保通知不停在旧的扫描状态。
                // 先 notify，再尝试 startForeground；任一失败都不影响另一条通道。
                notificationManager.notify(NOTIFICATION_ID, finalNotification)
                Log.d(
                    TAG,
                    "final id=$NOTIFICATION_ID scanned=${result.scanned} " +
                        "imported=${result.imported.size} skipped=${result.skipped.size}"
                )
            } catch (t: Throwable) {
                Log.w(TAG, "final notify failed id=$NOTIFICATION_ID", t)
            }
            try {
                startForegroundCompat(finalNotification)
            } catch (t: Throwable) {
                Log.w(TAG, "final startForeground failed id=$NOTIFICATION_ID", t)
            }
            sendBroadcast(
                Intent(ACTION_SYNC_DONE)
                    .setPackage(packageName)
                    .putExtra(EXTRA_SCANNED, result.scanned)
                    .putExtra(EXTRA_FOUND_COUNT, result.scanned)
                    .putExtra(EXTRA_IMPORTED_COUNT, result.imported.size)
                    .putExtra(EXTRA_SKIPPED_COUNT, result.skipped.size)
                    .putStringArrayListExtra(
                        EXTRA_FOUND_LIST,
                        ArrayList(result.found.take(MAX_LIST_EXTRA))
                    )
                    .putStringArrayListExtra(
                        EXTRA_IMPORTED_LIST,
                        ArrayList(result.imported.take(MAX_LIST_EXTRA))
                    )
                    .putStringArrayListExtra(
                        EXTRA_SKIPPED_LIST,
                        ArrayList(result.skipped.take(MAX_LIST_EXTRA))
                    )
            )
            running = false
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(false)
                }
            } catch (ignored: Throwable) {
            }
            stopSelf()
        }
    }

    private fun syncAll(): SyncResult {
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val trees = knownTrees(prefs)
        val foundList = mutableListOf<String>()
        val importedList = mutableListOf<String>()
        val skippedList = mutableListOf<String>()
        if (trees.isEmpty()) {
            return SyncResult(0, foundList, importedList, skippedList)
        }
        val allBooks = BookRepository.all()
        val existing = allBooks.mapNotNull { it.sourceUri }.toSet()
        val missingByTitle = HashMap<String, String>()
        allBooks.filterNot { BookStorage.exists(this, it) }.forEach { book ->
            missingByTitle[book.sourceName.ifEmpty { book.title }.trim().lowercase()] = book.id
        }

        val seenUris = existing.toMutableSet()
        val seenNameSizes = HashSet<String>()
        allBooks.forEach { book ->
            if (book.sourceSize > 0L) {
                seenNameSizes.add(
                    dedupKey(book.sourceName.ifEmpty { book.title }, book.sourceSize)
                )
            }
        }
        val targetGroup = importTargetGroup(prefs)

        var scannedBase = 0
        trees.forEach { treeUri ->
            val base = scannedBase
            val found = scanFolder(treeUri) { count, name ->
                scannedCount.set(base + count)
                currentName = name
                updateProgress()
            }
            if (found == null) {
                skippedList.add((treeUri.lastPathSegment ?: treeUri.toString()) + "（无法读取文件夹）")
                skippedCount.set(skippedList.size)
                updateProgress(force = true)
            } else {
                scannedBase = base + found.size
                scannedCount.set(scannedBase)
                progressTotal = scannedBase
                currentName = ""
                updateProgress(force = true)

                // 逐条处理：每个文件处理后立即计数，通知按节流刷新。
                found.forEach itemLoop@ { item ->
                    currentName = item.displayPath
                    // 「发现」按本次扫描到的 ZIP 总数统计（含已在书架中的）。
                    foundList.add(item.displayPath)
                    val uriString = item.uri.toString()
                    if (uriString in seenUris) {
                        skippedList.add(item.displayPath + "（已导入）")
                        skippedCount.set(skippedList.size)
                        updateProgress()
                        return@itemLoop
                    }
                    val titleKey = item.name.substringBeforeLast('.').trim().lowercase()
                    val bookId = missingByTitle.remove(titleKey)
                    if (bookId != null) {
                        BookRepository.updateSource(bookId, uriString)
                        updateProgress()
                        return@itemLoop
                    }

                    val title = item.name.substringBeforeLast('.').trim()
                    val nameSizeKey = if (item.size > 0L) dedupKey(title, item.size) else null
                    if (nameSizeKey != null && nameSizeKey in seenNameSizes) {
                        skippedList.add(item.displayPath + "（重复）")
                        skippedCount.set(skippedList.size)
                        updateProgress()
                        return@itemLoop
                    }
                    try {
                        val book = BookImporter.import(
                            this,
                            item.uri,
                            item.name,
                            item.modified,
                            item.size
                        )
                        book.groupId = targetGroup
                        BookRepository.add(book)
                        importedList.add(item.displayPath)
                        importedCount.set(importedList.size)
                        seenUris.add(uriString)
                        if (item.size > 0L) {
                            seenNameSizes.add(
                                dedupKey(book.sourceName.ifEmpty { book.title }, item.size)
                            )
                        }
                    } catch (t: Throwable) {
                        // 详细原因只写日志；结果列表按失败原因分类显示（不是书本/压缩包损坏/无法读取/不支持的格式）。
                        Log.w(TAG, "更新目录导入失败：${item.displayPath}", t)
                        skippedList.add(
                            item.displayPath + "（导入失败：" +
                                importFailureReason(t) + "）"
                        )
                        skippedCount.set(skippedList.size)
                    }
                    updateProgress()
                }
            }
        }
        updateProgress(force = true)
        return SyncResult(scannedCount.get(), foundList, importedList, skippedList)
    }

    /** 导入失败原因：优先用数据层带分类的 ImportFailure，其余按异常类型兜底分类。 */
    private fun importFailureReason(t: Throwable): String {
        val res = when (ImportFailure.find(t)?.reason) {
            ImportFailure.Reason.NOT_BOOK -> R.string.import_reason_not_book
            ImportFailure.Reason.CORRUPT -> R.string.import_reason_corrupt
            ImportFailure.Reason.UNREADABLE -> R.string.import_reason_unreadable
            ImportFailure.Reason.UNSUPPORTED -> R.string.import_reason_unsupported
            null -> fallbackImportReason(t)
        }
        return getString(res)
    }

    private fun fallbackImportReason(t: Throwable): Int {
        var current: Throwable? = t
        var depth = 0
        while (current != null && depth++ < 8) {
            when (current) {
                is UnsupportedZipFeatureException -> return R.string.import_reason_unsupported
                is SecurityException, is FileNotFoundException -> return R.string.import_reason_unreadable
                is java.util.zip.ZipException, is EOFException -> return R.string.import_reason_corrupt
            }
            current = current.cause
        }
        return if (t is IOException) {
            R.string.import_reason_unreadable
        } else {
            R.string.import_reason_not_book
        }
    }

    private fun knownTrees(prefs: android.content.SharedPreferences): List<Uri> {
        val uris = LinkedHashSet<String>()
        prefs.getString(KEY_BOUND_TREE, null)?.takeIf { it.isNotEmpty() }?.let { uris.add(it) }
        prefs.getStringSet(KEY_TREES, emptySet())?.let { uris.addAll(it) }
        if (uris.isEmpty()) {
            contentResolver.persistedUriPermissions.forEach { permission ->
                if (permission.isReadPermission && DocumentsContract.isTreeUri(permission.uri)) {
                    uris.add(permission.uri.toString())
                }
            }
        }
        return uris.map { Uri.parse(it) }
    }

    private fun importTargetGroup(prefs: android.content.SharedPreferences): String {
        val current = prefs.getString(KEY_LAST_NORMAL_GROUP, null)
        if (!current.isNullOrEmpty() && GroupRepository.find(current) != null) return current
        return GroupRepository.DEFAULT_ID
    }

    /** 递归读取所选文件夹（含任意层级子文件夹）里的所有 .zip；失败返回 null。 */
    private fun scanFolder(
        treeUri: Uri,
        onFound: ((count: Int, name: String) -> Unit)? = null
    ): List<ImportItem>? {
        return try {
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (ignored: Throwable) {
            }
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE
            )
            val items = mutableListOf<ImportItem>()
            val visited = HashSet<String>()

            fun walk(documentId: String, relativeDir: String) {
                if (!visited.add(documentId)) return
                val childrenUri =
                    DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
                val children = mutableListOf<ChildEntry>()
                contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        children.add(
                            ChildEntry(
                                id,
                                name,
                                cursor.getString(2),
                                if (cursor.isNull(3)) 0L else cursor.getLong(3),
                                if (cursor.isNull(4)) 0L else cursor.getLong(4)
                            )
                        )
                    }
                }
                children.forEach { child ->
                    val relative = if (relativeDir.isEmpty()) {
                        child.name
                    } else {
                        "$relativeDir/${child.name}"
                    }
                    if (child.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (!shouldSkipDir(child.name)) walk(child.documentId, relative)
                    } else if (!child.name.startsWith(".") &&
                        isSupportedDocument(child.name)
                    ) {
                        items.add(
                            ImportItem(
                                child.name,
                                DocumentsContract.buildDocumentUriUsingTree(
                                    treeUri,
                                    child.documentId
                                ),
                                child.modified,
                                child.size,
                                relative
                            )
                        )
                        onFound?.invoke(items.size, relative)
                    }
                }
            }

            walk(DocumentsContract.getTreeDocumentId(treeUri), "")
            items.sortedBy { it.displayPath.lowercase() }
        } catch (t: Throwable) {
            null
        }
    }

    private fun shouldSkipDir(name: String): Boolean {
        val lower = name.lowercase()
        return name.startsWith(".") ||
            lower == "__macosx" ||
            lower == "\$recycle.bin" ||
            lower == "system volume information"
    }

    private fun isSupportedDocument(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".zip") || lower.endsWith(".epub") || lower.endsWith(".txt")
    }

    private fun dedupKey(title: String, size: Long): String =
        title.trim().lowercase() + "|" + size
}
