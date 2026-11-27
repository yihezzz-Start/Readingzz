package com.localcomic.reader.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.localcomic.reader.databinding.ItemChapterBinding

class ChapterAdapter(
    private val titles: List<String>,
    private val onOpen: (Int) -> Unit
) : RecyclerView.Adapter<ChapterAdapter.Holder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(
            ItemChapterBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )
    }

    override fun getItemCount(): Int = titles.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.binding.chapterName.text = titles[position]
        holder.binding.root.setOnClickListener { onOpen(position) }
    }

    class Holder(val binding: ItemChapterBinding) : RecyclerView.ViewHolder(binding.root)
}
