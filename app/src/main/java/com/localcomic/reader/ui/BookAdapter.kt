package com.localcomic.reader.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.localcomic.reader.R
import com.localcomic.reader.data.Book
import com.localcomic.reader.databinding.ItemBookBinding
import com.localcomic.reader.databinding.ItemBookListBinding
import java.util.concurrent.Executors

class BookAdapter(
    private val onClick: (Book) -> Unit,
    private val onLongClick: (Book, View) -> Unit
) : RecyclerView.Adapter<BookAdapter.BaseHolder>() {

    private var items: List<Book> = emptyList()
    private var unavailable: Set<String> = emptySet()
    private var listMode = false
    private val coverCache = LruCache<String, Bitmap>(24)
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun submit(books: List<Book>) {
        items = books
        notifyDataSetChanged()
    }

    /** 原 zip 已丢失/无权限的书籍 id 集合，显示灰色占位与提示。 */
    fun setUnavailable(ids: Set<String>) {
        if (ids == unavailable) return
        unavailable = ids
        notifyDataSetChanged()
    }

    fun setListMode(value: Boolean) {
        if (value == listMode) return
        listMode = value
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = if (listMode) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BaseHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 1) {
            ListHolder(ItemBookListBinding.inflate(inflater, parent, false))
        } else {
            Holder(ItemBookBinding.inflate(inflater, parent, false))
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: BaseHolder, position: Int) {
        holder.bind(items[position])
    }

    private fun bindViews(
        cover: ImageView,
        title: TextView,
        progress: TextView,
        badge: ImageView,
        root: View,
        book: Book
    ) {
        val context = root.context
        title.text = book.title
        badge.visibility = if (book.favorite) View.VISIBLE else View.GONE
        root.setOnClickListener { onClick(book) }
        root.setOnLongClickListener {
            onLongClick(book, root)
            true
        }

        if (unavailable.contains(book.id)) {
            cover.tag = null
            cover.setImageDrawable(null)
            cover.setBackgroundColor(ContextCompat.getColor(context, R.color.cover_missing))
            progress.setTextColor(ContextCompat.getColor(context, R.color.warning))
            progress.text = context.getString(R.string.file_missing_badge)
            return
        }

        cover.setBackgroundColor(ContextCompat.getColor(context, R.color.cover_placeholder))
        progress.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        progress.text = if (book.isEbook) {
            val percent = (book.lastPage / 10).coerceIn(0, 100)
            if (percent <= 0) {
                context.getString(R.string.unread)
            } else {
                context.getString(R.string.read_percent, percent)
            }
        } else if (book.lastPage <= 0 || book.pageCount <= 0) {
            context.getString(R.string.unread)
        } else {
            context.getString(
                R.string.read_progress,
                (book.lastPage + 1).coerceAtMost(book.pageCount),
                book.pageCount
            )
        }

        if (book.fileMissing) {
            // 切到外部存储时原文件未匹配到：私有副本仍可用，这里只做提示。
            progress.text = progress.text.toString() +
                context.getString(R.string.storage_missing_suffix)
            progress.setTextColor(ContextCompat.getColor(context, R.color.warning))
        }

        val path = book.customCoverPath ?: book.coverPath
        cover.tag = path
        val cached = path?.let { coverCache.get(it) }
        if (cached != null) {
            cover.setImageBitmap(cached)
            return
        }
        cover.setImageDrawable(null)
        if (path != null) {
            executor.execute {
                val bitmap = decodeCover(path)
                mainHandler.post {
                    if (bitmap != null) {
                        coverCache.put(path, bitmap)
                        if (cover.tag == path) {
                            cover.setImageBitmap(bitmap)
                        }
                    }
                }
            }
        } else if (book.bookType == Book.TYPE_TXT && book.title.isNotBlank()) {
            // 没有封面的 TXT 用书名生成文字封面，避免灰色占位。
            val key = "text:${book.title}"
            cover.tag = key
            val cachedText = coverCache.get(key)
            if (cachedText != null) {
                cover.setImageBitmap(cachedText)
                return
            }
            executor.execute {
                val bitmap = TextCoverRenderer.render(book.title, "TXT")
                mainHandler.post {
                    coverCache.put(key, bitmap)
                    if (cover.tag == key) cover.setImageBitmap(bitmap)
                }
            }
        }
    }

    abstract class BaseHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        abstract fun bind(book: Book)
    }

    inner class Holder(private val binding: ItemBookBinding) : BaseHolder(binding.root) {
        override fun bind(book: Book) {
            bindViews(
                binding.coverImage,
                binding.bookTitle,
                binding.bookProgress,
                binding.favoriteBadge,
                binding.root,
                book
            )
        }
    }

    inner class ListHolder(private val binding: ItemBookListBinding) : BaseHolder(binding.root) {
        override fun bind(book: Book) {
            bindViews(
                binding.coverImage,
                binding.bookTitle,
                binding.bookProgress,
                binding.favoriteBadge,
                binding.root,
                book
            )
        }
    }

    private fun decodeCover(path: String): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                null
            } else {
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 360 && sample < 8) {
                    sample *= 2
                }
                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(path, options)
            }
        } catch (t: Throwable) {
            null
        }
    }
}
