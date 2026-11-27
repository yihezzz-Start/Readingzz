package com.localcomic.reader.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.localcomic.reader.data.PageLoader
import com.localcomic.reader.databinding.ItemPageBinding

/**
 * 竖向连续阅读的页面列表：每页宽高比按原始图片计算，页面之间无间距，首尾拼接。
 */
class PageAdapter(
    private val pageCount: Int,
    private val ratios: FloatArray,
    private val loader: PageLoader
) : RecyclerView.Adapter<PageAdapter.Holder>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun getItemCount(): Int = pageCount

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(position)
    }

    inner class Holder(private val binding: ItemPageBinding) : RecyclerView.ViewHolder(binding.root) {

        fun bind(position: Int) {
            val width = binding.root.resources.displayMetrics.widthPixels.coerceAtLeast(1)
            var ratio = ratios.getOrElse(position) { 0f }
            if (ratio < 0.05f) ratio = 1.4f
            val height = (width * ratio).toInt().coerceAtLeast(1)

            val params = binding.root.layoutParams
            if (params == null) {
                binding.root.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    height
                )
            } else if (params.height != height) {
                params.width = ViewGroup.LayoutParams.MATCH_PARENT
                params.height = height
                binding.root.layoutParams = params
            }

            binding.pageImage.tag = position
            val cached = loader.cached(position)
            if (cached != null) {
                binding.pageImage.setImageBitmap(cached)
                binding.pageProgress.visibility = View.GONE
                binding.pageError.visibility = View.GONE
                return
            }

            binding.pageImage.setImageDrawable(null)
            binding.pageProgress.visibility = View.VISIBLE
            binding.pageError.visibility = View.GONE
            loader.load(position) { bitmap ->
                if (binding.pageImage.tag != position) return@load
                binding.pageProgress.visibility = View.GONE
                if (bitmap != null) {
                    binding.pageImage.setImageBitmap(bitmap)
                    binding.pageError.visibility = View.GONE
                } else {
                    binding.pageError.visibility = View.VISIBLE
                }
            }
        }
    }
}
