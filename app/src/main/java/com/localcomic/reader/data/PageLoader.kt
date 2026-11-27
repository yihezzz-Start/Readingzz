package com.localcomic.reader.data

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors

/**
 * 页面图片的异步加载 + 内存缓存（按字节数计算缓存大小）。
 */
class PageLoader(
    private val archive: ComicArchive,
    private val targetWidth: Int,
    maxCacheBytes: Int
) {

    private val cache = object : LruCache<Int, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.allocationByteCount
    }

    private val executor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val waiting = HashMap<Int, MutableList<(Bitmap?) -> Unit>>()

    fun cached(index: Int): Bitmap? = cache.get(index)

    fun load(index: Int, callback: (Bitmap?) -> Unit) {
        cache.get(index)?.let {
            callback(it)
            return
        }
        synchronized(waiting) {
            val list = waiting[index]
            if (list != null) {
                list.add(callback)
                return
            }
            waiting[index] = mutableListOf(callback)
        }
        executor.execute {
            val bitmap = try {
                archive.decodePage(index, targetWidth)
            } catch (t: Throwable) {
                null
            }
            mainHandler.post {
                val callbacks = synchronized(waiting) { waiting.remove(index) }
                if (bitmap != null) cache.put(index, bitmap)
                callbacks?.forEach { it(bitmap) }
            }
        }
    }

    fun shutdown() {
        executor.shutdownNow()
        cache.evictAll()
    }
}
