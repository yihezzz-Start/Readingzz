package com.localcomic.reader.ui

import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.localcomic.reader.data.EbookSettingsStore
import com.localcomic.reader.databinding.ItemEbookParagraphBinding

data class EbookParagraph(
    val text: String,
    val startOffset: Int,
    val heading: Boolean,
    val separator: Boolean = false
)

/** 按段落渲染的纯文本列表，样式变化时整体刷新即可实时生效。 */
class EbookAdapter(
    private val style: () -> EbookSettingsStore.Style
) : RecyclerView.Adapter<EbookAdapter.Holder>() {

    private val items = mutableListOf<EbookParagraph>()
    private var highlight: String? = null

    fun submit(paragraphs: List<EbookParagraph>) {
        items.clear()
        items.addAll(paragraphs)
        notifyDataSetChanged()
    }

    /** 搜索正文命中后高亮关键词，传 null 取消高亮。 */
    fun setHighlight(query: String?) {
        val normalized = query?.takeIf { it.isNotBlank() }
        if (normalized == highlight) return
        highlight = normalized
        notifyDataSetChanged()
    }

    fun refreshStyle() {
        notifyDataSetChanged()
    }

    fun startOffset(position: Int): Int =
        items.getOrNull(position)?.startOffset ?: 0

    /** 段落渲染时在正文前补的缩进字符数（"　　"），标题/分隔符不加。 */
    fun prefixLength(position: Int): Int {
        val item = items.getOrNull(position) ?: return 0
        return if (item.heading || item.separator) 0 else 2
    }

    /** 段落内第 lineStart 个显示字符对应的正文偏移，用于滚动时精确记录位置。 */
    fun offsetAtLine(position: Int, lineStart: Int): Int {
        val item = items.getOrNull(position) ?: return 0
        val raw = lineStart - prefixLength(position)
        return item.startOffset + raw.coerceAtLeast(0)
    }

    fun positionForOffset(offset: Int): Int {
        if (items.isEmpty()) return 0
        var low = 0
        var high = items.size - 1
        var result = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (items[mid].startOffset <= offset) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemEbookParagraphBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return Holder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], style())
    }

    inner class Holder(private val binding: ItemEbookParagraphBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: EbookParagraph, style: EbookSettingsStore.Style) {
            val density = binding.root.resources.displayMetrics.density
            binding.paragraphText.apply {
                val display = when {
                    item.heading || item.separator -> item.text
                    else -> "　　${item.text}"
                }
                text = highlight(display, highlight)
                setTextColor(style.textColor)
                // 标题比正文大 4sp（Legado titleSize 默认值），分隔符保持正文字号。
                textSize = if (item.heading) style.fontSizeSp + 4f else style.fontSizeSp
                letterSpacing = style.letterSpacingEm
                setLineSpacing(0f, style.lineSpacing)
                gravity = if (item.separator) Gravity.CENTER_HORIZONTAL else Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // 两端对齐：与 EPUB 的 text-align: justify 保持一致。
                    justificationMode = if (item.heading || item.separator) {
                        Layout.JUSTIFICATION_MODE_NONE
                    } else {
                        Layout.JUSTIFICATION_MODE_INTER_WORD
                    }
                }
                typeface = if (item.heading) {
                    Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                } else {
                    weightTypeface(style.fontWeight)
                }
                val top = if (item.heading) (12 * density).toInt() else 0
                val bottom = (style.paragraphSpacingDp * density).toInt()
                setPadding(0, top, 0, bottom)
            }
        }
    }

    /** 粗 / 中 / 细三档字重，与分页模式保持同一套观感：700 > 500 > 300。 */
    private fun weightTypeface(weight: Int): Typeface = when (weight) {
        EbookSettingsStore.WEIGHT_BOLD -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Typeface.create(Typeface.SANS_SERIF, 700, false)
            } else {
                Typeface.DEFAULT_BOLD
            }
        }

        EbookSettingsStore.WEIGHT_MEDIUM -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                Typeface.create(Typeface.SANS_SERIF, 500, false)
            } else {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        }

        else -> Typeface.create("sans-serif-light", Typeface.NORMAL)
    }

    private fun highlight(text: String, query: String?): CharSequence {
        if (query.isNullOrEmpty()) return text
        val spannable = SpannableString(text)
        var from = 0
        while (from <= text.length - query.length) {
            val index = text.indexOf(query, from, ignoreCase = true)
            if (index < 0) break
            spannable.setSpan(
                BackgroundColorSpan(0x66FFC107),
                index,
                index + query.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            from = index + query.length
        }
        return spannable
    }
}
