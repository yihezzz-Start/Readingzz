package com.localcomic.reader.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AlignmentSpan
import android.text.style.BackgroundColorSpan
import android.text.style.LineHeightSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.localcomic.reader.R
import com.localcomic.reader.data.Book
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.EbookContent
import com.localcomic.reader.data.EbookEditor
import com.localcomic.reader.data.EbookParser
import com.localcomic.reader.data.EbookSettingsStore
import com.localcomic.reader.data.EpubPageCountCache
import com.localcomic.reader.data.EpubWebRenderer
import com.localcomic.reader.data.PageTurnStore
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.data.WebBook
import com.localcomic.reader.databinding.ActivityEbookReaderBinding
import com.localcomic.reader.databinding.DialogEbookSettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 电子书阅读页：
 * - EPUB 用 WebView 渲染原书 HTML，保留标题/段落/图片与基本版式；
 * - TXT 用段落列表渲染；
 * - 两者共用目录、书签、百分比进度、阅读时长与阅读设置。
 */
class EbookReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEbookReaderBinding
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var adapter: EbookAdapter
    private lateinit var book: Book

    private var content: EbookContent? = null
    private var webBook: WebBook? = null
    private var style = EbookSettingsStore.Style()
    private var currentProgress = 0 // 0..1000，电子书统一按百分比
    private var startValue = 0
    /** TXT 精确起点（字符偏移）。千分比在长篇里精度不足，重开时会落到开头。 */
    private var txtRestoreOffset = -1
    private var totalChars = 0
    private var isEpub = false
    private var restoring = true
    private var barsVisible = true
    private var readingStartedAt = 0L
    private var activeDialog: Dialog? = null
    private lateinit var screenOnKeeper: ScreenOnKeeper
    private var topInset = 0
    private var bottomInset = 0
    /** 首次 inset 分发只负责落尺寸，不触发分页重排（避免开书首帧后再重排一次）。 */
    private var insetsApplied = false

    private var pageMode = PageTurnStore.SCROLL
    private val paged: Boolean get() = pageMode != PageTurnStore.SCROLL
    private var pageIndex = 0
    private var pageCount = 1
    private var txtSpec: TxtSpec? = null
    private var txtNextSpec: TxtSpec? = null
    private var txtPrevSpec: TxtSpec? = null
    private val txtSpecCache = HashMap<Int, TxtSpec>()
    /** 已知的规范页起点 -> 页：由某个锚点顺序推进得到，用于向前翻时精确回推上一页。 */
    private val txtChain = java.util.TreeMap<Int, TxtSpec>()
    private val txtBitmapCache = HashMap<Int, Bitmap>()
    private val txtBitmapRanks = HashMap<Int, Int>()
    private var txtPageJob: Job? = null
    private var pagedGeneration = 0
    private var paragraphStarts: IntArray = IntArray(0)
    private var txtPaging = false
    private var lastAppliedStyle: EbookSettingsStore.Style? = null
    private var pagedHighlight: String? = null
    private var pageAnimating = false
    private var pageTouchReady = false
    private var epubPageCount = 1
    /** 页数缓存：最近一次写入的排版指纹，避免每轮测量都重复落盘。 */
    private var lastSavedPageFingerprint: String? = null
    /** 首屏是否已经展示；图片未解码完时先等，避免封面按自然尺寸被抓进位图。 */
    private var epubInitialShown = false
    private var epubShownPendingImages = false
    /** 页数为 1 时，用户尝试翻页会触发一次节流重测。 */
    private var lastEpubCountCheck = 0L
    /** 进书耗时统计：从拿到书籍到首屏可翻页，用于量化打开速度。 */
    private var openStartedAt = 0L

    private val saveHandler = Handler(Looper.getMainLooper())
    private val saveRunnable = Runnable { persistProgress() }

    private val catalogLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        when (data.getStringExtra(EbookCatalogActivity.EXTRA_TYPE)) {
            EbookCatalogActivity.TYPE_CHAPTER -> openChapter(
                data.getIntExtra(EbookCatalogActivity.EXTRA_INDEX, -1),
                data.getIntExtra(EbookCatalogActivity.EXTRA_OFFSET, -1)
            )

            EbookCatalogActivity.TYPE_PROGRESS -> jumpToSearchResult(
                data.getIntExtra(EbookCatalogActivity.EXTRA_PROGRESS, 0),
                data.getStringExtra(EbookCatalogActivity.EXTRA_QUERY),
                data.getIntExtra(EbookCatalogActivity.EXTRA_HIT_INDEX, -1)
            )
        }
    }

    private val editLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) reloadBody()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 先关闭系统栏占位再挂内容：让 inset 在第一帧布局前就分发下来，
        // 避免工具栏先按 56dp/64dp 画一帧、再被 inset 撑高，出现"开书抖一下"。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityEbookReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        screenOnKeeper = ScreenOnKeeper(this)

        logFirstFrames()
        WindowInsetsControllerCompat(window, binding.root).apply {
            show(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            // 顶/底留白交给工具栏；正文区域再让出状态栏与导航栏安全区，避免文字被系统栏压住。
            view.setPadding(bars.left, 0, bars.right, 0)
            val area = binding.contentArea
            val changed = area.paddingTop != bars.top || area.paddingBottom != bars.bottom
            val firstApply = !insetsApplied
            area.setPadding(0, bars.top, 0, bars.bottom)
            topInset = bars.top
            bottomInset = bars.bottom
            applyBarInsets()
            insetsApplied = true
            // 首次应用 inset 只是把尺寸落到最终值，不触发整页重排；
            // 否则开书时会在首帧之后又重排/重抓一次，看起来就是"正文抖一下"。
            if (changed && paged && !firstApply) schedulePagedRefresh()
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)

        val bookId = intent.getStringExtra(ReaderActivity.EXTRA_BOOK_ID)
        val found = bookId?.let { BookRepository.find(it) }
        if (found == null || !found.isEbook) {
            Toast.makeText(this, R.string.book_not_found, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        book = found
        openStartedAt = SystemClock.uptimeMillis()
        // 复用上次确认过的截图方式，避免每次冷启动都重新试画 WebView（约 350ms）。
        epubDrawUnreliable = capturePrefs.getBoolean("draw_unreliable", false)
        isEpub = book.bookType == Book.TYPE_EPUB
        pageMode = PageTurnStore.effective(this, book.id)
        startValue = intent.getIntExtra(ReaderActivity.EXTRA_START_PAGE, book.lastPage)
        txtRestoreOffset = if (book.bookType == Book.TYPE_TXT) book.lastOffset else -1
        binding.readerTitle.text = book.title

        style = EbookSettingsStore.load(this)
        layoutManager = LinearLayoutManager(this)
        binding.textList.layoutManager = layoutManager
        binding.textList.itemAnimator = null
        binding.textList.setItemViewCacheSize(6)
        adapter = EbookAdapter { style }
        binding.textList.adapter = adapter
        binding.textList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (!restoring && !paged) updateTxtProgress()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && !restoring) {
                    updateTxtProgress()
                    persistProgress()
                }
            }
        })
        binding.textList.setOnTouchListener { view, event ->
            detectCenterTap(view, event) { toggleBars() }
            false
        }

        binding.epubWeb.onCenterTap = { toggleBars() }
        binding.epubWeb.onScroll = { _, _ ->
            if (!restoring && !paged && binding.epubWeb.isVisible) {
                updateWebProgress()
            }
        }
        setupPageTurnView()

        binding.btnBack.setOnClickListener { finish() }
        binding.btnMore.setOnClickListener { showMoreMenu() }
        binding.btnCatalog.setOnClickListener {
            captureProgress()
            catalogLauncher.launch(
                Intent(this, EbookCatalogActivity::class.java)
                    .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
            )
        }
        binding.btnDisplay.setOnClickListener { showReadSettings() }
        binding.btnBookmark.setOnClickListener { toggleBookmark() }
        binding.btnSettings.setOnClickListener {
            startActivity(
                Intent(this, EbookSettingsPlaceholderActivity::class.java)
                    .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
            )
        }

        applyStyle()
        if (isEpub) loadEpub() else loadTxt()
    }

    override fun onResume() {
        super.onResume()
        screenOnKeeper.onResume()
        if (::book.isInitialized) {
            readingStartedAt = SystemClock.elapsedRealtime()
            style = EbookSettingsStore.load(this)
            applyStyle()
            // 本书为「默认」时跟随全局设置，从设置页返回后立即生效。
            if (PageTurnStore.book(this, book.id) == PageTurnStore.DEFAULT) {
                applyPageMode(PageTurnStore.effective(this, book.id))
            }
            // 后台取消了未完成的按需分页时，回前台只补当前页，不重算整本书。
            if (paged && !isEpub && content != null && txtSpec == null &&
                txtPageJob?.isActive != true
            ) {
                enterTxtPaged(
                    currentProgress,
                    txtCurrentOffset().takeIf { it > 0 } ?: book.lastOffset
                )
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        screenOnKeeper.onInteraction()
    }

    override fun onPause() {
        super.onPause()
        screenOnKeeper.onPause()
        // 分页模式下 captureProgress() 不会更新进度，这里强制按当前页算一次，退出后位置才留得住。
        if (paged) {
            if (!restoring) updatePagedProgress()
        } else if (!isEpub) {
            // TXT 滚动：直接按首个可见段落换算，避免估算高度为 0 时把进度存成书籍开头。
            currentProgress = txtScrollProgressNow()
        }
        captureProgress()
        persistProgress()
        Log.d(
            "EbookPaged",
            "onPause 保存进度 progress=$currentProgress paged=$paged " +
                "pageIndex=$pageIndex 页数=$epubPageCount txtStart=${txtSpec?.start ?: -1}"
        )
        flushReadingTime()
        // 抓图可能停在半途（翻页层 alpha=0、遮罩已隐藏）。息屏/切后台时恢复到手头的整页位图，
        // 否则亮屏第一帧看到的是被留空的翻页层（空白页），要等下一次抓图才恢复正文。
        binding.pageTurnView.let {
            if (it.alpha != 1f) it.alpha = 1f
            it.inputBlocked = false
            it.cancelPendingGestures()
        }
        savePageSnapshot()
        hideCaptureShield()
        // 进后台即取消正在进行的按需分页与截图，避免占用 CPU/内存。
        cancelTxtPaging()
        epubCaptureQueue.clear()
        epubCaptureAbortable.clear()
        epubCaptureBusy = false
    }

    override fun onDestroy() {
        screenOnKeeper.release()
        flushReadingTime()
        cancelTxtPaging()
        clearTxtCaches()
        epubCaptureQueue.clear()
        epubCaptureAbortable.clear()
        saveHandler.removeCallbacks(saveRunnable)
        saveHandler.removeCallbacks(pagedRefreshRunnable)
        dismissCaptureShield()
        binding.epubWeb.destroy()
        super.onDestroy()
    }

    // ---------------- 加载 ----------------

    private fun loadTxt() {
        lifecycleScope.launch {
            // 书架点击时已开始预载：优先复用；还在跑就等它，避免同一个文件解析两次。
            val preloaded = EbookPreload.take(book.id) ?: EbookPreload.await(book.id)
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (preloaded != null) {
                        Log.d("TxtOpen", "预载命中 预处理=${preloaded.elapsedMs}ms")
                        preloaded.content to preloaded.paragraphs
                    } else {
                        // 没有内存预载时优先复用上次落盘的排版索引，跳过解码/分章/分段。
                        val cacheStartedAt = SystemClock.uptimeMillis()
                        val cached = TxtIndexCache.load(this@EbookReaderActivity, book)
                        if (cached != null) {
                            Log.d(
                                "TxtOpen",
                                "排版缓存命中 耗时=${SystemClock.uptimeMillis() - cacheStartedAt}ms"
                            )
                            cached.content to cached.paragraphs
                        } else {
                            val parseStartedAt = SystemClock.uptimeMillis()
                            val parsed = EbookParser.parse(this@EbookReaderActivity, book)
                            val parseMs = SystemClock.uptimeMillis() - parseStartedAt
                            val buildStartedAt = SystemClock.uptimeMillis()
                            val paragraphs = EbookPreload.buildParagraphs(parsed.text, parsed.chapters)
                            Log.d(
                                "TxtOpen",
                                "未预载 解析=${parseMs}ms 分段=${SystemClock.uptimeMillis() - buildStartedAt}ms"
                            )
                            TxtIndexCache.save(this@EbookReaderActivity, book, parsed, paragraphs)
                            parsed to paragraphs
                        }
                    }
                }
            }
            binding.ebookLoading.isVisible = false
            result.onSuccess { (parsed, paragraphs) ->
                Log.d(
                    "TxtOpen",
                    "预处理完成 自进书=${SystemClock.uptimeMillis() - openStartedAt}ms 段落数=${paragraphs.size}"
                )
                content = parsed
                totalChars = parsed.text.length
                paragraphStarts = paragraphs.map { it.startOffset }.toIntArray()
                adapter.submit(paragraphs)
                val offset = txtRestoreOffset.takeIf { it in 1 until totalChars } ?: -1
                txtRestoreOffset = -1
                if (paged) {
                    enterTxtPaged(normalizeProgress(startValue), offset)
                } else {
                    restoreTxt(offset)
                }
            }.onFailure { failOpen(it) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadEpub() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { EpubWebRenderer.prepare(this@EbookReaderActivity, book) }
            }
            result.onSuccess { prepared ->
                webBook = prepared
                Log.d(
                    "EpubOpen",
                    "解析完成 耗时=${SystemClock.uptimeMillis() - openStartedAt}ms"
                )
                binding.textList.isVisible = false
                // 滚动模式先藏住 WebView（INVISIBLE 仍参与布局，不能用 GONE）：
                // 等排版/图片稳定并落到上次阅读位置后再一次性显示，
                // 否则会先看到第一页（或未适配尺寸的封面）再跳走。
                binding.epubWeb.visibility = if (paged) View.VISIBLE else View.INVISIBLE
                if (!paged) {
                    // 兜底：页面异常/超时时也要把 WebView 显示出来，别一直停在"加载中"。
                    binding.epubWeb.postDelayed({
                        if (!paged && binding.epubWeb.visibility != View.VISIBLE) {
                            binding.epubWeb.visibility = View.VISIBLE
                            binding.ebookLoading.isVisible = false
                            restoring = false
                            Log.w("EpubOpen", "滚动首屏兜底显示（恢复流程未完成）")
                        }
                    }, 5000L)
                }
                // 分页模式先铺满同色翻页层，别让 WebView 加载期间的原始封面（未适配大小）透出来。
                if (paged) {
                    binding.pageTurnView.mode = pageMode
                    binding.pageTurnView.setContent(null, epubBackground())
                    binding.pageTurnView.isVisible = true
                    binding.pageTurnView.bringToFront()
                    // 首屏封面占位：只在从书首打开时显示，避免中途续读先闪一张封面。
                    if (normalizeProgress(startValue) <= 0) loadCoverPlaceholder()
                    // 上次离开时存下的整页快照：续读时先铺上，消掉开书空白期。
                    showPageSnapshotIfAvailable()
                }
                binding.epubWeb.setBackgroundColor(style.bgColor)
                // 电子书只做纵向阅读，禁止横向滚动条与横向越界回弹。
                binding.epubWeb.isHorizontalScrollBarEnabled = false
                binding.epubWeb.overScrollMode = View.OVER_SCROLL_NEVER
                binding.epubWeb.settings.apply {
                    javaScriptEnabled = true
                    blockNetworkLoads = true
                    blockNetworkImage = false
                    allowFileAccess = true
                    allowContentAccess = false
                    allowFileAccessFromFileURLs = true
                    allowUniversalAccessFromFileURLs = false
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    domStorageEnabled = false
                }
                binding.epubWeb.setOnLongClickListener { true }
                binding.epubWeb.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest
                    ): Boolean = blockExternal(request.url)

                    @Deprecated("Deprecated in Java")
                    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                        blockExternal(Uri.parse(url))

                    override fun onPageFinished(view: WebView, url: String) {
                        super.onPageFinished(view, url)
                        Log.d(
                            "EpubOpen",
                            "Web 加载完成 耗时=${SystemClock.uptimeMillis() - openStartedAt}ms"
                        )
                        applyWebStyle()
                        if (paged) {
                            binding.ebookLoading.isVisible = false
                            enterEpubPaged(normalizeProgress(startValue))
                        } else {
                            // 滚动模式显式关掉横向分栏/横向滚动，避免部分 EPUB 拖出空白。
                            // 加载期间 WebView 保持隐藏，恢复位置完成后再显示（见 settleEpubScroll）。
                            binding.epubWeb.evaluateJavascript(scrollModeCssScript(), null)
                            restoreEpubProgress()
                        }
                    }
                }
                binding.epubWeb.loadUrl(Uri.fromFile(prepared.htmlFile).toString())
            }.onFailure { failOpen(it) }
        }
    }

    /**
     * 首屏占位：解析完成就地把书架封面等比居中铺上，填掉"进书等待"的空白期。
     * 首张页面位图到达后由 setContent 一次性替换；占位图只做等比缩放、绝不拉伸，
     * 因此第一帧就是最终尺寸，不会再出现封面被放大的瞬间。
     */
    private fun loadCoverPlaceholder() {
        if (!isEpub || !paged) return
        val path = book.customCoverPath?.takeIf { it.isNotEmpty() } ?: book.coverPath
        if (path.isNullOrEmpty()) return
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    val bounds = android.graphics.BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }
                    android.graphics.BitmapFactory.decodeFile(path, bounds)
                    var sample = 1
                    val longest = maxOf(bounds.outWidth, bounds.outHeight)
                    while (longest / sample > 1600) sample *= 2
                    android.graphics.BitmapFactory.decodeFile(
                        path,
                        android.graphics.BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                    )
                }.getOrNull()
            }
            if (bitmap == null || isFinishing || isDestroyed) {
                bitmap?.recycle()
                return@launch
            }
            if (paged && isEpub) {
                binding.pageTurnView.setPlaceholder(bitmap)
            } else {
                bitmap.recycle()
            }
        }
    }

    private fun blockExternal(uri: Uri): Boolean {
        val html = webBook?.htmlFile ?: return true
        if (uri.scheme != "file") return true
        // 只允许当前合并页的锚点跳转，禁止打开 EPUB 内其他文档或外部链接。
        return uri.path != html.absolutePath
    }

    private fun failOpen(error: Throwable) {
        binding.ebookLoading.isVisible = false
        Toast.makeText(
            this,
            getString(
                R.string.ebook_open_failed,
                error.message ?: getString(R.string.import_unknown_error)
            ),
            Toast.LENGTH_LONG
        ).show()
        finish()
    }

    /** 只由符号/标点组成的短行（如 ——、***、◇◇◇）按分隔符居中显示，不参与段首缩进。 */
    private fun isSeparatorLine(text: String): Boolean {
        if (text.length !in 1..16) return false
        if (text.any { it.isLetterOrDigit() }) return false
        return text.any { !it.isWhitespace() }
    }

    // ---------------- 进度 ----------------

    /** 兼容上一版保存的字符偏移，统一转换为 0..1000。 */
    private fun normalizeProgress(value: Int): Int {
        if (value <= 1000) return value.coerceIn(0, 1000)
        val total = if (totalChars > 0) totalChars else book.charCount
        return if (total > 0) {
            (value.toLong() * 1000 / total).toInt().coerceIn(0, 1000)
        } else {
            0
        }
    }

    private fun restoreTxt(offset: Int = -1) {
        currentProgress = normalizeProgress(startValue)
        // 有精确字符偏移时优先使用：千分比在长篇里只能定位到几千字外。
        val charOffset = if (offset >= 0) {
            offset
        } else {
            (currentProgress.toLong() * totalChars / 1000).toInt()
        }
        val position = adapter.positionForOffset(charOffset)
        layoutManager.scrollToPositionWithOffset(position, 0)
        val charInItem = (charOffset - adapter.startOffset(position) +
            adapter.prefixLength(position)).coerceAtLeast(0)
        binding.textList.doOnLayout {
            val textView = layoutManager.findViewByPosition(position) as? TextView
            val layout = textView?.layout
            if (textView != null && layout != null) {
                // 段内也要定位到行：否则长篇里会停在段落开头，看起来像没记住位置。
                val line = layout.getLineForOffset(charInItem.coerceIn(0, layout.text.length))
                val y = layout.getLineTop(line) + textView.paddingTop
                if (y > 0) binding.textList.scrollBy(0, y)
            }
            binding.textList.post {
                restoring = false
                Log.d(
                    "TxtOpen",
                    "首屏就绪（滚动） 进书耗时=${SystemClock.uptimeMillis() - openStartedAt}ms"
                )
                updateChrome()
            }
        }
    }

    private fun restoreEpubProgress() {
        val target = normalizeProgress(startValue)
        currentProgress = target
        restoring = true
        settleEpubScroll(target, 0)
    }

    /**
     * 滚动模式恢复：WebView 隐藏状态下反复校正滚动位置，等文档高度（图片解码）稳定后一次性显示。
     * 这样用户看到的第一帧就是上次位置/最终排版，不会再出现"先第一页再跳"或"封面放大一瞬间"。
     */
    private fun settleEpubScroll(target: Int, attempt: Int) {
        if (paged || !isEpub || isFinishing || isDestroyed) return
        val web = binding.epubWeb
        web.evaluateJavascript(scrollPercentScript(target)) {
            if (paged || !isEpub || isFinishing || isDestroyed) return@evaluateJavascript
            web.evaluateJavascript(scrollStateScript()) { value ->
                if (paged || !isEpub || isFinishing || isDestroyed) return@evaluateJavascript
                val parts = value?.trim('"')?.split(',')
                val offset = parts?.getOrNull(0)?.toIntOrNull() ?: 0
                val range = parts?.getOrNull(1)?.toIntOrNull() ?: 0
                val imagesOk = parts?.getOrNull(2)?.toIntOrNull() ?: 0
                val imagesTotal = parts?.getOrNull(3)?.toIntOrNull() ?: 0
                val expect = (range.toLong() * target / 1000L).toInt()
                val imagesReady = imagesOk >= imagesTotal
                // 有进度时文档高度还没量出来（range=0）说明排版未稳定，不能当成"已到位"。
                val stable = imagesReady && (range > 0 || target <= 0) &&
                    kotlin.math.abs(offset - expect) <= 4
                if (stable || attempt >= 12) {
                    Log.d(
                        "EpubOpen",
                        "滚动恢复完成 attempt=$attempt offset=$offset expect=$expect range=$range " +
                            "图片=$imagesOk/$imagesTotal stable=$stable"
                    )
                    // 等当前这一帧真正画完再显示，保证第一帧就是最终排版。
                    web.postOnAnimation {
                        if (paged || !isEpub || isFinishing || isDestroyed) return@postOnAnimation
                        binding.epubWeb.visibility = View.VISIBLE
                        binding.ebookLoading.isVisible = false
                        restoring = false
                        updateChrome()
                        Log.d(
                            "EpubOpen",
                            "首屏就绪（滚动） 进书耗时=${SystemClock.uptimeMillis() - openStartedAt}ms"
                        )
                    }
                } else {
                    web.postDelayed({ settleEpubScroll(target, attempt + 1) }, 90L)
                }
            }
        }
    }

    /** TXT 滚动进度：用首个可见段落的字符偏移换算，不依赖 RecyclerView 的高度估算。 */
    private fun txtScrollProgressNow(): Int {
        if (totalChars <= 0) return currentProgress
        val pos = layoutManager.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return currentProgress
        val offset = adapter.startOffset(pos)
        return (offset.toLong() * 1000 / totalChars).toInt().coerceIn(0, 1000)
    }

    private fun updateTxtProgress() {
        if (paged) return
        currentProgress = txtScrollProgressNow()
        Log.d("EbookPaged", "TXT 滚动进度 progress=$currentProgress 首段=${layoutManager.findFirstVisibleItemPosition()}")
        updateChrome()
        scheduleSave()
    }

    private fun updateWebProgress() {
        if (paged) return
        val range = binding.epubWeb.scrollRange - binding.epubWeb.scrollExtent
        val offset = binding.epubWeb.scrollOffset
        currentProgress = if (range > 0) {
            (offset.toLong() * 1000 / range).toInt().coerceIn(0, 1000)
        } else {
            0
        }
        updateChrome()
        scheduleSave()
    }

    private fun captureProgress() {
        if (restoring || !::book.isInitialized || paged) return
        if (isEpub) {
            if (binding.epubWeb.isVisible) updateWebProgress()
        } else {
            updateTxtProgress()
        }
    }

    private fun scheduleSave() {
        saveHandler.removeCallbacks(saveRunnable)
        saveHandler.postDelayed(saveRunnable, 600L)
    }

    private fun persistProgress() {
        if (restoring || !::book.isInitialized) return
        // TXT 额外写入精确字符偏移：长篇的千分比精度不足，会把开头几页一直存成 0。
        val offset = if (isEpub) null else txtCurrentOffset().takeIf { it >= 0 }
        BookRepository.updateProgress(book.id, currentProgress, offset)
    }

    /** 当前 TXT 阅读位置的字符偏移；无法确定时返回 -1（不覆盖已保存的位置）。 */
    private fun txtCurrentOffset(): Int {
        if (isEpub) return -1
        if (paged) return txtSpec?.start ?: -1
        val pos = layoutManager.findFirstVisibleItemPosition()
        if (pos == RecyclerView.NO_POSITION) return -1
        val view = layoutManager.findViewByPosition(pos) ?: return adapter.startOffset(pos)
        val textView = view as? TextView ?: return adapter.startOffset(pos)
        val layout = textView.layout ?: return adapter.startOffset(pos)
        // 段落可能很长，只记段落起点会把整章都当成同一位置；按被列表顶边裁到的行换算。
        val topInView = (-view.top).coerceAtLeast(0)
        val line = layout.getLineForVertical(topInView.coerceIn(0, layout.height - 1))
        return adapter.offsetAtLine(pos, layout.getLineStart(line))
    }

    private fun updateChrome() {
        val marked = book.bookmarks.contains(currentProgress)
        binding.bookmarkIcon.setImageResource(
            if (marked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark
        )
        binding.btnBookmark.contentDescription =
            getString(if (marked) R.string.remove_bookmark else R.string.add_bookmark)
        updatePageIndicator()
    }

    private fun jumpToProgress(value: Int) {
        val target = normalizeProgress(value)
        currentProgress = target
        if (paged) {
            jumpPagedTo(target)
            return
        }
        if (isEpub) {
            binding.epubWeb.evaluateJavascript(scrollPercentScript(target), null)
            binding.epubWeb.postDelayed({ updateWebProgress() }, 350L)
        } else {
            val charOffset = (target.toLong() * totalChars / 1000).toInt()
            val position = adapter.positionForOffset(charOffset)
            layoutManager.scrollToPositionWithOffset(position, 0)
            binding.textList.post { updateTxtProgress() }
        }
        updateChrome()
        persistProgress()
    }

    private fun scrollPercentScript(percent: Int): String {
        val ratio = percent.coerceIn(0, 1000) / 1000f
        return "(function(){var m=Math.max(0,document.documentElement.scrollHeight-" +
            "window.innerHeight);window.scrollTo(0,m*$ratio);})()"
    }

    /** 滚动恢复诊断：当前偏移、可滚动范围、图片就绪数/总数（用于判断排版是否稳定）。 */
    private fun scrollStateScript(): String =
        "(function(){var d=document.documentElement,i=document.images||[],ok=0;" +
            "for(var k=0;k<i.length;k++){if(i[k].complete&&i[k].naturalWidth>0)ok++;}" +
            "var m=Math.max(0,(d.scrollHeight||0)-(window.innerHeight||d.clientHeight||1));" +
            "return [Math.round(window.scrollY||window.pageYOffset||0),Math.round(m),ok,i.length].join(',');})()"

    // ---------------- 翻页动画 ----------------

    private fun applyPageMode(mode: String) {
        if (mode == pageMode) return
        val wasPaged = paged
        // 切换前先把当前位置落到 currentProgress，否则分页↔滚动会带着旧值（常见是 0）重排。
        if (!restoring) {
            if (paged) {
                updatePagedProgress()
            } else if (isEpub) {
                captureProgress()
            }
        }
        if (!paged && !isEpub) currentProgress = txtScrollProgressNow()
        val keep = normalizeProgress(currentProgress)
        // 切换前记录精确字符偏移：千分比对长 TXT 太粗，直接传 keep 会回到书籍开头。
        val keepOffset = if (!isEpub) txtCurrentOffset() else -1
        pageMode = mode
        binding.pageTurnView.mode = mode
        // 切模式时清掉排队手势，避免把分页模式里积压的翻页带到另一种模式里执行。
        binding.pageTurnView.cancelPendingGestures()
        Log.d(
            "EbookPaged",
            "切换翻页动画 mode=$mode 保持进度=$keep 偏移=$keepOffset wasPaged=$wasPaged"
        )
        if (mode == PageTurnStore.SCROLL) {
            if (wasPaged) exitPagedMode(keep, keepOffset)
        } else if (!wasPaged) {
            if (isEpub) enterEpubPaged(keep) else enterTxtPaged(keep, keepOffset)
        }
        persistProgress()
    }

    private fun pageFromProgress(progress: Int, count: Int): Int {
        if (count <= 1) return 0
        val ratio = progress.coerceIn(0, 1000) / 1000f
        return (ratio * (count - 1)).roundToInt().coerceIn(0, count - 1)
    }

    /** 一页的字符区间；rank 是相对当前页的序号，用于 ±8 页窗口淘汰。 */
    private data class TxtSpec(val start: Int, val end: Int, val rank: Int)

    /** 一次排版窗口：只包含起始偏移附近有限字符，绝不铺开整本书。 */
    private class TxtWindow(
        val text: CharSequence,
        val layout: StaticLayout,
        private val sbStarts: IntArray,
        private val sbBodyStarts: IntArray,
        private val rawBodyStarts: IntArray,
        private val rawLengths: IntArray,
        val limit: Int
    ) {
        fun sbToRaw(offset: Int): Int {
            if (sbStarts.isEmpty()) return limit
            var low = 0
            var high = sbStarts.size - 1
            var found = 0
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (sbStarts[mid] <= offset) {
                    found = mid
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            val delta = (offset - sbBodyStarts[found]).coerceAtLeast(0)
            return (rawBodyStarts[found] + delta)
                .coerceAtMost(rawBodyStarts[found] + rawLengths[found])
        }
    }

    private fun pagedWindowChars(): Int {
        val density = resources.displayMetrics.scaledDensity
        val linePx = (style.fontSizeSp * density * style.lineSpacing).coerceAtLeast(1f)
        val textPx = (style.fontSizeSp * density).coerceAtLeast(1f)
        val lines = (pagedContentHeight() / linePx).toInt().coerceAtLeast(6)
        val perLine = (pagedContentWidth() / textPx).toInt().coerceAtLeast(6)
        return (lines * perLine * 3).coerceIn(1200, 24000)
    }

    /** 只对 [start, start+maxChars) 这一段做富文本与 StaticLayout，用于按需分页。 */
    private fun buildWindow(start: Int, maxChars: Int): TxtWindow? {
        val raw = content?.text ?: return null
        val total = raw.length
        if (start >= total) return null
        val limit = minOf(total, start + maxChars.coerceIn(600, 64000))
        val sb = SpannableStringBuilder()
        val sbStarts = ArrayList<Int>()
        val sbBodyStarts = ArrayList<Int>()
        val rawBodyStarts = ArrayList<Int>()
        val rawLengths = ArrayList<Int>()
        var pos = start
        var first = true
        while (pos < limit) {
            var lineEnd = raw.indexOf('\n', pos)
            if (lineEnd < 0) lineEnd = total
            val line = raw.substring(pos, lineEnd)
            val trimmed = line.trim()
            if (trimmed.isNotEmpty()) {
                val leading = line.indexOf(trimmed).coerceAtLeast(0)
                if (!first) {
                    val sep = sb.length
                    sb.append('\n')
                    if (style.paragraphSpacingDp > 0) {
                        sb.setSpan(
                            ParagraphSpacingSpan(dp(style.paragraphSpacingDp)),
                            sep,
                            sep + 1,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
                val heading = EbookParser.isHeadingLine(trimmed)
                val separator = isSeparatorLine(trimmed)
                val sbStart = sb.length
                if (!heading && !separator) sb.append("　　")
                val sbBody = sb.length
                sb.append(trimmed)
                val sbEnd = sb.length
                when {
                    heading -> {
                        sb.setSpan(
                            StyleSpan(Typeface.BOLD),
                            sbStart,
                            sbEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        sb.setSpan(
                            RelativeSizeSpan((style.fontSizeSp + 4f) / style.fontSizeSp),
                            sbStart,
                            sbEnd,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }

                    separator -> sb.setSpan(
                        AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER),
                        sbStart,
                        sbEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                val query = pagedHighlight
                if (!query.isNullOrBlank() && query.length <= trimmed.length) {
                    var from = 0
                    while (from <= trimmed.length - query.length) {
                        val hit = trimmed.indexOf(query, from, ignoreCase = true)
                        if (hit < 0) break
                        sb.setSpan(
                            BackgroundColorSpan(0x66FFC107),
                            sbBody + hit,
                            sbBody + hit + query.length,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        from = hit + query.length
                    }
                }
                sbStarts.add(sbStart)
                sbBodyStarts.add(sbBody)
                rawBodyStarts.add(pos + leading)
                rawLengths.add(trimmed.length)
                first = false
            }
            pos = lineEnd + 1
        }
        if (sb.isEmpty()) return null
        val layout = buildPagedLayout(sb, pagedContentWidth())
        return TxtWindow(
            sb,
            layout,
            sbStarts.toIntArray(),
            sbBodyStarts.toIntArray(),
            rawBodyStarts.toIntArray(),
            rawLengths.toIntArray(),
            pos
        )
    }

    /**
     * 按真实行高拆页：只把「整行都在可用高度内」的最后一行作为本页末尾，
     * 取其行尾字符偏移作为下一页起点，保证页间不重不漏、底部不出现半行。
     */
    private fun pageEndInWindow(window: TxtWindow, height: Int): Int {
        val layout = window.layout
        if (layout.lineCount == 0) return window.limit
        var line = layout.lineCount - 1
        while (line > 0 && layout.getLineBottom(line) > height) line--
        if (layout.getLineBottom(line) > height) {
            // 极端情况（可用高度连第一行都放不下）仍保留一行，保证偏移继续向前推进。
            return window.sbToRaw(layout.getLineEnd(0))
        }
        return window.sbToRaw(layout.getLineEnd(line))
    }

    /** 计算从 start 开始的一页；start 必须小于正文长度。 */
    private fun computeSpec(start: Int, rank: Int): TxtSpec? {
        val total = content?.text?.length ?: return null
        if (start >= total) return null
        val height = pagedContentHeight()
        var chars = pagedWindowChars()
        var window = buildWindow(start, chars) ?: return null
        while (window.layout.height < height + dp(8) &&
            window.limit < total && chars < 48000
        ) {
            chars = (chars * 2).coerceAtMost(48000)
            window = buildWindow(start, chars) ?: break
        }
        val end = pageEndInWindow(window, height)
        if (end <= start) {
            val fallback = window.sbToRaw(window.layout.getLineEnd(0))
                .coerceAtLeast(start + 1)
            return TxtSpec(start, fallback.coerceAtMost(total), rank)
        }
        return TxtSpec(start, end.coerceAtMost(total), rank)
    }

    private fun paragraphStartAtOrBefore(offset: Int): Int {
        val starts = paragraphStarts
        if (starts.isEmpty()) return 0
        var low = 0
        var high = starts.size - 1
        var found = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= offset) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return starts[found]
    }

    /**
     * 上一页：优先返回「结尾正好等于当前页起点」的已知页，保证同一位置往返翻页内容不变；
     * 没有命中时，从当前位置之前最近的规范页起点（没有则章节起点）顺序推进回推。
     */
    private fun computePrevSpec(before: Int): TxtSpec? {
        if (before <= 0) return null
        // 本函数在后台线程执行，链缓存只在主线程写入，读取时加锁取快照。
        val snapshot = synchronized(txtChain) {
            val hit = txtChain.entries.firstOrNull { it.value.end == before }?.value
            hit to txtChain.floorEntry(before - 1)?.value?.start
        }
        snapshot.first?.let { return it }
        var cursor = snapshot.second ?: chapterStartAtOrBefore(before)
        if (cursor >= before) cursor = chapterStartAtOrBefore(before)
        var last: TxtSpec? = null
        var guard = 0
        while (cursor < before && guard++ < 600) {
            val spec = computeSpec(cursor, -1) ?: break
            if (spec.end >= before) return last ?: spec
            last = spec
            if (spec.end <= cursor) break
            cursor = spec.end
        }
        return last
    }

    /** 当前位置所属章节的首字偏移；没有章节信息时以全书开头为锚。 */
    private fun chapterStartAtOrBefore(offset: Int): Int {
        val chapters = content?.chapters ?: return 0
        var best = 0
        for (chapter in chapters) {
            if (chapter.start <= offset) best = chapter.start else break
        }
        return best
    }

    /** 记录规范页起点，供之后的上一页精确回推与往返复用。 */
    private fun rememberSpec(spec: TxtSpec) {
        synchronized(txtChain) { txtChain[spec.start] = spec }
    }

    /** 章节跳转：从该偏移所在段落开始排一页，落在该章首字而不是章前的空白。 */
    private fun specAtOffset(offset: Int): TxtSpec? {
        val total = content?.text?.length ?: return null
        if (total <= 0) return null
        val start = paragraphStartAtOrBefore(offset.coerceIn(0, total - 1))
        return computeSpec(start, 0)
    }

    /** 用字符偏移估算落点页：先跳到目标所在段落，再向后最多走 32 页找到包含目标的页。 */
    private fun initialSpec(progress: Int): TxtSpec? {
        val total = content?.text?.length ?: return null
        if (total <= 0) return null
        val target = (progress.coerceIn(0, 1000).toLong() * total / 1000)
            .toInt().coerceIn(0, total - 1)
        return initialSpecAt(target)
    }

    /** 按精确字符偏移找包含该位置的页：先到段落首，再向后推进到目标所在页。 */
    private fun initialSpecAt(offset: Int): TxtSpec? {
        val total = content?.text?.length ?: return null
        if (total <= 0) return null
        val target = offset.coerceIn(0, total - 1)
        var spec = computeSpec(paragraphStartAtOrBefore(target), 0) ?: return null
        var guard = 0
        // 推进到“起点 <= 目标”的最后一页：目标正好是某页起点时，恢复的应与保存的那一页一致。
        while (guard++ < 64) {
            val next = computeSpec(spec.end, 0) ?: break
            if (next.end <= next.start || next.start > target) break
            spec = next
        }
        return spec
    }

    private fun offsetToProgress(offset: Int): Int {
        val total = content?.text?.length ?: 0
        if (total <= 0) return 0
        return (offset.toLong() * 1000 / total).toInt().coerceIn(0, 1000)
    }

    private fun updatePagedProgress() {
        if (!isEpub) {
            txtSpec?.let { currentProgress = offsetToProgress(it.start) }
            updateChrome()
            scheduleSave()
            return
        }
        val count = epubPageCount
        // 页数未知（1）时不要把进度归零：保留恢复位置，翻页后再校准。
        if (count > 1) {
            // 必须四舍五入：恢复时 pageFromProgress 也是 round。
            // 以前这里用整除（向下取整），恢复时会算出 page-0.673 再四舍五入，
            // 有约 1/4 的页会落回「上一页」，表现为重开书偶尔退一页。
            currentProgress = (pageIndex * 1000.0 / (count - 1)).roundToInt().coerceIn(0, 1000)
        }
        updateChrome()
        scheduleSave()
    }

    private fun cancelTxtPaging() {
        pagedGeneration++
        txtPageJob?.cancel()
        txtPageJob = null
        txtPaging = false
    }

    /** 退出/销毁/尺寸变化时丢弃全部分页数据与位图引用。 */
    private fun clearTxtCaches() {
        txtSpec = null
        txtNextSpec = null
        txtPrevSpec = null
        txtSpecCache.clear()
        synchronized(txtChain) { txtChain.clear() }
        // 不主动 recycle：绘制线程或翻页动画可能仍持有引用，交给 GC 回收更安全。
        txtBitmapCache.clear()
        txtBitmapRanks.clear()
        currentPageBitmap = null
    }

    /** 内存不足时丢弃当前页以外的位图引用，再重试一次渲染。 */
    private fun dropTxtBitmapsExceptCurrent() {
        val iterator = txtBitmapCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value === currentPageBitmap ||
                entry.value === binding.pageTurnView.currentTarget()
            ) {
                continue
            }
            iterator.remove()
            txtBitmapRanks.remove(entry.key)
        }
    }

    /**
     * 分页数据保留当前页前后各 8 页（最多 17 条）；
     * 全屏 Bitmap 只保留前后各 2 页，全屏位图单张约 8~12MB，17 张会直接把堆打满。
     */
    private fun trimTxtCaches(cur: TxtSpec) {
        val specIterator = txtSpecCache.entries.iterator()
        while (specIterator.hasNext()) {
            if (abs(specIterator.next().value.rank - cur.rank) > 8) specIterator.remove()
        }
        if (txtSpecCache.size > 17) {
            val keys = txtSpecCache.keys.iterator()
            while (txtSpecCache.size > 17 && keys.hasNext()) {
                if (keys.next() != cur.start) keys.remove()
            }
        }
        val bitmapIterator = txtBitmapCache.entries.iterator()
        while (bitmapIterator.hasNext()) {
            val entry = bitmapIterator.next()
            val rank = txtBitmapRanks[entry.key]
            val protected = entry.value === currentPageBitmap ||
                entry.value === binding.pageTurnView.currentTarget()
            if (!protected && (rank == null || abs(rank - cur.rank) > 2)) {
                // 只丢引用，不 recycle，避免并发绘制时命中已回收位图。
                bitmapIterator.remove()
                txtBitmapRanks.remove(entry.key)
            }
        }
    }

    private fun cacheTxtSpec(spec: TxtSpec) {
        txtSpecCache[spec.start] = spec
        trimTxtCaches(txtSpec ?: spec)
    }

    private fun cacheTxtBitmap(spec: TxtSpec, bitmap: Bitmap) {
        txtBitmapCache[spec.start] = bitmap
        txtBitmapRanks[spec.start] = spec.rank
        trimTxtCaches(txtSpec ?: spec)
    }

    private fun renderTxtSpec(spec: TxtSpec): Bitmap? {
        val width = pagedPageWidth()
        val height = pagedPageHeight()
        if (width < dp(120) || height < dp(120)) return null
        val chars = ((spec.end - spec.start) + pagedWindowChars()).coerceIn(1200, 64000)
        val window = buildWindow(spec.start, chars) ?: return null
        // 用本页最后一行在“实际绘制用的 layout”里的行底作为裁剪基准，
        // 不再依赖另一个线程里算出的可用高度，避免最后一行被裁掉一部分。
        val lineBottom = lineBottomForRaw(window, spec.end)
        val clipBottom = (dp(5) + lineBottom + dp(2)).coerceAtLeast(dp(5) + lineBottom)
        val bitmapHeight = maxOf(height, clipBottom + dp(2))
        val bitmap = try {
            Bitmap.createBitmap(width, bitmapHeight, Bitmap.Config.ARGB_8888)
        } catch (t: Throwable) {
            Log.w("EbookReader", "分页位图分配失败", t)
            return null
        }
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(style.bgColor)
            canvas.save()
            canvas.clipRect(0f, 0f, width.toFloat(), clipBottom.toFloat())
            canvas.translate(dp(22).toFloat(), dp(5).toFloat())
            window.layout.draw(canvas)
            canvas.restore()
        } catch (t: Throwable) {
            Log.w("EbookReader", "分页绘制失败", t)
            bitmap.recycle()
            return null
        }
        return bitmap
    }

    /** 找到字符偏移 end 所在行的行底（含 descent 与行距），用于精确裁剪本页。 */
    private fun lineBottomForRaw(window: TxtWindow, end: Int): Int {
        val layout = window.layout
        for (line in 0 until layout.lineCount) {
            if (window.sbToRaw(layout.getLineEnd(line)) >= end) {
                return layout.getLineBottom(line)
            }
        }
        return layout.height
    }

    /** 先尝试渲染；失败（通常是内存不足）时释放窗口内其它位图再重试一次。 */
    private suspend fun renderTxtSpecSafe(spec: TxtSpec): Bitmap? {
        withContext(Dispatchers.Default) { renderTxtSpec(spec) }?.let { return it }
        dropTxtBitmapsExceptCurrent()
        return withContext(Dispatchers.Default) { renderTxtSpec(spec) }
    }

    /** 全量扫描 Bitmap 是否已有内容（不是纯背景色），EPUB 截图校验用。 */
    private fun bitmapHasContent(bitmap: Bitmap, background: Int): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        for (pixel in pixels) {
            if (pixel != background) return true
        }
        return false
    }

    private fun showTxtSpec(spec: TxtSpec, bitmap: Bitmap) {
        Log.d(
            "EbookPaged",
            "TXT 页 start=${spec.start} end=${spec.end} 尺寸=" +
                "${pagedPageWidth()}x${pagedPageHeight()}" +
                " pad=${binding.contentArea.paddingTop}/${binding.contentArea.paddingBottom}" +
                " insets=${pagingInsets()}"
        )
        txtSpec = spec
        txtNextSpec = null
        txtPrevSpec = null
        txtPaging = false
        rememberSpec(spec)
        cacheTxtSpec(spec)
        currentPageBitmap = bitmap
        cacheTxtBitmap(spec, bitmap)
        binding.pageTurnView.setContent(bitmap, style.bgColor)
        currentProgress = offsetToProgress(spec.start)
        updateChrome()
        scheduleSave()
    }

    private fun prefetchTxtNeighbours(gen: Int) {
        val cur = txtSpec ?: return
        txtPageJob = lifecycleScope.launch {
            try {
                val next = withContext(Dispatchers.Default) {
                    computeSpec(cur.end, cur.rank + 1)
                }
                if (gen != pagedGeneration || txtSpec?.start != cur.start) return@launch
                if (next != null) {
                    txtNextSpec = next
                    rememberSpec(next)
                    cacheTxtSpec(next)
                }
                val prev = withContext(Dispatchers.Default) {
                    computePrevSpec(cur.start)?.copy(rank = cur.rank - 1)
                }
                if (gen != pagedGeneration || txtSpec?.start != cur.start) return@launch
                if (prev != null) {
                    txtPrevSpec = prev
                    rememberSpec(prev)
                    cacheTxtSpec(prev)
                }
                listOfNotNull(txtNextSpec, txtPrevSpec).forEach { spec ->
                    if (txtBitmapCache[spec.start] != null) return@forEach
                    val bitmap = renderTxtSpecSafe(spec) ?: return@forEach
                    if (gen != pagedGeneration || txtSpec?.start != cur.start) {
                        bitmap.recycle()
                        return@launch
                    }
                    cacheTxtBitmap(spec, bitmap)
                }
            } catch (t: Throwable) {
                Log.w("EbookReader", "预取下一页失败", t)
            }
        }
    }

    /** 翻页前按需生成目标页；只算相邻一页，不触碰整本书。 */
    private fun prepareTxtTarget(direction: Int) {
        val anchor = txtSpec ?: return
        val cachedSpec = if (direction > 0) txtNextSpec else txtPrevSpec
        if (cachedSpec != null) {
            val cached = txtBitmapCache[cachedSpec.start]
            if (cached != null && !cached.isRecycled &&
                cached.width == pagedPageWidth() && cached.height == pagedPageHeight()
            ) {
                binding.pageTurnView.setTarget(cached, direction)
                return
            }
        }
        cancelTxtPaging()
        val gen = pagedGeneration
        txtPageJob = lifecycleScope.launch {
            try {
                val spec = withContext(Dispatchers.Default) {
                    if (direction > 0) {
                        computeSpec(anchor.end, anchor.rank + 1)
                    } else {
                        computePrevSpec(anchor.start)?.copy(rank = anchor.rank - 1)
                    }
                } ?: return@launch
                if (gen != pagedGeneration || txtSpec?.start != anchor.start) return@launch
                if (direction > 0) txtNextSpec = spec else txtPrevSpec = spec
                rememberSpec(spec)
                cacheTxtSpec(spec)
                val bitmap = txtBitmapCache[spec.start]?.takeUnless { it.isRecycled }
                    ?: renderTxtSpecSafe(spec)
                if (gen != pagedGeneration || txtSpec?.start != anchor.start) return@launch
                if (bitmap != null) {
                    if (txtBitmapCache[spec.start] == null) cacheTxtBitmap(spec, bitmap)
                    binding.pageTurnView.setTarget(bitmap, direction)
                } else {
                    // 生成失败也要复位翻页控件，避免一直停留在等待目标页的状态。
                    binding.pageTurnView.setTarget(null, direction)
                }
            } catch (t: Throwable) {
                Log.w("EbookReader", "生成目标页失败", t)
            }
        }
    }

    private fun enterTxtPaged(progress: Int, offset: Int = -1) {
        // 先固定入口进度：即便后续排版失败或用户立刻退出，保存的位置也不会变成 0。
        currentProgress = normalizeProgress(progress)
        binding.textList.isVisible = false
        binding.epubWeb.isVisible = false
        binding.pageTurnView.isVisible = true
        // 分页模式下由 PageTurnView 接收轻点：左右 30% 翻页，中间区域收起工具栏。
        binding.pageTurnView.isClickable = true
        binding.pageTurnView.isFocusable = true
        binding.pageTurnView.bringToFront()
        binding.pageTurnView.mode = pageMode
        // TXT 保持原有拖动阻尼，不随 EPUB 的跟手改动变化。
        binding.pageTurnView.trackFingerWithoutTarget = false
        cancelTxtPaging()
        txtPaging = true
        updateChrome()
        val gen = pagedGeneration
        // 只渲染当前页；后续页在滑到附近时再增量生成。
        binding.contentArea.doOnLayout {
            if (!paged || gen != pagedGeneration) return@doOnLayout
            txtPageJob = lifecycleScope.launch {
                try {
                    val spec = withContext(Dispatchers.Default) {
                        if (offset >= 0) initialSpecAt(offset) else initialSpec(progress)
                    }
                    val bitmap = spec?.let { renderTxtSpecSafe(it) }
                    if (gen != pagedGeneration || !paged) {
                        bitmap?.recycle()
                        return@launch
                    }
                    if (spec != null && bitmap != null) {
                        showTxtSpec(spec, bitmap)
                        restoring = false
                        Log.d(
                            "TxtOpen",
                            "首屏就绪（分页） 进书耗时=${SystemClock.uptimeMillis() - openStartedAt}ms"
                        )
                        prefetchTxtNeighbours(gen)
                    } else {
                        txtPaging = false
                        updateChrome()
                    }
                } catch (t: Throwable) {
                    Log.w("EbookReader", "首屏分页失败", t)
                    txtPaging = false
                    updateChrome()
                }
            }
        }
    }

    private fun txtNavigateTo(progress: Int) {
        cancelTxtPaging()
        txtPaging = true
        updateChrome()
        val gen = pagedGeneration
        txtPageJob = lifecycleScope.launch {
            try {
                val spec = withContext(Dispatchers.Default) { initialSpec(progress) }
                val bitmap = spec?.let { renderTxtSpecSafe(it) }
                if (gen != pagedGeneration || !paged) {
                    bitmap?.recycle()
                    return@launch
                }
                if (spec != null && bitmap != null) {
                    showTxtSpec(spec, bitmap)
                    prefetchTxtNeighbours(gen)
                } else {
                    txtPaging = false
                    updateChrome()
                }
            } catch (t: Throwable) {
                Log.w("EbookReader", "分页跳转失败", t)
                txtPaging = false
                updateChrome()
            }
        }
    }

    /** 目录跳转：直接按章节首字偏移分页，不做千分比取整，保证落在该章第一页。 */
    private fun txtNavigateToOffset(offset: Int) {
        cancelTxtPaging()
        txtPaging = true
        updateChrome()
        val gen = pagedGeneration
        txtPageJob = lifecycleScope.launch {
            try {
                val spec = withContext(Dispatchers.Default) { specAtOffset(offset) }
                val bitmap = spec?.let { renderTxtSpecSafe(it) }
                if (gen != pagedGeneration || !paged) {
                    bitmap?.recycle()
                    return@launch
                }
                if (spec != null && bitmap != null) {
                    rememberSpec(spec)
                    showTxtSpec(spec, bitmap)
                    restoring = false
                    prefetchTxtNeighbours(gen)
                } else {
                    txtPaging = false
                    updateChrome()
                }
            } catch (t: Throwable) {
                Log.w("EbookReader", "目录分页跳转失败", t)
                txtPaging = false
                updateChrome()
            }
        }
    }

    private fun jumpPagedTo(progress: Int) {
        currentProgress = progress.coerceIn(0, 1000)
        if (isEpub) {
            if (epubPageCount > 1) {
                pageIndex = pageFromProgress(currentProgress, epubPageCount)
                epubScrollTo(pageIndex)
                showEpubPage(pageIndex)
            }
        } else {
            txtNavigateTo(currentProgress)
        }
        updateChrome()
        persistProgress()
    }

    private fun pagedPageWidth(): Int {
        val insets = pagingInsets()
        val left = maxOf(binding.contentArea.paddingLeft, insets?.left ?: 0)
        val right = maxOf(binding.contentArea.paddingRight, insets?.right ?: 0)
        return (binding.contentArea.width - left - right).coerceAtLeast(1)
    }

    private fun pagedPageHeight(): Int {
        val insets = pagingInsets()
        val top = maxOf(binding.contentArea.paddingTop, insets?.top ?: 0)
        val bottom = maxOf(binding.contentArea.paddingBottom, insets?.bottom ?: 0)
        return (binding.contentArea.height - top - bottom).coerceAtLeast(1)
    }

    /** 首帧渲染时 contentArea 的系统栏 padding 可能还没下发，直接用窗口 insets 兜底。 */
    private fun pagingInsets(): androidx.core.graphics.Insets? =
        ViewCompat.getRootWindowInsets(binding.root)
        ?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )

    /** 文字区左右各 22dp、上下 5dp / 4dp，对齐「阅读.apk」默认页边距。 */
    private fun pagedContentWidth(): Int = (pagedPageWidth() - dp(44)).coerceAtLeast(1)

    private fun pagedContentHeight(): Int = (pagedPageHeight() - dp(9)).coerceAtLeast(1)

    private fun pagedTypeface(weight: Int): Typeface = when (weight) {
        // 粗档按微信读书的观感取 700（常规 Bold），900/Black 会明显偏粗。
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

    private fun buildPagedLayout(text: CharSequence, width: Int): StaticLayout {
        val current = style
        val paint = TextPaint().apply {
            isAntiAlias = true
            color = current.textColor
            textSize = current.fontSizeSp * resources.displayMetrics.scaledDensity
            typeface = pagedTypeface(current.fontWeight)
            letterSpacing = current.letterSpacingEm
        }
        val builder = StaticLayout.Builder
            .obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, current.lineSpacing)
            .setIncludePad(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // 两端对齐，与「阅读.apk」正文一致；分隔符/标题的 AlignmentSpan 优先。
            builder.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD)
        }
        return builder.build()
    }

    private fun enterEpubPaged(progress: Int) {
        currentProgress = normalizeProgress(progress)
        epubInitialShown = false
        epubShownPendingImages = false
        epubCaptureGeneration++
        binding.textList.isVisible = false
        binding.epubWeb.isVisible = true
        // 软件层才能稳定截取 WebView 画面用于翻页 Bitmap。
        binding.epubWeb.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        binding.pageTurnView.isVisible = true
        binding.pageTurnView.isClickable = true
        binding.pageTurnView.isFocusable = true
        binding.pageTurnView.bringToFront()
        binding.pageTurnView.mode = pageMode
        // EPUB 的目标页要松手后才能截图：关闭"目标页未就绪就只跟 20% 位移"的阻尼，拖动完全跟手。
        binding.pageTurnView.trackFingerWithoutTarget = true
        // 已经有可显示的画面（离开时的整页快照/封面占位）就保留到首屏真实位图到达为止。
        // 之前这里无条件 setContent(null)，会把刚铺上的快照清掉，
        // 首屏要等抓图完成才回来，看起来就是"正文先出现→变空白→又出现"。
        val pv = binding.pageTurnView
        val keepSnapshot = pv.currentBitmap() != null
        if (!keepSnapshot && pv.currentPlaceholder() == null) {
            pv.setContent(null, epubBackground())
        }
        Log.d(
            "EpubPaged",
            "进入分页 progress=$progress 保留已有画面=$keepSnapshot " +
                "（有占位=${pv.currentPlaceholder() != null}）"
        )
        // 预先把抓图遮罩窗口挂起来（透明），抓图时只切 alpha，WebView 不会被露出一帧。
        ensureCaptureShield()
        // 只在书首（进度 0）用封面占位；续读直接等目标页截图，避免先闪一张封面。
        if (normalizeProgress(progress) <= 0) loadCoverPlaceholder()
        binding.epubWeb.evaluateJavascript(pagedCssScript(), null)
        val web = binding.epubWeb
        if (web.width > 0 && web.height > 0) {
            val cachedPages = EpubPageCountCache.load(this, book.id, pageLayoutFingerprint())
            if (cachedPages != null) {
                // 排版指纹命中：页数直接复用，跳过"注入 CSS → 读 scrollWidth → 轮询修正"这一整段。
                // 仍然要等 WebView 走一遍布局才能滚到目标页，但不用再等测量结果回来。
                Log.d(
                    "EpubPaged",
                    "页数缓存命中 pages=$cachedPages progress=$progress " +
                        "指纹=${pageLayoutFingerprint()}"
                )
                epubPageCount = cachedPages
                pageCount = cachedPages
                pageIndex = pageFromProgress(progress, cachedPages)
                showEpubPage(pageIndex)
                epubInitialShown = true
                epubShownPendingImages = false
                restoring = false
                updatePagedProgress()
                prefetchEpubNeighbours()
                // 后台复核：图片解码/字体环境与缓存不一致时，测量结果会把页码纠正回来。
                requestEpubPageCount(progress, 0)
                return
            }
        }
        web.doOnLayout {
            // 真机排查：确认翻页层盖在 WebView 之上且分栏可横向滚动。
            val parent = binding.pageTurnView.parent as? ViewGroup
            val pvIndex = parent?.indexOfChild(binding.pageTurnView) ?: -1
            val webIndex = parent?.indexOfChild(binding.epubWeb) ?: -1
            Log.d(
                "EpubPaged",
                "分页层检查 pvShown=${binding.pageTurnView.isShown} " +
                    "pv=${binding.pageTurnView.width}x${binding.pageTurnView.height} " +
                    "web=${binding.epubWeb.width}x${binding.epubWeb.height} " +
                    "pvIndex=$pvIndex webIndex=$webIndex pvOnTop=${pvIndex > webIndex} " +
                    "hScrollBar=${binding.epubWeb.isHorizontalScrollBarEnabled}"
            )
            // 不再固定等 280ms：多栏 CSS 注入后读一次 scrollWidth 就会触发同步重排，
            // 量不准再快速重试（见 requestEpubPageCount），别把首屏硬拖过 1 秒。
            requestEpubPageCount(progress, 0)
        }
    }

    /**
     * 分栏页数只在这份"排版指纹"内有效：设备显示尺寸、字体排版参数、页边距、
     * 分栏 CSS 版本，以及合成 HTML 的长度与修改时间。任一变化都必须重新测量。
     */
    private fun pageLayoutFingerprint(): String {
        val html = webBook?.htmlFile
        val metrics = resources.displayMetrics
        return buildString {
            append(binding.epubWeb.width).append('x').append(binding.epubWeb.height)
            append("|d").append(metrics.density)
            append("|f").append(style.fontSizeSp).append(',').append(style.fontWeight)
            append(',').append(style.letterSpacingEm).append(',').append(style.lineSpacing)
            append(',').append(style.paragraphSpacingDp)
            append("|m").append(EPUB_SIDE_MARGIN_PX)
            append("|css").append(PAGED_CSS_VERSION)
            append("|h").append(html?.length() ?: 0).append(':').append(html?.lastModified() ?: 0)
        }
    }

    /** 页面快照只和书、页码、排版参数、底色绑定；任一不同就不用，避免闪一页错排版。 */
    private fun snapshotSignature(): String = buildString {
        append(style.fontSizeSp).append(',').append(style.fontWeight)
        append(',').append(style.letterSpacingEm).append(',').append(style.lineSpacing)
        append(',').append(style.paragraphSpacingDp)
        append(",bg").append(style.bgColor)
    }

    private fun snapshotFile(): File = File(cacheDir, "page_snapshot/${book.id}.jpg")

    /**
     * 离开阅读页时把当前整页位图存到磁盘。系统在息屏/后台回收 Activity 后重新打开这本书时，
     * 先用这张快照顶上，避免"第一眼空白、之后才出现正文"。
     */
    private fun savePageSnapshot() {
        if (!isEpub || !paged) return
        val bitmap = currentPageBitmap?.takeUnless { it.isRecycled } ?: return
        val progress = currentProgress
        val signature = snapshotSignature()
        val file = snapshotFile()
        Thread {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, file.name + ".tmp")
                FileOutputStream(tmp).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
                }
                if (tmp.length() > 0) {
                    if (file.exists()) file.delete()
                    if (tmp.renameTo(file)) {
                        snapshotPrefs.edit()
                            .putString(book.id, "$progress|$signature")
                            .apply()
                        Log.d("EpubPaged", "页面快照已保存 progress=$progress")
                    }
                }
            }.onFailure { Log.w("EpubPaged", "页面快照保存失败", it) }
        }.start()
    }

    /** 开书时如果磁盘上有同一页的快照，先铺上去，正文截图就绪后再无缝替换。 */
    private fun showPageSnapshotIfAvailable() {
        if (!isEpub || !paged) return
        val progress = normalizeProgress(startValue)
        if (progress <= 0) return
        val meta = snapshotPrefs.getString(book.id, null) ?: return
        val separator = meta.indexOf('|')
        if (separator <= 0) return
        if (meta.substring(0, separator).toIntOrNull() != progress) return
        if (meta.substring(separator + 1) != snapshotSignature()) return
        val file = snapshotFile()
        if (!file.exists()) return
        lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                }.getOrNull()
            }
            if (bitmap == null) return@launch
            if (!paged || !isEpub || isFinishing || isDestroyed || currentPageBitmap != null) {
                bitmap.recycle()
                return@launch
            }
            Log.d("EpubPaged", "开书快照命中 progress=$progress")
            binding.pageTurnView.setContent(bitmap, epubBackground())
        }
    }

    /**
     * 分栏页数需要等 CSS 多栏布局生效后才能量准。首次结果可能仍是 1，
     * 因此先按当前结果展示，再轮询几次修正，避免把可翻页的书误判成单页。
     */
    private fun requestEpubPageCount(progress: Int, attempt: Int) {
        if (!paged || !isEpub) return
        binding.epubWeb.evaluateJavascript(pageStateScript()) { value ->
            if (!paged || !isEpub) return@evaluateJavascript
            val parts = value?.trim('"')?.split(',')
            var measured = parts?.getOrNull(0)?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1
            val loaded = parts?.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
            val imageTotal = parts?.getOrNull(2)?.trim()?.toIntOrNull() ?: 0
            val innerWidth = parts?.getOrNull(3)?.trim()?.toIntOrNull() ?: 0
            val columnWidth = parts?.getOrNull(4)?.trim() ?: "-"
            val scrollWidth = parts?.getOrNull(5)?.trim() ?: "-"
            val viewportDiag = parts?.getOrNull(6)?.trim() ?: "-"
            val web = binding.epubWeb
            val jsPages = measured
            if (measured <= 1 && web.width > 0) {
                // JS 尚未反映分栏宽度时，用 WebView 原生水平滚动范围兜底（向上取整）。
                val native = (web.horizontalRange + web.width - 1) / web.width
                if (native > measured) measured = native
            }
            Log.d(
                "EpubPaged",
                "页数测量 attempt=$attempt pages=$measured iw=$innerWidth cw=$columnWidth " +
                    "sw=$scrollWidth vp=$viewportDiag js=$value nativeRange=${web.horizontalRange} " +
                    "webW=${web.width} 图片=$loaded/$imageTotal 当前=$epubPageCount progress=$progress"
            )
            // 一旦量到多页，后续测量结果不再回退成 1；量不到时按未知处理（允许先翻、翻完再校准）。
            val imagesPending = imageTotal > 0 && loaded < imageTotal
            val imagesReady = !imagesPending
            if (jsPages > 1 && imagesReady && web.width > 0) {
                // 图片都解码完的测量结果才可信：页数按排版指纹落盘，下次开书直接复用。
                val fingerprint = pageLayoutFingerprint()
                if (fingerprint != lastSavedPageFingerprint) {
                    EpubPageCountCache.save(this, book.id, fingerprint, jsPages)
                    lastSavedPageFingerprint = fingerprint
                    Log.d("EpubPaged", "页数缓存已写入 pages=$jsPages")
                }
            }
            // 首屏等图片解码完再截图（最多等约 3s），否则第一帧封面尺寸不对，之后才"放大"变正常。
            val firstDisplayAllowed = imagesReady || attempt >= 10
            val needRefresh = epubInitialShown && imagesReady && epubShownPendingImages
            if (measured > 1 && firstDisplayAllowed && (measured != epubPageCount || needRefresh)) {
                if (needRefresh) pageCache.remove(pageIndex)
                epubPageCount = measured
                pageCount = measured
                pageIndex = pageFromProgress(progress, measured)
                epubScrollTo(pageIndex)
                showEpubPage(pageIndex)
                epubInitialShown = true
                epubShownPendingImages = imagesPending
                restoring = false
                updatePagedProgress()
                prefetchEpubNeighbours()
            } else if (measured <= 1 && epubPageCount <= 1 && firstDisplayAllowed &&
                attempt >= 10 && (!epubInitialShown || needRefresh)
            ) {
                // 只有确认量不到多页（多次轮询后仍为 1）才按单页书展示。
                // 否则首屏会先显示第 0 页再跳到上次位置，产生"闪一下第一页"。
                if (needRefresh) pageCache.remove(pageIndex)
                pageIndex = pageFromProgress(progress, epubPageCount)
                epubScrollTo(pageIndex)
                showEpubPage(pageIndex)
                epubInitialShown = true
                epubShownPendingImages = imagesPending
                restoring = false
                updatePagedProgress()
            }
            // 图片解码完成后列高/列数还会变化，图片未全部就绪或首屏还没出时继续轮询。
            if ((measured <= 1 || imagesPending || !epubInitialShown) && attempt < 12) {
                // 前几次快速轮询：多栏 CSS 生效、图片解码通常几十毫秒内完成，
                // 之前固定 300ms 一次会把有阅读记录的书硬拖到 1 秒以上才出正文。
                val delay = if (attempt < 4) 60L else 300L
                binding.epubWeb.postDelayed(
                    { requestEpubPageCount(progress, attempt + 1) },
                    delay
                )
            }
        }
    }

    private fun epubBackground(): Int = style.bgColor

    private fun showEpubPage(index: Int, retried: Boolean = false) {
        pageIndex = index
        val cached = pageCache[index]
        if (cached != null && cached.width == binding.epubWeb.width &&
            cached.height == binding.epubWeb.height
        ) {
            currentPageBitmap = cached
            binding.pageTurnView.setContent(cached, epubBackground())
            return
        }
        pageCache.remove(index)
        // 抓图前确保遮罩窗口已就绪（后续只切 alpha，不会露出下层 WebView）。
        ensureCaptureShield()
        // 截图期间保留上一页画面，避免目标页尚未就绪时出现空白。
        captureEpubPage(index) { bitmap ->
            Log.d(
                "EpubPaged",
                "首屏/跳页截图：index=$index ok=${bitmap != null} 当前页=$pageIndex " +
                    "进书耗时=${SystemClock.uptimeMillis() - openStartedAt}ms"
            )
            if (bitmap != null && pageIndex == index &&
                bitmap.width == binding.epubWeb.width &&
                bitmap.height == binding.epubWeb.height
            ) {
                cacheBitmap(index, bitmap)
                currentPageBitmap = bitmap
                binding.pageTurnView.setContent(bitmap, epubBackground())
            } else if (bitmap != null && pageIndex == index) {
                // 尺寸已变（首帧布局/旋屏）：丢掉旧尺寸位图重截，避免被拉满屏幕造成"封面放大瞬间"。
                Log.d(
                    "EpubPaged",
                    "首屏/跳页位图尺寸过期 ${bitmap.width}x${bitmap.height} " +
                        "当前=${binding.epubWeb.width}x${binding.epubWeb.height}"
                )
                binding.epubWeb.postDelayed(
                    { if (paged && pageIndex == index) showEpubPage(index, true) },
                    150L
                )
            } else if (bitmap == null && !retried && paged && pageIndex == index) {
                // 首次截图可能撞上排版/图片解码尚未稳定，补一次，避免停在无内容状态无法翻页。
                binding.epubWeb.postDelayed({ if (paged && pageIndex == index) showEpubPage(index, true) }, 300L)
            }
        }
    }

    private fun pagedCssScript(): String {
        val css = """
            html{height:100vh!important;max-width:none!important;width:auto!important;overflow-x:auto!important;overflow-y:hidden!important;}
            body{height:100vh!important;max-width:none!important;width:auto!important;column-width:100vw!important;column-gap:0!important;column-fill:auto!important;margin:0!important;padding:0!important;overflow:visible!important;}
            body>section,body>div,section,div,p,figure,table,h1,h2,h3,h4,h5,h6{max-width:100%!important;box-sizing:border-box!important;}
            /* 书内部分段落写死 width:100%，叠加 22px 页边距后会越出右边界，强制按容器自动宽度排版。 */
            p{width:auto!important;height:auto!important;}
            h1,h2,h3,h4,h5,h6{white-space:normal!important;}
            p,div,section,li,td,th,h1,h2,h3,h4,h5,h6,a,span{overflow-wrap:anywhere!important;word-break:break-word!important;}
            /* 书内写死高度/行高的块在分栏里会被硬压进当前页，造成文字重叠；
               统一放开高度并继承同一行高，放不下的内容由分栏顺延到下一页。 */
            body *{max-height:none!important;min-height:0!important;line-height:inherit!important;}
            div,section,article,figure,table,tr,td,th,li,ul,ol,blockquote{height:auto!important;max-height:none!important;min-height:0!important;}
            p,li,td,th,blockquote{orphans:1!important;widows:1!important;}
            /* 多栏下 Chromium 对表格的切片绘制会错位：目录页的单行多列表格会叠到后面几页的正文上。
               把表格降级为块级流后内容能按普通块正常分栏，不会再出现文字重叠。 */
            table,tbody,tr,td,th{display:block!important;width:auto!important;height:auto!important;}
            img,video,svg{display:block!important;float:none!important;width:auto!important;height:auto!important;max-width:100%!important;max-height:calc(100vh - 16px)!important;margin:0 auto!important;break-inside:avoid!important;page-break-inside:avoid!important;-webkit-column-break-inside:avoid!important;}
            div.duokan-image-single,div.duokan-image-gallery,div.duokan-image-gallery-cell,div.float-img,div.img-hr{float:none!important;width:auto!important;max-width:100%!important;margin:0 auto!important;break-inside:avoid!important;page-break-inside:avoid!important;}
            div.pgbkb{break-before:column!important;page-break-before:always!important;}
            div.pgbka{break-after:column!important;page-break-after:always!important;}
            /* 每章从新的一页开始，目录跳转才能精确落在该章第一页（跳过卷首避免多出空白页）。 */
            body>section{break-before:column!important;page-break-before:always!important;}
            body>section:first-child{break-before:auto!important;page-break-before:auto!important;}
            /* 文末补偿列：撑大可滚动宽度，让最后一页能滚到最左侧（见 pagedTailJs）。 */
            .paged-tail-col{width:1px!important;height:1px!important;margin:0!important;padding:0!important;
                border:0!important;visibility:hidden!important;overflow:hidden!important;break-before:column!important;
                page-break-before:always!important;-webkit-column-break-before:always!important;}
            ::-webkit-scrollbar{display:none!important;}
        """.trimIndent()
        return "(function(){var o=document.getElementById('scroll-style');if(o)o.remove();" +
            "var s=document.getElementById('paged-style');" +
            "if(!s){s=document.createElement('style');s.id='paged-style';" +
            "document.head.appendChild(s);}s.innerHTML=${JSONObject.quote(css)};" +
            "document.body.getBoundingClientRect();$pagedTailJs" +
            "window.scrollTo(0,0);})();"
    }

    /** 滚动模式：彻底关闭横向分栏与横向滚动，避免从右往左拖出空白。 */
    private fun scrollModeCssScript(): String {
        val css = """
            html,body{max-width:100%!important;width:auto!important;overflow-x:hidden!important;}
            body{column-width:auto!important;column-count:auto!important;column-gap:normal!important;column-fill:balance!important;}
            body *{max-width:100%!important;box-sizing:border-box!important;}
            /* 清除书内 width:100% + 页边距造成的右侧 22px 越界（作者/插画师介绍段落等）。 */
            p{width:auto!important;height:auto!important;}
            h1,h2,h3,h4,h5,h6{white-space:normal!important;}
            p,div,section,li,td,th,a,span{overflow-wrap:anywhere!important;word-break:break-word!important;}
            img,video,svg{display:block!important;float:none!important;width:auto!important;height:auto!important;max-width:100%!important;margin:0 auto!important;}
            div.float-img,div.img-hr,div.duokan-image-single,div.duokan-image-gallery,div.duokan-image-gallery-cell{float:none!important;width:auto!important;max-width:100%!important;margin-left:auto!important;margin-right:auto!important;}
            ::-webkit-scrollbar{display:none!important;}
        """.trimIndent()
        return "(function(){var s=document.getElementById('scroll-style');" +
            "if(!s){s=document.createElement('style');s.id='scroll-style';" +
            "document.head.appendChild(s);}s.innerHTML=${JSONObject.quote(css)};" +
            "var cs=document.querySelectorAll('.paged-tail-col');" +
            "for(var i=cs.length-1;i>=0;i--)cs[i].remove();" +
            "window.scrollTo(0,window.scrollY);})();"
    }

    private fun removePagedCssScript(): String =
        "(function(){var s=document.getElementById('paged-style');if(s)s.remove();" +
            "window.scrollTo(0,0);})();"

    /** 分栏页宽：取 body 的计算列宽（column-width:100vw），避免 WebView 下 body 宽度异常导致页数恒为 1、无法翻页。 */
    private val pagedWidthJs: String =
        "parseFloat(window.getComputedStyle(document.body).columnWidth)||" +
            "window.innerWidth||document.documentElement.clientWidth||1"

    /**
     * 文末补偿列。
     * 部分 WebView 的 window.innerWidth（本机 1440）比真实可视宽度（visualViewport.width=360）大，
     * 横向滚动上限按 innerWidth 计算，导致最后 innerWidth-pw 宽度内的页永远滚不到。
     * 在正文末尾补同样数量的空列，把 scrollWidth 撑到「最后一页起点 + innerWidth」，
     * 页数统计时再把这部分减掉（tailK）。
     */
    private val pagedTailJs: String =
        "var pw=$pagedWidthJs;" +
            "var K=Math.min(8,Math.max(0,Math.ceil(((window.innerWidth||0)-pw)/pw)));" +
            "var cs=document.querySelectorAll('.paged-tail-col');" +
            "for(var i=cs.length;i<K;i++){var c=document.createElement('div');" +
            "c.className='paged-tail-col';document.body.appendChild(c);}" +
            "for(var j=cs.length-1;j>=K;j--){cs[j].remove();}" +
            "var tailK=K;"

    /** 页数 + 图片解码进度 + 分栏诊断值，便于真机 logcat 定位。 */
    private fun pageStateScript(): String =
        "(function(){var i=document.images||[],ok=0;" +
            "for(var k=0;k<i.length;k++){if(i[k].complete&&i[k].naturalWidth>0)ok++;}" +
            "var d=document.documentElement,b=document.body;" +
            "var pw=$pagedWidthJs;$pagedTailJs" +
            "var sw=Math.max(d.scrollWidth||0,b?b.scrollWidth||0:0);" +
            "sw-=tailK*pw;" +
            "var vv=window.visualViewport,mv=document.querySelector('meta[name=viewport]');" +
            "var diag=window.devicePixelRatio+'|'+(vv?vv.width:0)+'|'+(vv?vv.scale:0)+'|'+" +
            "d.clientWidth+'|'+(b?b.clientWidth:0)+'|'+(b?b.offsetWidth:0)+'|'+" +
            "(mv?mv.content:'-');" +
            "return [Math.max(1,Math.ceil(sw/pw-0.001)),ok,i.length," +
            "window.innerWidth||0,pw,sw].join(',')+','+diag;})();"

    /** 目录锚点所在页：返回「页码,总页数」，分页模式直接按这个页码落页。 */
    private fun epubChapterPageScript(anchor: String): String =
        "(function(){var e=document.getElementById(${JSONObject.quote(anchor)});" +
            "if(!e)return '-1,0';var d=document.documentElement,b=document.body;" +
            "var pw=$pagedWidthJs;$pagedTailJs" +
            "var sw=Math.max(d.scrollWidth||0,b?b.scrollWidth||0:0)-tailK*pw;" +
            "var pages=Math.max(1,Math.ceil(sw/pw-0.001));" +
            "var r=e.getBoundingClientRect();" +
            "var x=r.left+(window.scrollX||window.pageXOffset||0);" +
            "return [Math.max(0,Math.round(x/pw)),pages].join(',');})();"

    private fun epubScrollTo(index: Int) {
        // 与 pageStateScript 使用同一个列宽，避免步长与测量不一致越翻越偏。
        binding.epubWeb.evaluateJavascript(
            "(function(){var pw=$pagedWidthJs;window.scrollTo($index*pw,0);})();",
            null
        )
    }

    /** 目录/搜索导致页面自行滚动后，把页码同步回进度。 */
    private fun syncEpubPageFromScroll() {
        if (!paged) return
        binding.epubWeb.evaluateJavascript(
            "(function(){var pw=$pagedWidthJs;" +
                "return Math.round((window.scrollX||window.pageXOffset||0)/pw);})()"
        ) { value ->
            if (!paged) return@evaluateJavascript
            val index = value?.trim('"')?.toIntOrNull() ?: return@evaluateJavascript
            pageIndex = index.coerceIn(0, (epubPageCount - 1).coerceAtLeast(0))
            showEpubPage(pageIndex)
            updatePagedProgress()
        }
    }

    private fun exitPagedMode(keep: Int, keepOffset: Int = -1) {
        cancelTxtPaging()
        epubCaptureGeneration++
        // 先藏 WebView 再关翻页层：顺序反了会有一两帧把分页画面（下一页）直接露出来。
        if (isEpub) binding.epubWeb.visibility = View.INVISIBLE
        binding.pageTurnView.isVisible = false
        dismissCaptureShield()
        epubCaptureQueue.clear()
        epubCaptureBusy = false
        pendingTargetIndex = -1
        pendingTargetDirection = 0
        clearPageCache()
        clearTxtCaches()
        if (isEpub) {
            // 重排期间 WebView 保持隐藏：分页残留画面（下一页）在滚动模式下会一闪而过。
            binding.epubWeb.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            binding.epubWeb.isHorizontalScrollBarEnabled = false
            binding.epubWeb.evaluateJavascript(removePagedCssScript(), null)
            binding.epubWeb.evaluateJavascript(scrollModeCssScript(), null)
            binding.epubWeb.postDelayed({
                // 等滚动脚本真正执行完再显示，避免先露出重排前的分页画面（闪烁下一页）。
                binding.epubWeb.evaluateJavascript(scrollPercentScript(keep)) {
                    binding.epubWeb.postDelayed({
                        if (!isFinishing && !isDestroyed && !paged) {
                            binding.epubWeb.visibility = View.VISIBLE
                        }
                    }, 100L)
                }
                currentProgress = keep
                restoring = false
                updateChrome()
                persistProgress()
            }, 220L)
        } else {
            // 同样先藏列表：等滚动到目标位置再显示，避免露出分页前的旧位置（闪一下上一页/下一页）。
            val list = binding.textList
            list.visibility = View.INVISIBLE
            startValue = keep
            currentProgress = keep
            restoreTxt(keepOffset)
            list.postDelayed({
                if (!paged) list.visibility = View.VISIBLE
            }, 120L)
        }
    }

    private fun setupPageTurnView() {
        binding.pageTurnView.mode = pageMode
        binding.pageTurnView.listener = object : PageTurnView.Listener {
            override fun hasPage(direction: Int): Boolean {
                if (!paged) return false
                if (isEpub) {
                    // 页数仍为 1 时，用户一尝试翻页就节流重测，避免图片加载完成前量到的单页结果一直生效。
                    if (epubPageCount <= 1 && direction > 0) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastEpubCountCheck > 800L) {
                            lastEpubCountCheck = now
                            requestEpubPageCount(currentProgress, 8)
                        }
                        // 页数未知时不当作边界：先允许翻页，成功落页后再按实际页数校准。
                        Log.d("EpubPaged", "hasPage(dir=$direction)=true（页数未知，先允许翻页）")
                        return true
                    }
                    val ok = (pageIndex + direction) in 0 until epubPageCount
                    Log.d(
                        "EpubPaged",
                        "hasPage(dir=$direction)=$ok pageIndex=$pageIndex " +
                            "epubPageCount=$epubPageCount"
                    )
                    return ok
                }
                val spec = txtSpec ?: return false
                val total = content?.text?.length ?: 0
                return if (direction > 0) spec.end < total else spec.start > 0
            }

            override fun requestTarget(direction: Int, allowCapture: Boolean) =
                prepareTarget(direction, allowCapture)

            override fun commitTurn(direction: Int) = commitPageTurn(direction)

            override fun onCenterTap() = toggleBars()

            override fun isChromeExpanded(): Boolean = barsVisible
        }
    }

    private fun prepareTarget(direction: Int, allowCapture: Boolean = true) {
        if (!isEpub) {
            prepareTxtTarget(direction)
            return
        }
        val index = pageIndex + direction
        if (index < 0 || (epubPageCount > 1 && index >= epubPageCount)) {
            Log.d(
                "EpubPaged",
                "prepareTarget 越界：index=$index count=$epubPageCount dir=$direction"
            )
            // 明确告知翻页层目标页不可用，避免挂起提交一直等待。
            binding.pageTurnView.setTarget(null, direction)
            return
        }
        pageCache[index]?.let {
            if (!it.isRecycled && it.width == binding.epubWeb.width &&
                it.height == binding.epubWeb.height
            ) {
                Log.d("EpubPaged", "prepareTarget 命中缓存：index=$index dir=$direction")
                binding.pageTurnView.setTarget(it, direction)
                return
            }
            pageCache.remove(index)
        }
        if (!allowCapture) {
            // 拖动跟手阶段只做缓存探测：抓图要隐藏翻页层，不能在这里触发。
            return
        }
        Log.d(
            "EpubPaged",
            "prepareTarget 请求截图：index=$index dir=$direction 页数=$epubPageCount"
        )
        pendingTargetDirection = direction
        pendingTargetIndex = index
        captureTargetWithRetry(direction, index, retried = false)
    }

    /** 目标页截图失败时 600ms 重试一次；仍失败则显式记录并保持原位，不静默。 */
    private fun captureTargetWithRetry(direction: Int, index: Int, retried: Boolean) {
        if (binding.pageTurnView.isSettling()) {
            // 动画期间禁止抓图（抓图会隐藏翻页层露出 WebView），落地后再继续。
            binding.epubWeb.postDelayed({
                val wanted = pendingTargetIndex == index &&
                    pendingTargetDirection == direction && pageIndex + direction == index
                if (wanted && paged && isEpub) {
                    captureTargetWithRetry(direction, index, retried)
                } else if (pendingTargetIndex == index) {
                    // 只有这次请求仍是当前请求时才复位翻页层；
                    // 否则会把用户新手势刚建立的目标状态一起清掉（同方向连滑时尤其明显）。
                    binding.pageTurnView.setTarget(null, direction)
                }
            }, 200L)
            return
        }
        captureEpubPage(index, priority = true) { bitmap ->
            val stillWanted = pendingTargetIndex == index &&
                pendingTargetDirection == direction && pageIndex + direction == index
            Log.d(
                "EpubPaged",
                "prepareTarget 截图结果：index=$index dir=$direction ok=${bitmap != null} " +
                    "wanted=$stillWanted retried=$retried"
            )
            if (bitmap != null) {
                if (looksLikeCurrentPage(bitmap, index)) {
                    if (!retried) {
                        // 抓到的是切页前的旧帧：先不缓存，等下一帧再截一次。
                        // 注意不能 recycle：同一张位图可能同时分发给预取回调。
                        Log.w("EpubPaged", "目标页截图仍是当前页，350ms 后重试 index=$index")
                        binding.epubWeb.postDelayed({
                            val wanted = pendingTargetIndex == index &&
                                pendingTargetDirection == direction && pageIndex + direction == index
                            if (wanted && paged && isEpub) {
                                captureTargetWithRetry(direction, index, true)
                            } else if (pendingTargetIndex == index) {
                                binding.pageTurnView.setTarget(null, direction)
                            }
                        }, 350L)
                        return@captureEpubPage
                    }
                    // 重试后仍然一致：可能确实是空白页，按正常页接受，避免卡住翻页。
                    Log.w("EpubPaged", "重试后目标页与当前页一致，按正常页接受 index=$index")
                }
                cacheBitmap(index, bitmap)
                if (stillWanted) binding.pageTurnView.setTarget(bitmap, direction)
                return@captureEpubPage
            }
            if (!stillWanted) {
                Log.d("EpubPaged", "目标页截图失败但已切页，丢弃 index=$index")
                return@captureEpubPage
            }
            if (!retried) {
                Log.w("EpubPaged", "目标页截图失败，600ms 后重试 index=$index dir=$direction")
                binding.epubWeb.postDelayed({
                    val wanted = pendingTargetIndex == index &&
                        pendingTargetDirection == direction && pageIndex + direction == index
                    if (wanted && paged && isEpub) {
                        captureTargetWithRetry(direction, index, true)
                    } else {
                        Log.d("EpubPaged", "重试前已切页，放弃 index=$index")
                    }
                }, 600L)
            } else {
                Log.w(
                    "EpubPaged",
                    "目标页重试后仍失败，保持原位 index=$index dir=$direction " +
                        "（页数=$epubPageCount 页宽=${binding.epubWeb.width}）"
                )
                binding.pageTurnView.setTarget(null, direction)
            }
        }
    }

    private fun commitPageTurn(direction: Int) {
        if (isEpub) {
            val target = pageIndex + direction
            // 缓存里没有时退回翻页层手里这张目标位图：它就是用户看着滑进来的那一页，
            // 直接用可以避免"动画演完了却没翻页"。
            val bitmap = pageCache[target]?.takeUnless { it.isRecycled }
                ?: binding.pageTurnView.currentTarget()?.takeUnless { it.isRecycled }
            if (bitmap == null) {
                Log.w("EpubPaged", "提交失败：index=$target 没有缓存位图，回弹")
                return
            }
            pageIndex = target
            pendingTargetIndex = -1
            pendingTargetDirection = 0
            if (epubPageCount <= pageIndex) {
                // 页数未知时先允许翻到新页，随后重测把真实页数补齐。
                epubPageCount = pageIndex + 1
                pageCount = epubPageCount
                Log.d("EpubPaged", "页数未知，按落页校准为 $epubPageCount 并重测")
                requestEpubPageCount(currentProgress, 8)
            }
            currentPageBitmap = bitmap
            binding.pageTurnView.setContent(bitmap, epubBackground())
            lastTurnCommitAt = SystemClock.uptimeMillis()
            // 分页时正文被翻页层完全盖住，不再把 WebView 拉回当前页（会多一次整页重绘）。
            prefetchEpubNeighbours(direction)
            updatePagedProgress()
            return
        }
        val spec = (if (direction > 0) txtNextSpec else txtPrevSpec) ?: return
        val bitmap = txtBitmapCache[spec.start]?.takeUnless { it.isRecycled } ?: return
        txtSpec = spec
        txtNextSpec = null
        txtPrevSpec = null
        currentPageBitmap = bitmap
        binding.pageTurnView.setContent(bitmap, style.bgColor)
        rememberSpec(spec)
        cacheTxtSpec(spec)
        cacheTxtBitmap(spec, bitmap)
        currentProgress = offsetToProgress(spec.start)
        updateChrome()
        scheduleSave()
        prefetchTxtNeighbours(pagedGeneration)
    }

    private var epubCaptureBusy = false
    /**
     * 「更多」菜单是否正在显示。
     * 抓图遮罩是独立全屏窗口，抓图时会整屏盖住几十毫秒，把菜单也一起挡住，
     * 表现出来就是"点更多后菜单闪一下"。菜单期间暂停后台抓图，关闭后再继续；
     * 阅读设置面板不在此列——它要靠抓图做字号/行距的实时预览。
     */
    private var moreMenuShowing = false

    private fun endMoreMenu() {
        moreMenuShowing = false
        if (paged && isEpub) {
            drainEpubCaptureQueue()
            pumpEpubPrefetch()
        }
    }
    /** 每次进入/退出分页自增，用于丢弃切换动画后仍在飞行中的截图。 */
    private var epubCaptureGeneration = 0
    private val epubCaptureQueue = ArrayDeque<() -> Unit>()
    /** 同一页的并发截图请求合并为一次，回调统一分发，避免重复抓图拖慢目标页。 */
    private val epubCaptureWaiters = HashMap<Int, MutableList<(Bitmap?) -> Unit>>()
    /**
     * 该页抓图是否"只是预取"：预取抓图要隐藏翻页层，一旦用户开始手势就让路，
     * 否则连续翻页时手势总落在遮罩期，表现为"滑了却没翻页"和卡顿。
     * 同一页只要有一个真实的目标页请求合并进来，就降级为不可中断。
     */
    private val epubCaptureAbortable = HashMap<Int, Boolean>()
    /**
     * 该机型 WebView.draw() 是否只画出背景（OPPO 等）；确认后直接走 PixelCopy。
     * 结论要落盘：否则每次冷启动第一张页面图都要先白试两次试画（约 350ms），
     * 续读时这 350ms 全加在"进书等一秒"里。
     */
    private var epubDrawUnreliable = false
    private val capturePrefs by lazy { getSharedPreferences("epub_capture", MODE_PRIVATE) }
    private val snapshotPrefs by lazy { getSharedPreferences("epub_snapshot", MODE_PRIVATE) }
    /** 抓图遮罩：独立窗口显示当前页，PixelCopy 只拷 Activity 窗口，因此不会被截进页面位图。 */
    private var shieldDialog: Dialog? = null
    private var shieldRoot: FrameLayout? = null
    private var shieldImage: ImageView? = null
    private var shieldLabel: TextView? = null
    private var shieldFirstFrameLogged = false
    /** 抓图遮罩的"冻结帧"：内容与抓图前的屏幕像素一致，隐藏翻页层/工具栏时看不出变化。 */
    private var shieldFrame: Bitmap? = null

    /** 单线程串行截取 WebView 页面，避免连续翻页并发渲染。 */
    private fun captureEpubPage(
        index: Int,
        priority: Boolean = false,
        prefetch: Boolean = false,
        onDone: (Bitmap?) -> Unit
    ) {
        // 页数未知（<=1）时不把翻页方向当作越界，先截出来再校准。
        if (index < 0 || (epubPageCount > 1 && index >= epubPageCount)) {
            Log.d("EpubPaged", "截图拒绝：index=$index 页数=$epubPageCount")
            onDone(null)
            return
        }
        val waiters = epubCaptureWaiters[index]
        if (waiters != null) {
            waiters.add(onDone)
            if (!prefetch) epubCaptureAbortable[index] = false
            return
        }
        epubCaptureWaiters[index] = mutableListOf(onDone)
        epubCaptureAbortable[index] = prefetch
        val job = { doCaptureEpubPage(index) }
        // 用户正在等的目标页插队，别排在预取后面。
        if (priority) epubCaptureQueue.addFirst(job) else epubCaptureQueue.addLast(job)
        drainEpubCaptureQueue()
    }

    /** 用户是否正在操作翻页层：预取抓图遇到手势立即让路，不抢着隐藏翻页层。 */
    private fun isUserInteracting(): Boolean {
        val pv = binding.pageTurnView
        return pv.isTouching() || !pv.isIdle()
    }

    /** 该页抓图是否可以被用户手势打断（仅预取且没有真实请求合并进来）。 */
    private fun shouldAbortCapture(index: Int): Boolean =
        epubCaptureAbortable[index] == true && isUserInteracting()

    private fun drainEpubCaptureQueue() {
        if (epubCaptureBusy) return
        // 弹层显示期间不开始新抓图：遮罩窗口会把弹层一起盖住几十毫秒（弹层闪烁）。
        if (moreMenuShowing) return
        val job = epubCaptureQueue.removeFirstOrNull() ?: return
        epubCaptureBusy = true
        job()
    }

    private fun doCaptureEpubPage(index: Int) {
        val web = binding.epubWeb
        if (web.width <= 0 || web.height <= 0) {
            Log.d("EpubPaged", "截图跳过：WebView 尺寸为 0 index=$index")
            finishEpubCapture(null, index)
            return
        }
        if (shouldAbortCapture(index)) {
            // 预取抓图还没开始，用户已经按下：直接放弃，别让这次抓图再抢占手势。
            Log.d("EpubPaged", "预取抓图让路：用户正在操作 index=$index")
            finishEpubCapture(null, index)
            return
        }
        val gen = epubCaptureGeneration
        var started = false
        fun startCapture() {
            if (started) return
            started = true
            if (gen != epubCaptureGeneration || !paged) {
                // 已切走分页（例如切到滚动模式）：丢弃这次截图，避免把分页残留的下一页露出来。
                finishEpubCapture(null, index)
                return
            }
            captureWebBitmap(0, { bitmap ->
                // 不再回滚 WebView 的滚动位置：分页时翻页层完全盖住正文，
                // 每次回滚都会多触发一次整页重绘，连续翻页会明显卡顿。
                finishEpubCapture(bitmap, index)
            }, { shouldAbortCapture(index) })
        }
        // 滚动后先确认 scrollX 真正到位：CSS 重排期间滚动位置可能被重置，
        // 此时隐藏翻页层抓图会把"第一页"暴露出来（覆盖翻页闪现第一页）。
        fun verifyScroll(retried: Boolean) {
            web.evaluateJavascript(
                "(function(){var pw=$pagedWidthJs;return [Math.round(window.scrollX||0)," +
                    "Math.round($index*pw)].join(',');})();"
            ) { value ->
                val parts = value?.trim('"')?.split(',')
                val scrollX = parts?.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                val want = parts?.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                if (abs(scrollX - want) > 2 && !retried) {
                    Log.w(
                        "EpubPaged",
                        "截图前滚动位置不符 scrollX=$scrollX 期望=$want，重新滚动 index=$index"
                    )
                    epubScrollTo(index)
                    web.postDelayed({ verifyScroll(true) }, 160L)
                } else if (abs(scrollX - want) > 2) {
                    // 仍不到位就不要截：否则会抓成第一页并缓存进目标页。
                    Log.w(
                        "EpubPaged",
                        "滚动校验仍不符，放弃本次截图 index=$index scrollX=$scrollX 期望=$want"
                    )
                    finishEpubCapture(null, index)
                } else {
                    Log.d("EpubPaged", "截图前滚动校验 index=$index scrollX=$scrollX 期望=$want")
                    startCapture()
                }
            }
        }
        // 等滚动脚本执行完、WebView 把新位置真正画出来再截图；否则 PixelCopy
        // 会抓到滚动前的旧帧，表现为"翻页后还是原来那一页"。
        web.evaluateJavascript(
            "(function(){var pw=$pagedWidthJs;window.scrollTo($index*pw,0);" +
                "return [Math.round(window.scrollX||0),Math.round($index*pw),pw].join(',');})();"
        ) { scrollInfo ->
            // scrollX 与期望值不一致说明分页模式下横向滚动被锁住或列宽不一致。
            Log.d(
                "EpubPaged",
                "滚动定位 index=$index scrollX/期望/pw=$scrollInfo " +
                    "canH=${web.canScrollHorizontally(1)}/${web.canScrollHorizontally(-1)}"
            )
            awaitWebVisual(web) {
                // 软件层只做局部失效时会把上一滚动位置的旧瓦片留在图层里，截图会出现半页残影。
                // 重建一次图层强制整屏重绘；若重建把 scrollX 重置了，verifyScroll 会复查并重滚。
                runCatching {
                    web.setLayerType(View.LAYER_TYPE_NONE, null)
                    web.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    web.invalidate()
                }
                // 以前固定等 120ms 让软件层整屏重绘完。改成等"确实又画了一帧"：
                // 通常 2 帧（约 32ms）就够，进书/跳页能少等近 100ms。
                awaitWebVisual(web) {
                    waitFrames(web, 2) { verifyScroll(false) }
                }
            }
        }
        // 兜底：JS 回调异常丢失时仍继续截图，避免队列卡死。
        web.postDelayed({ startCapture() }, 800L)
    }

    /** 等 WebView 当前视觉状态就绪（滚动/换页已画好）再继续；超时兜底避免卡死队列。 */
    private fun awaitWebVisual(web: WebView, action: () -> Unit) {
        var fired = false
        fun fire() {
            if (fired) return
            fired = true
            action()
        }
        try {
            web.postVisualStateCallback(
                SystemClock.uptimeMillis(),
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) = fire()
                }
            )
        } catch (t: Throwable) {
            Log.w("EpubPaged", "postVisualStateCallback 不可用", t)
        }
        web.postDelayed({ fire() }, 400L)
    }

    /** WebView 离屏截图：最多重试两次，确认画面里真的有内容再返回。 */
    private fun captureWebBitmap(
        attempt: Int,
        onDone: (Bitmap?) -> Unit,
        abortCheck: () -> Boolean = { false }
    ) {
        val target = binding.epubWeb
        if (epubDrawUnreliable) {
            // draw 已确认在该机型只能画出背景：直接窗口抓图，省掉两次试画等待（约 350ms）。
            captureWindowRegion(target, onDone, abortCheck)
            return
        }
        target.postDelayed({
            val web = binding.epubWeb
            if (web.width <= 0 || web.height <= 0) {
                onDone(null)
                return@postDelayed
            }
            val bitmap = try {
                val bmp = Bitmap.createBitmap(web.width, web.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawColor(epubBackground())
                web.draw(canvas)
                bmp
            } catch (e: Exception) {
                Log.w("EpubPaged", "截图异常 attempt=$attempt", e)
                null
            } catch (e: OutOfMemoryError) {
                Log.w("EpubPaged", "截图 OOM attempt=$attempt", e)
                null
            }
            when {
                bitmap != null && bitmapHasContent(bitmap, epubBackground()) -> onDone(bitmap)
                attempt < 1 -> {
                    Log.d("EpubPaged", "draw 截图空白，重试 attempt=$attempt")
                    bitmap?.recycle()
                    web.invalidate()
                    captureWebBitmap(attempt + 1, onDone, abortCheck)
                }
                else -> {
                    // OPPO 等机型 WebView.draw() 始终只画出背景色，改用窗口 PixelCopy 兜底，
                    // 并记住该机型行为，后续截图不再空转试画。
                    Log.w("EpubPaged", "draw 连续空白，改用 PixelCopy 截图 attempt=$attempt")
                    epubDrawUnreliable = true
                    capturePrefs.edit().putBoolean("draw_unreliable", true).apply()
                    bitmap?.recycle()
                    captureWindowRegion(web, onDone, abortCheck)
                }
            }
        }, if (attempt == 0) 90L else 160L)
    }

    /**
     * 从窗口抓取 WebView 所在区域。窗口里必须只剩正文：翻页层、顶栏、底栏、页码
     * 任一留在画面里都会被烧进页面位图（点不到的工具栏映迹、底端页码重影）。
     * 隐藏后必须等窗口真正合成一帧再抓，否则拿到的是隐藏前的旧帧。
     */
    private fun captureWindowRegion(
        web: WebView,
        onDone: (Bitmap?) -> Unit,
        abortCheck: () -> Boolean = { false }
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Log.w("EpubPaged", "PixelCopy 不可用 API=${Build.VERSION.SDK_INT}")
            onDone(null)
            return
        }
        if (web.width <= 0 || web.height <= 0) {
            onDone(null)
            return
        }
        if (abortCheck()) {
            // 走到这一步说明滚动/等帧期间用户已经开始手势：预取抓图让路，翻页层保持可见。
            Log.d("EpubPaged", "预取抓图让路：手势已开始，不遮挡翻页层")
            onDone(null)
            return
        }
        val activityWindow = window ?: run {
            onDone(null)
            return
        }
        val bitmap = try {
            Bitmap.createBitmap(web.width, web.height, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            Log.w("EpubPaged", "PixelCopy Bitmap OOM", e)
            onDone(null)
            return
        }
        val location = IntArray(2)
        web.getLocationInWindow(location)
        val rect = android.graphics.Rect(
            location[0],
            location[1],
            location[0] + web.width,
            location[1] + web.height
        )
        val pv = binding.pageTurnView
        val topBar = binding.topBar
        val bottomBar = binding.bottomBar
        val indicator = binding.pageIndicator
        val loading = binding.ebookLoading
        val pvAlpha = pv.alpha
        val topVisibility = topBar.visibility
        val bottomVisibility = bottomBar.visibility
        val indicatorVisibility = indicator.visibility
        val loadingVisibility = loading.visibility
        // 翻页层用 alpha 而不是 INVISIBLE：拖动过程中改 visibility 会收到 ACTION_CANCEL。
        // 遮罩用视图 visible/GONE 切换（与翻页层同一帧重绘），且遮罩内容永远是"当前页"，
        // 因此冷抓等待期间即便遮罩被看到，也只能看到当前页，不会露出目标页或 WebView。
        // 抓图前置条件：遮罩必须已经真正挂上。否则宁可放弃这次抓图，也绝不隐藏翻页层露出 WebView。
        if (moreMenuShowing && abortCheck()) {
            // 弹层在抓图途中打开了：预取让路，避免遮罩窗口把「更多」菜单盖上几十毫秒。
            Log.d("EpubPaged", "弹层显示中，预取抓图让路")
            bitmap.recycle()
            onDone(null)
            return
        }
        if (!showCaptureShield()) {
            bitmap.recycle()
            onDone(null)
            return
        }
        binding.pageTurnView.inputBlocked = true
        pv.alpha = 0f
        Log.d("EpubPaged", "抓图遮罩已盖住翻页层 时刻=${SystemClock.uptimeMillis()}")
        if (topVisibility == View.VISIBLE) topBar.visibility = View.INVISIBLE
        if (bottomVisibility == View.VISIBLE) bottomBar.visibility = View.INVISIBLE
        // 页码常驻在底部中央，之前没藏导致每张页面位图都带一个旧页码，和实时页码叠成重影。
        if (indicatorVisibility == View.VISIBLE) indicator.visibility = View.INVISIBLE
        if (loadingVisibility == View.VISIBLE) loading.visibility = View.INVISIBLE
        fun restore(adoptTouch: Boolean = false) {
            // 先恢复翻页层（覆盖当前页位图），再撤掉遮罩，任何一帧都不会露出 WebView。
            if (pv.alpha != pvAlpha) pv.alpha = pvAlpha
            binding.pageTurnView.inputBlocked = false
            if (adoptTouch || binding.pageTurnView.isTouching()) {
                // 抓图遮罩期间手指已经按下（无论是否已抬起）：优先接管为正常拖动，
                // 否则遮罩撤掉后剩下的 MOVE/UP 会因为没起手而被丢掉（"滑了没反应"）。
                binding.pageTurnView.adoptBlockedGesture()
            } else {
                binding.pageTurnView.replayPendingTap()
            }
            if (topBar.visibility != topVisibility) topBar.visibility = topVisibility
            if (bottomBar.visibility != bottomVisibility) bottomBar.visibility = bottomVisibility
            if (indicator.visibility != indicatorVisibility) {
                indicator.visibility = indicatorVisibility
            }
            if (loading.visibility != loadingVisibility) loading.visibility = loadingVisibility
            hideCaptureShield()
        }
        val decor = activityWindow.decorView
        decor.invalidate()
        waitFrames(decor, 3) {
            if (isFinishing || isDestroyed || !paged) {
                restore()
                bitmap.recycle()
                onDone(null)
                return@waitFrames
            }
            if (abortCheck()) {
                // 遮罩已经盖上（约 60ms），用户这时按下：立即撤掉遮罩并接管手势。
                Log.d("EpubPaged", "预取抓图被手势打断，立即恢复翻页层")
                restore(adoptTouch = pv.isTouching())
                bitmap.recycle()
                onDone(null)
                return@waitFrames
            }
            try {
                android.view.PixelCopy.request(activityWindow, rect, bitmap, { result ->
                    restore()
                    if (result == android.view.PixelCopy.SUCCESS &&
                        bitmapHasContent(bitmap, epubBackground())
                    ) {
                        Log.d("EpubPaged", "PixelCopy 截图成功 ${bitmap.width}x${bitmap.height}")
                        onDone(bitmap)
                    } else {
                        Log.w("EpubPaged", "PixelCopy 截图失败 result=$result")
                        bitmap.recycle()
                        onDone(null)
                    }
                }, Handler(Looper.getMainLooper()))
            } catch (t: Throwable) {
                restore()
                bitmap.recycle()
                Log.w("EpubPaged", "PixelCopy 异常", t)
                onDone(null)
            }
        }
    }

    /** 等待若干次绘制帧，确保隐藏浮层后的状态已经合成进窗口；超时兜底避免卡死。 */
    private fun waitFrames(view: View, frames: Int, action: () -> Unit) {
        var fired = false
        fun fire() {
            if (fired) return
            fired = true
            action()
        }
        var remaining = frames
        fun step() {
            if (remaining <= 0) {
                fire()
            } else {
                remaining--
                view.postOnAnimation { step() }
            }
        }
        step()
        view.postDelayed({ fire() }, 250L)
    }

    /** 采样对比：目标页截图与当前页完全一致，说明抓到的是尚未切换的旧帧。 */
    private fun looksLikeCurrentPage(bitmap: Bitmap, index: Int): Boolean {
        if (index == pageIndex) return false
        val current = currentPageBitmap ?: return false
        if (current.isRecycled || bitmap.isRecycled) return false
        if (current.width != bitmap.width || current.height != bitmap.height) return false
        // 只比中间区域，避开顶部工具栏和底部页码，旧帧（翻页层+工具栏）在中间仍与当前页一致。
        val left = (bitmap.width * 0.04f).toInt()
        val right = (bitmap.width * 0.96f).toInt()
        val top = (bitmap.height * 0.14f).toInt()
        val bottom = (bitmap.height * 0.86f).toInt()
        val stepX = ((right - left) / 10).coerceAtLeast(1)
        val stepY = ((bottom - top) / 20).coerceAtLeast(1)
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                if (current.getPixel(x, y) != bitmap.getPixel(x, y)) return false
                x += stepX
            }
            y += stepY
        }
        return true
    }

    private fun finishEpubCapture(bitmap: Bitmap?, index: Int) {
        epubCaptureBusy = false
        epubCaptureAbortable.remove(index)
        epubCaptureWaiters.remove(index)?.forEach { it(bitmap) }
        drainEpubCaptureQueue()
    }

    /** 预取队列：由近到远排好待抓的页，空闲时逐张抓，避免连续翻页时目标页还没缓存。 */
    private val prefetchPending = ArrayDeque<Int>()
    private var prefetchPumpScheduled = false
    private val prefetchPumpRunnable = Runnable {
        prefetchPumpScheduled = false
        pumpEpubPrefetch()
    }

    /**
     * 双向预取：先翻页方向，再反向，再多备一页。
     * 以前只在"工具栏已收起"时才预取，而进书后工具栏默认展开，导致几乎不预取，
     * 连续翻页时目标页只能临时抓图，翻到一半就露出半页空白。
     * 连续快速翻页（间隔 < 0.7s）时只备前后各一页：再多备的两页会和白抓抢主线程、卡住手势。
     */
    private fun prefetchEpubNeighbours(direction: Int = 1) {
        if (!paged || !isEpub) return
        prefetchPending.clear()
        val near = if (direction >= 0) 1 else -1
        prefetchPending.addLast(pageIndex + near)
        prefetchPending.addLast(pageIndex - near)
        val rapid = SystemClock.uptimeMillis() - lastTurnCommitAt < RAPID_TURN_MS
        if (!rapid) {
            prefetchPending.addLast(pageIndex + near * 2)
            prefetchPending.addLast(pageIndex - near * 2)
        }
        pumpEpubPrefetch()
    }

    private fun schedulePrefetchPump(delay: Long = 80L) {
        if (prefetchPumpScheduled) return
        prefetchPumpScheduled = true
        binding.epubWeb.postDelayed(prefetchPumpRunnable, delay)
    }

    /** 一次只抓一张，抓完再排下一张；动画/拖动/用户目标页抓图期间一律让路。 */
    private fun pumpEpubPrefetch() {
        if (prefetchPending.isEmpty()) return
        if (!paged || !isEpub) {
            prefetchPending.clear()
            return
        }
        val pv = binding.pageTurnView
        if (pv.isSettling() || !pv.isIdle() ||
            epubCaptureBusy || epubCaptureQueue.isNotEmpty()
        ) {
            schedulePrefetchPump(120L)
            return
        }
        if (moreMenuShowing) {
            // 「更多」菜单开着：后台预取没有意义，还会让遮罩窗口盖住菜单。
            schedulePrefetchPump(150L)
            return
        }
        prefetchEpubPage(prefetchPending.removeFirst())
        // 张与张之间留一点空隙，好让用户的手势优先得到响应（抓图期间手势会被暂存）。
        if (prefetchPending.isNotEmpty()) schedulePrefetchPump(100L)
    }

    private fun prefetchEpubPage(index: Int) {
        if (index < 0 || index >= epubPageCount) return
        if (index == pageIndex) return
        if (pageCache[index] != null) return
        if (epubCaptureWaiters.containsKey(index)) return
        captureEpubPage(index, prefetch = true) { bitmap ->
            if (bitmap == null) return@captureEpubPage
            if (looksLikeCurrentPage(bitmap, index)) {
                Log.w("EpubPaged", "预取截图仍是当前页，不缓存 index=$index")
            } else {
                cacheBitmap(index, bitmap)
            }
        }
    }

    private val pageCache = LinkedHashMap<Int, Bitmap>(4, 0.75f, true)
    private var currentPageBitmap: Bitmap? = null
    /** 上一次真正落页的时刻：用于判断用户是否在连续快速翻页。 */
    private var lastTurnCommitAt = 0L
    private var pendingTargetDirection = 0
    private var pendingTargetIndex = -1

    private fun cacheBitmap(index: Int, bitmap: Bitmap) {
        pageCache[index] = bitmap
        // 与 TXT 一致：全屏截图只保留当前页前后各 2 页，避免堆被大量整屏位图占满。
        val iterator = pageCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val protected = entry.value === currentPageBitmap ||
                entry.value === binding.pageTurnView.currentTarget()
            if (!protected && abs(entry.key - pageIndex) > 2) {
                // 不主动 recycle，防止绘制线程仍在引用。
                iterator.remove()
            }
        }
    }

    private fun clearPageCache() {
        binding.pageTurnView.setContent(null, style.bgColor)
        currentPageBitmap = null
        pageCache.clear()
    }
    private fun toggleBookmark() {
        val marked = BookRepository.toggleBookmark(book.id, currentProgress)
        updateChrome()
        Toast.makeText(
            this,
            if (marked) R.string.bookmark_added else R.string.bookmark_removed,
            Toast.LENGTH_SHORT
        ).show()
    }

    // ---------------- 目录 / 搜索 / 更多 ----------------

    private fun openChapter(index: Int, offset: Int = -1) {
        if (index < 0) return
        if (isEpub) {
            val anchor = webBook?.chapters?.getOrNull(index)?.anchor ?: return
            if (paged) {
                jumpEpubChapter(anchor, retry = true)
            } else {
                binding.epubWeb.evaluateJavascript(
                    "(function(){var e=document.getElementById(${JSONObject.quote(anchor)});" +
                        "if(e)window.scrollTo(0,e.getBoundingClientRect().top+" +
                        "(window.scrollY||window.pageYOffset||0));})();",
                    null
                )
                binding.epubWeb.postDelayed({ updateWebProgress() }, 350L)
            }
        } else {
            val chapter = content?.chapters?.getOrNull(index) ?: return
            // 目录项直接携带章节首字的字符偏移，避免换算成千分比时被取整到 0。
            val start = if (offset >= 0) offset else chapter.start
            pagedHighlight = null
            adapter.setHighlight(null)
            if (paged) {
                txtNavigateToOffset(start)
            } else {
                val position = adapter.positionForOffset(start)
                layoutManager.scrollToPositionWithOffset(position, 0)
                binding.textList.post { updateTxtProgress() }
                updateChrome()
                persistProgress()
            }
        }
    }

    /** 分页模式下按锚点算出章节所在页并直接落页，不依赖滚动位置同步。 */
    private fun jumpEpubChapter(anchor: String, retry: Boolean) {
        if (!paged) return
        binding.epubWeb.evaluateJavascript(epubChapterPageScript(anchor)) { value ->
            if (!paged) return@evaluateJavascript
            val parts = value?.trim('"')?.split(',')
            val index = parts?.getOrNull(0)?.trim()?.toIntOrNull() ?: -1
            val pages = parts?.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
            if (index < 0) return@evaluateJavascript
            if (pages > 0) {
                epubPageCount = pages
                pageCount = pages
            }
            if (epubPageCount <= 1) {
                // 分栏尚未生效：重新量一次再跳；仍失败就停在当前页，避免被钳制到第 0 页。
                if (retry) {
                    requestEpubPageCount(currentProgress, 0)
                    binding.epubWeb.postDelayed({ jumpEpubChapter(anchor, false) }, 700L)
                }
                return@evaluateJavascript
            }
            pageIndex = index.coerceIn(0, epubPageCount - 1)
            epubScrollTo(pageIndex)
            showEpubPage(pageIndex)
            updatePagedProgress()
            persistProgress()
            prefetchEpubNeighbours()
        }
    }

    private fun jumpToSearchResult(progress: Int, query: String?, hitIndex: Int) {
        if (query.isNullOrBlank()) {
            applyHighlight(null)
            jumpToProgress(progress)
            return
        }
        if (isEpub) {
            jumpToProgress(progress)
            binding.epubWeb.postDelayed({ applyHighlight(query, hitIndex) }, 250L)
        } else {
            applyHighlight(query)
            jumpToProgress(progress)
        }
    }

    private fun applyHighlight(query: String?, hitIndex: Int = -1) {
        if (isEpub) {
            binding.epubWeb.evaluateJavascript(highlightScript(query, hitIndex), null)
            if (paged) {
                binding.epubWeb.postDelayed({ syncEpubPageFromScroll() }, 600L)
            }
        } else {
            pagedHighlight = query?.takeIf { it.isNotBlank() }
            adapter.setHighlight(query)
            // 分页模式由随后跳转的 jumpToProgress 重新按需生成当前页。
        }
    }

    /** 在合并后的 EPUB 页里标记所有命中并滚动到选中的那一处。 */
    private fun highlightScript(query: String?, hitIndex: Int): String {
        val literal = JSONObject.quote(query ?: "")
        return """
            (function(q,hit){
              var old=document.querySelectorAll('mark.reader-hit');
              for(var i=old.length-1;i>=0;i--){
                var m=old[i],p=m.parentNode;
                if(!p)continue;
                while(m.firstChild)p.insertBefore(m.firstChild,m);
                p.removeChild(m);p.normalize();
              }
              if(!q)return 0;
              var lq=q.toLowerCase(),jobs=[],total=0;
              var walker=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT,null,false);
              var n;
              while((n=walker.nextNode())!==null){
                var t=n.nodeValue;
                if(!t)continue;
                var lt=t.toLowerCase(),idx=[],from=0,pos;
                while((pos=lt.indexOf(lq,from))>=0){
                  idx.push(pos);from=pos+lq.length;
                  if(idx.length>=50)break;
                }
                if(idx.length){jobs.push({node:n,idx:idx});total+=idx.length;}
                if(total>=300)break;
              }
              for(var j=jobs.length-1;j>=0;j--){
                var job=jobs[j];
                for(var k=job.idx.length-1;k>=0;k--){
                  try{
                    var node=job.node,r=document.createRange();
                    r.setStart(node,job.idx[k]);
                    r.setEnd(node,job.idx[k]+q.length);
                    var mark=document.createElement('mark');
                    mark.className='reader-hit';
                    mark.style.backgroundColor='#FFEB3B';
                    mark.style.color='#000';
                    r.surroundContents(mark);
                  }catch(e){}
                }
              }
              if(!total)return 0;
              var all=document.querySelectorAll('mark.reader-hit');
              var target=(hit>=0&&hit<all.length)?all[hit]:all[0];
              if(target)target.scrollIntoView({block:'center'});
              return total;
            })($literal,$hitIndex)
        """.trimIndent()
    }

    private fun showMoreMenu() {
        val popup = PopupMenu(this, binding.btnMore)
        popup.menuInflater.inflate(R.menu.ebook_more_menu, popup.menu)
        // 弹层出现时记录翻页层/抓图状态：用来定位"点更多时翻页动画窗口闪一下"是否由抓图遮罩引起。
        popup.setOnDismissListener {
            Log.d(
                "EpubPaged",
                "更多弹层关闭 pvAlpha=${binding.pageTurnView.alpha} " +
                    "遮罩图=${shieldImage?.visibility} 抓图中=$epubCaptureBusy 队列=${epubCaptureQueue.size}"
            )
            endMoreMenu()
        }
        // EPUB 不开放任何改写正文的入口，避免破坏原书版式；TXT 仍然保留。
        if (isEpub) {
            listOf(
                R.id.action_edit_content,
                R.id.action_update_catalog,
                R.id.action_remove_duplicate_titles,
                R.id.action_reparagraph
            ).forEach { popup.menu.findItem(it)?.isVisible = false }
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_edit_content -> {
                    captureProgress()
                    editLauncher.launch(
                        Intent(this, EbookEditActivity::class.java)
                            .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                    )
                }

                R.id.action_update_catalog ->
                    confirmTransform(R.string.ebook_update_catalog) { it }

                R.id.action_remove_duplicate_titles ->
                    confirmTransform(R.string.ebook_remove_duplicate_titles) {
                        EbookEditor.removeDuplicateTitles(it)
                    }

                R.id.action_reparagraph ->
                    confirmTransform(R.string.ebook_reparagraph) { EbookEditor.reparagraph(it) }

                R.id.action_page_turn -> showBookPageTurnDialog()
            }
            true
        }
        moreMenuShowing = true
        try {
            popup.show()
        } catch (t: Throwable) {
            // 弹层没显示出来时必须解除抓图暂停，否则后台预取会一直停着。
            Log.w("EpubPaged", "更多弹层显示失败", t)
            endMoreMenu()
            return
        }
        Log.d(
            "EpubPaged",
            "更多弹层显示 pvAlpha=${binding.pageTurnView.alpha} " +
                "pvShown=${binding.pageTurnView.isShown} 遮罩图=${shieldImage?.visibility} " +
                "抓图中=$epubCaptureBusy 队列=${epubCaptureQueue.size} 预取=${prefetchPending.size}"
        )
    }

    /** 本书翻页动画：默认跟随全局，其余选项覆盖全局并持久化。 */
    private fun showBookPageTurnDialog() {
        val modes = PageTurnStore.MODES
        val global = PageTurnStore.global(this)
        val labels = modes.map { mode ->
            if (mode == PageTurnStore.DEFAULT) {
                getString(R.string.page_turn_default_value, pageTurnLabel(this, global))
            } else {
                pageTurnLabel(this, mode)
            }
        }.toTypedArray()
        val checked = modes.indexOf(PageTurnStore.book(this, book.id)).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.page_turn_book)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                val mode = modes[which]
                PageTurnStore.setBook(this, book.id, mode)
                dialog.dismiss()
                applyPageMode(PageTurnStore.effective(this, book.id))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmTransform(titleRes: Int, transform: (String) -> String) {
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(titleRes)
            .setMessage(R.string.ebook_transform_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> runTransform(titleRes, transform) }
            .show()
    }

    private fun runTransform(titleRes: Int, transform: (String) -> String) {
        captureProgress()
        val keep = currentProgress
        Toast.makeText(this, R.string.ebook_processing, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = EbookEditor.loadText(this@EbookReaderActivity, book)
                    EbookEditor.saveText(this@EbookReaderActivity, book, transform(text))
                }
            }
            result.onSuccess {
                currentProgress = keep
                Toast.makeText(
                    this@EbookReaderActivity,
                    R.string.ebook_transform_done,
                    Toast.LENGTH_SHORT
                ).show()
                reloadBody()
            }.onFailure { error ->
                MaterialAlertDialogBuilder(
                    this@EbookReaderActivity,
                    R.style.ThemeOverlay_ComicReader_Dialog
                )
                    .setTitle(titleRes)
                    .setMessage(
                        getString(
                            R.string.ebook_save_failed,
                            error.message ?: getString(R.string.import_unknown_error)
                        )
                    )
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    /** 正文被覆盖写回后重新解析，保持当前进度。 */
    private fun reloadBody() {
        startValue = currentProgress
        restoring = true
        binding.ebookLoading.isVisible = true
        content = null
        webBook = null
        adapter.setHighlight(null)
        if (isEpub) {
            EbookEditor.invalidateWebCache(this, book)
            loadEpub()
        } else {
            loadTxt()
        }
    }

    // ---------------- 阅读设置 ----------------

    private fun showReadSettings() {
        val settings = DialogEbookSettingsBinding.inflate(layoutInflater)
        settings.fontSizeBar.max = 22
        settings.fontSizeBar.progress = (style.fontSizeSp - 12f).roundToInt().coerceIn(0, 22)
        settings.letterBar.max = 30
        settings.letterBar.progress = (style.letterSpacingEm * 100).roundToInt().coerceIn(0, 30)
        settings.lineBar.max = 16
        settings.lineBar.progress = ((style.lineSpacing - 1f) * 10).roundToInt().coerceIn(0, 16)
        settings.paraBar.max = 40
        settings.paraBar.progress = style.paragraphSpacingDp.coerceIn(0, 40)
        when (style.fontWeight) {
            EbookSettingsStore.WEIGHT_BOLD -> settings.weightBold.isChecked = true
            EbookSettingsStore.WEIGHT_MEDIUM -> settings.weightMedium.isChecked = true
            else -> settings.weightLight.isChecked = true
        }
        updateSettingLabels(settings)

        settings.fontSizeBar.setOnSeekBarChangeListener(
            seekListener { value ->
                updateStyle(style.copy(fontSizeSp = 12f + value))
                updateSettingLabels(settings)
            }
        )
        settings.letterBar.setOnSeekBarChangeListener(
            seekListener { value ->
                updateStyle(style.copy(letterSpacingEm = value / 100f))
                updateSettingLabels(settings)
            }
        )
        settings.lineBar.setOnSeekBarChangeListener(
            seekListener { value ->
                updateStyle(style.copy(lineSpacing = 1f + value / 10f))
                updateSettingLabels(settings)
            }
        )
        settings.paraBar.setOnSeekBarChangeListener(
            seekListener { value ->
                updateStyle(style.copy(paragraphSpacingDp = value))
                updateSettingLabels(settings)
            }
        )
        settings.weightGroup.setOnCheckedChangeListener { _, checkedId ->
            val weight = when (checkedId) {
                R.id.weightBold -> EbookSettingsStore.WEIGHT_BOLD
                R.id.weightMedium -> EbookSettingsStore.WEIGHT_MEDIUM
                else -> EbookSettingsStore.WEIGHT_LIGHT
            }
            updateStyle(style.copy(fontWeight = weight))
        }
        bindColorSwatches(settings)
        settings.btnCustomColor.setOnClickListener {
            showCustomColorDialog { color ->
                updateStyle(style.copy(bgColor = color))
                bindColorSwatches(settings)
            }
        }

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(settings.root)
        applyDialogWindow(dialog)
        dialog.window?.setLayout(
            minOf(resources.displayMetrics.widthPixels - dp(24), dp(560))
                .coerceAtLeast(dp(280)),
            (resources.displayMetrics.heightPixels * 0.82f).toInt()
        )
        showManagedDialog(dialog)
    }

    private fun updateSettingLabels(settings: DialogEbookSettingsBinding) {
        settings.fontSizeValue.text = "${style.fontSizeSp.roundToInt()}sp"
        settings.letterValue.text = String.format("%.2fem", style.letterSpacingEm)
        settings.lineValue.text = String.format("%.1f×", style.lineSpacing)
        settings.paraValue.text = "${style.paragraphSpacingDp}dp"
    }

    private fun seekListener(onChange: (Int) -> Unit): SeekBar.OnSeekBarChangeListener {
        return object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        }
    }

    private fun updateStyle(newStyle: EbookSettingsStore.Style) {
        style = newStyle.copy(customized = true)
        EbookSettingsStore.save(this, style)
        applyStyle()
    }

    private fun applyStyle() {
        // onResume 会反复调用；只有排版真的变了才重建分页，避免回前台时全量重算。
        // 首次应用只落样式：此时 WebView 还没加载完，若排一次 refresh，
        // 会在首屏刚抓好之后又把 pageCache 清掉重抓一次，表现为"正文出来又空白再出来"。
        val firstApply = lastAppliedStyle == null
        val styleChanged = !firstApply && lastAppliedStyle != style
        lastAppliedStyle = style
        binding.ebookRoot.setBackgroundColor(style.bgColor)
        binding.textList.setBackgroundColor(style.bgColor)
        binding.epubWeb.setBackgroundColor(style.bgColor)
        binding.ebookLoading.setTextColor(style.textColor)
        if (::adapter.isInitialized) adapter.refreshStyle()
        applyPageIndicatorStyle()
        if (isEpub && webBook != null) applyWebStyle()
        if (paged && styleChanged) schedulePagedRefresh()
        applyTheme()
    }

    /** 页码浮标：仅 TXT 分页模式使用；EPUB 页码由 PageTurnView 自己绘制。 */
    private fun applyPageIndicatorStyle() {
        binding.pageIndicator.setTextColor(style.textColor)
        binding.pageIndicator.background = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(pageLabelBackground())
        }
        updatePageIndicator()
    }

    private fun updatePageIndicator() {
        // 小说正文不再显示底部页码：EPUB 与 TXT 一致。既不会压住最后一行，
        // 也不会被 PixelCopy 截进页面位图形成重影。
        binding.pageIndicator.isVisible = false
        binding.pageTurnView.setPageLabel(null, style.textColor, 0)
    }

    private fun pageLabelBackground(): Int =
        if (ThemeStore.isLight(style.bgColor)) 0x1A000000 else 0x33FFFFFF

    /**
     * 抓图遮罩：另开一个全屏窗口盖住"当前页"，PixelCopy 只拷 Activity 窗口不会把它截进去。
     *
     * 关键时序：遮罩窗口在进入分页时就预先 show 好（alpha=0），抓图时只切换 alpha。
     * 这样"遮罩可见"与"翻页层隐藏"是同一帧的两次视图属性变更，WebView 不会在中间被看到；
     * 若等抓图时才 show 窗口，窗口首帧会晚一帧合成，中间就会露出 WebView（目标页残影）。
     */
    private fun ensureCaptureShield() {
        try {
            val dialog = shieldDialog ?: createCaptureShield()
            if (!dialog.isShowing && !isFinishing && !isDestroyed) {
                dialog.show()
                dialog.window?.setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT
                )
                val shownAt = SystemClock.uptimeMillis()
                // 记录遮罩窗口真正画出首帧的时刻，用来核对"抓图请求"是否晚于它，
                // 这是冷抓路径残影的关键时序。
                dialog.window?.decorView?.viewTreeObserver?.addOnDrawListener(
                    object : android.view.ViewTreeObserver.OnDrawListener {
                        override fun onDraw() {
                            if (shieldFirstFrameLogged) return
                            shieldFirstFrameLogged = true
                            Log.d(
                                "EpubPaged",
                                "遮罩窗口首帧 耗时=${SystemClock.uptimeMillis() - shownAt}ms"
                            )
                            runCatching {
                                dialog.window?.decorView?.viewTreeObserver
                                    ?.removeOnDrawListener(this)
                            }
                        }
                    }
                )
            }
        } catch (t: Throwable) {
            Log.w("EpubPaged", "抓图遮罩预显示失败", t)
        }
    }

    /** 遮罩显隐用视图可见性（同一帧随窗口重绘），不要用窗口 alpha：窗口 alpha 由 WMS 异步下发，会晚一帧，冷抓时正好露出 WebView。 */
    private fun setShieldVisible(visible: Boolean) {
        try {
            // 只切换图片，root 保持已布局：切换 GONE 会让下一次显示重新测量，露出窗口首帧。
            shieldImage?.visibility = if (visible) View.VISIBLE else View.GONE
        } catch (t: Throwable) {
            Log.w("EpubPaged", "抓图遮罩显隐失败", t)
        }
    }

    private fun showCaptureShield(): Boolean {
        val requestedAt = SystemClock.uptimeMillis()
        try {
            ensureCaptureShield()
            if (shieldDialog?.isShowing != true) {
                Log.w("EpubPaged", "抓图取消：遮罩窗口未就绪，保持翻页层可见")
                return false
            }
            // 遮罩必须是"抓图前那一帧"的像素级复刻：正文 + 顶栏 + 底栏。
            // 以前只把当前页位图拉伸铺满，工具栏区域会被放大的正文顶替，
            // 抓图那一瞬就会看到工具栏消失/正文跳一下。
            val frame = composeShieldFrame()
            if (frame != null) {
                shieldImage?.background = null
                shieldImage?.scaleType = ImageView.ScaleType.FIT_XY
                shieldImage?.setImageBitmap(frame)
                shieldImage?.invalidate()
            } else {
                // 兜底：冻结帧合成失败时至少用当前页位图铺满，绝不露出下层 WebView。
                val bitmap = currentPageBitmap ?: binding.pageTurnView.currentPlaceholder()
                shieldImage?.scaleType = ImageView.ScaleType.FIT_XY
                shieldImage?.setImageBitmap(bitmap)
            }
            // 页码已全局关闭，遮罩层也不显示任何页码。
            shieldLabel?.visibility = View.GONE
            setShieldVisible(true)
            val shieldLoc = IntArray(2)
            shieldRoot?.getLocationOnScreen(shieldLoc)
            val winLoc = IntArray(2)
            shieldDialog?.window?.decorView?.getLocationOnScreen(winLoc)
            Log.d(
                "EpubPaged",
                "抓图遮罩可见 +${SystemClock.uptimeMillis() - requestedAt}ms " +
                    "内容=${if (frame == null) "当前页位图" else "冻结帧(正文+工具栏)"} " +
                    "root=${shieldRoot?.width}x${shieldRoot?.height}@${shieldLoc[0]},${shieldLoc[1]} " +
                    "win=${shieldDialog?.window?.decorView?.width}x${shieldDialog?.window?.decorView?.height}" +
                    "@${winLoc[0]},${winLoc[1]}"
            )
            return true
        } catch (t: Throwable) {
            Log.w("EpubPaged", "抓图遮罩显示失败", t)
            return false
        }
    }

    /**
     * 把当前屏幕上真正可见的内容按窗口坐标画进一张位图：翻页层（当前页）+ 顶栏 + 底栏。
     * 抓图期间 Activity 窗口要临时隐藏翻页层和工具栏，遮罩只要和抓图前完全一致，
     * 用户就看不到任何闪动；也不依赖两个窗口的合成是否同一帧。
     */
    private fun composeShieldFrame(): Bitmap? {
        val root = shieldRoot ?: return null
        val w = if (root.width > 0) root.width else binding.root.width
        val h = if (root.height > 0) root.height else binding.root.height
        if (w <= 0 || h <= 0) return null
        var frame = shieldFrame
        if (frame == null || frame.isRecycled || frame.width != w || frame.height != h) {
            frame = runCatching {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            }.getOrNull() ?: return null
            shieldFrame = frame
        }
        val canvas = Canvas(frame)
        // 和阅读页同一底色（白/羊皮纸/夜间），状态栏与刘海留白区域也一致，避免闪烁。
        canvas.drawColor(style.bgColor)
        val origin = IntArray(2)
        root.getLocationOnScreen(origin)
        fun drawView(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view.width <= 0 || view.height <= 0) return
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            canvas.save()
            canvas.translate(
                (location[0] - origin[0]).toFloat(),
                (location[1] - origin[1]).toFloat()
            )
            view.draw(canvas)
            canvas.restore()
        }
        drawView(binding.pageTurnView)
        drawView(binding.ebookLoading)
        drawView(binding.topBar)
        drawView(binding.bottomBar)
        drawView(binding.pageIndicator)
        return frame
    }

    /** 只把遮罩隐藏，保留窗口：下次抓图无需重新 show，避免窗口首帧晚一帧。 */
    private fun hideCaptureShield() {
        setShieldVisible(false)
    }

    private fun dismissCaptureShield() {
        try {
            if (shieldDialog?.isShowing == true) shieldDialog?.dismiss()
        } catch (t: Throwable) {
            Log.w("EpubPaged", "抓图遮罩关闭失败", t)
        }
        shieldDialog = null
        shieldRoot = null
        shieldImage?.setImageBitmap(null)
        shieldImage = null
        shieldLabel = null
        shieldFrame = null
    }

    private fun createCaptureShield(): Dialog {
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(this)
        val image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
        root.addView(
            image,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val label = TextView(this).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(3), dp(10), dp(3))
        }
        root.addView(
            label,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(18)
            }
        )
        dialog.setContentView(root)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            )
            setDimAmount(0f)
            setWindowAnimations(0)
            // 遮罩窗口必须和 Activity 一样铺满整屏（含状态栏区），
            // 否则会被 inset 下移/压扁，冻结帧和真实画面差 120px，抓图瞬间看起来就是工具栏/正文抖一下。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setDecorFitsSystemWindows(false)
            }
            statusBarColor = Color.TRANSPARENT
            navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                attributes = attributes.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        // root 始终参与布局（否则第一张冻结帧拿到 0x0，只能退回拉伸当前页位图，工具栏会丢），
        // 显隐只切换里面的图片；窗口本身保持可见，避免窗口 alpha 由 WMS 异步下发晚一帧。
        root.visibility = View.VISIBLE
        image.visibility = View.GONE
        shieldFirstFrameLogged = false
        shieldDialog = dialog
        shieldRoot = root
        shieldImage = image
        shieldLabel = label
        return dialog
    }

    /** 设置面板拖动时防抖，避免每一帧都重建分页。 */
    private fun schedulePagedRefresh() {
        saveHandler.removeCallbacks(pagedRefreshRunnable)
        saveHandler.postDelayed(pagedRefreshRunnable, 300L)
    }

    private val pagedRefreshRunnable = Runnable { refreshPagedContent() }

    /** 排版、字号或工具栏留白变化后重建当前分页，保持千分比进度不变。 */
    private fun refreshPagedContent() {
        val keep = currentProgress
        binding.contentArea.doOnLayout {
            if (!paged || !binding.pageTurnView.isVisible) return@doOnLayout
            if (isEpub) {
                val web = binding.epubWeb
                if (webBook == null || web.width <= 0 || !web.isVisible) return@doOnLayout
                // 首屏还没出时（inset 回调晚到也会走到这里）交给 enterEpubPaged 的测量流程，
                // 不要提前清缓存、重复测量，避免首屏刚抓好的页面又被丢掉。
                if (!epubInitialShown) return@doOnLayout
                // 排版变了，旧字重的页面位图不能再用，否则会出现前后页一页粗一页细。
                pageCache.clear()
                // 与首次进入走同一套测量：等图片解码完成后再定页数，避免大图页被量成碎页。
                requestEpubPageCount(keep, 0)
                prefetchEpubNeighbours()
            } else {
                if (content == null) return@doOnLayout
                // 记住当前页的字符起点：字号/字重变化后按偏移重新分页，停在原位置而不是跳回第一页。
                val keepOffset = txtSpec?.start
                    ?: ((keep.toLong() * (content?.text?.length ?: 0)) / 1000).toInt()
                // 清掉旧排版缓存，避免预取命中旧字重位图。
                clearTxtCaches()
                txtNavigateToOffset(keepOffset)
            }
        }
    }

    /** EPUB 统一套用应用排版：字体、字重、字距、行距、段距、缩进、两端对齐与页边距。 */
    private fun applyWebStyle() {
        val text = String.format("#%06X", 0xFFFFFF and style.textColor)
        val bg = String.format("#%06X", 0xFFFFFF and style.bgColor)
        val css = """
            html,body{background:$bg!important;}
            body{
                color:$text!important;
                font-family:sans-serif!important;
                font-size:${style.fontSizeSp}px!important;
                font-weight:${style.cssFontWeight}!important;
                letter-spacing:${style.letterSpacingEm}em!important;
                line-height:${style.lineSpacing}!important;
                text-align:justify!important;
                text-justify:inter-ideograph!important;
                text-indent:2em!important;
                margin:0!important;
                padding:0!important;
            }
            body p,body div,body span,body li,body td{
                color:$text!important;
                font-family:sans-serif!important;
                font-size:${style.fontSizeSp}px!important;
                font-weight:${style.cssFontWeight}!important;
                letter-spacing:${style.letterSpacingEm}em!important;
                line-height:${style.lineSpacing}!important;
                text-align:justify!important;
            }
            p{margin:0 ${EPUB_SIDE_MARGIN_PX}px ${style.paragraphSpacingDp}px!important;}
            body>div{margin-left:${EPUB_SIDE_MARGIN_PX}px!important;margin-right:${EPUB_SIDE_MARGIN_PX}px!important;}
            h1,h2,h3,h4,h5,h6{
                color:$text!important;
                font-weight:700!important;
                letter-spacing:${style.letterSpacingEm}em!important;
                text-indent:0!important;
                text-align:left!important;
                margin:0.8em ${EPUB_SIDE_MARGIN_PX}px 0.4em!important;
                line-height:1.35!important;
            }
            h1{font-size:${style.fontSizeSp * 1.45f}px!important;}
            h2{font-size:${style.fontSizeSp * 1.3f}px!important;}
            h3{font-size:${style.fontSizeSp * 1.18f}px!important;}
            h4,h5,h6{font-size:${style.fontSizeSp * 1.08f}px!important;}
            a{color:inherit!important;}
            img,video,svg{
                max-width:calc(100vw - ${EPUB_SIDE_MARGIN_PX * 2}px)!important;
                height:auto!important;
                margin-left:${EPUB_SIDE_MARGIN_PX}px!important;
                margin-right:${EPUB_SIDE_MARGIN_PX}px!important;
            }
            mark.reader-hit{color:#000!important;}
        """.trimIndent()
        val script = "(function(){var s=document.getElementById('reader-style');" +
            "if(!s){s=document.createElement('style');s.id='reader-style';" +
            "document.head.appendChild(s);}s.innerHTML=${JSONObject.quote(css)};})();"
        binding.epubWeb.evaluateJavascript(script, null)
    }

    private companion object {
        /** EPUB 文字区左右边距，与 TXT 分页的 22dp 对齐。 */
        const val EPUB_SIDE_MARGIN_PX = 22
        /** 相邻两次落页小于该间隔视为"连续快速翻页"，预取收缩到前后各一页。 */
        const val RAPID_TURN_MS = 700L
        /** 分栏排版 CSS 版本：改 pagedCssScript 时必须 +1，让页数缓存自动失效。 */
        const val PAGED_CSS_VERSION = 2
    }

    private fun bindColorSwatches(settings: DialogEbookSettingsBinding) {
        val presets = listOf(
            Color.WHITE,
            0xFFF5EFE0.toInt(),
            0xFFE8E8E8.toInt(),
            EbookSettingsStore.GREEN_BG,
            0xFF2B2B2B.toInt()
        )
        settings.colorRow.removeAllViews()
        presets.forEach { color ->
            val swatch = View(this)
            val size = dp(38)
            val params = LinearLayout.LayoutParams(size, size)
            params.marginEnd = dp(10)
            swatch.layoutParams = params
            swatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(
                    if (color == style.bgColor) dp(3) else dp(1),
                    if (color == style.bgColor) ThemeStore.primary(this@EbookReaderActivity)
                    else 0xFFBBBBBB.toInt()
                )
            }
            swatch.setOnClickListener {
                updateStyle(style.copy(bgColor = color))
                bindColorSwatches(settings)
            }
            settings.colorRow.addView(swatch)
        }
    }

    private fun showCustomColorDialog(onPicked: (Int) -> Unit) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val preview = View(this)
        preview.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(48)
        )
        layout.addView(preview)

        val channels = intArrayOf(
            Color.red(style.bgColor),
            Color.green(style.bgColor),
            Color.blue(style.bgColor)
        )
        val labels = arrayOf(
            getString(R.string.color_red),
            getString(R.string.color_green),
            getString(R.string.color_blue)
        )

        fun refreshPreview() {
            preview.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.rgb(channels[0], channels[1], channels[2]))
            }
        }
        refreshPreview()

        for (index in 0..2) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, 0)
            }
            val name = TextView(this).apply {
                text = labels[index]
                textSize = 14f
                setTextColor(Color.parseColor("#333333"))
                width = dp(32)
            }
            val value = TextView(this).apply {
                text = channels[index].toString()
                textSize = 13f
                setTextColor(Color.parseColor("#777777"))
                width = dp(36)
                gravity = Gravity.END
            }
            val bar = SeekBar(this).apply {
                max = 255
                progress = channels[index]
            }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    channels[index] = progress
                    value.text = progress.toString()
                    refreshPreview()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
            row.addView(name)
            row.addView(
                bar,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(value)
            layout.addView(row)
        }

        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.text_custom_color)
            .setView(layout)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onPicked(Color.rgb(channels[0], channels[1], channels[2]))
            }
            .show()
    }

    // ---------------- 全屏 / 主题 / 弹窗 ----------------

    /** 工具栏高度包含系统栏留白，状态栏区域与顶栏/底栏使用同一背景色。 */
    /** 记录开书前 40 帧工具栏/正文的真实几何，用于定位"进书抖一下"发生在哪一帧。 */
    private fun logFirstFrames() {
        val frames = intArrayOf(0)
        binding.root.viewTreeObserver.addOnDrawListener {
            val n = frames[0]
            if (n < 40) {
                val top = IntArray(2).also { binding.topBar.getLocationOnScreen(it) }
                val bottom = IntArray(2).also { binding.bottomBar.getLocationOnScreen(it) }
                Log.d(
                    "EbookLayout",
                    "帧$n topY=${top[1]} topH=${binding.topBar.height} " +
                        "topTr=${binding.topBar.translationY} topA=${binding.topBar.alpha} " +
                        "bottomY=${bottom[1]} bottomH=${binding.bottomBar.height} " +
                        "pv=${binding.pageTurnView.width}x${binding.pageTurnView.height} " +
                        "bars=$barsVisible"
                )
            }
            frames[0]++
        }
    }

    private fun applyBarInsets() {
        val topHeight = dp(56) + topInset
        val bottomHeight = dp(64) + bottomInset
        val oldTop = binding.topBar.layoutParams.height
        val oldBottom = binding.bottomBar.layoutParams.height
        if (oldTop != topHeight || oldBottom != bottomHeight) {
            Log.d(
                "EbookReader",
                "工具栏尺寸 top=$topHeight bottom=$bottomHeight inset=$topInset/$bottomInset " +
                    "t=${if (openStartedAt == 0L) 0 else SystemClock.uptimeMillis() - openStartedAt}ms"
            )
        }
        binding.topBar.layoutParams = binding.topBar.layoutParams.apply { height = topHeight }
        binding.topBar.setPadding(dp(4), topInset, dp(4), 0)
        binding.bottomBar.layoutParams = binding.bottomBar.layoutParams.apply {
            height = bottomHeight
        }
        binding.bottomBar.setPadding(0, 0, 0, bottomInset)
        binding.topBar.translationY = if (barsVisible) 0f else -topHeight.toFloat()
        binding.bottomBar.translationY = if (barsVisible) 0f else bottomHeight.toFloat()
    }

    /** 顶栏向上滑出、底栏向下滑出；正文排版与位置保持完全静止，仅浮层移动。 */
    private fun toggleBars() {
        barsVisible = !barsVisible
        val top = binding.topBar
        val bottom = binding.bottomBar
        top.animate().cancel()
        bottom.animate().cancel()
        val topOffset = (dp(56) + topInset).toFloat()
        val bottomOffset = (dp(64) + bottomInset).toFloat()
        top.animate()
            .translationY(if (barsVisible) 0f else -topOffset)
            .setDuration(220L)
            .start()
        bottom.animate()
            .translationY(if (barsVisible) 0f else bottomOffset)
            .setDuration(220L)
            .start()
        updatePageIndicator()
        refreshSystemBarIcons()
    }

    /** 工具栏收起后系统栏覆盖在正文上，图标明暗跟随正文背景。 */
    private fun refreshSystemBarIcons() {
        val color = if (barsVisible) ThemeStore.toolbar(this) else style.bgColor
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = ThemeStore.isLight(color)
            isAppearanceLightNavigationBars = ThemeStore.isLight(color)
        }
    }

    /**
     * 正文轻点：顶栏/底栏未收起时，点击正文任意位置都收起工具栏（不再限定屏幕中央）。
     * 分页模式的左右翻页热区由 PageTurnView 先行消费，不会走到这里。
     */
    private fun detectCenterTap(view: View, event: MotionEvent, onTap: () -> Unit) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tapDownX = event.x
                tapDownY = event.y
            }
            MotionEvent.ACTION_UP -> {
                if (abs(event.x - tapDownX) < dp(12) && abs(event.y - tapDownY) < dp(12)) {
                    onTap()
                }
            }
        }
    }

    private var tapDownX = 0f
    private var tapDownY = 0f

    private fun applyTheme() {
        val toolbar = ThemeStore.toolbar(this)
        val contrast = ThemeStore.contrastColor(toolbar)
        binding.topBar.setBackgroundColor(toolbar)
        binding.bottomBar.setBackgroundColor(toolbar)
        binding.readerTitle.setTextColor(contrast)
        binding.btnBack.imageTintList = ColorStateList.valueOf(contrast)
        binding.btnMore.imageTintList = ColorStateList.valueOf(contrast)
        for (index in 0 until binding.bottomBar.childCount) {
            val item = binding.bottomBar.getChildAt(index) as? ViewGroup ?: continue
            val icon = item.getChildAt(0)
            val label = item.getChildAt(1) as? TextView ?: continue
            label.setTextColor(contrast)
            when (icon) {
                is ImageView -> icon.imageTintList = ColorStateList.valueOf(contrast)
                is TextView -> icon.setTextColor(contrast)
            }
        }
        refreshSystemBarIcons()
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

    private fun applyDialogWindow(dialog: Dialog) {
        val width = minOf(resources.displayMetrics.widthPixels - dp(32), dp(560))
            .coerceAtLeast(dp(240))
        dialog.window?.apply {
            setBackgroundDrawableResource(R.drawable.bg_dialog)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            setWindowAnimations(R.style.Animation_Dialog_Fade)
        }
    }

    private fun flushReadingTime() {
        if (readingStartedAt <= 0L) return
        val elapsed = SystemClock.elapsedRealtime() - readingStartedAt
        readingStartedAt = 0L
        if (::book.isInitialized && elapsed > 0L) {
            BookRepository.addReadDuration(book.id, elapsed)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

/** 段距：把额外高度加在段落末尾，效果等同「阅读.apk」的 paragraphSpacing。 */
private class ParagraphSpacingSpan(private val extra: Int) : LineHeightSpan {
    override fun chooseHeight(
        text: CharSequence,
        start: Int,
        end: Int,
        spanstartv: Int,
        lineHeight: Int,
        fm: Paint.FontMetricsInt
    ) {
        fm.bottom += extra
    }
}
