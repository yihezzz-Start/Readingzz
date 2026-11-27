package com.localcomic.reader.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.localcomic.reader.R
import com.localcomic.reader.data.GroupRepository
import com.localcomic.reader.data.PageTurnStore
import com.localcomic.reader.data.StorageLocation
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    companion object {
        private const val FAVORITES_ID = "favorites"
        private const val KEY_START_GROUP = "start_group"
    }

    private class StartOption(val id: String, val label: String)

    private lateinit var binding: ActivitySettingsBinding
    private val prefs by lazy { getSharedPreferences("library_prefs", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnStartGroup.setOnClickListener { showStartGroupDialog() }
        binding.btnStorageLocation.setOnClickListener { showStorageLocationDialog() }
        binding.btnPageTurn.setOnClickListener {
            startActivity(Intent(this, PageTurnSettingsActivity::class.java))
        }
        binding.btnBookmarks.setOnClickListener {
            startActivity(Intent(this, BookmarksActivity::class.java))
        }
        binding.btnHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        binding.btnPersonalization.setOnClickListener {
            startActivity(Intent(this, ThemeSettingsActivity::class.java))
        }
        binding.btnBackup.setOnClickListener {
            startActivity(Intent(this, BackupActivity::class.java))
        }
        binding.btnFileManage.setOnClickListener {
            startActivity(Intent(this, FileManagerActivity::class.java))
        }
        binding.btnExit.setOnClickListener { finishAffinity() }

        updateStartGroupValue()
        updateStorageValue()
        updatePageTurnValue()
        applyTheme()
    }

    override fun onResume() {
        super.onResume()
        updateStartGroupValue()
        updateStorageValue()
        updatePageTurnValue()
        applyTheme()
    }

    private fun updateStorageValue() {
        binding.storageLocationValue.text = getString(
            if (StorageLocation.mode(this) == StorageLocation.MODE_APP) {
                R.string.settings_storage_value_app
            } else {
                R.string.settings_storage_value_external
            }
        )
    }

    /** 缓存位置：应用程序（复制副本）/ 外部存储（读取原文件），切换后迁移已有书籍。 */
    private fun showStorageLocationDialog() {
        val current = StorageLocation.mode(this)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        // 保留每项完整说明，并把弹窗竖向拉长，两个选项（含说明）一屏即可看全，不需要滚动。
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(10))
            minimumHeight = dp(200)
        }
        val secondary = android.util.TypedValue().also {
            theme.resolveAttribute(android.R.attr.textColorSecondary, it, true)
        }
        val descColor = if (secondary.resourceId != 0) {
            ContextCompat.getColor(this, secondary.resourceId)
        } else {
            secondary.data
        }
        val radios = mutableListOf<RadioButton>()
        lateinit var dialog: androidx.appcompat.app.AlertDialog

        fun addOption(mode: String, title: String, desc: String) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, dp(10))
                isClickable = true
            }
            val radio = RadioButton(this).apply {
                text = title
                textSize = 16f
                isChecked = mode == current
                isClickable = false
                isFocusable = false
                setPadding(0, 0, 0, 0)
            }
            val descView = TextView(this).apply {
                text = desc
                textSize = 13f
                setTextColor(descColor)
                setLineSpacing(0f, 1.15f)
                setPadding(dp(42), dp(2), 0, 0)
            }
            row.addView(radio)
            row.addView(descView)
            row.setOnClickListener {
                runCatching { dialog.dismiss() }
                if (mode == StorageLocation.mode(this)) {
                    return@setOnClickListener
                }
                radios.forEach { it.isChecked = false }
                radio.isChecked = true
                Log.d("SettingsStorage", "选择缓存位置 target=$mode")
                StorageLocation.setMode(this, mode)
                updateStorageValue()
                startStorageMigration(mode)
            }
            radios.add(radio)
            container.addView(row)
        }

        addOption(
            StorageLocation.MODE_APP,
            getString(R.string.settings_storage_app),
            getString(R.string.settings_storage_app_desc)
        )
        addOption(
            StorageLocation.MODE_EXTERNAL,
            getString(R.string.settings_storage_external),
            getString(R.string.settings_storage_external_desc)
        )

        Log.d("SettingsStorage", "打开缓存位置选择，当前=$current")
        dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.settings_storage_dialog)
            .setView(container)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 迁移在后台线程执行，逐本落盘；期间用进度对话框提示，结束展示结果汇总。 */
    private fun startStorageMigration(target: String) {
        val density = resources.displayMetrics.density
        val padding = (20 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val label = TextView(this).apply {
            text = getString(R.string.settings_storage_migrating)
            textSize = 14f
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        container.addView(label)
        container.addView(bar)
        val dialog = MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.settings_storage_location)
            .setView(container)
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                // 迁移异常不能把进度框永久挂在屏幕上（会导致后续点选项都没反应）。
                runCatching {
                    StorageLocation.migrate(this@SettingsActivity, target) { done, total, title ->
                        runOnUiThread {
                            if (total > 0) bar.progress = (done * 100 / total).coerceIn(0, 100)
                            label.text = if (title.isNotEmpty() && done < total) {
                                "$title（${done + 1}/$total）"
                            } else {
                                getString(R.string.settings_storage_migrating)
                            }
                        }
                    }
                }.getOrElse { t ->
                    Log.w("SettingsStorage", "缓存位置迁移失败 target=$target", t)
                    StorageLocation.MigrationResult(
                        0,
                        listOf(StorageLocation.Failure("迁移", t.message ?: "未知错误")),
                        emptyList()
                    )
                }
            }
            runCatching { dialog.dismiss() }
            if (isFinishing || isDestroyed) return@launch
            updateStorageValue()
            showMigrationResult(result)
        }
    }

    private fun showMigrationResult(result: StorageLocation.MigrationResult) {
        val message = StringBuilder(
            getString(
                R.string.settings_storage_migrate_summary,
                result.success,
                result.failed.size,
                result.missing.size
            )
        )
        if (result.failed.isNotEmpty()) {
            message.append("\n\n").append(getString(R.string.settings_storage_migrate_failed_title))
            result.failed.take(8).forEach { message.append("\n· ").append(it.title).append("：").append(it.reason) }
            if (result.failed.size > 8) message.append("\n…")
        }
        if (result.missing.isNotEmpty()) {
            message.append("\n\n").append(getString(R.string.settings_storage_migrate_missing_title))
            result.missing.take(8).forEach { message.append("\n· ").append(it.title).append("：").append(it.reason) }
            if (result.missing.size > 8) message.append("\n…")
        }
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.settings_storage_migrate_done)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun updatePageTurnValue() {
        binding.pageTurnValue.text = getString(
            R.string.page_turn_value,
            pageTurnLabel(this, PageTurnStore.global(this))
        )
    }

    /** 启动组可选：全部、收藏，以及当前可见的自定义分组。 */
    private fun startOptions(): List<StartOption> {
        val options = mutableListOf(
            StartOption(GroupRepository.DEFAULT_ID, getString(R.string.group_all)),
            StartOption(FAVORITES_ID, getString(R.string.group_favorites))
        )
        GroupRepository.all()
            .filter { it.id != GroupRepository.DEFAULT_ID && it.visible }
            .forEach { options.add(StartOption(it.id, it.displayName())) }
        return options
    }

    private fun currentStartGroup(): String {
        val saved = prefs.getString(KEY_START_GROUP, GroupRepository.DEFAULT_ID)
            ?: GroupRepository.DEFAULT_ID
        if (startOptions().none { it.id == saved }) {
            prefs.edit().putString(KEY_START_GROUP, GroupRepository.DEFAULT_ID).apply()
            return GroupRepository.DEFAULT_ID
        }
        return saved
    }

    private fun updateStartGroupValue() {
        val id = currentStartGroup()
        binding.startGroupValue.text = startOptions().firstOrNull { it.id == id }?.label
            ?: getString(R.string.group_all)
    }

    private fun showStartGroupDialog() {
        val options = startOptions()
        val checked = options.indexOfFirst { it.id == currentStartGroup() }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_ComicReader_Dialog)
            .setTitle(R.string.settings_start_group_dialog)
            .setSingleChoiceItems(
                options.map { it.label }.toTypedArray(),
                checked
            ) { dialog, which ->
                prefs.edit().putString(KEY_START_GROUP, options[which].id).apply()
                updateStartGroupValue()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun applyTheme() {
        val background = ThemeStore.background(this)
        binding.root.setBackgroundColor(background)
        val toolbar = ThemeStore.toolbar(this)
        binding.toolbar.setBackgroundColor(toolbar)
        val contrast = ThemeStore.contrastColor(toolbar)
        binding.toolbar.setTitleTextColor(contrast)
        binding.toolbar.navigationIcon?.setTint(contrast)

        val primary = ThemeStore.primary(this)
        binding.sectionSettings.setTextColor(primary)
        binding.sectionReading.setTextColor(primary)
        binding.sectionOther.setTextColor(primary)

        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = ThemeStore.isLight(toolbar)
            isAppearanceLightNavigationBars = ThemeStore.isLight(background)
        }
    }
}
