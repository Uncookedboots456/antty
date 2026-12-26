package dev.antty.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.R

/**
 * 终端右上角的大小条：「列×行」（点开改大小）、固定、放大。捏合或点当前标签时浮出，几秒后收起；
 * 放大开着时收成一个写着倍数的小胶囊，点它再展开。经典引擎只显示「列×行」。
 */
class SizeBar(context: Context, onSize: () -> Unit, onFix: () -> Unit, onZoom: () -> Unit) : FrameLayout(context) {

    /** [zoom] 是放大几倍，没放大是 null；[controls]：能固定、能放大（新引擎） */
    data class State(val cols: Int, val rows: Int, val fixed: Boolean, val zoom: Float?, val controls: Boolean)

    private enum class Mode { HIDDEN, PILL, BAR }
    private var mode = Mode.HIDDEN
    private var state = State(0, 0, false, null, false)

    private val size = label(13f).apply {
        setPadding(dp(14), 0, dp(12), 0)
        setOnClickListener { restartTimer(); onSize() }
    }
    private val fix = toggle(R.string.main_size_fix) { restartTimer(); onFix() }
    private val zoom = toggle(R.string.main_size_zoom) { restartTimer(); onZoom() }
    private val bar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = face(if (Palette.GLASS) 22f else 12f)
        clipToOutline = true
        addView(size, LinearLayout.LayoutParams(WRAP, dp(HEIGHT)))
        addView(fix, LinearLayout.LayoutParams(WRAP, dp(HEIGHT)))
        addView(zoom, LinearLayout.LayoutParams(WRAP, dp(HEIGHT)))
    }
    /** 看上去 28 高，按得到的地方 44 高 */
    private val pill = label(12f).apply {
        background = InsetDrawable(face(if (Palette.GLASS) 14f else 9f), 0, dp(8), 0, dp(8))
        setPadding(dp(10), 0, dp(10), 0)
        setOnClickListener { show(state) }
    }
    private val settle = Runnable { setMode(if (state.zoom != null) Mode.PILL else Mode.HIDDEN) }

    init {
        for (v in listOf(bar, pill)) {
            v.visibility = GONE
            v.alpha = 0f
            addView(v, LayoutParams(WRAP, dp(HEIGHT), Gravity.TOP or Gravity.END))
        }
    }

    /** 浮出来，重新计时 */
    fun show(s: State) {
        apply(s)
        setMode(Mode.BAR)
        restartTimer()
    }

    /** 数字、开关变了：开着就更新，收着时只看要不要留小胶囊 */
    fun update(s: State) {
        apply(s)
        if (mode != Mode.BAR) setMode(if (s.zoom != null) Mode.PILL else Mode.HIDDEN)
    }

    fun hide() {
        removeCallbacks(settle)
        state = state.copy(zoom = null)
        setMode(Mode.HIDDEN)
    }

    private fun apply(s: State) {
        if (s == state) return
        state = s
        val grid = "${s.cols}×${s.rows}"
        size.text = grid
        size.contentDescription = context.getString(R.string.main_size_desc, s.cols, s.rows)
        size.isClickable = s.controls
        size.importantForAccessibility = if (s.controls) IMPORTANT_FOR_ACCESSIBILITY_YES else IMPORTANT_FOR_ACCESSIBILITY_NO
        size.setPadding(dp(14), 0, dp(if (s.controls) 12 else 14), 0)
        fix.visibility = if (s.controls) VISIBLE else GONE
        zoom.visibility = fix.visibility
        mark(fix, if (s.fixed) Icon.Kind.LOCK else Icon.Kind.UNLOCK, s.fixed, "")
        val times = s.zoom?.let { String.format(java.util.Locale.ROOT, "%.1f×", it) }.orEmpty()
        mark(zoom, if (s.zoom != null) Icon.Kind.ZOOM_OUT else Icon.Kind.ZOOM_IN, s.zoom != null, times)
        if (s.zoom != null) {
            pill.text = times
            pill.contentDescription = context.getString(R.string.main_size_zoomed, times)
        }
    }

    private fun mark(v: TextView, kind: Icon.Kind, on: Boolean, text: String) {
        val color = if (on) Palette.ACCENT_FG else Palette.TEXT_DIM
        v.isSelected = on
        v.text = text
        v.setTextColor(color)
        v.setCompoundDrawablesRelativeWithIntrinsicBounds(Icon(kind, color, dp(20)), null, null, null)
        v.compoundDrawablePadding = if (text.isEmpty()) 0 else dp(4)
    }

    private fun restartTimer() {
        removeCallbacks(settle)
        val am = context.getSystemService(AccessibilityManager::class.java)
        // 开着读屏、设过「操作超时」的人要更久
        postDelayed(settle, am.getRecommendedTimeoutMillis(HOLD_MS, AccessibilityManager.FLAG_CONTENT_CONTROLS).toLong())
    }

    private fun setMode(m: Mode) {
        if (mode == m) return
        mode = m
        fade(bar, m == Mode.BAR)
        fade(pill, m == Mode.PILL)
    }

    private fun fade(v: View, on: Boolean) {
        v.animate().cancel()
        if (on) {
            v.visibility = VISIBLE
            v.animate().alpha(1f).setDuration(FADE_MS).withEndAction(null).start()
        } else if (v.visibility == VISIBLE) {
            // 淡出途中不再接点按
            v.animate().alpha(0f).setDuration(FADE_MS).withEndAction { v.visibility = GONE }.start()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(settle)
        super.onDetachedFromWindow()
    }

    private fun face(radius: Float) =
        context.rounded(Palette.OVERLAY, radius, Themes.blend(Palette.OVERLAY, Palette.TEXT, 0.07f), strokeDp = 1f)

    private fun label(sp: Float) = object : TextView(context) {
        override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
    }.apply {
        textSize = sp
        typeface = Fonts.mono(context)
        maxLines = 1
        gravity = Gravity.CENTER
        setTextColor(Palette.TEXT)
        // 会自己收起来，不抢终端的键盘焦点
        isFocusable = false
        background = RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), null, GradientDrawable().apply { setColor(-1) })
    }

    private fun toggle(name: Int, onClick: () -> Unit) = label(13f).apply {
        minWidth = dp(HEIGHT)
        setPadding(dp(12), 0, dp(12), 0)
        contentDescription = context.getString(name)
        setOnClickListener { onClick() }
    }

    private companion object {
        const val HEIGHT = 44
        const val HOLD_MS = 3000
        const val FADE_MS = 150L
        const val WRAP = LayoutParams.WRAP_CONTENT
    }
}
