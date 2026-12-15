package dev.antty.ui.settings

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.SeekBar
import dev.antty.R
import dev.antty.ui.Palette
import dev.antty.ui.dp
import kotlin.math.roundToInt

/*
 * HSV 取色的两个控件（打磨稿 04a「强调色 · 自定义」，便签：给个 RGB 选择图或者直接输入 16 进制）：
 * 饱和度 / 亮度方块 [SvSquare] 和色相条 [HueBar]。外面怎么用、什么时候写设置见 AppearancePages.accentPicker。
 *
 * 两个控件的画布四周比看得见的方块 / 色条多留一圈（[SvSquare.INSET_DP]、[HueBar.HEIGHT_DP]），
 * 滑块走到边上时不被裁掉（设计稿里滑块圆心可以落在边上，一半露在外面）。用的地方用负外边距抵掉这一圈。
 *
 * 操作方式：
 * - 手指：按下就跟手，松手才算选定（[ColorPickerListener.onCommit]）。按下时不让外面的 ScrollView 抢走竖向拖动。
 * - 方向键：方块上左右调饱和度；按确认键进入「调亮度」，这时上下调亮度，再按确认键 / Esc 退出
 *   （平时上下键用来在设置项之间移动，不能被方块吞掉）。色相条左右调色相。
 * - 读屏：都报成可调节的控件（SeekBar），音量键 / 滑动手势走 ACTION_SCROLL_FORWARD / BACKWARD：
 *   方块调饱和度，另有「亮度调高 / 调低」两个自定义操作；色相条调色相。完整的读屏路径是旁边的 HEX 输入框。
 * 每一步都回调 [ColorPickerListener.onStep]，由外面防抖后再写设置。
 */

internal interface ColorPickerListener {
    /** 手指拖动中：只更新预览。 */
    fun onLive()
    /** 松手：写设置。 */
    fun onCommit()
    /** 方向键 / 读屏调了一步：预览已更新，外面防抖后写设置。 */
    fun onStep()
    /** 开始 / 结束手指拖动（拖动中不重画页面）。 */
    fun onTracking(tracking: Boolean) {}
}

/** 两个控件共用的 HSV（色相 0..360，饱和度、亮度 0..1）。 */
internal class Hsv(val values: FloatArray) {
    var h: Float get() = values[0]; set(v) { values[0] = v.coerceIn(0f, 360f) }
    var s: Float get() = values[1]; set(v) { values[1] = v.coerceIn(0f, 1f) }
    var v: Float get() = values[2]; set(x) { values[2] = x.coerceIn(0f, 1f) }
    fun color(): Int = Color.HSVToColor(values)
    fun hueColor(): Int = Color.HSVToColor(floatArrayOf(h, 1f, 1f))
}

/**
 * 滑块：白色 3dp 圈 + 填色 + 一点阴影（设计稿 box-shadow 0 1px 4px rgba(0,0,0,.6)）。
 * 形状的 setShadowLayer 从 API 28 起硬件加速也画（minSdk 29），不用切软件层。
 */
private class Thumb(context: Context) {
    private val ring = context.dp(3f).toFloat()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = ring; color = Color.WHITE }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        setShadowLayer(context.dp(4f).toFloat(), 0f, context.dp(1f).toFloat(), 0x99000000.toInt())
    }

    fun draw(canvas: Canvas, cx: Float, cy: Float, radius: Float, color: Int) {
        // 阴影圈本身被下面的填色盖住，只露出外面那圈阴影
        canvas.drawCircle(cx, cy, radius, shadow)
        fill.color = color
        canvas.drawCircle(cx, cy, radius, fill)
        canvas.drawCircle(cx, cy, radius - ring / 2, stroke)
    }
}

/** 读屏自定义操作的编号：不和平台的标准操作重号就行。 */
private const val ACTION_VALUE_UP = 0x7E0A0C01
private const val ACTION_VALUE_DOWN = 0x7E0A0C02

/** 饱和度（横）× 亮度（竖）方块：圆角 8，底是「白 → 纯色相」再叠「透明 → 黑」。 */
@SuppressLint("ViewConstructor")
internal class SvSquare(context: Context, private val hsv: Hsv, private val listener: ColorPickerListener) : View(context) {
    private val inset = context.dp(INSET_DP).toFloat()
    private val radius = context.dp(8f).toFloat()
    private val thumbRadius = context.dp(9f).toFloat()
    private val focusStroke = context.dp(2f).toFloat()
    private val thumb = Thumb(context)
    private val rect = RectF()
    private val clip = Path()
    private val sat = Paint(Paint.ANTI_ALIAS_FLAG)
    private val value = Paint(Paint.ANTI_ALIAS_FLAG)
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = focusStroke }
    private var shaderHue = -1f

    /** 方向键「调亮度」状态：上下键调亮度，不移动焦点。 */
    private var editingValue = false

    init {
        isFocusable = true
        tag = "picker:sv"
        updateDescription()
    }

    /** 外面改了颜色（HEX 输入、色相条）后调用。 */
    fun refresh() {
        updateDescription()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        rect.set(inset, inset, w - inset, h - inset)
        clip.reset()
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
        value.shader = LinearGradient(0f, rect.top, 0f, rect.bottom, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
        shaderHue = -1f
    }

    override fun onDraw(canvas: Canvas) {
        if (rect.isEmpty) return
        if (shaderHue != hsv.h) {
            sat.shader = LinearGradient(rect.left, 0f, rect.right, 0f, Color.WHITE, hsv.hueColor(), Shader.TileMode.CLAMP)
            shaderHue = hsv.h
        }
        canvas.save()
        canvas.clipPath(clip)
        canvas.drawRect(rect, sat)
        canvas.drawRect(rect, value)
        canvas.restore()
        if (isFocused) {
            // 方向键焦点：强调色描边；「调亮度」时加粗
            focusPaint.color = Palette.ACCENT_FG
            focusPaint.strokeWidth = if (editingValue) focusStroke * 2 else focusStroke
            val o = focusPaint.strokeWidth / 2 + context.dp(2f)
            canvas.drawRoundRect(rect.left - o, rect.top - o, rect.right + o, rect.bottom + o, radius + o, radius + o, focusPaint)
        }
        thumb.draw(canvas, rect.left + hsv.s * rect.width(), rect.top + (1 - hsv.v) * rect.height(), thumbRadius, hsv.color())
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled || rect.isEmpty) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                listener.onTracking(true)
                moveTo(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> moveTo(e.x, e.y)
            MotionEvent.ACTION_UP -> {
                moveTo(e.x, e.y)
                parent?.requestDisallowInterceptTouchEvent(false)
                listener.onTracking(false)
                listener.onCommit()
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                listener.onTracking(false)
                listener.onCommit()
            }
        }
        return true
    }

    private fun moveTo(x: Float, y: Float) {
        hsv.s = (x - rect.left) / rect.width()
        hsv.v = 1 - (y - rect.top) / rect.height()
        refresh()
        listener.onLive()
    }

    private fun step(ds: Float, dv: Float) {
        hsv.s += ds
        hsv.v += dv
        refresh()
        listener.onStep()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { step(-KEY_STEP, 0f); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { step(KEY_STEP, 0f); return true }
            KeyEvent.KEYCODE_DPAD_UP -> if (editingValue) { step(0f, KEY_STEP); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (editingValue) { step(0f, -KEY_STEP); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) {
                    editingValue = !editingValue
                    announceForAccessibility(context.getString(if (editingValue) R.string.appearance_a11y_brightness_on else R.string.appearance_a11y_brightness_off))
                    invalidate()
                }
                return true
            }
            KeyEvent.KEYCODE_ESCAPE -> if (editingValue) { editingValue = false; invalidate(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) editingValue = false
        invalidate()
    }

    private fun percent(f: Float) = (f * 100).roundToInt()

    private fun stateText() = context.getString(R.string.appearance_sv_state, percent(hsv.s), percent(hsv.v))

    private fun updateDescription() {
        contentDescription = context.getString(R.string.appearance_sv_cd)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) stateDescription = stateText()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT, 0f, 100f, hsv.s * 100)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) info.contentDescription = context.getString(R.string.appearance_sv_cd_state, stateText())
        if (hsv.s < 1f) info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (hsv.s > 0f) info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
        if (hsv.v < 1f) info.addAction(AccessibilityAction(ACTION_VALUE_UP, context.getString(R.string.appearance_brightness_up)))
        if (hsv.v > 0f) info.addAction(AccessibilityAction(ACTION_VALUE_DOWN, context.getString(R.string.appearance_brightness_down)))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> step(A11Y_STEP, 0f)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> step(-A11Y_STEP, 0f)
            ACTION_VALUE_UP -> step(0f, A11Y_STEP)
            ACTION_VALUE_DOWN -> step(0f, -A11Y_STEP)
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) announceForAccessibility(stateText())
        return true
    }

    companion object {
        /** 画布四周多留的一圈：滑块半径 9 + 阴影。 */
        const val INSET_DP = 11f
        private const val KEY_STEP = 0.02f
        private const val A11Y_STEP = 0.05f
    }
}

/** 色相条：高 14、圆角 7 的彩虹条，22dp 的滑块填纯色相。 */
@SuppressLint("ViewConstructor")
internal class HueBar(context: Context, private val hsv: Hsv, private val listener: ColorPickerListener) : View(context) {
    private val trackHeight = context.dp(14f).toFloat()
    private val thumbRadius = context.dp(11f).toFloat()
    private val focusStroke = context.dp(2f).toFloat()
    private val thumb = Thumb(context)
    private val track = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = focusStroke }

    init {
        isFocusable = true
        tag = "picker:hue"
        updateDescription()
    }

    fun refresh() {
        updateDescription()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // 左右各留滑块半径，色条两端是 0° 和 360°
        val cy = h / 2f
        track.set(thumbRadius, cy - trackHeight / 2, w - thumbRadius, cy + trackHeight / 2)
        trackPaint.shader = LinearGradient(track.left, 0f, track.right, 0f,
            intArrayOf(0xFFFF0000.toInt(), 0xFFFFFF00.toInt(), 0xFF00FF00.toInt(), 0xFF00FFFF.toInt(),
                0xFF0000FF.toInt(), 0xFFFF00FF.toInt(), 0xFFFF0000.toInt()),
            null, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        if (track.isEmpty) return
        val r = trackHeight / 2
        canvas.drawRoundRect(track, r, r, trackPaint)
        if (isFocused) {
            focusPaint.color = Palette.ACCENT_FG
            val o = focusStroke / 2 + context.dp(2f)
            canvas.drawRoundRect(track.left - o, track.top - o, track.right + o, track.bottom + o, r + o, r + o, focusPaint)
        }
        thumb.draw(canvas, track.left + hsv.h / 360f * track.width(), track.centerY(), thumbRadius, hsv.hueColor())
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled || track.isEmpty) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                listener.onTracking(true)
                moveTo(e.x)
            }
            MotionEvent.ACTION_MOVE -> moveTo(e.x)
            MotionEvent.ACTION_UP -> {
                moveTo(e.x)
                parent?.requestDisallowInterceptTouchEvent(false)
                listener.onTracking(false)
                listener.onCommit()
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                listener.onTracking(false)
                listener.onCommit()
            }
        }
        return true
    }

    private fun moveTo(x: Float) {
        hsv.h = (x - track.left) / track.width() * 360f
        refresh()
        listener.onLive()
    }

    private fun step(dh: Float) {
        hsv.h += dh
        refresh()
        listener.onStep()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_LEFT -> { step(-KEY_STEP); true }
        KeyEvent.KEYCODE_DPAD_RIGHT -> { step(KEY_STEP); true }
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    private fun stateText() = "${hsv.h.roundToInt()}°"

    private fun updateDescription() {
        contentDescription = context.getString(R.string.appearance_hue_cd)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) stateDescription = stateText()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, 0f, 360f, hsv.h)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) info.contentDescription = context.getString(R.string.appearance_hue_cd_state, stateText())
        if (hsv.h < 360f) info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (hsv.h > 0f) info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> step(A11Y_STEP)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> step(-A11Y_STEP)
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) announceForAccessibility(context.getString(R.string.appearance_hue_announce, stateText()))
        return true
    }

    companion object {
        /** 画布高度：色条 14 + 上下各 12，手指好按，滑块（22 + 阴影）也放得下。 */
        const val HEIGHT_DP = 38
        private const val KEY_STEP = 3f
        private const val A11Y_STEP = 10f
    }
}
