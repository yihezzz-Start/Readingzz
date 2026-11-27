package com.localcomic.reader.ui

import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.localcomic.reader.R
import com.localcomic.reader.data.PageTurnStore
import com.localcomic.reader.data.ThemeStore
import com.localcomic.reader.databinding.ActivityPageTurnBinding

/** 翻页动画名称，供设置页与阅读页共用。 */
fun pageTurnLabel(context: Context, mode: String): String = context.getString(
    when (mode) {
        PageTurnStore.COVER -> R.string.page_turn_cover
        PageTurnStore.SLIDE -> R.string.page_turn_slide
        PageTurnStore.CURL -> R.string.page_turn_curl
        PageTurnStore.NONE -> R.string.page_turn_none
        PageTurnStore.DEFAULT -> R.string.page_turn_default
        else -> R.string.page_turn_scroll
    }
)

/** 全局翻页动画选择页；漫画不受影响。 */
class PageTurnSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPageTurnBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityPageTurnBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        binding.toolbar.setNavigationOnClickListener { finish() }

        val current = PageTurnStore.global(this)
        when (current) {
            PageTurnStore.COVER -> binding.modeCover.isChecked = true
            PageTurnStore.SLIDE -> binding.modeSlide.isChecked = true
            PageTurnStore.CURL -> binding.modeCurl.isChecked = true
            PageTurnStore.NONE -> binding.modeNone.isChecked = true
            // 全局只有五个具体模式，没有「默认」；未知值回落为滚动。
            else -> binding.modeScroll.isChecked = true
        }
        binding.modeGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.modeCover -> PageTurnStore.COVER
                R.id.modeSlide -> PageTurnStore.SLIDE
                R.id.modeCurl -> PageTurnStore.CURL
                R.id.modeNone -> PageTurnStore.NONE
                R.id.modeScroll -> PageTurnStore.SCROLL
                else -> PageTurnStore.SCROLL
            }
            PageTurnStore.setGlobal(this, mode)
        }
        applyTheme()
    }

    override fun onResume() {
        super.onResume()
        applyTheme()
    }

    private fun applyTheme() {
        val background = ThemeStore.background(this)
        binding.root.setBackgroundColor(background)
        val toolbar = ThemeStore.toolbar(this)
        binding.toolbar.setBackgroundColor(toolbar)
        val contrast = ThemeStore.contrastColor(toolbar)
        binding.toolbar.setTitleTextColor(contrast)
        binding.toolbar.navigationIcon?.setTint(contrast)
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = ThemeStore.isLight(toolbar)
            isAppearanceLightNavigationBars = ThemeStore.isLight(background)
        }
    }
}
