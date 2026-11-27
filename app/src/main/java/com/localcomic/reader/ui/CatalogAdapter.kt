package com.localcomic.reader.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.localcomic.reader.R
import com.localcomic.reader.databinding.ItemCatalogPageBinding

/**
 * 目录：页码宫格，当前页高亮。
 */
class CatalogAdapter(
    private val pageCount: Int,
    private val selected: Int,
    private val onPick: (Int) -> Unit
) : RecyclerView.Adapter<CatalogAdapter.Holder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemCatalogPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun getItemCount(): Int = pageCount

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(position)
    }

    inner class Holder(private val binding: ItemCatalogPageBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(position: Int) {
            val context: Context = binding.root.context
            binding.pageNumber.text = (position + 1).toString()
            val isSelected = position == selected
            binding.pageNumber.setBackgroundResource(
                if (isSelected) R.drawable.bg_page_selected else R.drawable.bg_page_normal
            )
            binding.pageNumber.setTextColor(
                ContextCompat.getColor(
                    context,
                    if (isSelected) R.color.white else R.color.text_primary
                )
            )
            binding.root.setOnClickListener { onPick(position) }
        }
    }
}
