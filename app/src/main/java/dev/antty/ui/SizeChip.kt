package dev.antty.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.TextView

/**
 * 终端尺寸小浮标（打磨稿 01：状态行不再常驻，列×行只在缩放时浮出一下）。
 * 双指缩放时浮在终端上方，最后一次变化 [HOLD_MS] 后淡出。
 */
class SizeChip(context: Context) : TextView(context) {

    private val hide = Runnable {
        animate().alpha(0f).setDuration(FADE_MS).withEndAction { visibility = GONE }.start()
    }

    init {
        textSize = 12f
        typeface = Fonts.mono(context)
        maxLines = 1
        gravity = Gravity.CENTER
        setTextColor(Palette.TEXT)
        background = context.rounded(Themes.blend(Palette.TERMINAL_BG, Palette.BAR, 0.9f), 12f, Palette.BAR_BORDER, strokeDp = 1f)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        visibility = GONE
        alpha = 0f
        // 只是缩放时的视觉提示，读屏不读
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** 显示「列×行」，重新计时淡出。 */
    fun show(columns: Int, rows: Int) {
        text = "$columns×$rows"
        removeCallbacks(hide)
        if (visibility != VISIBLE || alpha < 1f) {
            visibility = VISIBLE
            animate().cancel()
            animate().alpha(1f).setDuration(FADE_MS).start()
        }
        postDelayed(hide, HOLD_MS)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(hide)
        super.onDetachedFromWindow()
    }

    companion object {
        const val HOLD_MS = 1000L
        const val FADE_MS = 150L
    }
}
