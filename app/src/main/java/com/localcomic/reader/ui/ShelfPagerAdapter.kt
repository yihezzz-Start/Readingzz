package com.localcomic.reader.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.localcomic.reader.R
import com.localcomic.reader.data.Book
import com.localcomic.reader.data.GroupRepository

/**
 * 分组横向分页：每个分组的书架是独立的一页，
 * 页内垂直滚动位置由外部回调记录与恢复。
 */
class ShelfPagerAdapter(
    private val onClick: (Book) -> Unit,
    private val onLongClick: (Book, View) -> Unit,
    private val onPageReady: (groupId: String, recycler: RecyclerView) -> Unit,
    private val onScrollPosition: (groupId: String, position: Int, offset: Int) -> Unit
) : RecyclerView.Adapter<ShelfPagerAdapter.PageHolder>() {

    var groupIds: List<String> = emptyList()
        private set

    private var books: Map<String, List<Book>> = emptyMap()
    private var unavailable: Set<String> = emptySet()
    private var listMode = false
    private var columns = 3

    /** 返回分组列表是否发生变化（变化时需要重建页面并同步当前页）。 */
    fun submit(
        groups: List<String>,
        booksByGroup: Map<String, List<Book>>,
        unavailableIds: Set<String>,
        listMode: Boolean,
        columns: Int
    ): Boolean {
        val groupsChanged = groups != groupIds
        groupIds = groups
        books = booksByGroup
        unavailable = unavailableIds
        this.listMode = listMode
        this.columns = columns
        if (groupsChanged) {
            notifyDataSetChanged()
        } else {
            for (index in groupIds.indices) {
                findHolder(index)?.bind(groupIds[index], restore = false)
            }
        }
        return groupsChanged
    }

    fun setUnavailable(ids: Set<String>) {
        unavailable = ids
        for (index in groupIds.indices) {
            findHolder(index)?.bookAdapter?.setUnavailable(ids)
        }
    }

    fun setViewMode(list: Boolean, columnCount: Int) {
        if (listMode == list && columns == columnCount) return
        listMode = list
        columns = columnCount
        for (index in groupIds.indices) {
            findHolder(index)?.applyMode(restoreScroll = true)
        }
    }

    private fun findHolder(index: Int): PageHolder? =
        if (index in groupIds.indices) {
            recyclerView?.findViewHolderForAdapterPosition(index) as? PageHolder
        } else {
            null
        }

    private var recyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        this.recyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        this.recyclerView = null
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun getItemCount(): Int = groupIds.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
        val context = parent.context
        val container = FrameLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.MATCH_PARENT
            )
        }
        val recycler = RecyclerView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            clipToPadding = false
            setPadding(context.dp(6), context.dp(4), context.dp(6), context.dp(16))
            setHasFixedSize(true)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val empty = TextView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            gravity = Gravity.CENTER
            setPadding(context.dp(24), 0, context.dp(24), 0)
            setLineSpacing(context.dp(6).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            textSize = 15f
            visibility = View.GONE
        }
        container.addView(recycler)
        container.addView(empty)
        return PageHolder(container, recycler, empty)
    }

    override fun onBindViewHolder(holder: PageHolder, position: Int) {
        holder.bind(groupIds[position], restore = true)
    }

    inner class PageHolder(
        container: FrameLayout,
        private val recycler: RecyclerView,
        private val emptyView: TextView
    ) : RecyclerView.ViewHolder(container) {

        val bookAdapter = BookAdapter(onClick, onLongClick)
        private var boundGroup: String? = null
        private var appliedListMode = false
        private var appliedColumns = 3
        private var modeApplied = false

        init {
            recycler.adapter = bookAdapter
            recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy == 0) return
                    val groupId = boundGroup ?: return
                    val manager = rv.layoutManager as? LinearLayoutManager ?: return
                    val position = manager.findFirstVisibleItemPosition()
                    if (position == RecyclerView.NO_POSITION) return
                    val offset = (manager.findViewByPosition(position)?.top ?: 0) - rv.paddingTop
                    onScrollPosition(groupId, position, offset)
                }
            })
        }

        fun bind(groupId: String, restore: Boolean) {
            val modeChanged = !modeApplied ||
                appliedListMode != listMode ||
                appliedColumns != columns
            if (modeChanged) applyMode(restoreScroll = false)
            bookAdapter.setListMode(listMode)
            bookAdapter.setUnavailable(unavailable)
            val list = books[groupId] ?: emptyList()
            bookAdapter.submit(list)
            emptyView.text = if (groupId == GroupRepository.DEFAULT_ID) {
                emptyView.context.getString(R.string.empty_library)
            } else {
                emptyView.context.getString(R.string.empty_shelf)
            }
            emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            val newGroup = boundGroup != groupId
            boundGroup = groupId
            if (restore && (newGroup || modeChanged)) {
                onPageReady(groupId, recycler)
            }
        }

        fun applyMode(restoreScroll: Boolean) {
            appliedListMode = listMode
            appliedColumns = columns
            modeApplied = true
            recycler.layoutManager = if (listMode) {
                LinearLayoutManager(recycler.context)
            } else {
                GridLayoutManager(recycler.context, columns)
            }
            bookAdapter.setListMode(listMode)
            if (restoreScroll) {
                boundGroup?.let { onPageReady(it, recycler) }
            }
        }
    }

    private fun Context.dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()
}
