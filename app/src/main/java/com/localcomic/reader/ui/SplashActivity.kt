package com.localcomic.reader.ui

import android.content.Intent
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.localcomic.reader.R
import com.localcomic.reader.data.IconSwitcher
import com.localcomic.reader.databinding.ActivitySplashBinding

/**
 * 启动页：按当前图标取对应原图，宽度铺满屏幕、上下居中，
 * 铺不到的区域保持纯白，不裁切不拉伸。
 */
class SplashActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySplashBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySplashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val variant = IconSwitcher.current(this)
        val id = resources.getIdentifier(
            "splash_full_$variant",
            "drawable",
            packageName
        )
        val drawable = ContextCompat.getDrawable(
            this,
            if (id != 0) id else R.drawable.splash_full_1
        )
        (drawable as? BitmapDrawable)?.apply {
            setFilterBitmap(true)
            setAntiAlias(true)
        }
        binding.splashImage.setImageDrawable(drawable)
        binding.splashImage.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyMatrix()
        }
        binding.splashImage.post { applyMatrix() }

        if (savedInstanceState == null) {
            binding.root.postDelayed({ openLibrary() }, 550L)
        } else {
            openLibrary()
        }
    }

    /** 按宽度缩放，纵向居中；不改变宽高比。 */
    private fun applyMatrix() {
        val drawable = binding.splashImage.drawable ?: return
        val imageWidth = drawable.intrinsicWidth
        val imageHeight = drawable.intrinsicHeight
        val viewWidth = binding.splashImage.width
        val viewHeight = binding.splashImage.height
        if (imageWidth <= 0 || imageHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) return
        val scale = viewWidth.toFloat() / imageWidth
        val dy = (viewHeight - imageHeight * scale) / 2f
        binding.splashImage.imageMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(0f, dy)
        }
    }

    private fun openLibrary() {
        if (isFinishing) return
        startActivity(Intent(this, LibraryActivity::class.java))
        finish()
        overridePendingTransition(0, 0)
    }
}
