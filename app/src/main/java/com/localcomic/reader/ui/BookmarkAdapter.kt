package com.localcomic.reader.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.localcomic.reader.R
import com.localcomic.reader.databinding.ItemBookmarkBinding

class BookmarkAdapter(
    private val items: MutableList<Int>,
    private val onOpen: (Int) -> Unit,
    private val onDelete: (Int) -> Unit,
    private val label: ((Int) -> String)? = null
) : RecyclerView.Adapter<BookmarkAdapter.Holder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemBookmarkBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(private val binding: ItemBookmarkBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(page: Int) {
            binding.bookmarkPage.text = label?.invoke(page)
                ?: binding.root.context.getString(R.string.bookmark_page, page + 1)
            binding.root.setOnClickListener { onOpen(page) }
            binding.deleteBookmark.setOnClickListener { onDelete(page) }
        }
    }
}
