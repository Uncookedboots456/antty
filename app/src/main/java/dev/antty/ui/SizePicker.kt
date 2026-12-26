package dev.antty.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.R
import dev.antty.settings.GridSize

/**
 * 选终端大小：跟随屏幕、（主屏上）固定成现在的大小、几个常用的、自定义。主屏的对话框和设置页共用。
 *
 * [current] 是选着的（null 跟随屏幕）；[screen] 是现在屏幕上的大小，有它才出现「现在的大小」。
 * [apply] 有值时（设置页）点一张卡立刻回调 [onPick]，自定义的在旁边放一个写着它的按钮；没有时（对话框）只记下选择，由外面读 [picked]。
 */
class SizePicker(
    context: Context, current: GridSize?, private val screen: GridSize?, private val columns: Int,
    private val apply: String? = null, private val onPick: (GridSize?) -> Unit = {},
) : LinearLayout(context) {

    private enum class Kind { AUTO, SCREEN, PRESET, CUSTOM }
    private class Tile(val kind: Kind, val size: GridSize?, val view: View, val preview: GridPreview, val check: View)

    private val tiles = ArrayList<Tile>()
    private var chosen: Tile
    private val cols = field(current?.cols ?: 120, R.string.size_cols)
    private val rows = field(current?.rows ?: 40, R.string.size_rows)
    private val custom = LinearLayout(context)
    private val range = TextView(context)

    /** 选着的大小，null 跟随屏幕。先看 [valid] */
    val picked: GridSize? get() = if (chosen.kind == Kind.CUSTOM) typed() else chosen.size
    /** 自定义的数字填得对不对 */
    val valid: Boolean get() = chosen.kind != Kind.CUSTOM || typed() != null
    /** [valid] 可能变了 */
    var onChange: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        add(Kind.AUTO, null, context.getString(R.string.size_auto))
        if (screen != null && screen != current && screen !in GridSize.PRESETS) add(Kind.SCREEN, screen, context.getString(R.string.size_now, screen.label))
        GridSize.PRESETS.forEach { add(Kind.PRESET, it, it.label) }
        add(Kind.CUSTOM, null, context.getString(R.string.size_custom))
        chosen = when (current) {
            null -> tiles.first()
            else -> tiles.firstOrNull { it.kind == Kind.PRESET && it.size == current } ?: tiles.last()
        }

        tiles.chunked(columns).forEachIndexed { r, line ->
            addView(LinearLayout(context).apply {
                for (i in 0 until columns) {
                    val v = line.getOrNull(i)?.view ?: View(context)
                    addView(v, LayoutParams(0, if (i < line.size) LayoutParams.WRAP_CONTENT else 1, 1f).apply { if (i > 0) marginStart = dp(GAP) })
                }
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { if (r > 0) topMargin = dp(GAP) })
        }

        custom.gravity = Gravity.CENTER_VERTICAL
        custom.addView(cols, LayoutParams(0, dp(44), 1f))
        custom.addView(TextView(context).apply {
            text = "×"
            textSize = 15f
            setTextColor(Palette.TEXT_DIM)
            gravity = Gravity.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(dp(28), LayoutParams.WRAP_CONTENT))
        custom.addView(rows, LayoutParams(0, dp(44), 1f))
        if (apply != null) custom.addView(context.styledButton(apply) { submit() }.apply { tag = "btn:size_apply" },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(12) })
        addView(custom, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        range.text = context.getString(R.string.size_range, GridSize.COLS_MIN, GridSize.COLS_MAX, GridSize.ROWS_MIN, GridSize.ROWS_MAX)
        range.textSize = 12f
        addView(range, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); marginStart = dp(4) })

        val watch = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = refresh()
        }
        cols.addTextChangedListener(watch)
        rows.addTextChangedListener(watch)
        rows.setOnEditorActionListener { _, _, _ -> submit(); apply != null }
        refresh()
    }

    private fun typed(): GridSize? = GridSize.parse("${cols.text}x${rows.text}")

    private fun submit() {
        if (apply != null && valid) onPick(picked)
    }

    private fun add(kind: Kind, size: GridSize?, label: String) {
        val preview = GridPreview(context, size ?: screen ?: GridSize(54, 50), dashed = kind == Kind.AUTO)
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(8))
            addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, dp(52)))
            addView(TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = if (columns > 5) 2 else 1
                setTextColor(Palette.TEXT)
                typeface = UiType.MEDIUM
                setAutoSizeTextTypeUniformWithConfiguration(9, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }, LayoutParams(LayoutParams.MATCH_PARENT, dp(if (columns > 5) 34 else 20)).apply { topMargin = dp(6) })
        }
        val check = ImageView(context).apply {
            setImageDrawable(Icon(Icon.Kind.CHECK, Palette.ON_PRIMARY, dp(12), strokeWidth = 3f))
            scaleType = ImageView.ScaleType.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.ACCENT) }
        }
        val view = FrameLayout(context).apply {
            addView(column, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            addView(check, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply { topMargin = dp(5); marginEnd = dp(5) })
            contentDescription = label
            isFocusable = true
            tag = "opt:size:${size ?: kind.name.lowercase()}"
        }
        val tile = Tile(kind, size, view, preview, check)
        view.accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.RadioButton"
                info.isCheckable = true
                info.isChecked = tile === chosen
            }
        }
        view.setOnClickListener {
            if (tile === chosen) return@setOnClickListener
            chosen = tile
            refresh()
            if (kind == Kind.CUSTOM) {
                cols.requestFocus()
                cols.post { context.getSystemService(InputMethodManager::class.java).showSoftInput(cols, 0) }
            } else if (apply != null) onPick(tile.size)
        }
        tiles += tile
    }

    private fun refresh() {
        for (t in tiles) {
            val on = t === chosen
            t.view.isSelected = on
            t.check.visibility = if (on) VISIBLE else GONE
            // 设置页里和别的选项卡一样；对话框自己就是浮层，卡片用 FILL
            val ring = if (on) Palette.ACCENT else null
            val face = if (apply != null) context.surface(14f, ring) else context.rounded(Palette.FILL, 14f, ring, strokeDp = 2f)
            val mask = GradientDrawable().apply { setColor(-1); cornerRadius = context.dp(if (apply != null) glassRadius(14f) else 14f).toFloat() }
            t.view.background = RippleDrawable(ColorStateList.valueOf(Palette.RIPPLE), face, mask)
        }
        val editing = chosen.kind == Kind.CUSTOM
        custom.visibility = if (editing) VISIBLE else GONE
        range.visibility = custom.visibility
        range.setTextColor(if (valid) Palette.TEXT_3 else Palette.DANGER)
        typed()?.let { tiles.last().preview.size = it }
        onChange?.invoke()
    }

    private fun field(value: Int, name: Int) = EditText(context).apply {
        setText(value.toString())
        textSize = 15f
        setTextColor(Palette.TEXT)
        typeface = Fonts.mono(context)
        gravity = Gravity.CENTER
        background = context.rounded(Palette.FILL, 12f)
        setPadding(dp(8), 0, dp(8), 0)
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(3))
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or if (name == R.string.size_cols) EditorInfo.IME_ACTION_NEXT else EditorInfo.IME_ACTION_DONE
        setSelectAllOnFocus(true)
        contentDescription = context.getString(name)
        tag = "input:size_" + if (name == R.string.size_cols) "cols" else "rows"
    }

    private companion object { const val GAP = 8 }
}

/** 一块终端的比例示意：几行字，按 [size] 的宽高比画，几张卡之间大小可比。[dashed]：大小会变（跟随屏幕），画虚线框。 */
private class GridPreview(context: Context, size: GridSize, private val dashed: Boolean) : View(context) {
    var size: GridSize = size
        set(v) { if (field != v) { field = v; invalidate() } }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val r = RectF()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        // 一格大约高是宽的 2.2 倍；120×40 差不多占满
        val gw = size.cols.toFloat()
        val gh = size.rows * 2.2f
        val k = minOf(w / maxOf(gw, 124f), h / maxOf(gh, 112f))
        r.set((w - gw * k) / 2, (h - gh * k) / 2, (w + gw * k) / 2, (h + gh * k) / 2)
        val rad = 3 * d
        fill.color = Palette.TERMINAL_BG
        canvas.drawRoundRect(r, rad, rad, fill)
        line.strokeWidth = d
        line.color = Palette.TEXT_3
        line.pathEffect = if (dashed) DashPathEffect(floatArrayOf(3 * d, 2 * d), 0f) else null
        canvas.drawRoundRect(r, rad, rad, line)
        fill.color = (Palette.TERMINAL_FG and 0xFFFFFF) or (0x80 shl 24)
        val step = 5 * d
        var y = r.top + 4 * d
        var i = 0
        while (y + 1.5f * d < r.bottom - 2 * d) {
            val len = (r.width() - 8 * d) * LENGTHS[i++ % LENGTHS.size]
            canvas.drawRect(r.left + 4 * d, y, r.left + 4 * d + len, y + 1.5f * d, fill)
            y += step
        }
    }

    private companion object { val LENGTHS = floatArrayOf(.55f, .9f, .7f, .35f, .8f) }
}
