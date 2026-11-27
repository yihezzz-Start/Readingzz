package com.localcomic.reader.ui

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.localcomic.reader.R
import com.localcomic.reader.data.Book
import com.localcomic.reader.data.BookImporter
import com.localcomic.reader.data.BookRepository
import com.localcomic.reader.data.BookStorage
import com.localcomic.reader.data.ComicArchive
import com.localcomic.reader.data.ComicGroup
import com.localcomic.reader.data.GroupRepository
import com.localcomic.reader.data.IconSwitcher
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.sync.SyncService
import com.localcomic.reader.databinding.ActivityLibraryBinding
import com.localcomic.reader.databinding.DialogDeleteBinding
import com.localcomic.reader.databinding.DialogGroupEditBinding
import com.localcomic.reader.databinding.DialogGroupsBinding
import com.localcomic.reader.databinding.DialogLayoutSettingsBinding
import com.localcomic.reader.databinding.DialogUpdateResultBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class LibraryActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "library_prefs"
        private const val KEY_SORT_KEY = "sort_key"
        private const val KEY_SORT_ASC = "sort_ascending"
        private const val KEY_FAVORITE_FIRST = "favorite_first"
        private const val KEY_VIEW_MODE = "view_mode"
        private const val KEY_CURRENT_GROUP = "current_group"
        private const val KEY_START_GROUP = "start_group"
        private const val KEY_TREES = "tree_uris"
        private const val KEY_BOUND_TREE = "bound_tree_uri"
        private const val KEY_FAVORITES_VISIBLE = "favorites_visible"
        private const val KEY_ALL_VISIBLE = "all_visible"
        private const val KEY_LAST_NORMAL_GROUP = "last_normal_group"
        private const val FAVORITES_ID = "favorites"
    }

    private enum class SortKey { ADDED, NAME, MODIFIED, LAST_READ, MANUAL }

    private data class SortConfig(
        val key: SortKey,
        val ascending: Boolean,
        val favoriteFirst: Boolean
    )

    private class ImportItem(
        val name: String,
        val uri: Uri,
        val modified: Long,
        val size: Long = 0L,
        val displayPath: String = name
    )

    private class ChildEntry(
        val documentId: String,
        val name: String,
        val mimeType: String?,
        val modified: Long,
        val size: Long
    )

    private class ImportOutcome(
        val success: Int,
        val failures: List<String>,
        val skipped: List<String> = emptyList(),
        val imported: List<String> = emptyList()
    )

    private class UpdateScan(
        val discovered: Int,
        val relinked: Int,
        val items: List<ImportItem>,
        val failures: List<String>,
        val found: List<String> = emptyList(),
        val skippedExisting: List<String> = emptyList()
    )

    private lateinit var binding: ActivityLibraryBinding
    private lateinit var pagerAdapter: ShelfPagerAdapter
    private var unavailableBooks: Set<String> = emptySet()
    private val tabChipViews = mutableListOf<TextView>()

    private var importing = false
    private var sortKey = SortKey.ADDED
    private var sortAscending = false
    private var favoriteFirst = false
    private var followAll = false
    private var favoritesVisible = true
    private var allVisible = true
    private var listMode = false
    private var gridColumns = 3
    private var currentGroupId = GroupRepository.DEFAULT_ID
    private var startGroupPending = false
    private val groupScrollPositions = HashMap<String, Pair<Int, Int>>()
    private var syncRefreshJob: Job? = null
    private var pageAnimator: ValueAnimator? = null

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) addFolderAndSync(uri)
        }

    /** 还没有绑定文件夹时，更新目录先让用户选择文件夹。 */
    private val pickUpdateFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) addFolderAndSync(uri)
        }

    private val pickZip =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importSingle(uri)
        }

    private var pendingCoverBookId: String? = null
    private var activeDialog: Dialog? = null
    private var activePopup: PopupMenu? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startSyncService()
            } else {
                Toast.makeText(
                    this,
                    R.string.sync_notification_denied,
                    Toast.LENGTH_LONG
                ).show()
                // 拒绝通知权限时退回应用内进度。
                updateFromFolders()
            }
        }

    private val syncReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != SyncService.ACTION_SYNC_DONE) return
            val found = intent.getStringArrayListExtra(SyncService.EXTRA_FOUND_LIST)
                ?: arrayListOf()
            val imported = intent.getStringArrayListExtra(SyncService.EXTRA_IMPORTED_LIST)
                ?: arrayListOf()
            val skipped = intent.getStringArrayListExtra(SyncService.EXTRA_SKIPPED_LIST)
                ?: arrayListOf()
            refresh()
            showUpdateResultDialog(
                foundCount = intent.getIntExtra(SyncService.EXTRA_FOUND_COUNT, found.size),
                importedCount = intent.getIntExtra(
                    SyncService.EXTRA_IMPORTED_COUNT,
                    imported.size
                ),
                skippedCount = intent.getIntExtra(SyncService.EXTRA_SKIPPED_COUNT, skipped.size),
                found = found,
                imported = imported,
                skipped = skipped
            )
        }
    }

    private val pickCoverArt =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            val bookId = pendingCoverBookId
            pendingCoverBookId = null
            if (uri != null && bookId != null) applyCustomCover(bookId, uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // 启动窗口使用带图片的 Splash 主题，进入内容前切回正常主题。
        setTheme(R.style.Theme_ComicReader)
        super.onCreate(savedInstanceState)
        // 下次启动应用时应用用户选择的图标（不立即切换，避免影响当前会话）。
        IconSwitcher.ensureApplied(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityLibraryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 仅冷启动使用「启动组」；从后台回到前台保留上次停留的分组。
        startGroupPending = savedInstanceState == null

        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        loadPrefs()

        pagerAdapter = ShelfPagerAdapter(
            onClick = { book ->
                val target = if (book.isEbook) {
                    EbookReaderActivity::class.java
                } else {
                    ReaderActivity::class.java
                }
                // TXT 在点击书架时就开始后台解析/分段，阅读页直接复用，缩短进书等待。
                if (book.isEbook && book.bookType == Book.TYPE_TXT) {
                    EbookPreload.start(this, book)
                }
                startActivity(
                    Intent(this, target)
                        .putExtra(ReaderActivity.EXTRA_BOOK_ID, book.id)
                )
            },
            onLongClick = { book, anchor -> showBookMenu(book, anchor) },
            onPageReady = { groupId, recycler -> restorePageScroll(groupId, recycler) },
            onScrollPosition = { groupId, position, offset ->
                groupScrollPositions[groupId] = position to offset
            }
        )
        binding.groupPager.adapter = pagerAdapter
        binding.groupPager.offscreenPageLimit = 1
        binding.groupPager.setPageTransformer { page, position ->
            // 距离中线越远越淡：offset 0.5 时约 0.5，边缘保留 0.2。
            val distance = if (position < 0f) -position else position
            page.alpha = (1f - distance).coerceIn(0.2f, 1f)
        }
        binding.groupPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrolled(
                position: Int,
                positionOffset: Float,
                positionOffsetPixels: Int
            ) {
                syncTabScroll(position, positionOffset)
            }

            override fun onPageSelected(position: Int) {
                handlePageSelected(position)
            }
        })
        applyViewMode(listMode, gridColumns)

        binding.toolbar.inflateMenu(R.menu.library_menu)
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_import_folder -> {
                    if (!importing) pickFolder.launch(null)
                    true
                }
                R.id.action_more -> {
                    if (binding.moreOverlay.visibility == View.VISIBLE) {
                        hideMoreMenu()
                    } else {
                        showMoreMenu()
                    }
                    true
                }
                else -> false
            }
        }

        setupMoreMenu()

        onBackPressedDispatcher.addCallback(this) {
            if (binding.moreOverlay.visibility == View.VISIBLE) {
                hideMoreMenu()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }

        applyTheme()
    }

    override fun onResume() {
        super.onResume()
        // 设置页可能修改了主题、恢复过备份，回到书架时重新读取并立即应用。
        val previousList = listMode
        val previousColumns = gridColumns
        loadPrefs()
        if (listMode != previousList || gridColumns != previousColumns) {
            applyViewMode(listMode, gridColumns)
        }
        applyTheme()
        refresh()
    }

    private fun prefs() = getSharedPreferences(PREFS, MODE_PRIVATE)

    // ---------------- 状态 ----------------

    private fun loadPrefs() {
        val p = prefs()
        favoritesVisible = p.getBoolean(KEY_FAVORITES_VISIBLE, true)
        allVisible = p.getBoolean(KEY_ALL_VISIBLE, true)
        val mode = p.getString(KEY_VIEW_MODE, "grid:3") ?: "grid:3"
        if (mode == "list") {
            listMode = true
            gridColumns = 3
        } else {
            listMode = false
            gridColumns = mode.substringAfter("grid:", "3").toIntOrNull()?.coerceIn(3, 6) ?: 3
        }
        val fromStartGroup = startGroupPending
        val preferredGroup = if (fromStartGroup) {
            p.getString(KEY_START_GROUP, GroupRepository.DEFAULT_ID)
                ?: GroupRepository.DEFAULT_ID
        } else {
            currentGroupId
        }
        startGroupPending = false
        currentGroupId = when {
            preferredGroup == FAVORITES_ID ->
                if (favoritesVisible) FAVORITES_ID else GroupRepository.DEFAULT_ID
            preferredGroup == GroupRepository.DEFAULT_ID -> GroupRepository.DEFAULT_ID
            GroupRepository.find(preferredGroup)?.visible == true -> preferredGroup
            else -> GroupRepository.DEFAULT_ID
        }
        if (fromStartGroup) {
            p.edit().putString(KEY_CURRENT_GROUP, currentGroupId).apply()
        }
        loadSortStateFor(currentGroupId)
    }

    private fun loadSortStateFor(groupId: String) {
        val p = prefs()
        followAll = groupId != GroupRepository.DEFAULT_ID &&
            p.getBoolean("follow_all_$groupId", true)
        val config = storedSortConfig(groupId)
        sortKey = config.key
        sortAscending = config.ascending
        favoriteFirst = config.favoriteFirst
    }

    private fun storedSortConfig(groupId: String): SortConfig {
        val p = prefs()
        val isAll = groupId == GroupRepository.DEFAULT_ID
        val legacyKey = p.getString(KEY_SORT_KEY, SortKey.ADDED.name) ?: SortKey.ADDED.name
        val keyName = if (isAll) {
            p.getString("sort_key_all", legacyKey) ?: legacyKey
        } else {
            p.getString("sort_key_$groupId", SortKey.ADDED.name) ?: SortKey.ADDED.name
        }
        val key = try {
            SortKey.valueOf(keyName)
        } catch (e: Exception) {
            SortKey.ADDED
        }
        val asc = if (isAll) {
            p.getBoolean("sort_asc_all", p.getBoolean(KEY_SORT_ASC, false))
        } else {
            p.getBoolean("sort_asc_$groupId", false)
        }
        val fav = if (isAll) {
            p.getBoolean("fav_all", p.getBoolean(KEY_FAVORITE_FIRST, false))
        } else {
            p.getBoolean("fav_$groupId", false)
        }
        return SortConfig(key, asc, fav)
    }

    private fun effectiveSortConfig(): SortConfig {
        return if (currentGroupId != GroupRepository.DEFAULT_ID && followAll) {
            storedSortConfig(GroupRepository.DEFAULT_ID)
        } else {
            SortConfig(sortKey, sortAscending, favoriteFirst)
        }
    }

    /** 保存布局偏好；自定义分组的排序由「分组管理 → 编辑」负责，这里不覆盖。 */
    private fun saveSortState(includeSort: Boolean = true) {
        val editor = prefs().edit()
            .putString(KEY_VIEW_MODE, if (listMode) "list" else "grid:$gridColumns")
        if (includeSort) {
            editor.putBoolean("follow_all_$currentGroupId", followAll)
                .putString("sort_key_$currentGroupId", sortKey.name)
                .putBoolean("sort_asc_$currentGroupId", sortAscending)
                .putBoolean("fav_$currentGroupId", favoriteFirst)
            if (currentGroupId == GroupRepository.DEFAULT_ID) {
                editor.putString(KEY_SORT_KEY, sortKey.name)
                    .putBoolean(KEY_SORT_ASC, sortAscending)
                    .putBoolean(KEY_FAVORITE_FIRST, favoriteFirst)
            }
        }
        editor.apply()
    }

    private fun loadManualOrder(groupId: String): List<String> {
        val raw = prefs().getString("manual_$groupId", "") ?: ""
        return raw.split(',').filter { it.isNotEmpty() }
    }

    private fun saveManualOrder(groupId: String, ids: List<String>) {
        prefs().edit().putString("manual_$groupId", ids.joinToString(",")).apply()
    }

    private fun applyViewMode(list: Boolean, columns: Int) {
        listMode = list
        gridColumns = columns
        pagerAdapter.setViewMode(list, columns)
    }

    private fun refresh() {
        renderBooks()
        lifecycleScope.launch {
            val books = BookRepository.all()
            val missing = withContext(Dispatchers.IO) {
                books.filterNot { BookStorage.exists(this@LibraryActivity, it) }
                    .map { it.id }
                    .toSet()
            }
            unavailableBooks = missing
            pagerAdapter.setUnavailable(missing)
        }
    }

    private fun renderBooks() {
        val groups = tabGroups()
        if (groups.isEmpty()) {
            binding.emptyView.text = getString(R.string.all_groups_hidden)
            binding.emptyView.visibility = View.VISIBLE
            binding.groupPager.visibility = View.GONE
            pagerAdapter.submit(emptyList(), emptyMap(), unavailableBooks, listMode, gridColumns)
            return
        }
        binding.emptyView.visibility = View.GONE
        binding.groupPager.visibility = View.VISIBLE
        if (groups.none { it.id == currentGroupId }) {
            currentGroupId = groups.first().id
            prefs().edit().putString(KEY_CURRENT_GROUP, currentGroupId).apply()
            loadSortStateFor(currentGroupId)
        }
        val all = BookRepository.all()
        val booksByGroup = LinkedHashMap<String, List<Book>>()
        groups.forEach { group ->
            val config = sortConfigFor(group.id)
            booksByGroup[group.id] = sortBooks(booksInGroup(group.id, all), config, group.id)
        }
        val ids = groups.map { it.id }
        val changed = pagerAdapter.submit(
            ids,
            booksByGroup,
            unavailableBooks,
            listMode,
            gridColumns
        )
        val index = ids.indexOf(currentGroupId).coerceAtLeast(0)
        val pagerGroup = pagerAdapter.groupIds.getOrNull(binding.groupPager.currentItem)
        if (changed || pagerGroup != currentGroupId) {
            binding.groupPager.setCurrentItem(index, false)
        }
    }

    private fun filteredBooks(): List<Book> = booksInGroup(currentGroupId, BookRepository.all())

    private fun booksInGroup(groupId: String, all: List<Book>): List<Book> = when (groupId) {
        GroupRepository.DEFAULT_ID -> all
        FAVORITES_ID -> all.filter { it.favorite }
        else -> all.filter { it.groupId == groupId }
    }

    /** 分组自己的排序；开启「与全部一致」时跟随「全部」。 */
    private fun sortConfigFor(groupId: String): SortConfig {
        val follow = groupId != GroupRepository.DEFAULT_ID &&
            prefs().getBoolean("follow_all_$groupId", true)
        return if (follow) {
            storedSortConfig(GroupRepository.DEFAULT_ID)
        } else {
            storedSortConfig(groupId)
        }
    }

    private fun sortBooks(books: List<Book>, config: SortConfig, groupId: String): List<Book> {
        if (config.key == SortKey.MANUAL) {
            val order = loadManualOrder(groupId)
            val index = HashMap<String, Int>(order.size)
            order.forEachIndexed { position, id -> index[id] = position }
            val manual = books.sortedWith(
                compareBy<Book> { index[it.id] ?: Int.MAX_VALUE }
                    .thenBy { it.addedAt }
            )
            return if (config.favoriteFirst) {
                manual.sortedByDescending { it.favorite }
            } else {
                manual
            }
        }
        val comparator: Comparator<Book> = when (config.key) {
            SortKey.ADDED -> Comparator<Book> { a, b -> a.addedAt.compareTo(b.addedAt) }
            SortKey.NAME -> Comparator<Book> { a, b ->
                ComicArchive.naturalCompare(a.title, b.title)
            }
            SortKey.MODIFIED -> Comparator<Book> { a, b -> a.zipModified.compareTo(b.zipModified) }
            SortKey.LAST_READ -> Comparator<Book> { a, b -> a.lastReadAt.compareTo(b.lastReadAt) }
            SortKey.MANUAL -> Comparator<Book> { _, _ -> 0 }
        }
        val sorted = if (config.ascending) {
            books.sortedWith(comparator)
        } else {
            books.sortedWith(comparator.reversed())
        }
        // 稳定排序：收藏分组内保持当前排序规则
        return if (config.favoriteFirst) sorted.sortedByDescending { it.favorite } else sorted
    }

    // ---------------- 分组 ----------------

    private fun tabGroups(): List<ComicGroup> {
        val groups = mutableListOf<ComicGroup>()
        if (allVisible) {
            groups.add(
                ComicGroup(GroupRepository.DEFAULT_ID, getString(R.string.group_all), "", true)
            )
        }
        if (favoritesVisible) {
            groups.add(
                ComicGroup(FAVORITES_ID, getString(R.string.group_favorites), "", true)
            )
        }
        GroupRepository.visible()
            .filter { it.id != GroupRepository.DEFAULT_ID && it.id != FAVORITES_ID }
            .forEach { groups.add(it) }
        return groups
    }

    private fun renderGroupTabs() {
        val groups = tabGroups()
        if (groups.none { it.id == currentGroupId }) {
            val fallback = groups.firstOrNull()?.id ?: GroupRepository.DEFAULT_ID
            if (fallback != currentGroupId) {
                currentGroupId = fallback
                prefs().edit().putString(KEY_CURRENT_GROUP, currentGroupId).apply()
                loadSortStateFor(currentGroupId)
            }
        }
        val container = binding.groupTabs
        container.removeAllViews()
        tabChipViews.clear()
        groups.forEach { group ->
            val chip = TextView(this).apply {
                text = group.displayName()
                textSize = 15f
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener { switchGroup(group.id) }
            }
            styleTab(chip, group.id == currentGroupId)
            container.addView(
                chip,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
            )
            tabChipViews.add(chip)
        }
        val primary = ThemeStore.primary(this)
        binding.tabHighlight.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor((primary and 0x00FFFFFF) or 0x1F000000)
        }
        container.post {
            scrollTabsToSelection(false)
            val index = groups.indexOfFirst { it.id == currentGroupId }
            updateTabHighlight(index, 0f)
        }
    }

    private fun styleTab(chip: TextView, selected: Boolean) {
        chip.setTextColor(
            ContextCompat.getColor(
                this,
                if (selected) R.color.text_primary else R.color.text_secondary
            )
        )
        if (selected) {
            chip.setTextColor(ThemeStore.primary(this))
        }
    }

    /** 只更新选中态，不重建分组栏，避免滑动过程中位置跳动。 */
    private fun applyTabStyles() {
        val groups = tabGroups()
        tabChipViews.forEachIndexed { index, chip ->
            styleTab(chip, groups.getOrNull(index)?.id == currentGroupId)
        }
    }

    /** 点分组栏：走与滑动相同的页面过渡。 */
    private fun switchGroup(groupId: String) {
        if (groupId == currentGroupId) return
        val index = pagerAdapter.groupIds.indexOf(groupId)
        if (index < 0) return
        currentGroupId = groupId
        val editor = prefs().edit().putString(KEY_CURRENT_GROUP, groupId)
        if (groupId != GroupRepository.DEFAULT_ID && groupId != FAVORITES_ID) {
            editor.putString(KEY_LAST_NORMAL_GROUP, groupId)
        }
        editor.apply()
        loadSortStateFor(groupId)
        applyTabStyles()
        animateToPage(index)
    }

    private fun handlePageSelected(position: Int) {
        val groupId = pagerAdapter.groupIds.getOrNull(position) ?: return
        if (groupId != currentGroupId) {
            currentGroupId = groupId
            val editor = prefs().edit().putString(KEY_CURRENT_GROUP, groupId)
            if (groupId != GroupRepository.DEFAULT_ID && groupId != FAVORITES_ID) {
                editor.putString(KEY_LAST_NORMAL_GROUP, groupId)
            }
            editor.apply()
            loadSortStateFor(groupId)
            applyTabStyles()
        }
    }

    /**
     * 用固定时长的 fake drag 驱动页面切换，分组栏随 offset 连续平移；
     * 比 ViewPager2 默认的快速平滑滚动更接近桌面翻页的节奏。
     */
    private fun animateToPage(target: Int) {
        val pager = binding.groupPager
        val from = pager.currentItem
        if (target == from || pagerAdapter.itemCount == 0) return
        pageAnimator?.cancel()
        val width = pager.width
        if (width <= 0) {
            pager.setCurrentItem(target, false)
            return
        }
        if (pager.isFakeDragging) pager.endFakeDrag()
        if (!pager.beginFakeDrag()) {
            pager.setCurrentItem(target, false)
            return
        }
        var lastFraction = 0f
        val distance = kotlin.math.abs(target - from)
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = (380L + 50L * distance).coerceAtMost(560L)
            interpolator = DecelerateInterpolator()
        }
        animator.addUpdateListener { animation ->
            val fraction = animation.animatedFraction
            val delta = fraction - lastFraction
            lastFraction = fraction
            if (pager.isFakeDragging) {
                pager.fakeDragBy(-delta * (target - from) * width)
            }
        }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (pager.isFakeDragging) pager.endFakeDrag()
                if (pager.currentItem != target) pager.setCurrentItem(target, false)
                if (pageAnimator === animator) pageAnimator = null
            }

            override fun onAnimationCancel(animation: Animator) {
                if (pager.isFakeDragging) pager.endFakeDrag()
                if (pageAnimator === animator) pageAnimator = null
            }
        })
        pageAnimator = animator
        animator.start()
    }

    /** 分组栏随页面滑动连续平移，选中高亮块按 offset 平滑流动。 */
    private fun syncTabScroll(position: Int, positionOffset: Float) {
        updateTabHighlight(position, positionOffset)
        val from = tabScrollTarget(position) ?: return
        val to = tabScrollTarget(position + 1)
        val x = if (to != null) {
            (from + (to - from) * positionOffset).toInt()
        } else {
            from
        }
        binding.groupTabsScroll.scrollTo(x, 0)
    }

    /** 高亮块在相邻分组之间连续插值并缓动，避免跳格或一闪而过。 */
    private fun updateTabHighlight(index: Int, offset: Float) {
        val highlight = binding.tabHighlight
        val first = tabChipViews.getOrNull(index)
        if (first == null || first.width == 0) {
            highlight.visibility = View.GONE
            return
        }
        highlight.visibility = View.VISIBLE
        val second = tabChipViews.getOrNull(index + 1)
        val raw = offset.coerceIn(0f, 1f)
        val eased = raw * raw * (3f - 2f * raw)
        val left = first.left + (((second?.left ?: first.left) - first.left) * eased)
        val width = first.width + (((second?.width ?: first.width) - first.width) * eased)
        val params = highlight.layoutParams as? FrameLayout.LayoutParams ?: return
        params.width = width.toInt().coerceAtLeast(0)
        params.height = first.height
        params.leftMargin = left.toInt()
        params.topMargin = first.top
        highlight.layoutParams = params
    }

    private fun tabScrollTarget(index: Int): Int? {
        if (index < 0) return null
        val chip = tabChipViews.getOrNull(index) ?: return null
        val scroll = binding.groupTabsScroll
        val width = scroll.width
        if (width <= 0) return null
        val max = (binding.groupTabs.width - width).coerceAtLeast(0)
        return (chip.left + chip.width / 2 - width / 2).coerceIn(0, max)
    }

    private fun scrollTabsToSelection(animated: Boolean) {
        val index = tabGroups().indexOfFirst { it.id == currentGroupId }
        val target = tabScrollTarget(index) ?: return
        if (animated) {
            binding.groupTabsScroll.smoothScrollTo(target, 0)
        } else {
            binding.groupTabsScroll.scrollTo(target, 0)
        }
    }

    /** 页内列表恢复上次离开时的精确位置。 */
    private fun restorePageScroll(groupId: String, recycler: RecyclerView) {
        val saved = groupScrollPositions[groupId] ?: return
        recycler.post {
            val manager = recycler.layoutManager as? LinearLayoutManager ?: return@post
            if (manager.itemCount == 0) return@post
            val position = saved.first.coerceIn(0, manager.itemCount - 1)
            manager.scrollToPositionWithOffset(position, saved.second)
        }
    }

    private fun showGroupsDialog() {
        val dialogBinding = DialogGroupsBinding.inflate(layoutInflater)
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(dialogBinding.root)
        dialogBinding.confirmGroups.setOnClickListener { dialog.dismiss() }
        dialogBinding.addGroup.setOnClickListener {
            showGroupEditDialog(
                group = null,
                onSaved = {
                    populateGroupList(dialogBinding)
                    renderGroupTabs()
                    renderBooks()
                }
            )
        }
        populateGroupList(dialogBinding)
        applyDialogWindow(dialog)
        showManagedDialog(dialog)
    }

    private fun populateGroupList(dialogBinding: DialogGroupsBinding) {
        val list = dialogBinding.groupList
        list.removeAllViews()

        // 「全部」：内置分组，可关闭显示，数据始终保留
        addGroupRow(
            list = list,
            label = getString(R.string.group_all),
            switchChecked = allVisible,
            switchEnabled = true,
            onEdit = null,
            onVisibleChanged = { checked ->
                allVisible = checked
                prefs().edit().putBoolean(KEY_ALL_VISIBLE, checked).apply()
                renderGroupTabs()
                renderBooks()
            }
        )
        // 「收藏」：内置虚拟分组，可控制是否显示在顶部
        addGroupRow(
            list = list,
            label = getString(R.string.group_favorites),
            switchChecked = favoritesVisible,
            switchEnabled = true,
            onEdit = null,
            onVisibleChanged = { checked ->
                favoritesVisible = checked
                prefs().edit().putBoolean(KEY_FAVORITES_VISIBLE, checked).apply()
                if (!checked && currentGroupId == FAVORITES_ID) {
                    currentGroupId = GroupRepository.DEFAULT_ID
                    prefs().edit().putString(KEY_CURRENT_GROUP, currentGroupId).apply()
                    loadSortStateFor(currentGroupId)
                }
                renderGroupTabs()
                renderBooks()
            }
        )
        GroupRepository.all()
            .filter { it.id != GroupRepository.DEFAULT_ID && it.id != FAVORITES_ID }
            .forEach { group ->
                addGroupRow(
                    list = list,
                    label = group.displayName(),
                    switchChecked = group.visible,
                    switchEnabled = true,
                    onEdit = {
                        showGroupEditDialog(
                            group = group,
                            onSaved = {
                                populateGroupList(dialogBinding)
                                renderGroupTabs()
                                renderBooks()
                            },
                            onDeleted = {
                                populateGroupList(dialogBinding)
                                renderGroupTabs()
                                renderBooks()
                            }
                        )
                    },
                    onVisibleChanged = { checked ->
                        GroupRepository.setVisible(group.id, checked)
                        renderGroupTabs()
                        renderBooks()
                    }
                )
            }
    }

    private fun addGroupRow(
        list: LinearLayout,
        label: String,
        switchChecked: Boolean,
        switchEnabled: Boolean,
        onEdit: (() -> Unit)?,
        onVisibleChanged: ((Boolean) -> Unit)?
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(8), dp(12), dp(8))
        }
        val name = TextView(this).apply {
            text = label
            textSize = 15f
            maxLines = 2
            setTextColor(ContextCompat.getColor(this@LibraryActivity, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(name)
        if (onEdit != null) {
            row.addView(TextView(this).apply {
                text = getString(R.string.group_edit)
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@LibraryActivity, R.color.brand))
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = selectableItemBackground()
                setOnClickListener { onEdit.invoke() }
            })
        }
        val toggle = MaterialSwitch(this).apply {
            isChecked = switchChecked
            isEnabled = switchEnabled
            isClickable = switchEnabled
            alpha = if (switchEnabled) 1f else 0.35f
            if (switchEnabled && onVisibleChanged != null) {
                setOnCheckedChangeListener { _, checked -> onVisibleChanged.invoke(checked) }
            }
        }
        row.addView(toggle)
        list.addView(row)
        list.addView(
            View(this).apply {
                setBackgroundColor(
                    ContextCompat.getColor(this@LibraryActivity, R.color.page_outline)
                )
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        )
    }

    private fun showGroupEditDialog(
        group: ComicGroup?,
        onSaved: (ComicGroup) -> Unit,
        onDeleted: (() -> Unit)? = null
    ) {
        val editBinding = DialogGroupEditBinding.inflate(layoutInflater)
        editBinding.groupName.setText(group?.name ?: "")
        editBinding.groupAlias.setText(group?.alias ?: "")

        val stored = if (group == null) {
            SortConfig(SortKey.ADDED, false, false)
        } else {
            storedSortConfig(group.id)
        }
        var basis = if (group == null) 0 else groupSortBasis(group.id)
        var ascending = stored.ascending
        var favorite = stored.favoriteFirst
        val labels = groupSortBasisLabels()

        fun updateSortUi() {
            editBinding.sortBasisRow.text =
                getString(R.string.sort_basis) + "：" + labels.getOrElse(basis) { "" }
            val directionEnabled = basis in 1..3
            if (!directionEnabled) ascending = false
            editBinding.sortAscSwitch.isEnabled = directionEnabled
            editBinding.sortAscSwitch.isChecked = directionEnabled && ascending
            val favoriteEnabled = basis != 0
            editBinding.favoriteFirstSwitch.isEnabled = favoriteEnabled
            editBinding.favoriteFirstSwitch.isChecked = if (favoriteEnabled) {
                favorite
            } else {
                storedSortConfig(GroupRepository.DEFAULT_ID).favoriteFirst
            }
        }
        updateSortUi()

        editBinding.sortBasisRow.setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            popup.menu.setGroupCheckable(Menu.NONE, true, true)
            labels.forEachIndexed { index, label ->
                val entry = popup.menu.add(Menu.NONE, index, index, label)
                entry.isCheckable = true
                entry.isChecked = index == basis
            }
            popup.setOnMenuItemClickListener { item ->
                basis = item.itemId
                updateSortUi()
                true
            }
            showPopup(popup)
        }
        editBinding.sortAscSwitch.setOnCheckedChangeListener { button, checked ->
            if (button.isEnabled) ascending = checked
        }
        editBinding.favoriteFirstSwitch.setOnCheckedChangeListener { button, checked ->
            if (button.isEnabled) favorite = checked
        }

        editBinding.deleteGroup.visibility = if (group != null) View.VISIBLE else View.GONE

        val dialog: AlertDialog = MaterialAlertDialogBuilder(
            this,
            R.style.ThemeOverlay_ComicReader_Dialog
        )
            .setTitle(if (group == null) R.string.group_new else R.string.group_edit_title)
            .setView(editBinding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
            .create()
        dialog.window?.setWindowAnimations(R.style.Animation_Dialog_Fade)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = editBinding.groupName.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(
                        this,
                        R.string.group_name_required,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                val note = editBinding.groupAlias.text.toString().trim()
                val saved = if (group == null) {
                    GroupRepository.add(name, note)
                } else {
                    GroupRepository.update(group.id, name, note)
                    group
                }
                saveGroupSortChoice(saved.id, basis, ascending, favorite)
                dialog.dismiss()
                onSaved(saved)
            }
        }
        if (group != null) {
            editBinding.deleteGroup.setOnClickListener {
                deleteGroup(group, dialog, onDeleted)
            }
        }
        showManagedDialog(dialog)
    }

    /** 分组编辑里的排序依据：0 = 跟随「全部」，1~5 对应具体依据。 */
    private fun groupSortBasisLabels(): List<String> = listOf(
        getString(R.string.sort_follow_all),
        getString(R.string.sort_by_added),
        getString(R.string.sort_by_name),
        getString(R.string.sort_by_modified),
        getString(R.string.sort_by_last_read),
        getString(R.string.sort_manual)
    )

    private fun groupSortBasis(groupId: String): Int {
        if (prefs().getBoolean("follow_all_$groupId", true)) return 0
        return when (storedSortConfig(groupId).key) {
            SortKey.ADDED -> 1
            SortKey.NAME -> 2
            SortKey.MODIFIED -> 3
            SortKey.LAST_READ -> 4
            SortKey.MANUAL -> 5
        }
    }

    private fun saveGroupSortChoice(
        groupId: String,
        basis: Int,
        ascending: Boolean,
        favorite: Boolean
    ) {
        val editor = prefs().edit()
        if (basis == 0) {
            editor.putBoolean("follow_all_$groupId", true)
        } else {
            val key = when (basis) {
                1 -> SortKey.ADDED
                2 -> SortKey.NAME
                3 -> SortKey.MODIFIED
                4 -> SortKey.LAST_READ
                else -> SortKey.MANUAL
            }
            editor.putBoolean("follow_all_$groupId", false)
                .putString("sort_key_$groupId", key.name)
                .putBoolean("sort_asc_$groupId", ascending && basis in 1..3)
                .putBoolean("fav_$groupId", favorite)
        }
        editor.apply()
        if (groupId == currentGroupId) {
            loadSortStateFor(currentGroupId)
            renderBooks()
        }
    }

    private fun deleteGroup(
        group: ComicGroup,
        editDialog: Dialog,
        onDeleted: (() -> Unit)?
    ) {
        val confirm = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.group_delete_title, group.displayName()))
            .setMessage(R.string.group_delete_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                BookRepository.reassignGroup(group.id, GroupRepository.DEFAULT_ID)
                GroupRepository.remove(group.id)
                prefs().edit()
                    .remove("follow_all_${group.id}")
                    .remove("sort_key_${group.id}")
                    .remove("sort_asc_${group.id}")
                    .remove("fav_${group.id}")
                    .remove("manual_${group.id}")
                    .apply()
                if (currentGroupId == group.id) {
                    currentGroupId = GroupRepository.DEFAULT_ID
                    prefs().edit().putString(KEY_CURRENT_GROUP, currentGroupId).apply()
                    loadSortStateFor(currentGroupId)
                }
                editDialog.dismiss()
                renderGroupTabs()
                refresh()
                onDeleted?.invoke()
            }
            .create()
        confirm.window?.setWindowAnimations(R.style.Animation_Dialog_Fade)
        showSecondaryDialog(confirm)
    }

    // ---------------- 书架布局 ----------------

    private fun showLayoutDialog() {
        val originalList = listMode
        val originalColumns = gridColumns
        val originalKey = sortKey
        val originalAsc = sortAscending
        val originalFavoriteFirst = favoriteFirst
        val originalFollowAll = followAll
        // 书架布局里的排序只作用于「全部」和「收藏」；自定义分组在分组编辑中设置。
        val sortEditable = currentGroupId == GroupRepository.DEFAULT_ID || currentGroupId == FAVORITES_ID

        // 「收藏」尚未单独设置排序时跟随「全部」，打开面板先展示「全部」的当前设置。
        if (sortEditable && originalFollowAll) {
            val base = storedSortConfig(GroupRepository.DEFAULT_ID)
            sortKey = base.key
            sortAscending = base.ascending
            favoriteFirst = base.favoriteFirst
            followAll = false
        }

        val dialogBinding = DialogLayoutSettingsBinding.inflate(layoutInflater)
        dialogBinding.sortSection.visibility = if (sortEditable) View.VISIBLE else View.GONE
        dialogBinding.favoriteRow.visibility = if (sortEditable) View.VISIBLE else View.GONE
        dialogBinding.sortHint.visibility = if (sortEditable) View.GONE else View.VISIBLE

        when {
            originalList -> dialogBinding.viewList.isChecked = true
            originalColumns == 4 -> dialogBinding.viewGrid4.isChecked = true
            originalColumns == 5 -> dialogBinding.viewGrid5.isChecked = true
            originalColumns == 6 -> dialogBinding.viewGrid6.isChecked = true
            else -> dialogBinding.viewGrid3.isChecked = true
        }
        if (sortEditable) {
            when {
                sortKey == SortKey.LAST_READ -> dialogBinding.sortLastRead.isChecked = true
                sortKey == SortKey.MANUAL -> dialogBinding.sortManual.isChecked = true
                sortKey == SortKey.ADDED && !sortAscending -> dialogBinding.sortAddedDesc.isChecked = true
                sortKey == SortKey.ADDED && sortAscending -> dialogBinding.sortAddedAsc.isChecked = true
                sortKey == SortKey.NAME && sortAscending -> dialogBinding.sortNameAsc.isChecked = true
                sortKey == SortKey.NAME && !sortAscending -> dialogBinding.sortNameDesc.isChecked = true
                sortKey == SortKey.MODIFIED && !sortAscending -> dialogBinding.sortModifiedDesc.isChecked = true
                else -> dialogBinding.sortModifiedAsc.isChecked = true
            }
            dialogBinding.favoriteFirstSwitch.isChecked = favoriteFirst
        }

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(dialogBinding.root)

        dialogBinding.viewGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.viewList -> true to 3
                R.id.viewGrid4 -> false to 4
                R.id.viewGrid5 -> false to 5
                R.id.viewGrid6 -> false to 6
                else -> false to 3
            }
            applyViewMode(mode.first, mode.second)
            renderBooks()
        }
        dialogBinding.sortGroup.setOnCheckedChangeListener { _, checkedId ->
            if (!sortEditable) return@setOnCheckedChangeListener
            followAll = false
            when (checkedId) {
                R.id.sortLastRead -> {
                    sortKey = SortKey.LAST_READ
                    sortAscending = false
                }
                R.id.sortManual -> {
                    sortKey = SortKey.MANUAL
                    sortAscending = false
                }
                R.id.sortAddedAsc -> {
                    sortKey = SortKey.ADDED
                    sortAscending = true
                }
                R.id.sortAddedDesc -> {
                    sortKey = SortKey.ADDED
                    sortAscending = false
                }
                R.id.sortNameAsc -> {
                    sortKey = SortKey.NAME
                    sortAscending = true
                }
                R.id.sortNameDesc -> {
                    sortKey = SortKey.NAME
                    sortAscending = false
                }
                R.id.sortModifiedDesc -> {
                    sortKey = SortKey.MODIFIED
                    sortAscending = false
                }
                else -> {
                    sortKey = SortKey.MODIFIED
                    sortAscending = true
                }
            }
            renderBooks()
        }
        dialogBinding.favoriteFirstSwitch.setOnCheckedChangeListener { button, checked ->
            if (!sortEditable || !button.isEnabled) return@setOnCheckedChangeListener
            favoriteFirst = checked
            renderBooks()
        }

        fun rollback() {
            applyViewMode(originalList, originalColumns)
            if (sortEditable) {
                sortKey = originalKey
                sortAscending = originalAsc
                favoriteFirst = originalFavoriteFirst
                followAll = originalFollowAll
            }
            renderBooks()
        }

        dialogBinding.cancelButton.setOnClickListener {
            rollback()
            dialog.dismiss()
        }
        dialog.setOnCancelListener { rollback() }
        dialogBinding.confirmButton.setOnClickListener {
            saveSortState(sortEditable)
            dialog.dismiss()
        }

        applyDialogWindow(dialog)
        showManagedDialog(dialog)
    }

    // ---------------- 更多菜单 ----------------

    private fun setupMoreMenu() {
        binding.moreOverlay.setOnClickListener { hideMoreMenu() }
        binding.morePanel.setOnClickListener { }
        binding.menuUpdate.setOnClickListener { hideMoreMenu { requestSync() } }
        binding.menuAddZip.setOnClickListener { hideMoreMenu { pickZip.launch(zipMimeTypes()) } }
        binding.menuGroups.setOnClickListener { hideMoreMenu { showGroupsDialog() } }
        binding.menuLayout.setOnClickListener { hideMoreMenu { showLayoutDialog() } }
        binding.menuSettings.setOnClickListener {
            hideMoreMenu {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(SyncService.ACTION_SYNC_DONE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(syncReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(syncReceiver, filter)
        }
        startSyncRefreshLoop()
    }

    override fun onStop() {
        syncRefreshJob?.cancel()
        syncRefreshJob = null
        try {
            unregisterReceiver(syncReceiver)
        } catch (ignored: Exception) {
        }
        super.onStop()
    }

    /** 后台导入期间每秒刷新书架，让新书逐步出现。 */
    private fun startSyncRefreshLoop() {
        if (syncRefreshJob?.isActive == true) return
        if (!SyncService.running) return
        syncRefreshJob = lifecycleScope.launch {
            while (isActive && SyncService.running) {
                delay(1000)
                if (!SyncService.running) break
                refresh()
            }
        }
    }

    private fun addFolderAndSync(uri: Uri) {
        persistPermission(uri)
        rememberTree(uri)
        requestSync()
    }

    /** 优先用前台服务 + 通知栏进度；没有通知权限时退回应用内进度。 */
    private fun requestSync() {
        if (SyncService.running || importing) {
            Toast.makeText(this, R.string.update_running, Toast.LENGTH_SHORT).show()
            return
        }
        if (knownTrees().isEmpty()) {
            // 还没有选取/绑定文件夹：先让用户添加文件夹，选定后继续正常更新流程。
            pickUpdateFolder.launch(null)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startSyncService()
        }
    }

    private fun startSyncService() {
        if (SyncService.running) {
            Toast.makeText(this, R.string.update_running, Toast.LENGTH_SHORT).show()
            return
        }
        ContextCompat.startForegroundService(
            this,
            Intent(this, SyncService::class.java)
        )
        Toast.makeText(this, R.string.sync_started, Toast.LENGTH_SHORT).show()
        // 等前台服务进入运行状态后再开始每秒刷新书架。
        binding.root.postDelayed({ startSyncRefreshLoop() }, 600)
    }

    private fun showMoreMenu() {
        val overlay = binding.moreOverlay
        val panel = binding.morePanel
        val panelWidth = dp(210)
        val margin = dp(8)
        val contentWidth = (
            binding.root.width - binding.root.paddingLeft - binding.root.paddingRight
            ).takeIf { it > 0 } ?: resources.displayMetrics.widthPixels

        val anchor = binding.toolbar.findViewById<View>(R.id.action_more)
        val anchorCenter = if (anchor != null) {
            val rootLocation = IntArray(2)
            val anchorLocation = IntArray(2)
            binding.root.getLocationOnScreen(rootLocation)
            anchor.getLocationOnScreen(anchorLocation)
            anchorLocation[0] - rootLocation[0] - binding.root.paddingLeft + anchor.width / 2
        } else {
            contentWidth - dp(28)
        }
        val maxLeft = (contentWidth - panelWidth - margin).coerceAtLeast(margin)
        val left = (anchorCenter - panelWidth / 2).coerceIn(margin, maxLeft)

        // 显示前一次性完成定位，避免先以错误位置出现一帧。
        val lp = FrameLayout.LayoutParams(
            panelWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = binding.toolbar.height + dp(4)
            leftMargin = left
        }
        panel.layoutParams = lp
        panel.alpha = 0f
        overlay.visibility = View.VISIBLE
        panel.animate()
            .alpha(1f)
            .setDuration(160)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun hideMoreMenu(after: (() -> Unit)? = null) {
        if (binding.moreOverlay.visibility != View.VISIBLE) {
            after?.invoke()
            return
        }
        val panel = binding.morePanel
        panel.animate().cancel()
        panel.animate()
            .alpha(0f)
            .setDuration(140)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                binding.moreOverlay.visibility = View.GONE
                panel.alpha = 1f
                after?.invoke()
            }
            .start()
    }

    private fun zipMimeTypes(): Array<String> = arrayOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/epub+zip",
        "text/plain",
        "text/*",
        "application/octet-stream"
    )

    // ---------------- 导入 ----------------

    private fun importSingle(uri: Uri) {
        if (importing) return
        if (SyncService.running) {
            Toast.makeText(this, R.string.update_running, Toast.LENGTH_SHORT).show()
            return
        }
        startImportUi(getString(R.string.import_preparing))
        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) {
                persistPermission(uri)
                describeUri(uri)
            }
            val outcome = withContext(Dispatchers.IO) { importAll(listOf(item)) }
            endImportUi()
            showOutcome(outcome)
        }
    }

    private fun updateFromFolders() {
        if (importing) return
        val trees = knownTrees()
        if (trees.isEmpty()) {
            Toast.makeText(this, R.string.no_folder_hint, Toast.LENGTH_LONG).show()
            return
        }
        // 后台更新：不遮挡书架，只在顶部显示进度。
        importing = true
        showSync(getString(R.string.updating_catalog))
        lifecycleScope.launch {
            var scanned = 0
            var lastUiAt = 0L
            fun updateSyncText(text: String, force: Boolean = false) {
                val now = SystemClock.elapsedRealtime()
                if (!force && now - lastUiAt < 250L) return
                lastUiAt = now
                runOnUiThread {
                    if (!isFinishing) binding.syncText.text = text
                }
            }
            try {
                val scan = withContext(Dispatchers.IO) {
                    val allBooks = BookRepository.all()
                    val existing = allBooks.mapNotNull { it.sourceUri }.toSet()
                    // 备份恢复后 URI 失效的书，按书名等待重新关联
                    val missingByTitle = HashMap<String, String>()
                    allBooks.filterNot { BookStorage.exists(this@LibraryActivity, it) }
                        .forEach { book ->
                            missingByTitle[
                                book.sourceName.ifEmpty { book.title }.trim().lowercase()
                            ] = book.id
                        }
                    var discovered = 0
                    var relinked = 0
                    val items = mutableListOf<ImportItem>()
                    val failures = mutableListOf<String>()
                    val foundPaths = mutableListOf<String>()
                    val skippedExisting = mutableListOf<String>()
                    trees.forEach { treeUri ->
                        val base = scanned
                        val found = scanFolder(treeUri) { count, name ->
                            updateSyncText(
                                getString(R.string.sync_progress_current, base + count, 0, 0, name)
                            )
                        }
                        if (found == null) {
                            failures.add(
                                (treeUri.lastPathSegment ?: treeUri.toString()) + "（无法读取文件夹）"
                            )
                        } else {
                            scanned += found.size
                            updateSyncText(
                                getString(R.string.sync_scanned, scanned),
                                force = true
                            )
                            found.forEach itemLoop@ { item ->
                                // 「发现」按本次扫描到的 ZIP 总数统计（含已在书架中的）。
                                foundPaths.add(item.displayPath)
                                val uriString = item.uri.toString()
                                if (uriString in existing) {
                                    skippedExisting.add(item.displayPath + "（已导入）")
                                    return@itemLoop
                                }
                                val titleKey =
                                    item.name.substringBeforeLast('.').trim().lowercase()
                                val bookId = missingByTitle.remove(titleKey)
                                if (bookId != null) {
                                    BookRepository.updateSource(bookId, uriString)
                                    relinked++
                                } else {
                                    discovered++
                                    items.add(item)
                                }
                            }
                        }
                    }
                    UpdateScan(discovered, relinked, items, failures, foundPaths, skippedExisting)
                }
                val outcome = if (scan.items.isEmpty()) {
                    ImportOutcome(0, emptyList())
                } else {
                    withContext(Dispatchers.IO) {
                        importAll(scan.items) { _, _, success, skippedCount ->
                            updateSyncText(
                                getString(R.string.sync_progress, scanned, success, skippedCount)
                            )
                        }
                    }
                }
                val skippedDetails = buildList {
                    addAll(scan.skippedExisting)
                    outcome.skipped.forEach { add(it + "（重复）") }
                    addAll(scan.failures)
                    addAll(outcome.failures)
                }
                updateSyncText(
                    getString(
                        R.string.sync_progress,
                        scanned,
                        outcome.success,
                        skippedDetails.size
                    ),
                    force = true
                )
                showUpdateResultDialog(
                    foundCount = scanned,
                    importedCount = outcome.success,
                    skippedCount = skippedDetails.size,
                    found = scan.found,
                    imported = outcome.imported,
                    skipped = skippedDetails
                )
            } finally {
                importing = false
                hideSync()
                refresh()
            }
        }
    }

    private fun showSync(text: String) {
        binding.syncBar.visibility = View.VISIBLE
        binding.syncText.text = text
    }

    private fun hideSync() {
        binding.syncBar.visibility = View.GONE
    }

    private fun rememberTree(treeUri: Uri) {
        val set = prefs().getStringSet(KEY_TREES, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (set.add(treeUri.toString())) {
            prefs().edit()
                .putStringSet(KEY_TREES, set)
                .putString(KEY_BOUND_TREE, treeUri.toString())
                .apply()
        } else {
            prefs().edit().putString(KEY_BOUND_TREE, treeUri.toString()).apply()
        }
    }

    /**
     * 更新目录要扫描的文件夹：优先当前绑定目录与记录的文件夹；
     * 没有记录时（旧版本数据）回退到系统里仍有效的持久化 tree 授权。
     */
    private fun knownTrees(): List<Uri> {
        val uris = LinkedHashSet<String>()
        prefs().getString(KEY_BOUND_TREE, null)?.takeIf { it.isNotEmpty() }?.let { uris.add(it) }
        prefs().getStringSet(KEY_TREES, emptySet())?.let { uris.addAll(it) }
        if (uris.isEmpty()) {
            contentResolver.persistedUriPermissions.forEach { permission ->
                if (permission.isReadPermission && DocumentsContract.isTreeUri(permission.uri)) {
                    uris.add(permission.uri.toString())
                }
            }
        }
        return uris.map { Uri.parse(it) }
    }

    /** 递归读取所选文件夹（含子文件夹）里的所有 .zip；失败返回 null。 */
    private fun scanFolder(
        treeUri: Uri,
        onFound: ((count: Int, name: String) -> Unit)? = null
    ): List<ImportItem>? {
        return try {
            persistPermission(treeUri)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_SIZE
            )
            val items = mutableListOf<ImportItem>()
            val visited = HashSet<String>()

            fun walk(documentId: String, relativeDir: String) {
                if (!visited.add(documentId)) return
                val childrenUri =
                    DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
                val children = mutableListOf<ChildEntry>()
                contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        children.add(
                            ChildEntry(
                                id,
                                name,
                                cursor.getString(2),
                                if (cursor.isNull(3)) 0L else cursor.getLong(3),
                                if (cursor.isNull(4)) 0L else cursor.getLong(4)
                            )
                        )
                    }
                }
                children.forEach { child ->
                    val relative = if (relativeDir.isEmpty()) {
                        child.name
                    } else {
                        "$relativeDir/${child.name}"
                    }
                    if (child.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (!shouldSkipDir(child.name)) walk(child.documentId, relative)
                    } else if (!child.name.startsWith(".") &&
                        isSupportedDocument(child.name)
                    ) {
                        items.add(
                            ImportItem(
                                child.name,
                                DocumentsContract.buildDocumentUriUsingTree(
                                    treeUri,
                                    child.documentId
                                ),
                                child.modified,
                                child.size,
                                relative
                            )
                        )
                        onFound?.invoke(items.size, relative)
                    }
                }
            }

            walk(DocumentsContract.getTreeDocumentId(treeUri), "")
            items.sortedBy { it.displayPath.lowercase() }
        } catch (t: Throwable) {
            null
        }
    }

    private fun shouldSkipDir(name: String): Boolean {
        val lower = name.lowercase()
        return name.startsWith(".") ||
            lower == "__macosx" ||
            lower == "\$recycle.bin" ||
            lower == "system volume information"
    }

    private fun isSupportedDocument(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".zip") || lower.endsWith(".epub") || lower.endsWith(".txt")
    }

    private fun persistPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (ignored: Exception) {
            }
        }
    }

    private fun describeUri(uri: Uri): ImportItem {
        var name = uri.lastPathSegment ?: "未命名.zip"
        var modified = 0L
        var size = 0L
        try {
            contentResolver.query(
                uri,
                arrayOf(
                    OpenableColumns.DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    OpenableColumns.SIZE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        cursor.getString(nameIndex)?.let { name = it }
                    }
                    val timeIndex =
                        cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (timeIndex >= 0 && !cursor.isNull(timeIndex)) {
                        modified = cursor.getLong(timeIndex)
                    }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
            }
        } catch (ignored: Exception) {
        }
        return ImportItem(name, uri, modified, size)
    }

    /**
     * 导入归属：当前在普通分组则归入该组；在「全部」/「收藏」时归入上次选定的普通分组，
     * 没有则归入「全部」。
     */
    private fun importTargetGroup(): String {
        if (currentGroupId != GroupRepository.DEFAULT_ID && currentGroupId != FAVORITES_ID) {
            return currentGroupId
        }
        val last = prefs().getString(KEY_LAST_NORMAL_GROUP, null)
        if (!last.isNullOrEmpty() && GroupRepository.find(last) != null) return last
        return GroupRepository.DEFAULT_ID
    }

    private fun importAll(
        items: List<ImportItem>,
        onProgress: ((processed: Int, total: Int, success: Int, skipped: Int) -> Unit)? = null
    ): ImportOutcome {
        var success = 0
        val failures = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val imported = mutableListOf<String>()
        val targetGroup = importTargetGroup()

        val seenUris = HashSet<String>()
        val seenNameSizes = HashSet<String>()
        BookRepository.all().forEach { book ->
            book.sourceUri?.takeIf { it.isNotEmpty() }?.let { seenUris.add(it) }
            if (book.sourceSize > 0L) {
                seenNameSizes.add(
                    dedupKey(book.sourceName.ifEmpty { book.title }, book.sourceSize)
                )
            }
        }

        items.forEachIndexed { index, item ->
            runOnUiThread {
                binding.importText.text =
                    getString(R.string.import_progress, index + 1, items.size, item.displayPath)
            }
            onProgress?.invoke(index, items.size, success, skipped.size)

            val title = item.name.substringBeforeLast('.').trim()
            val nameSizeKey = if (item.size > 0L) dedupKey(title, item.size) else null
            if (item.uri.toString() in seenUris ||
                (nameSizeKey != null && nameSizeKey in seenNameSizes)
            ) {
                skipped.add(item.displayPath)
                onProgress?.invoke(index + 1, items.size, success, skipped.size)
                return@forEachIndexed
            }
            try {
                val book = BookImporter.import(
                    this,
                    item.uri,
                    item.name,
                    item.modified,
                    item.size
                )
                book.groupId = targetGroup
                BookRepository.add(book)
                success++
                imported.add(item.displayPath)
                seenUris.add(item.uri.toString())
                if (item.size > 0L) {
                    seenNameSizes.add(
                        dedupKey(book.sourceName.ifEmpty { book.title }, item.size)
                    )
                }
            } catch (t: Throwable) {
                failures.add(
                    item.displayPath + "：" +
                        (t.message ?: getString(R.string.import_unknown_error))
                )
            }
            onProgress?.invoke(index + 1, items.size, success, skipped.size)
        }
        onProgress?.invoke(items.size, items.size, success, skipped.size)
        return ImportOutcome(success, failures, skipped, imported)
    }

    private fun dedupKey(title: String, size: Long): String =
        title.trim().lowercase() + "|" + size

    private fun startImportUi(message: String) {
        importing = true
        binding.importOverlay.visibility = View.VISIBLE
        binding.importText.text = message
    }

    private fun endImportUi() {
        importing = false
        binding.importOverlay.visibility = View.GONE
        refresh()
    }

    private fun showOutcome(outcome: ImportOutcome) {
        if (outcome.failures.isEmpty() && outcome.skipped.isEmpty()) {
            Toast.makeText(
                this,
                getString(R.string.import_success, outcome.success),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val message = buildString {
            append(
                getString(
                    R.string.import_result_summary_full,
                    outcome.success,
                    outcome.skipped.size,
                    outcome.failures.size
                )
            )
            if (outcome.skipped.isNotEmpty()) {
                append("\n")
                append(getString(R.string.import_skipped_header))
                outcome.skipped.take(20).forEach { append("\n• ").append(it) }
                if (outcome.skipped.size > 20) {
                    append("\n")
                    append(getString(R.string.import_more_failures, outcome.skipped.size - 20))
                }
            }
            if (outcome.failures.isNotEmpty()) {
                append("\n")
                append(getString(R.string.import_failed_header))
                outcome.failures.take(20).forEach { append("\n• ").append(it) }
                if (outcome.failures.size > 20) {
                    append("\n")
                    append(getString(R.string.import_more_failures, outcome.failures.size - 20))
                }
            }
        }
        val alert = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_result_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        alert.window?.setWindowAnimations(R.style.Animation_Dialog_Fade)
        showManagedDialog(alert)
    }

    private fun showUpdateResultDialog(
        foundCount: Int,
        importedCount: Int,
        skippedCount: Int,
        found: List<String>,
        imported: List<String>,
        skipped: List<String>
    ) {
        val view = DialogUpdateResultBinding.inflate(layoutInflater)
        view.resultSummary.text = getString(
            R.string.update_result_body,
            foundCount,
            importedCount,
            skippedCount
        )
        bindDrawer(
            view.discoveredHeader,
            view.discoveredTitle,
            view.discoveredArrow,
            view.discoveredList,
            R.string.update_result_discovered,
            foundCount,
            found
        )
        bindDrawer(
            view.importedHeader,
            view.importedTitle,
            view.importedArrow,
            view.importedList,
            R.string.update_result_imported,
            importedCount,
            imported
        )
        bindDrawer(
            view.skippedHeader,
            view.skippedTitle,
            view.skippedArrow,
            view.skippedList,
            R.string.update_result_skipped,
            skippedCount,
            skipped
        )
        val maxHeight = (resources.displayMetrics.heightPixels * 0.62f).toInt()
        view.root.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            maxHeight
        )
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_result_title)
            .setView(view.root)
            .setPositiveButton(R.string.got_it, null)
            .create()
        dialog.window?.setWindowAnimations(R.style.Animation_Dialog_Fade)
        showManagedDialog(dialog)
    }

    /** 抽屉默认收起，标题行显示数量；点击展开/收起明细。 */
    private fun bindDrawer(
        header: View,
        title: TextView,
        arrow: TextView,
        list: LinearLayout,
        titleRes: Int,
        total: Int,
        items: List<String>
    ) {
        title.text = getString(titleRes, total)
        list.removeAllViews()
        if (items.isEmpty()) {
            list.addView(detailText(getString(R.string.update_result_empty)))
        } else {
            items.forEach { list.addView(detailText(it)) }
            if (total > items.size) {
                list.addView(
                    detailText(getString(R.string.update_result_more, total - items.size))
                )
            }
        }
        list.visibility = View.GONE
        arrow.text = "▸"
        header.setOnClickListener {
            val expand = list.visibility != View.VISIBLE
            list.visibility = if (expand) View.VISIBLE else View.GONE
            arrow.text = if (expand) "▾" else "▸"
        }
    }

    private fun detailText(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(ContextCompat.getColor(this@LibraryActivity, R.color.text_secondary))
        setPadding(0, dp(4), 0, dp(4))
    }

    // ---------------- 书本操作 ----------------

    private fun showBookMenu(book: Book, anchor: View) {
        val manual = effectiveSortConfig().key == SortKey.MANUAL
        val popup = PopupMenu(this, anchor)
        var nextId = 0
        val upId = if (manual) nextId++ else -1
        val downId = if (manual) nextId++ else -1
        val favoriteId = nextId++
        val coverId = nextId++
        val resetCoverId = if (book.customCoverPath != null) nextId++ else -1
        val moveId = nextId++
        val deleteId = nextId++

        if (manual) {
            popup.menu.add(Menu.NONE, upId, 0, getString(R.string.move_up))
            popup.menu.add(Menu.NONE, downId, 1, getString(R.string.move_down))
        }
        popup.menu.add(
            Menu.NONE,
            favoriteId,
            2,
            getString(if (book.favorite) R.string.unfavorite else R.string.favorite)
        )
        popup.menu.add(Menu.NONE, coverId, 3, getString(R.string.change_cover))
        if (resetCoverId >= 0) {
            popup.menu.add(Menu.NONE, resetCoverId, 4, getString(R.string.reset_cover))
        }
        popup.menu.add(Menu.NONE, moveId, 5, getString(R.string.move_to_group))
        popup.menu.add(Menu.NONE, deleteId, 6, getString(R.string.delete))

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                upId -> moveBook(book, -1)
                downId -> moveBook(book, 1)
                favoriteId -> {
                    val nowFavorite = BookRepository.toggleFavorite(book.id)
                    refresh()
                    Toast.makeText(
                        this,
                        if (nowFavorite) R.string.favorite_added else R.string.favorite_removed,
                        Toast.LENGTH_SHORT
                    ).show()
                }
                coverId -> {
                    pendingCoverBookId = book.id
                    pickCoverArt.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
                resetCoverId -> {
                    book.customCoverPath?.let { File(it).delete() }
                    BookRepository.updateCustomCover(book.id, null)
                    refresh()
                }
                moveId -> showMoveGroupMenu(book, anchor)
                deleteId -> confirmDelete(book)
            }
            true
        }
        showPopup(popup)
    }

    /** 手动排序模式下的上移/下移，顺序按当前分组持久化。 */
    private fun moveBook(book: Book, delta: Int) {
        val config = effectiveSortConfig()
        if (config.key != SortKey.MANUAL) return
        val list = sortBooks(filteredBooks(), config, currentGroupId).toMutableList()
        val index = list.indexOfFirst { it.id == book.id }
        val target = index + delta
        if (index < 0 || target !in list.indices) return
        val moved = list.removeAt(index)
        list.add(target, moved)
        saveManualOrder(currentGroupId, list.map { it.id })
        renderBooks()
    }

    private fun showMoveGroupMenu(book: Book, anchor: View) {
        val groups = GroupRepository.all()
            .filter { it.id != GroupRepository.DEFAULT_ID && it.id != FAVORITES_ID }
        val popup = PopupMenu(this, anchor)
        groups.forEachIndexed { index, group ->
            popup.menu.add(Menu.NONE, index, index, group.displayName())
        }
        val newId = groups.size
        popup.menu.add(Menu.NONE, newId, newId, getString(R.string.new_group_move))
        popup.setOnMenuItemClickListener { item ->
            if (item.itemId == newId) {
                showGroupEditDialog(
                    group = null,
                    onSaved = { created -> moveBookToGroup(book, created.id) }
                )
            } else {
                groups.getOrNull(item.itemId)?.let { moveBookToGroup(book, it.id) }
            }
            true
        }
        showPopup(popup)
    }

    private fun moveBookToGroup(book: Book, groupId: String) {
        BookRepository.setGroup(book.id, groupId)
        prefs().edit().putString(KEY_LAST_NORMAL_GROUP, groupId).apply()
        renderGroupTabs()
        refresh()
    }

    private fun confirmDelete(book: Book) {
        val dialogBinding = DialogDeleteBinding.inflate(layoutInflater)
        dialogBinding.deleteZipCheck.isChecked = true
        dialogBinding.deleteZipLabel.setOnClickListener {
            dialogBinding.deleteZipCheck.toggle()
        }
        val alert = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.delete_title, book.title))
            .setMessage(R.string.delete_message)
            .setView(dialogBinding.root)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                deleteBook(book, dialogBinding.deleteZipCheck.isChecked)
            }
            .create()
        alert.window?.setWindowAnimations(R.style.Animation_Dialog_Fade)
        showManagedDialog(alert)
    }

    private fun deleteBook(book: Book, deleteZip: Boolean) {
        lifecycleScope.launch {
            val error = if (!deleteZip) {
                null
            } else {
                withContext(Dispatchers.IO) {
                    BookStorage.deleteSource(this@LibraryActivity, book)
                }
            }
            if (error != null) {
                val alert = MaterialAlertDialogBuilder(this@LibraryActivity)
                    .setTitle(R.string.delete_failed_title)
                    .setMessage(getString(R.string.delete_failed_message, error))
                    .setPositiveButton(android.R.string.ok, null)
                    .create()
                alert.window?.setWindowAnimations(R.style.Animation_Dialog_Fade)
                showManagedDialog(alert)
                return@launch
            }
            withContext(Dispatchers.IO) {
                val cover = book.coverPath
                if (!cover.isNullOrEmpty()) File(cover).delete()
                BookRepository.remove(book.id)
            }
            refresh()
            Toast.makeText(this@LibraryActivity, R.string.delete_done, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------- 通用 ----------------

    // ---------------- 主题 / 设置 ----------------

    private fun applyTheme() {
        val background = ThemeStore.background(this)
        val imageFile = ThemeStore.backgroundImagePath(this)
            ?.let { File(it) }
            ?.takeIf { it.exists() }
        val bitmap = imageFile?.let {
            try {
                BitmapFactory.decodeFile(it.absolutePath)
            } catch (e: Exception) {
                null
            }
        }
        if (bitmap != null) {
            binding.root.background = BitmapDrawable(resources, bitmap)
        } else {
            binding.root.setBackgroundColor(background)
        }
        val toolbar = ThemeStore.toolbar(this)
        binding.toolbar.setBackgroundColor(toolbar)
        binding.groupTabsScroll.setBackgroundColor(toolbar)
        val contrast = ThemeStore.contrastColor(toolbar)
        binding.toolbar.overflowIcon?.setTint(contrast)
        binding.toolbar.menu?.let { menu ->
            for (index in 0 until menu.size()) {
                menu.getItem(index).icon?.setTint(contrast)
            }
        }
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = ThemeStore.isLight(toolbar)
            isAppearanceLightNavigationBars = ThemeStore.isLight(background)
        }
        renderGroupTabs()
    }

    // ---------------- 自定义封面 ----------------

    private fun applyCustomCover(bookId: String, uri: Uri) {
        lifecycleScope.launch {
            val path = withContext(Dispatchers.IO) { saveCustomCover(bookId, uri) }
            if (path != null) {
                BookRepository.updateCustomCover(bookId, path)
                refresh()
                Toast.makeText(this@LibraryActivity, R.string.cover_updated, Toast.LENGTH_SHORT)
                    .show()
            } else {
                Toast.makeText(this@LibraryActivity, R.string.cover_failed, Toast.LENGTH_SHORT)
                    .show()
            }
        }
    }

    /** 等比居中裁剪为 3:4 后保存到应用私有目录。 */
    private fun saveCustomCover(bookId: String, uri: Uri): String? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 720) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val source = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, options)
            } ?: return null

            val targetRatio = 3f / 4f
            val sourceRatio = source.width.toFloat() / source.height.toFloat()
            val cropWidth: Int
            val cropHeight: Int
            if (sourceRatio > targetRatio) {
                cropHeight = source.height
                cropWidth = (cropHeight * targetRatio).toInt().coerceAtLeast(1)
            } else {
                cropWidth = source.width
                cropHeight = (cropWidth / targetRatio).toInt().coerceAtLeast(1)
            }
            val x = ((source.width - cropWidth) / 2).coerceAtLeast(0)
            val y = ((source.height - cropHeight) / 2).coerceAtLeast(0)
            val cropped = Bitmap.createBitmap(source, x, y, cropWidth, cropHeight)
            val scaled = Bitmap.createScaledBitmap(cropped, 480, 640, true)
            if (scaled !== cropped) cropped.recycle()
            source.recycle()

            val dir = File(filesDir, "covers")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, "${bookId}_custom.jpg")
            val saved = FileOutputStream(outFile).use {
                scaled.compress(Bitmap.CompressFormat.JPEG, 88, it)
            }
            scaled.recycle()
            if (saved) outFile.absolutePath else null
        } catch (t: Throwable) {
            null
        }
    }

    /** 同一时刻只保留一个弹窗，避免连续点击叠出多层。 */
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

    /** 在当前编辑弹窗之上再弹确认框（不关闭下层弹窗）。 */
    private fun showSecondaryDialog(dialog: Dialog) {
        activeDialog = dialog
        dialog.setOnDismissListener { if (activeDialog === dialog) activeDialog = null }
        dialog.window?.apply {
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
        }
        dialog.show()
    }

    /** 长按/点击菜单：先收起上一个，再显示新的。 */
    private fun showPopup(popup: PopupMenu) {
        activePopup?.dismiss()
        activePopup = popup
        popup.setOnDismissListener { if (activePopup === popup) activePopup = null }
        popup.show()
    }

    private fun applyDialogWindow(dialog: Dialog, maxWidthDp: Int = 520) {
        val width = minOf(
            resources.displayMetrics.widthPixels - dp(32),
            dp(maxWidthDp)
        ).coerceAtLeast(dp(240))
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0f)
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            setWindowAnimations(R.style.Animation_Dialog_Fade)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun selectableItemBackground(): android.graphics.drawable.Drawable? {
        val out = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
        return ContextCompat.getDrawable(this, out.resourceId)
    }
}
