package dev.antty.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import dev.antty.R

/**
 * 内置编程键盘（键盘层，打磨稿 01b，样式参考 xime）。
 *
 * 只模拟物理键盘：每个键都变成一个 [KeyEvent]（US 布局的键码 + Shift），交给 [Listener.onKey]，
 * 由终端按处理蓝牙 / USB 键盘的同一条路径处理。所以 vim、htop 里的行为和接实体键盘一样。
 * 文字层（librime 中文输入、候选浮层）以后单独做，不在这里；语言键先去掉了。
 *
 * CTRL / ALT / ⇧ 是一次性的修饰键：点一下亮起，作用于下一个键（屏幕键盘或实体键盘都行），用完自动松开。
 * ⇧ 连点两下锁定大写。
 *
 * CTRL / ALT + 方向键（HOME、END 也一样）：不用自己拼序列。Termux 的 TerminalView（v0.118.1）在 onKeyDown 里
 * 先调 readControlKey() / readAltKey()（就是这里的 [consumeCtrl] / [consumeAlt]），把结果并进 keyMod 再交给
 * KeyHandler.getCode，方向键走 transformForModifiers("\e[1", keyMod, 'A')，发出 xterm 修饰序列
 * （CTRL+↑ = ESC[1;5A，ALT+↑ = ESC[1;3A，⇧+↑ = ESC[1;2A）。所以方向键照常发 KeyEvent，⇧ 放在 meta 里即可。
 *
 * 手机横屏（[LayoutMetrics.wideKeyboard]）换成 [WIDE_ROWS]：按电脑键盘横向排满，工具行在最下面，默认只留这一行；
 * 点它右边的青色箭头展开 / 收起，两种状态里工具行的位置不变（2026-12-21）。
 *
 * 竖屏行序（从上到下）：工具行 → 符号行 → 数字行 → 三排字母 → ⇥ 空格 ↵ → ~ | $ & ; 复制 粘贴。
 * 键名一律用自带的 Roboto 粗体、字母大写，不跟终端字体走；中文键名（空格、复制、粘贴）用系统无衬线（Noto）。
 * 尺寸一律用 dp、不跟系统字号放大：键帽大小是固定的，放大后 HOME 这类键名会挤不下。
 */
@SuppressLint("ViewConstructor")
class AnttyKeyboard(context: Context, private val listener: Listener) : LinearLayout(context) {

    interface Listener {
        /** 发一个按键；[meta] 里只会有 Shift，CTRL / ALT 由终端通过 [consumeCtrl] / [consumeAlt] 读。 */
        fun onKey(keyCode: Int, meta: Int)
        fun onCopy()
        fun onPaste()
        /** 工具行最后一个键：收起内置键盘。 */
        fun onCollapse()
    }

    internal enum class Mod { CTRL, ALT, SHIFT }
    internal enum class Latch { OFF, ONCE, LOCKED }
    internal enum class Act { COPY, PASTE, COLLAPSE, TOGGLE_FULL }

    /** 键帽样式：工具行透明键、符号行暗色块、字母数字色块、强调色实底的功能键（⇧ ⌫ ⇥ ↵）。 */
    /** 键的样子：工具行（透明）、符号行、字母数字、修饰键（⇧ ⌫ ⇥，中性色）、回车（强调色，界面 v1.0 只有它用强调色）。 */
    internal enum class Look { TOOL, SYMBOL, CAP, MOD, FN }

    /** 键按下去做什么。 */
    internal sealed interface Does {
        /** 打一个字符；[long] 是长按时打的字符（「[ ]」这类成对的键）。 */
        data class Ch(val ch: Char, val long: Char? = null) : Does
        /** 发一个键码；[repeat] 按住连发，[long] 是长按时改发的键码（HOME → PgUp），同样按住连发。 */
        data class Code(val code: Int, val repeat: Boolean = false, val long: Int? = null) : Does
        data class Modifier(val mod: Mod) : Does
        data class Action(val act: Act) : Does
    }

    internal data class Key(
        val does: Does,
        val label: String,
        val look: Look,
        /** 读屏描述：字面量（字母、数字、键名）；有 [descRes] 时以资源为准。 */
        val desc: String,
        val weight: Float = 1f,
        val icon: Icon.Kind? = null,
        /** 「空格」这类提示字：常规字重、提示色。 */
        val hint: Boolean = false,
        /** 收起键：工具行里唯一用正文色的键（设计稿 #C0CAF5）。 */
        val strong: Boolean = false,
        /** 读屏描述的资源（0 = 用 [desc]）；[descArgs] 是格式化参数的资源（成对键的两个符号名）。 */
        val descRes: Int = 0,
        val descArgs: List<Int> = emptyList(),
        /** 键帽文字的资源（0 = 用 [label]）。 */
        val labelRes: Int = 0,
        /** 键帽上的小字：长按打出的东西（字符键在右上角，工具行在键名上面）。 */
        val corner: String = "",
    ) {
        fun labelIn(c: Context): String = if (labelRes != 0) c.getString(labelRes) else label
        fun descIn(c: Context): String = when {
            descRes == 0 -> desc
            descArgs.isEmpty() -> c.getString(descRes)
            else -> c.getString(descRes, *descArgs.map { c.getString(it) }.toTypedArray())
        }
    }

    /** 一行：键帽高度（不含阴影）、字号、键间距。 */
    internal class Row(val keys: List<Key>, val height: Int, val textDp: Float, val gap: Int = 4) {
        /** 工具行（ESC、CTRL、方向键…）：只留一行时留下的就是它。 */
        val isTool: Boolean get() = keys.first().look == Look.TOOL
    }

    /**
     * 软键盘修饰键状态与按键派发逻辑（纯 Kotlin，便于 JVM 单测直接覆盖）。
     *
     * ⇧ 有两档生效态：
     * - [Latch.ONCE]（单次 Shift）：作用于下一个字符或支持 Shift 的功能键（如 ↵ 换行、⇥ Backtab、方向键选区），用完回到 [Latch.OFF]。
     * - [Latch.LOCKED]（大写锁定 / Caps Lock）：持续生效直到再次点击 ⇧，仅修饰可打印字符（不含空格），不给 ↵ / ESC / ⌫ / ⇥ / 方向键加 Shift。
     *
     * ESC 与 ⌫（退格）在内置键盘上永远不携带 Shift：新引擎 `libghostty-vt` 会把 Shift+Esc / Shift+Backspace
     * 编成 `CSI 27;2;...~` 或 Kitty `CSI u` 序列，导致编辑器和 shell 里的 ESC / 退格失效。
     */
    internal class KeyState(private val onChanged: (Mod) -> Unit = {}) {
        private val latches = mutableMapOf(Mod.CTRL to Latch.OFF, Mod.ALT to Latch.OFF, Mod.SHIFT to Latch.OFF)

        fun latch(mod: Mod): Latch = latches.getValue(mod)

        fun consume(mod: Mod): Boolean {
            val l = latches.getValue(mod)
            if (l == Latch.ONCE) set(mod, Latch.OFF)
            return l != Latch.OFF
        }

        private fun set(mod: Mod, latch: Latch) {
            latches[mod] = latch
            onChanged(mod)
        }

        fun press(does: Does, long: Boolean, onKey: (Int, Int) -> Unit, onAction: (Act) -> Unit) {
            when (does) {
                is Does.Ch -> {
                    val ch = if (long && does.long != null) does.long else does.ch
                    val (code, shifted) = US_LAYOUT[ch] ?: return
                    val l = latches.getValue(Mod.SHIFT)
                    if (l == Latch.ONCE) set(Mod.SHIFT, Latch.OFF)
                    // 本身就要 Shift 的符号（! " ~ …）固定带 Shift；
                    // 空格在单次 ⇧（ONCE）与大写锁定（LOCKED）下均不带 Shift，避免 Kitty 协议下误发 Shift+Space 且保持行为一致
                    val meta = when {
                        shifted -> SHIFT
                        ch == ' ' -> 0
                        l != Latch.OFF -> SHIFT
                        else -> 0
                    }
                    onKey(code, meta)
                }
                is Does.Code -> {
                    val l = latches.getValue(Mod.SHIFT)
                    if (l == Latch.ONCE) set(Mod.SHIFT, Latch.OFF)
                    // ESC 与退格不带 Shift；其余功能键仅在单次 ⇧（ONCE）时允许带 Shift（如 Shift+Enter 换行、Shift+Tab）
                    val allowOnceShift = does.code != KeyEvent.KEYCODE_ESCAPE && does.code != KeyEvent.KEYCODE_DEL
                    val meta = if (allowOnceShift && l == Latch.ONCE) SHIFT else 0
                    onKey(if (long && does.long != null) does.long else does.code, meta)
                }
                is Does.Modifier -> {
                    val now = latches.getValue(does.mod)
                    set(does.mod, when {
                        now == Latch.OFF -> Latch.ONCE
                        now == Latch.ONCE && does.mod == Mod.SHIFT -> Latch.LOCKED
                        else -> Latch.OFF
                    })
                }
                is Does.Action -> onAction(does.act)
            }
        }

        /**
         * 预览里显示的东西 = 这一下真正会发出去的：按 ⇧ 换成上档字符（字母不按 ⇧ 时是小写），
         * CTRL 亮着写成 ^C，ALT 亮着写成 M-x，两个都亮是 M-^C（和 `cat -v` 的写法一样）。
         */
        fun previewText(d: Does.Ch, long: Boolean): String {
            val base = if (long && d.long != null) d.long else d.ch
            val needsShift = US_LAYOUT[base]?.second ?: false
            val c = if (!needsShift && latches.getValue(Mod.SHIFT) != Latch.OFF) SHIFTED[base] ?: base else base
            val core = if (latches.getValue(Mod.CTRL) != Latch.OFF) "^" + c.uppercaseChar() else c.toString()
            return if (latches.getValue(Mod.ALT) != Latch.OFF) "M-$core" else core
        }
    }

    /** 按键振动（设置里的 keyboard.haptics）。 */
    var haptics = true

    /** 按键预览（设置里的 keyboard.keyPreview）。 */
    var keyPreview = true
        set(v) { field = v; if (!v) preview.hide() }

    /** 是否处于实体键盘模式：显示「展开/收起完整键盘」切换键，默认只展开功能键行。 */
    var physicalMode = false
        set(v) {
            if (field == v) return
            field = v
            barOnly = defaultBarOnly()
            toggleFullView?.visibility = if (v || wide) VISIBLE else GONE
            toggleFullView?.refresh()
        }

    /** 现在用的是横屏排法（见 [LayoutMetrics.wideKeyboard]）。 */
    private var wide = false

    /** 用户在横屏上展开过完整键盘：下次打开键盘照样展开。 */
    private var wideExpanded = false

    /** 打开键盘时是不是只留工具行：实体键盘模式，或横屏上没展开过。 */
    fun defaultBarOnly(): Boolean = physicalMode || (wide && !wideExpanded)

    /** 仅显示功能键行（实体键盘模式下最大化终端区，点工具行键盘按钮可展开完整 QWERTY）。 */
    var barOnly = false
        set(v) {
            if (field == v) return
            field = v
            applyLayoutMode()
        }

    private var rows = ROWS
    private val rowViews = mutableListOf<LinearLayout>()
    private var toggleFullView: KeyView? = null
    private val modViews = mutableMapOf<Mod, MutableList<KeyView>>()
    private var currentSpec = LayoutMetrics(412, 892).keyboardSpec()
    private val state = KeyState { mod -> modViews[mod]?.forEach { it.refresh() } }
    private val preview = KeyPreview(context)

    private val roboto = Fonts.keyboard(context)
    private val cjkBold = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val cjkRegular = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)

    init {
        orientation = VERTICAL
        // 整块键盘和终端同底色（设计稿 #16161E）；内边距上 4、左右 6、下 10。
        // 键帽下面 2dp 的阴影算在键的高度里（CSS 里 box-shadow 不占位置），所以行距 6 和下边距 10 各减掉 2，看上去和设计稿一样。
        setBackgroundColor(Palette.KEYBOARD_PANEL)
        buildRows()
    }

    private fun buildRows() {
        removeAllViews()
        rowViews.clear()
        modViews.clear()
        toggleFullView = null
        for (r in rows) {
            val rv = row(r, isToolRow = r.isTool)
            rowViews += rv
            addView(rv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        layoutRows()
        applyLayoutMode()
    }

    /** 按窗口高度自适应行高与行距（横向保持全宽；手机横屏等矮窗下压缩，保证终端区可见）。 */
    fun applyMetrics(metrics: LayoutMetrics) {
        val spec = metrics.keyboardSpec()
        if (spec == currentSpec && metrics.wideKeyboard == wide) return
        currentSpec = spec
        if (metrics.wideKeyboard != wide) {
            wide = metrics.wideKeyboard
            rows = if (wide) WIDE_ROWS else ROWS
            buildRows()
            barOnly = defaultBarOnly()
            return
        }
        layoutRows()
    }

    /** 按 [currentSpec] 给每行、每个键定尺寸。 */
    private fun layoutRows() {
        val spec = currentSpec
        applyPadding()
        var prevShadow = 0
        rows.forEachIndexed { i, r ->
            val rv = rowViews[i]
            val lp = rv.layoutParams as LayoutParams
            lp.topMargin = if (i > 0) (dp(spec.rowGapDp) - prevShadow).coerceAtLeast(0) else 0
            rv.layoutParams = lp
            val rowH = dp(spec.rowHeightDp(r.height))
            for (j in 0 until rv.childCount) {
                val kv = rv.getChildAt(j) as? KeyView ?: continue
                val shadow = if (kv.key.look == Look.TOOL) 0 else dp(SHADOW_DP)
                val klp = kv.layoutParams as LayoutParams
                klp.height = rowH + shadow
                kv.layoutParams = klp
                kv.applyScale(spec.textScale, spec.iconScale)
            }
            prevShadow = if (r.keys.first().look == Look.TOOL) 0 else dp(SHADOW_DP)
        }
        requestLayout()
    }

    private fun applyPadding() {
        val top = dp(currentSpec.topPadDp)
        val bottom = if (barOnly) top else (dp(currentSpec.bottomPadDp) - dp(SHADOW_DP)).coerceAtLeast(0)
        setPadding(dp(6), top, dp(6), bottom)
    }

    private fun applyLayoutMode() {
        preview.hide()
        rowViews.forEachIndexed { i, rv ->
            rv.visibility = if (barOnly && !rows[i].isTool) GONE else VISIBLE
        }
        applyPadding()
        toggleFullView?.refresh()
    }

    /** 终端读 CTRL：亮着就用掉。实体键盘按键时也会来读，所以屏幕上的 CTRL 能和实体键盘组合。 */
    fun consumeCtrl(): Boolean = state.consume(Mod.CTRL)
    fun consumeAlt(): Boolean = state.consume(Mod.ALT)

    private fun press(key: Key, long: Boolean) {
        state.press(
            key.does,
            long,
            onKey = { code, meta -> listener.onKey(code, meta) },
            onAction = { act ->
                when (act) {
                    Act.COPY -> listener.onCopy()
                    Act.PASTE -> listener.onPaste()
                    Act.COLLAPSE -> listener.onCollapse()
                    Act.TOGGLE_FULL -> {
                        barOnly = !barOnly
                        if (wide) wideExpanded = !barOnly
                    }
                }
            },
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        preview.attach(rootView)
    }

    override fun onDetachedFromWindow() {
        preview.detach()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) preview.hide()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != VISIBLE) preview.hide()
    }

    private fun row(r: Row, isToolRow: Boolean = false) = LinearLayout(context).apply {
        orientation = HORIZONTAL
        val keys = if (!isToolRow) r.keys else buildList {
            // 实体键盘模式和横屏在收起键前放一个「展开/收起完整键盘」按钮，平时隐藏不占宽度
            addAll(r.keys.dropLast(1))
            add(Key(Does.Action(Act.TOGGLE_FULL), "", Look.TOOL, "", icon = Icon.Kind.KEYBOARD, descRes = R.string.kb_expand_full))
            add(r.keys.last())
        }
        keys.forEachIndexed { i, key ->
            val v = KeyView(context, key, r.textDp)
            if (key.does is Does.Modifier) modViews.getOrPut(key.does.mod) { mutableListOf() } += v
            if (key.does == Does.Action(Act.TOGGLE_FULL)) {
                toggleFullView = v
                v.visibility = if (physicalMode || wide) VISIBLE else GONE
            }
            val shadow = if (key.look == Look.TOOL) 0 else dp(SHADOW_DP)
            addView(v, LayoutParams(0, dp(r.height) + shadow, key.weight).apply { if (i > 0) marginStart = dp(r.gap) })
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class KeyView(context: Context, val key: Key, textDp: Float) : View(context) {
        private val handler = Handler(Looper.getMainLooper())
        private var longFired = false
        private var down = false

        /** 键帽下沿阴影的高度；工具行没有阴影。 */
        private val shadow = if (key.look == Look.TOOL) 0 else dp(SHADOW_DP)
        private val cjk = key.labelIn(context).any { it.code > 0x2FFF }
        private val baseTextPx = (if (cjk) 13f else textDp) * context.resources.displayMetrics.density
        private var iconScale = currentSpec.iconScale
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = when {
                !cjk -> roboto
                key.hint -> cjkRegular
                else -> cjkBold
            }
            textSize = baseTextPx * currentSpec.textScale
        }
        private val cornerPaint = if (key.corner.isEmpty()) null else Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = roboto
            textAlign = if (key.look == Look.TOOL) Paint.Align.CENTER else Paint.Align.RIGHT
            textSize = 9f * context.resources.displayMetrics.density
        }
        private var glyph: Drawable? = when {
            (key.does as? Does.Modifier)?.mod == Mod.SHIFT -> ShiftGlyph(context.dp(22f), 2.2f)
            key.icon != null && key.look == Look.TOOL -> Icon(key.icon, 0, context.dp(18f), 2.4f)
            key.icon != null -> Icon(key.icon, 0, context.dp(22f), 2.2f)
            else -> null
        }
        private val previewable = key.does is Does.Ch && key.does.ch != ' '

        private val repeat = object : Runnable {
            override fun run() {
                val code = key.does as Does.Code
                if (!longFired && code.long != null) {
                    if (haptics) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    if (keyPreview) preview.show(this@KeyView, height - shadow, key.corner)
                }
                longFired = true
                press(key, long = code.long != null)
                val paging = (code.long ?: code.code).let { it == KeyEvent.KEYCODE_PAGE_UP || it == KeyEvent.KEYCODE_PAGE_DOWN }
                handler.postDelayed(this, if (paging) PAGE_REPEAT_MS else REPEAT_MS)
            }
        }
        private val longPress = Runnable {
            longFired = true
            if (haptics) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (previewable && keyPreview) preview.show(this, height - shadow, state.previewText(key.does as Does.Ch, long = true))
            press(key, long = true)
        }

        init {
            isClickable = true
            // 点击（含读屏的双击）走 OnClickListener；成对键的长按也给读屏一个入口
            setOnClickListener { press(key, long = false) }
            if ((key.does as? Does.Ch)?.long != null || (key.does as? Does.Code)?.long != null) setOnLongClickListener { press(key, long = true); true }
            // 不参与实体键盘 Tab / 方向键焦点遍历，避免焦点掉进 ~70 个软键里
            isFocusable = false
            isFocusableInTouchMode = false
            refresh()
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        down = true
                        longFired = false
                        refresh()
                        if (haptics) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        if (previewable && keyPreview) preview.show(this, height - shadow, state.previewText(key.does as Does.Ch, long = false))
                        val d = key.does
                        when {
                            d is Does.Code && (d.repeat || d.long != null) -> handler.postDelayed(repeat, ViewConfiguration.getLongPressTimeout().toLong())
                            d is Does.Ch && d.long != null -> handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        release()
                        if (!longFired) performClick()
                    }
                    MotionEvent.ACTION_CANCEL -> release()
                }
                true
            }
        }

        private fun release() {
            handler.removeCallbacksAndMessages(null)
            down = false
            preview.hide(this)
            refresh()
        }

        override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

        override fun onDetachedFromWindow() {
            handler.removeCallbacksAndMessages(null)
            down = false
            super.onDetachedFromWindow()
        }

        fun refresh() {
            val latch = (key.does as? Does.Modifier)?.let { state.latch(it.mod) } ?: Latch.OFF
            val toggleOn = key.does == Does.Action(Act.TOGGLE_FULL) && !wide && physicalMode && !barOnly
            val on = (latch != Latch.OFF || toggleOn) && !down
            val (face, shade, ink) = when (key.look) {
                // 工具行：透明；CTRL / ALT 亮着时强调色淡底 + 强调色字
                Look.TOOL -> Triple(
                    when { down -> Palette.KEY_PRESSED; on -> Palette.accentTint(Palette.KEYBOARD_PANEL); else -> 0 },
                    0,
                    when { on || (wide && key.does == Does.Action(Act.TOGGLE_FULL)) -> Palette.ACCENT_FG; key.strong -> Palette.TEXT; else -> Palette.KEY_TOOL_TEXT },
                )
                Look.SYMBOL -> Triple(if (down) Palette.KEY_PRESSED else Palette.KEY_SYMBOL, Palette.KEY_SHADOW, Palette.KEY_TEXT)
                Look.CAP -> Triple(if (down) Palette.KEY_PRESSED else Palette.KEY_CAP, Palette.KEY_SHADOW,
                    if (key.hint) Palette.KEY_HINT else Palette.KEY_TEXT)
                // 修饰键：比字母键亮一档的中性色；⇧ 亮着时和 CTRL 一样是强调色淡底 + 强调色图标
                Look.MOD -> Triple(
                    when { down -> Palette.KEY_PRESSED; on -> Palette.accentTint(Palette.KEYBOARD_PANEL); else -> Palette.KEY_MOD },
                    Palette.KEY_SHADOW,
                    if (on) Palette.ACCENT_FG else Palette.KEY_TEXT,
                )
                // 回车是强调色实底；按下时把强调色压暗一点（灰色的 KEY_PRESSED 上深色图标看不清）
                Look.FN -> Triple(if (down) Themes.blend(Palette.ACCENT, 0xFF000000.toInt(), 0.22f) else Palette.ACCENT,
                    Palette.KEY_FN_SHADOW, Palette.ON_ACCENT_KEY)
            }
            // ⇧ 锁定：键帽外加一圈强调色描边（配合下面实心箭头 + 底横），和「按一次」一眼分得开
            val ring = if (key.look == Look.MOD && latch == Latch.LOCKED) Palette.ACCENT_FG else null
            val faceDrawable = context.rounded(face, RADIUS, ring, strokeDp = 1.5f)
            background = if (shadow == 0) faceDrawable else LayerDrawable(arrayOf(context.rounded(shade, RADIUS), faceDrawable)).apply {
                setLayerInset(0, 0, shadow, 0, 0)
                setLayerInset(1, 0, 0, 0, shadow)
            }
            paint.color = ink
            cornerPaint?.color = if (key.look == Look.TOOL) Palette.ACCENT_FG else Palette.KEY_HINT
            // 横屏的展开键画成上 / 下箭头，指向完整键盘会去的方向
            if (wide && key.does == Does.Action(Act.TOGGLE_FULL)) {
                glyph = Icon(if (barOnly) Icon.Kind.CHEVRON_UP else Icon.Kind.CHEVRON_DOWN, ink, context.dp(18f), 2.4f)
            }
            when (val g = glyph) {
                is Icon -> g.color = ink
                is ShiftGlyph -> { g.color = ink; g.latch = latch }
            }
            isSelected = latch != Latch.OFF || toggleOn
            contentDescription = if (key.does == Does.Action(Act.TOGGLE_FULL)) {
                context.getString(if (barOnly) R.string.kb_expand_full else R.string.kb_collapse_to_fn)
            } else when (latch) {
                Latch.OFF -> key.descIn(context)
                Latch.ONCE -> context.getString(R.string.kb_desc_pressed, key.descIn(context))
                Latch.LOCKED -> context.getString(R.string.kb_desc_locked, key.descIn(context))
            }
            invalidate()
        }

        fun applyScale(textScale: Float, glyphScale: Float) {
            paint.textSize = baseTextPx * textScale
            iconScale = glyphScale
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = (height - shadow) / 2f
            val g = glyph
            if (g != null) {
                val s = (g.intrinsicWidth * iconScale).toInt().coerceAtLeast(dp(12))
                g.setBounds((cx - s / 2f).toInt(), (cy - s / 2f).toInt(), (cx + s / 2f).toInt(), (cy + s / 2f).toInt())
                g.draw(canvas)
                return
            }
            val text = key.labelIn(context)
            if (text.isEmpty()) return
            // 放不下就临时缩小（窄屏上的 HOME），不改 paint 本身的字号
            val size = paint.textSize
            val maxW = width - dp(4)
            val w = paint.measureText(text)
            if (w > maxW && w > 0) paint.textSize = size * maxW / w
            val fm = paint.fontMetrics
            val base = cy - (fm.ascent + fm.descent) / 2
            val c = cornerPaint
            when {
                c == null -> canvas.drawText(text, cx, base, paint)
                // 工具行：小字在上、键名在下，两行一起居中
                key.look == Look.TOOL -> {
                    canvas.drawText(text, cx, base + dp(5), paint)
                    canvas.drawText(key.corner, cx, base - dp(7), c)
                }
                else -> {
                    canvas.drawText(text, cx, base, paint)
                    canvas.drawText(key.corner, width - dp(5).toFloat(), dp(2) - c.fontMetrics.ascent, c)
                }
            }
            paint.textSize = size
        }
    }

    /**
     * ⇧ 键的图标：和 [Icon.Kind.SHIFT] 同一个箭头（24 格，M12 4 l8 8.5 h-4.5 V19 h-7 v-6.5 H4 z）。
     * 设计稿只画了平时的样子，另外两种状态照 Gboard 的习惯：
     * 平时空心箭头；按一次（只作用于下一个键）实心箭头；锁定实心箭头上移一点、下面加一横（⇪），键帽再加一圈描边。
     */
    private class ShiftGlyph(private val sizePx: Int, private val strokeWidth: Float) : Drawable() {
        var color: Int = 0
            set(v) { if (field != v) { field = v; invalidateSelf() } }
        var latch: Latch = Latch.OFF
            set(v) { if (field != v) { field = v; invalidateSelf() } }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val arrow = Path().apply {
            moveTo(12f, 4f); lineTo(20f, 12.5f); lineTo(15.5f, 12.5f); lineTo(15.5f, 19f)
            lineTo(8.5f, 19f); lineTo(8.5f, 12.5f); lineTo(4f, 12.5f); close()
        }

        override fun getIntrinsicWidth() = sizePx
        override fun getIntrinsicHeight() = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val s = minOf(b.width(), b.height()) / 24f
            canvas.save()
            canvas.translate(b.exactCenterX() - 12 * s, b.exactCenterY() - 12 * s)
            canvas.scale(s, s)
            paint.color = color
            paint.strokeWidth = strokeWidth
            paint.style = if (latch == Latch.OFF) Paint.Style.STROKE else Paint.Style.FILL_AND_STROKE
            if (latch == Latch.LOCKED) {
                canvas.save()
                canvas.translate(0f, -1.5f)
                canvas.drawPath(arrow, paint)
                canvas.restore()
                paint.style = Paint.Style.STROKE
                canvas.drawLine(8.5f, 21f, 15.5f, 21f, paint)
            } else {
                canvas.drawPath(arrow, paint)
            }
            canvas.restore()
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    internal companion object {
        const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        const val REPEAT_MS = 50L
        /** 按住翻页的间隔：比方向键慢，看得清翻到哪了。 */
        const val PAGE_REPEAT_MS = 180L
        /** 键帽圆角（设计稿 8px）。 */
        const val RADIUS = 8f
        /** 键帽下沿阴影（设计稿 box-shadow: 0 2px 0）。 */
        const val SHADOW_DP = 2

        /** 字符 → (US 布局键码, 是否要 Shift)。 */
        val US_LAYOUT: Map<Char, Pair<Int, Boolean>> = buildMap {
            ('a'..'z').forEachIndexed { i, c -> put(c, KeyEvent.KEYCODE_A + i to false) }
            ('0'..'9').forEachIndexed { i, c -> put(c, KeyEvent.KEYCODE_0 + i to false) }
            "!@#\$%^&*()".forEachIndexed { i, c -> put(c, (if (i == 9) KeyEvent.KEYCODE_0 else KeyEvent.KEYCODE_1 + i) to true) }
            for ((plain, shifted, code) in PAIRS) {
                put(plain, code to false)
                put(shifted, code to true)
            }
            put(' ', KeyEvent.KEYCODE_SPACE to false)
        }

        /** US 布局上不带 Shift 的符号和它的上档字符。 */
        val PAIRS get() = listOf(
            Triple('-', '_', KeyEvent.KEYCODE_MINUS),
            Triple('=', '+', KeyEvent.KEYCODE_EQUALS),
            Triple('[', '{', KeyEvent.KEYCODE_LEFT_BRACKET),
            Triple(']', '}', KeyEvent.KEYCODE_RIGHT_BRACKET),
            Triple('\\', '|', KeyEvent.KEYCODE_BACKSLASH),
            Triple(';', ':', KeyEvent.KEYCODE_SEMICOLON),
            Triple('\'', '"', KeyEvent.KEYCODE_APOSTROPHE),
            Triple(',', '<', KeyEvent.KEYCODE_COMMA),
            Triple('.', '>', KeyEvent.KEYCODE_PERIOD),
            Triple('/', '?', KeyEvent.KEYCODE_SLASH),
            Triple('`', '~', KeyEvent.KEYCODE_GRAVE),
        )

        /** 按着 ⇧ 时实际打出的字符（预览用，和终端按 US 布局 + Shift 查出来的一致）。 */
        val SHIFTED: Map<Char, Char> = buildMap {
            ('a'..'z').forEach { put(it, it.uppercaseChar()) }
            "1234567890".zip("!@#\$%^&*()").forEach { (d, s) -> put(d, s) }
            for ((plain, shifted, _) in PAIRS) put(plain, shifted)
        }

        /** 读屏用的符号名。 */
        val SYMBOL_NAMES: Map<Char, Int> = mapOf(
            '!' to R.string.kb_sym_exclaim,
            '%' to R.string.kb_sym_percent,
            '/' to R.string.kb_sym_slash,
            '+' to R.string.kb_sym_plus,
            '*' to R.string.kb_sym_asterisk,
            '<' to R.string.kb_sym_less,
            '>' to R.string.kb_sym_greater,
            '\"' to R.string.kb_sym_dquote,
            '-' to R.string.kb_sym_minus,
            '=' to R.string.kb_sym_equals,
            '[' to R.string.kb_sym_lbracket,
            ']' to R.string.kb_sym_rbracket,
            '{' to R.string.kb_sym_lbrace,
            '}' to R.string.kb_sym_rbrace,
            '(' to R.string.kb_sym_lparen,
            ')' to R.string.kb_sym_rparen,
            '_' to R.string.kb_sym_underscore,
            ':' to R.string.kb_sym_colon,
            ',' to R.string.kb_sym_comma,
            '.' to R.string.kb_sym_period,
            '~' to R.string.kb_sym_tilde,
            '|' to R.string.kb_sym_pipe,
            '\$' to R.string.kb_sym_dollar,
            '&' to R.string.kb_sym_ampersand,
            ';' to R.string.kb_sym_semicolon,
            '`' to R.string.kb_sym_backtick,
            '\\' to R.string.kb_sym_backslash,
            '\'' to R.string.kb_sym_squote,
        )

        fun ch(c: Char, look: Look = Look.CAP, weight: Float = 1f) =
            Key(Does.Ch(c), c.uppercaseChar().toString(), look, c.uppercaseChar().toString(), weight,
                descRes = SYMBOL_NAMES[c] ?: 0)

        /** 成对的键：点一下打左边，长按打右边。 */
        fun pair(a: Char, b: Char, look: Look) =
            Key(Does.Ch(a, b), "$a $b", look, "",
                descRes = R.string.kb_desc_pair, descArgs = listOf(SYMBOL_NAMES.getValue(a), SYMBOL_NAMES.getValue(b)))

        fun tool(label: String, code: Int, descRes: Int, icon: Icon.Kind? = null, repeat: Boolean = false, long: Int? = null, corner: String = "") =
            Key(Does.Code(code, repeat, long), label, Look.TOOL, "", icon = icon, descRes = descRes, corner = corner)

        private val ARROWS = listOf(
            tool("", KeyEvent.KEYCODE_DPAD_LEFT, R.string.kb_arrow_left, Icon.Kind.CHEVRON_LEFT, repeat = true),
            tool("", KeyEvent.KEYCODE_DPAD_UP, R.string.kb_arrow_up, Icon.Kind.CHEVRON_UP, repeat = true),
            tool("", KeyEvent.KEYCODE_DPAD_DOWN, R.string.kb_arrow_down, Icon.Kind.CHEVRON_DOWN, repeat = true),
            tool("", KeyEvent.KEYCODE_DPAD_RIGHT, R.string.kb_arrow_right, Icon.Kind.CHEVRON_RIGHT, repeat = true),
        )
        private val COLLAPSE = Key(Does.Action(Act.COLLAPSE), "", Look.TOOL, "", descRes = R.string.kb_collapse, icon = Icon.Kind.KEYBOARD_HIDE, strong = true)

        /** 横屏排法的符号、数字键：点一下打 [a]，长按打上档的 [b]（按 ⇧ 也一样），[b] 写在右上角。 */
        private fun dual(a: Char, b: Char) = ch(a).copy(does = Does.Ch(a, b), corner = b.toString())

        val ROWS: List<Row> = listOf(
            // 工具行：透明键，11dp，间距 2
            Row(listOf(
                tool("ESC", KeyEvent.KEYCODE_ESCAPE, R.string.kb_key_esc),
                Key(Does.Modifier(Mod.CTRL), "CTRL", Look.TOOL, "Ctrl"),
                Key(Does.Modifier(Mod.ALT), "ALT", Look.TOOL, "Alt"),
                tool("HOME", KeyEvent.KEYCODE_MOVE_HOME, R.string.kb_key_home_pgup, long = KeyEvent.KEYCODE_PAGE_UP, corner = "PGUP"),
                tool("END", KeyEvent.KEYCODE_MOVE_END, R.string.kb_key_end_pgdn, long = KeyEvent.KEYCODE_PAGE_DOWN, corner = "PGDN"),
            ) + ARROWS + COLLAPSE, height = 38, textDp = 11f, gap = 2),
            // 符号行：稍暗的色块
            Row("!%/+*<>\"-".map { ch(it, Look.SYMBOL) } + pair('[', ']', Look.SYMBOL) + pair('{', '}', Look.SYMBOL),
                height = 38, textDp = 15f),
            Row("1234567890=".map { ch(it) }, height = 40, textDp = 16f),
            Row("qwertyuiop".map { ch(it) }, height = 44, textDp = 18f),
            Row("asdfghjkl".map { ch(it) } + pair('(', ')', Look.CAP), height = 44, textDp = 18f),
            Row(listOf(Key(Does.Modifier(Mod.SHIFT), "", Look.MOD, "Shift", weight = 1.5f)) + "zxcvbnm".map { ch(it) } +
                Key(Does.Code(KeyEvent.KEYCODE_DEL, repeat = true), "", Look.MOD, "", 1.5f, Icon.Kind.BACKSPACE, descRes = R.string.kb_backspace),
                height = 44, textDp = 18f),
            Row(listOf(
                Key(Does.Code(KeyEvent.KEYCODE_TAB), "", Look.MOD, "Tab", 1.4f, Icon.Kind.TAB),
                ch('_'), ch(':'),
                Key(Does.Ch(' '), "", Look.CAP, "", 3.6f, hint = true, descRes = R.string.kb_space, labelRes = R.string.kb_space),
                ch(','), ch('.'),
                Key(Does.Code(KeyEvent.KEYCODE_ENTER), "", Look.FN, "", 1.4f, Icon.Kind.ENTER, descRes = R.string.kb_enter),
            ), height = 44, textDp = 18f),
            Row("~|$&;".map { ch(it, Look.SYMBOL) } + listOf(
                Key(Does.Action(Act.COPY), "", Look.SYMBOL, "", 1.6f, descRes = R.string.common_copy, labelRes = R.string.common_copy),
                Key(Does.Action(Act.PASTE), "", Look.SYMBOL, "", 1.6f, descRes = R.string.common_paste, labelRes = R.string.common_paste),
            ), height = 38, textDp = 15f),
        )

        /** 手机横屏的排法：和电脑键盘一样横向排满，工具行（带空格）在最下面。 */
        val WIDE_ROWS: List<Row> = listOf(
            Row(listOf(dual('`', '~')) + "1234567890".zip("!@#\$%^&*()").map { (d, s) -> dual(d, s) } + dual('-', '_') + dual('=', '+') +
                Key(Does.Code(KeyEvent.KEYCODE_DEL, repeat = true), "", Look.MOD, "", 1.5f, Icon.Kind.BACKSPACE, descRes = R.string.kb_backspace),
                height = 38, textDp = 16f),
            Row("qwertyuiop".map { ch(it) } + dual('[', '{') + dual(']', '}') + dual('\\', '|'), height = 38, textDp = 17f),
            Row("asdfghjkl".map { ch(it) } + dual(';', ':') + dual('\'', '"') +
                Key(Does.Code(KeyEvent.KEYCODE_ENTER), "", Look.FN, "", 1.8f, Icon.Kind.ENTER, descRes = R.string.kb_enter),
                height = 38, textDp = 17f),
            Row(listOf(Key(Does.Modifier(Mod.SHIFT), "", Look.MOD, "Shift", weight = 1.5f)) + "zxcvbnm".map { ch(it) } +
                dual(',', '<') + dual('.', '>') + dual('/', '?') +
                Key(Does.Action(Act.COPY), "", Look.SYMBOL, "", 1.2f, descRes = R.string.common_copy, labelRes = R.string.common_copy) +
                Key(Does.Action(Act.PASTE), "", Look.SYMBOL, "", 1.2f, descRes = R.string.common_paste, labelRes = R.string.common_paste),
                height = 38, textDp = 17f),
            Row(listOf(
                tool("ESC", KeyEvent.KEYCODE_ESCAPE, R.string.kb_key_esc),
                Key(Does.Code(KeyEvent.KEYCODE_TAB), "TAB", Look.TOOL, "Tab"),
                Key(Does.Modifier(Mod.CTRL), "CTRL", Look.TOOL, "Ctrl"),
                Key(Does.Modifier(Mod.ALT), "ALT", Look.TOOL, "Alt"),
                Key(Does.Ch(' '), "", Look.CAP, "", 3.4f, hint = true, descRes = R.string.kb_space, labelRes = R.string.kb_space),
                tool("HOME", KeyEvent.KEYCODE_MOVE_HOME, R.string.kb_key_home),
                tool("END", KeyEvent.KEYCODE_MOVE_END, R.string.kb_key_end),
                tool("PGUP", KeyEvent.KEYCODE_PAGE_UP, R.string.kb_key_pgup, repeat = true),
                tool("PGDN", KeyEvent.KEYCODE_PAGE_DOWN, R.string.kb_key_pgdn, repeat = true),
            ) + ARROWS + COLLAPSE, height = 38, textDp = 11f, gap = 3),
        )
    }
}
