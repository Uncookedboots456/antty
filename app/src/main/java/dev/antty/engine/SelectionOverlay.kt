package dev.antty.engine

import dev.antty.R
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.ui.Palette
import dev.antty.ui.dp
import dev.antty.ui.rounded
import kotlin.math.hypot

/**
 * 新引擎的文本选区覆盖层：画两个可拖动的水滴形选区手柄 + 悬浮操作栏（复制 / 全选 / 取消）。
 *
 * 只有存在选区时才显示；未点中手柄或操作栏的触摸直接透传给底下的 [EngineView]（方便滚动或点按取消）。
 * 拖到视口顶 / 底边缘时会自动滚屏，支持跨屏选择。
 */
@SuppressLint("ViewConstructor")
class SelectionOverlay(
    context: Context,
    private val engineView: EngineView,
    private val onCopy: (String) -> Unit,
) : FrameLayout(context) {

    private val handleLayer = HandleLayer(context)
    private val actionBar: LinearLayout

    /** 选区端点在视图坐标中的位置（滚出视口时为 null） */
    private var startPt: Pair<Float, Float>? = null
    private var endPt: Pair<Float, Float>? = null

    /** 当前拖动的手柄：0 无、1 起点、2 终点 */
    private var dragging = 0
    private var lastDragX = 0f
    private var lastDragY = 0f
    /** 拖到了哪边（-1 / 0 / 1）：画面移得动就移画面，移不动才滚屏 */
    private var autoScrollDir = 0
    private var autoPanDir = 0

    private val autoScroll = object : Runnable {
        override fun run() {
            if (dragging == 0 || (autoScrollDir == 0 && autoPanDir == 0)) return
            if (!engineView.panForEdge(autoPanDir, autoScrollDir) && autoScrollDir != 0) engineView.scrollRows(autoScrollDir, lastDragX, lastDragY)
            applyDragPoint(lastDragX, lastDragY)
            postDelayed(this, AUTO_SCROLL_MS)
        }
    }

    init {
        visibility = GONE
        addView(handleLayer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        actionBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = context.rounded(Palette.OVERLAY, 12f, dev.antty.ui.Themes.blend(Palette.OVERLAY, Palette.TEXT, 0.07f), strokeDp = 1f)
            elevation = dp(6).toFloat()
            setPadding(dp(4), dp(2), dp(4), dp(2))
            addView(barButton(context.getString(R.string.common_copy), accent = true) {
                val text = engineView.selectedText()
                engineView.clearSelection()
                if (!text.isNullOrEmpty()) onCopy(text)
            })
            addView(barDivider())
            addView(barButton(context.getString(R.string.main_select_all), accent = false) {
                engineView.selectAll()
            })
            addView(barDivider())
            addView(barButton(context.getString(R.string.common_cancel), accent = false) {
                engineView.clearSelection()
            })
        }
        addView(actionBar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private fun barButton(label: String, accent: Boolean, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 13f
        setTextColor(if (accent) Palette.ACCENT_FG else Palette.TEXT)
        if (accent) setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        minWidth = dp(52)
        minHeight = dp(38)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener { onClick() }
    }

    private fun barDivider(): View = View(context).apply {
        setBackgroundColor(Palette.FILL)
        layoutParams = LinearLayout.LayoutParams(dp(1), dp(18))
    }

    /** 根据当前选区端点刷新手柄位置与悬浮操作栏 */
    fun refresh(bounds: IntArray?) {
        if (bounds == null || bounds.size < 4) {
            val hadFocus = hasFocus()
            dragging = 0
            stopAutoScroll()
            startPt = null
            endPt = null
            visibility = GONE
            if (hadFocus) engineView.requestFocus()
            return
        }
        val cw = engineView.stepX
        val ch = engineView.stepY
        // 画面放大后端点可能移出了屏幕，和滚出视口一样不画
        fun point(col: Int, row: Int, right: Int): Pair<Float, Float>? {
            if (col < 0 || row < 0) return null
            val x = engineView.originX + (col + right) * cw
            val y = engineView.originY + (row + 1) * ch
            return if (width > 0 && (x < -cw || x > width + cw || y < 0 || y > height + ch)) null else x to y
        }
        startPt = point(bounds[0], bounds[1], 0)
        endPt = point(bounds[2], bounds[3], 1)
        visibility = VISIBLE
        handleLayer.invalidate()
        positionActionBar(ch)
    }

    private fun positionActionBar(cellH: Float) {
        if (width <= 0 || height <= 0) {
            post { if (visibility == VISIBLE) positionActionBar(engineView.stepY) }
            return
        }
        if (actionBar.width == 0) {
            actionBar.measure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST),
            )
        }
        val bw = actionBar.measuredWidth.coerceAtLeast(actionBar.width)
        val bh = actionBar.measuredHeight.coerceAtLeast(actionBar.height)
        val margin = dp(8)
        val anchorX = when {
            startPt != null && endPt != null -> (startPt!!.first + endPt!!.first) * 0.5f
            startPt != null -> startPt!!.first
            endPt != null -> endPt!!.first
            else -> width * 0.5f
        }
        val topY = when {
            startPt != null -> startPt!!.second - cellH - bh - margin
            endPt != null -> endPt!!.second - cellH - bh - margin
            else -> margin.toFloat()
        }
        val bottomY = when {
            endPt != null -> endPt!!.second + dp(HANDLE_RADIUS_DP * 2 + 8)
            startPt != null -> startPt!!.second + dp(HANDLE_RADIUS_DP * 2 + 8)
            else -> (height - bh - margin).toFloat()
        }
        val y = if (topY >= margin) topY else bottomY.coerceAtMost((height - bh - margin).toFloat()).coerceAtLeast(margin.toFloat())
        val x = (anchorX - bw * 0.5f).coerceIn(margin.toFloat(), (width - bw - margin).coerceAtLeast(margin).toFloat())
        actionBar.translationX = x
        actionBar.translationY = y
    }

    private fun stopAutoScroll() {
        autoScrollDir = 0
        autoPanDir = 0
        removeCallbacks(autoScroll)
    }

    private fun applyDragPoint(x: Float, y: Float) {
        // 手指在手柄上时，目标格子稍微往手柄上方偏移半个手柄高，避免手指挡住正在选的字
        val targetY = (y - dp(HANDLE_RADIUS_DP) - engineView.stepY * 0.4f).coerceIn(0f, height.toFloat())
        val (col, row) = engineView.pixelToCell(x, targetY)
        val isStart = dragging == 1
        val swapped = engineView.updateSelectionHandle(isStart, col, row)
        if (swapped) dragging = if (isStart) 2 else 1
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (visibility == VISIBLE && event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0
        ) {
            engineView.clearSelection()
            engineView.requestFocus()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDetachedFromWindow() {
        stopAutoScroll()
        super.onDetachedFromWindow()
    }

    private inner class HandleLayer(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = context.dp(1.5f).toFloat()
        }
        private val path = Path()
        private val radius = dp(HANDLE_RADIUS_DP).toFloat()
        private val hitRadius = dp(28).toFloat()

        override fun onDraw(canvas: Canvas) {
            fillPaint.color = Palette.ACCENT_FG
            strokePaint.color = Palette.TERMINAL_BG
            startPt?.let { (x, y) -> drawTeardrop(canvas, x, y, leftTilted = true) }
            endPt?.let { (x, y) -> drawTeardrop(canvas, x, y, leftTilted = false) }
        }

        private val oval = android.graphics.RectF()

        /** 水滴形选区手柄：单闭合轮廓（270° 圆弧 + 指向选区端点的尖角），描边无内部接缝。 */
        private fun drawTeardrop(canvas: Canvas, x: Float, y: Float, leftTilted: Boolean) {
            val r = radius
            val cx = if (leftTilted) x - r else x + r
            val cy = y + r
            oval.set(cx - r, cy - r, cx + r, cy + r)
            path.reset()
            path.moveTo(x, y)
            if (leftTilted) {
                // 尖角在右上：(x, y) → (x, cy) 顺时针画 270° 到 (cx, y) → 闭合回 (x, y)
                path.lineTo(x, cy)
                path.arcTo(oval, 0f, 270f, false)
            } else {
                // 尖角在左上：(x, y) → (cx, y) 顺时针画 270° 到 (x, cy) → 闭合回 (x, y)
                path.lineTo(cx, y)
                path.arcTo(oval, 270f, 270f, false)
            }
            path.close()
            canvas.drawPath(path, fillPaint)
            canvas.drawPath(path, strokePaint)
        }

        private fun hitHandle(x: Float, y: Float): Int {
            val r = radius
            val dStart = startPt?.let { (sx, sy) -> hypot(x - (sx - r), y - (sy + r)) } ?: Float.MAX_VALUE
            val dEnd = endPt?.let { (ex, ey) -> hypot(x - (ex + r), y - (ey + r)) } ?: Float.MAX_VALUE
            val min = minOf(dStart, dEnd)
            if (min > hitRadius) return 0
            return if (dStart <= dEnd) 1 else 2
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val hit = hitHandle(event.x, event.y)
                    if (hit == 0) return false
                    dragging = hit
                    lastDragX = event.x
                    lastDragY = event.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging == 0) return false
                    lastDragX = event.x
                    lastDragY = event.y
                    applyDragPoint(event.x, event.y)
                    val edge = engineView.stepY.coerceIn(dp(18).toFloat(), dp(40).toFloat())
                    val side = when {
                        event.x < dp(18) -> -1
                        event.x > width - dp(18) -> 1
                        else -> 0
                    }
                    val dir = when {
                        event.y < edge -> -1
                        event.y > height - edge -> 1
                        else -> 0
                    }
                    if (dir != autoScrollDir || side != autoPanDir) {
                        autoScrollDir = dir
                        autoPanDir = side
                        removeCallbacks(autoScroll)
                        if (dir != 0 || side != 0) postDelayed(autoScroll, AUTO_SCROLL_MS)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging == 0) return false
                    dragging = 0
                    stopAutoScroll()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            }
            return false
        }
    }

    companion object {
        private const val HANDLE_RADIUS_DP = 10
        private const val AUTO_SCROLL_MS = 75L
    }
}
