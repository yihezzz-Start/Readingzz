package com.localcomic.reader.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.localcomic.reader.R
import com.localcomic.reader.data.IconSwitcher
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.databinding.ActivityThemeSettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/** 个性化设置：主题颜色、背景图与应用图标。 */
class ThemeSettingsActivity : AppCompatActivity() {

    companion object {
        private val ICON_RESOURCES = intArrayOf(
            R.mipmap.ic_launcher_1,
            R.mipmap.ic_launcher_2,
            R.mipmap.ic_launcher_3,
            R.mipmap.ic_launcher_4,
            R.mipmap.ic_launcher_5,
            R.mipmap.ic_launcher_6,
            R.mipmap.ic_launcher_7,
            R.mipmap.ic_launcher_8,
            R.mipmap.ic_launcher_9,
            R.mipmap.ic_launcher_10,
            R.mipmap.ic_launcher_11
        )
    }

    private lateinit var binding: ActivityThemeSettingsBinding

    private val pickThemeBackground =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) applyBackgroundImage(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityThemeSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.btnBgImage.setOnClickListener {
            pickThemeBackground.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
        binding.btnRemoveBg.setOnClickListener {
            ThemeStore.setBackgroundImage(this, null)
            File(File(filesDir, "theme"), "bg.jpg").delete()
            applyTheme()
        }
        binding.btnResetTheme.setOnClickListener {
            ThemeStore.reset(this)
            applyTheme()
            rebuildSwatches()
        }

        rebuildSwatches()
        renderIconGrid()
        applyTheme()
    }

    override fun onResume() {
        super.onResume()
        renderIconGrid()
        applyTheme()
    }

    // ---------------- 主题 ----------------

    private fun rebuildSwatches() {
        buildColorRow(binding.primaryRow, ThemeStore.primary(this)) { color ->
            ThemeStore.setPrimary(this, color)
            applyTheme()
            rebuildSwatches()
        }
        buildColorRow(binding.backgroundRow, ThemeStore.background(this)) { color ->
            ThemeStore.setBackground(this, color)
            ThemeStore.setBackgroundImage(this, null)
            applyTheme()
            rebuildSwatches()
        }
        buildColorRow(binding.toolbarRow, ThemeStore.toolbar(this)) { color ->
            ThemeStore.setToolbar(this, color)
            applyTheme()
            rebuildSwatches()
        }
    }

    private fun buildColorRow(row: LinearLayout, selected: Int, onPick: (Int) -> Unit) {
        val palette = intArrayOf(
            0xFF5B5BD6.toInt(),
            0xFFE53935.toInt(),
            0xFFFB8C00.toInt(),
            0xFF43A047.toInt(),
            0xFF00897B.toInt(),
            0xFF1E88E5.toInt(),
            0xFF8E24AA.toInt(),
            0xFF546E7A.toInt()
        )
        row.removeAllViews()
        val size = dp(32)
        palette.forEach { color ->
            val swatch = View(this)
            swatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                if (color == selected) {
                    setStroke(dp(3), ThemeStore.contrastColor(color))
                }
            }
            swatch.setOnClickListener { onPick(color) }
            row.addView(
                swatch,
                LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) }
            )
        }
    }

    // ---------------- 应用图标 ----------------

    private fun renderIconGrid() {
        val container = binding.iconGrid
        container.removeAllViews()
        val current = IconSwitcher.current(this)
        val variants = IconSwitcher.VARIANTS
        var index = 0
        while (index < variants.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            repeat(4) {
                if (index < variants.size) {
                    row.addView(
                        buildIconCell(variants[index], current),
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
                    )
                } else {
                    row.addView(
                        Space(this),
                        LinearLayout.LayoutParams(0, 1, 1f)
                    )
                }
                index++
            }
            container.addView(row)
        }
    }

    private fun buildIconCell(variant: Int, current: Int): View {
        val selected = variant == current
        val primary = ThemeStore.primary(this)
        val cell = FrameLayout(this)
        val image = ImageView(this).apply {
            setImageResource(ICON_RESOURCES[variant - 1])
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.WHITE)
                setStroke(
                    dp(if (selected) 2 else 1),
                    if (selected) {
                        primary
                    } else {
                        ContextCompat.getColor(this@ThemeSettingsActivity, R.color.page_outline)
                    }
                )
            }
            contentDescription = getString(R.string.settings_icon_variant, variant)
        }
        cell.addView(
            image,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(66)
            )
        )
        if (selected) {
            cell.addView(
                TextView(this).apply {
                    text = "✓"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(primary)
                    }
                },
                FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply {
                    topMargin = dp(2)
                    marginEnd = dp(2)
                }
            )
        }
        cell.setOnClickListener { selectIcon(variant) }
        return cell
    }

    private fun selectIcon(variant: Int) {
        if (variant == IconSwitcher.current(this)) return
        if (!IconSwitcher.applyNow(this, variant)) {
            Toast.makeText(this, R.string.settings_icon_failed, Toast.LENGTH_LONG).show()
            return
        }
        renderIconGrid()
        Toast.makeText(this, R.string.settings_icon_switched, Toast.LENGTH_LONG).show()
        // 退出应用，让桌面立即刷新为新图标。
        binding.root.postDelayed({ finishAffinity() }, 700)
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
        binding.titleTheme.setTextColor(primary)
        binding.titleIcon.setTextColor(primary)
        binding.btnBgImage.setTextColor(primary)

        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = ThemeStore.isLight(toolbar)
            isAppearanceLightNavigationBars = ThemeStore.isLight(background)
        }
    }

    private fun applyBackgroundImage(uri: Uri) {
        lifecycleScope.launch {
            val path = withContext(Dispatchers.IO) {
                try {
                    val dir = File(filesDir, "theme")
                    if (!dir.exists()) dir.mkdirs()
                    val target = File(dir, "bg.jpg")
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                    target.absolutePath
                } catch (t: Throwable) {
                    null
                }
            }
            if (path != null) {
                ThemeStore.setBackgroundImage(this@ThemeSettingsActivity, path)
                applyTheme()
                Toast.makeText(
                    this@ThemeSettingsActivity,
                    R.string.theme_image_set,
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this@ThemeSettingsActivity,
                    R.string.theme_image_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
