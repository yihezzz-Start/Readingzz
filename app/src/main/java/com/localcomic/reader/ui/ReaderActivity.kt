package com.localcomic.reader.ui

import android.app.Dialog
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.SystemClock
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.localcomic.reader.R
import com.localcomic.reader.data.Book
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.ComicArchive
import com.localcomic.reader.data.PageLoader
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.databinding.ActivityReaderBinding
import com.localcomic.reader.databinding.DialogBookmarksBinding
import com.localcomic.reader.databinding.DialogCatalogBinding

class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_BOOK_ID = "extra_book_id"
        const val EXTRA_START_PAGE = "extra_start_page"
    }

    private lateinit var binding: ActivityReaderBinding
    private lateinit var archive: ComicArchive
    private lateinit var loader: PageLoader
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var book: Book

    private var currentPage = 0
    private var overlaysVisible = true

    /** 本次阅读会话开始时间（elapsedRealtime），0 表示未在计时。 */
    private var readingStartedAt = 0L
    private var activeDialog: Dialog? = null
    private lateinit var screenOnKeeper: ScreenOnKeeper

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        screenOnKeeper = ScreenOnKeeper(this)
        hideSystemBars()
        applyReaderTheme()

        val bookId = intent.getStringExtra(EXTRA_BOOK_ID)
        val found = bookId?.let { BookRepository.find(it) }
        if (found == null) {
            Toast.makeText(this, R.string.book_not_found, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        book = found

        archive = try {
            ComicArchive.open(this, book)
        } catch (e: Exception) {
            Toast.makeText(
                this,
                getString(
                    R.string.open_failed,
                    e.message ?: getString(R.string.file_missing)
                ),
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }

        if (archive.pageCount == 0) {
            Toast.makeText(this, R.string.no_images, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        val screenWidth = resources.displayMetrics.widthPixels
        val maxCacheBytes =
            (Runtime.getRuntime().maxMemory() / 6).coerceAtMost(96L * 1024 * 1024).toInt()
        loader = PageLoader(archive, minOf(screenWidth, 1440), maxCacheBytes)

        val manager = LinearLayoutManager(this)
        layoutManager = manager
        binding.pageList.layoutManager = manager
        binding.pageList.itemAnimator = null
        binding.pageList.setItemViewCacheSize(4)
        binding.pageList.adapter = PageAdapter(
            pageCount = archive.pageCount,
            ratios = book.pageRatios,
            loader = loader
        )
        // 在 RecyclerView 层统一识别单击，避免图片子视图/缩放容器吞掉点击导致工具栏收不起来。
        val tapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (isCenterTap(binding.pageList, e.rawX, e.rawY)) {
                    toggleOverlays()
                    return true
                }
                return false
            }
        })
        binding.pageList.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                tapDetector.onTouchEvent(e)
                return false
            }
        })
        binding.pageList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                binding.zoomContainer.onContentScrolled()
                if (dy != 0) syncCurrentPage()
            }
        })

        binding.readerTitle.text = book.title
        binding.btnBack.setOnClickListener { finish() }
        binding.btnBookmark.setOnClickListener { toggleBookmark() }
        binding.btnCatalog.setOnClickListener { showCatalog() }
        binding.btnBookmarkList.setOnClickListener { showBookmarks() }

        val startPage = intent.getIntExtra(EXTRA_START_PAGE, book.lastPage)
            .coerceIn(0, archive.pageCount - 1)
        currentPage = startPage
        updateChrome()
        binding.pageList.post {
            layoutManager.scrollToPositionWithOffset(startPage, 0)
            updateChrome()
        }
    }

    override fun onResume() {
        super.onResume()
        screenOnKeeper.onResume()
        if (::book.isInitialized) {
            readingStartedAt = SystemClock.elapsedRealtime()
        }
        // 从目录/书签弹窗回来后重新进入沉浸状态，避免系统栏在顶部留下色条。
        applyImmersiveMode()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        screenOnKeeper.onInteraction()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::binding.isInitialized) applyImmersiveMode()
    }

    override fun onPause() {
        super.onPause()
        screenOnKeeper.onPause()
        flushReadingTime()
        saveProgress()
    }

    override fun onDestroy() {
        screenOnKeeper.release()
        flushReadingTime()
        if (::loader.isInitialized) loader.shutdown()
        if (::archive.isInitialized) archive.close()
        super.onDestroy()
    }

    /** 把本次会话的阅读耗时累加并持久化，随后停止计时。 */
    private fun flushReadingTime() {
        if (readingStartedAt <= 0L) return
        val elapsed = SystemClock.elapsedRealtime() - readingStartedAt
        readingStartedAt = 0L
        if (::book.isInitialized && elapsed > 0L) {
            BookRepository.addReadDuration(book.id, elapsed)
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 状态栏/导航栏全透明，避免与漫画背景之间出现色块或黑带。
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        // 允许内容延伸进刘海/挖孔区域，否则顶部会被系统留出一条黑边。
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            // 关闭系统栏对比度强制着色（部分机型会给导航栏/状态栏加半透明底）。
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        // 工具栏自身吸收系统栏 inset，正文/图片始终铺满整屏。
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.setPadding(dp(4), dp(4) + bars.top, dp(4), dp(4))
            binding.bottomBar.setPadding(dp(12), 0, dp(4), dp(4) + bars.bottom)
            insets
        }
        applyImmersiveMode()
        refreshSystemBarAppearance()
    }

    private fun applyImmersiveMode() {
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /** 系统栏被临时呼出后图标应为浅色，与漫画黑底一致。 */
    private fun refreshSystemBarAppearance() {
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun syncCurrentPage() {
        val first = layoutManager.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION || first == currentPage) return
        currentPage = first
        updateChrome()
    }

    private fun updateChrome() {
        if (!::archive.isInitialized) return
        binding.pageIndicator.text =
            getString(R.string.page_indicator, currentPage + 1, archive.pageCount)
        val marked = book.bookmarks.contains(currentPage)
        binding.btnBookmark.setImageResource(
            if (marked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark
        )
        binding.btnBookmark.contentDescription =
            getString(if (marked) R.string.remove_bookmark else R.string.add_bookmark)
    }

    private fun toggleOverlays() {
        overlaysVisible = !overlaysVisible
        val bars = listOf(binding.topBar, binding.bottomBar)
        bars.forEach { bar ->
            bar.animate().cancel()
            if (overlaysVisible) {
                bar.isVisible = true
                bar.alpha = 0f
                bar.animate().alpha(1f).setDuration(180L).start()
            } else {
                bar.animate().alpha(0f).setDuration(180L).withEndAction {
                    bar.isVisible = false
                }.start()
            }
        }
    }

    /** 只有点击画面中央区域才切换工具栏，避免误触。 */
    private fun isCenterTap(view: View, x: Float, y: Float): Boolean {
        val metrics = resources.displayMetrics
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return false
        return x in metrics.widthPixels * 0.2f..metrics.widthPixels * 0.8f &&
            y in metrics.heightPixels * 0.15f..metrics.heightPixels * 0.85f
    }

    private fun toggleBookmark() {
        val marked = BookRepository.toggleBookmark(book.id, currentPage)
        updateChrome()
        Toast.makeText(
            this,
            if (marked) R.string.bookmark_added else R.string.bookmark_removed,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun saveProgress() {
        if (::book.isInitialized) {
            BookRepository.updateProgress(book.id, currentPage)
        }
    }

    private fun jumpToPage(page: Int) {
        val target = page.coerceIn(0, archive.pageCount - 1)
        currentPage = target
        layoutManager.scrollToPositionWithOffset(target, 0)
        updateChrome()
        saveProgress()
    }

    private fun showCatalog() {
        val dialogBinding = DialogCatalogBinding.inflate(layoutInflater)
        dialogBinding.catalogTitle.text = getString(R.string.catalog_title, archive.pageCount)

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(dialogBinding.root)

        val grid = dialogBinding.pageList
        grid.layoutManager = GridLayoutManager(this, 5)
        grid.layoutParams = grid.layoutParams.apply {
            height = (resources.displayMetrics.heightPixels * 0.6f).toInt()
        }
        grid.adapter = CatalogAdapter(archive.pageCount, currentPage) { page ->
            jumpToPage(page)
            dialog.dismiss()
        }

        applyDialogWindow(dialog)
        showManagedDialog(dialog)
        grid.post { grid.scrollToPosition(currentPage) }
    }

    private fun showBookmarks() {
        val dialogBinding = DialogBookmarksBinding.inflate(layoutInflater)
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(dialogBinding.root)

        val marks = book.bookmarks.sorted().toMutableList()
        val list = dialogBinding.bookmarkList
        val empty = dialogBinding.bookmarkEmpty
        list.layoutManager = LinearLayoutManager(this)
        list.layoutParams = list.layoutParams.apply {
            height = (resources.displayMetrics.heightPixels * 0.5f).toInt()
        }

        lateinit var marksAdapter: BookmarkAdapter
        marksAdapter = BookmarkAdapter(
            items = marks,
            onOpen = { page ->
                jumpToPage(page)
                dialog.dismiss()
            },
            onDelete = { page ->
                BookRepository.toggleBookmark(book.id, page)
                val index = marks.indexOf(page)
                if (index >= 0) {
                    marks.removeAt(index)
                    marksAdapter.notifyItemRemoved(index)
                }
                empty.isVisible = marks.isEmpty()
                list.isVisible = marks.isNotEmpty()
                updateChrome()
            }
        )
        list.adapter = marksAdapter
        empty.isVisible = marks.isEmpty()
        list.isVisible = marks.isNotEmpty()

        applyDialogWindow(dialog)
        showManagedDialog(dialog)
    }

    private fun showManagedDialog(dialog: Dialog) {
        val previous = activeDialog
        if (previous != null && previous !== dialog && previous.isShowing) previous.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
        }
        dialog.show()
    }

    /**
     * 在显示前固定弹窗尺寸并只使用淡入淡出，避免出现后再次改尺寸导致的抖动/偏移。
     */
    private fun applyDialogWindow(dialog: Dialog) {
        val width = minOf(
            resources.displayMetrics.widthPixels - dp(32),
            dp(560)
        ).coerceAtLeast(dp(240))
        dialog.window?.apply {
            setBackgroundDrawableResource(R.drawable.bg_dialog)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            setWindowAnimations(R.style.Animation_Dialog_Fade)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 阅读页顶/底栏跟随「操作栏颜色」，强调色始终跟随主色调。 */
    private fun applyReaderTheme() {
        val toolbarCustom = ThemeStore.isToolbarCustom(this)
        val toolbar = ThemeStore.toolbar(this)
        val contrast = ThemeStore.contrastColor(toolbar)

        if (toolbarCustom) {
            binding.topBar.setBackgroundColor(toolbar)
            binding.bottomBar.setBackgroundColor(toolbar)
            binding.readerTitle.setTextColor(contrast)
            binding.pageIndicator.setTextColor(contrast)
            binding.btnBack.imageTintList = ColorStateList.valueOf(contrast)
            binding.btnBookmark.imageTintList = ColorStateList.valueOf(contrast)
        }
        // 底栏「目录」「书签」用白字：默认深色浮层上更清晰，浅色自定义栏上退回对比色。
        val barText = if (toolbarCustom && ThemeStore.isLight(toolbar)) contrast else 0xFFFFFFFF.toInt()
        binding.btnCatalog.setTextColor(barText)
        binding.btnBookmarkList.setTextColor(barText)
        binding.btnCatalog.compoundDrawableTintList = ColorStateList.valueOf(barText)
        binding.btnBookmarkList.compoundDrawableTintList = ColorStateList.valueOf(barText)
    }
}
