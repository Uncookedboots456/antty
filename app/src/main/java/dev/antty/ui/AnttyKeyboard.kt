package dev.antty.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 内置编程键盘（键盘层，画布 01b / 05 屏）。
 *
 * 只模拟物理键盘：每个键都变成一个 [KeyEvent]（US 布局的键码 + Shift），交给 [Listener.onKey]，
 * 由终端按处理蓝牙 / USB 键盘的同一条路径处理。所以 vim、htop 里的行为和接实体键盘一样。
 * 文字层（librime 中文输入、候选浮层）以后单独做，不在这里。
 *
 * CTRL / ALT / ⇧ 是一次性的修饰键：点一下亮起，作用于下一个键（屏幕键盘或实体键盘都行），用完自动松开。
 * ⇧ 连点两下锁定大写。
 */
@SuppressLint("ViewConstructor")
class AnttyKeyboard(context: Context, private val listener: Listener) : LinearLayout(context) {

    interface Listener {
        /** 发一个按键；[meta] 里只会有 Shift，CTRL / ALT 由终端通过 [consumeCtrl] / [consumeAlt] 读。 */
        fun onKey(keyCode: Int, meta: Int)
        fun onCopy()
        fun onPaste()
        fun onToggleLanguage()
    }

    private enum class Mod { CTRL, ALT, SHIFT }
    private enum class Latch { OFF, ONCE, LOCKED }
    private enum class Act { COPY, PASTE, LANGUAGE }

    private sealed interface Key {
        val label: String
        val weight: Float
        val special: Boolean

        /** 打一个字符；[long] 是长按时打的字符（「[ ]」这类成对的键）。 */
        data class Ch(val ch: Char, val long: Char? = null, override val label: String = long?.let { "$ch $it" } ?: ch.toString(),
                      override val weight: Float = 1f, override val special: Boolean = false) : Key
        data class Code(override val label: String, val code: Int, val repeat: Boolean = false,
                        override val weight: Float = 1f, override val special: Boolean = false) : Key
        data class Modifier(override val label: String, val mod: Mod, override val weight: Float = 1f, override val special: Boolean = false) : Key
        data class Action(override val label: String, val act: Act, override val weight: Float = 1f, override val special: Boolean = true) : Key
    }

    /** 按键振动（设置里的 keyboard.haptics）。 */
    var haptics = true

    private val latches = mutableMapOf(Mod.CTRL to Latch.OFF, Mod.ALT to Latch.OFF, Mod.SHIFT to Latch.OFF)
    private val modViews = mutableMapOf<Mod, MutableList<KeyView>>()

    init {
        orientation = VERTICAL
        // 功能键行：面板色底，和下面的主键区分开（设计稿 01b）
        addView(row(FUNCTION_ROW, height = 36, textSp = 11f).apply {
            setBackgroundColor(Palette.BAR)
            setPadding(dp(6), dp(6), dp(6), dp(4))
        })
        addView(LinearLayout(context).apply {
            orientation = VERTICAL
            setBackgroundColor(Palette.KEYBOARD_PANEL)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            MAIN_ROWS.forEachIndexed { i, keys ->
                addView(row(keys, height = 40, textSp = 14f), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) topMargin = dp(5)
                })
            }
        })
    }

    /** 终端读 CTRL：亮着就用掉。实体键盘按键时也会来读，所以屏幕上的 CTRL 能和实体键盘组合。 */
    fun consumeCtrl(): Boolean = consume(Mod.CTRL)
    fun consumeAlt(): Boolean = consume(Mod.ALT)

    private fun consume(mod: Mod): Boolean {
        val l = latches.getValue(mod)
        if (l == Latch.ONCE) set(mod, Latch.OFF)
        return l != Latch.OFF
    }

    private fun shiftMeta(): Int {
        val l = latches.getValue(Mod.SHIFT)
        if (l == Latch.ONCE) set(Mod.SHIFT, Latch.OFF)
        return if (l != Latch.OFF) SHIFT else 0
    }

    private fun set(mod: Mod, latch: Latch) {
        latches[mod] = latch
        modViews[mod]?.forEach { it.refresh() }
    }

    private fun press(key: Key, long: Boolean) {
        when (key) {
            is Key.Ch -> {
                val (code, shifted) = US_LAYOUT[if (long && key.long != null) key.long else key.ch] ?: return
                // 字母和数字跟随 ⇧；本身就要 Shift 的符号（! " ~ …）固定带 Shift
                val meta = if (shifted) { shiftMeta(); SHIFT } else shiftMeta()
                listener.onKey(code, meta)
            }
            is Key.Code -> listener.onKey(key.code, shiftMeta())
            is Key.Modifier -> {
                val now = latches.getValue(key.mod)
                set(key.mod, when {
                    now == Latch.OFF -> Latch.ONCE
                    now == Latch.ONCE && key.mod == Mod.SHIFT -> Latch.LOCKED
                    else -> Latch.OFF
                })
            }
            is Key.Action -> when (key.act) {
                Act.COPY -> listener.onCopy()
                Act.PASTE -> listener.onPaste()
                Act.LANGUAGE -> listener.onToggleLanguage()
            }
        }
    }

    private fun row(keys: List<Key>, height: Int, textSp: Float) = LinearLayout(context).apply {
        orientation = HORIZONTAL
        keys.forEachIndexed { i, key ->
            val v = KeyView(context, key, textSp)
            if (key is Key.Modifier) modViews.getOrPut(key.mod) { mutableListOf() } += v
            addView(v, LayoutParams(0, dp(height), key.weight).apply { if (i > 0) marginStart = dp(4) })
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class KeyView(context: Context, val key: Key, textSp: Float) : TextView(context) {
        private val handler = Handler(Looper.getMainLooper())
        private var longFired = false
        private var down = false

        private val repeat = object : Runnable {
            override fun run() {
                longFired = true
                press(key, long = false)
                handler.postDelayed(this, REPEAT_MS)
            }
        }
        private val longPress = Runnable {
            longFired = true
            if (haptics) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            press(key, long = true)
        }

        init {
            text = key.label
            gravity = Gravity.CENTER
            // 中文标签（中/EN、复制、粘贴、空格）比单个符号小一号，照设计稿
            // 键帽用 dp，不跟系统字体放大走：放大后 HOME、CTRL 这类标签会挤不下
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (key.label.any { it.code > 0x2FFF }) textSp - 2 else textSp)
            typeface = Fonts.monoBold(context)
            maxLines = 1
            includeFontPadding = false
            setPadding(0, 0, 0, 0)
            contentDescription = when (key) {
                is Key.Ch -> if (key.ch == ' ') "空格" else key.label
                else -> key.label
            }
            isClickable = true
            refresh()
            setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        down = true
                        longFired = false
                        refresh()
                        if (haptics) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        when {
                            key is Key.Code && key.repeat -> handler.postDelayed(repeat, ViewConfiguration.getLongPressTimeout().toLong())
                            key is Key.Ch && key.long != null -> handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        handler.removeCallbacksAndMessages(null)
                        down = false
                        refresh()
                        if (!longFired) { performClick(); press(key, long = false) }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacksAndMessages(null)
                        down = false
                        refresh()
                    }
                }
                true
            }
        }

        fun refresh() {
            val latch = (key as? Key.Modifier)?.let { latches.getValue(it.mod) } ?: Latch.OFF
            // 选中态用强调色（设计稿 05 屏）：按一次 = 强调色描边的深底，锁定 = 强调色实底
            val locked = latch == Latch.LOCKED && !down
            val once = latch == Latch.ONCE && !down
            val fill = when {
                down -> Palette.KEY_PRESSED
                locked -> Palette.ACCENT
                once -> Palette.ACCENT_SOFT
                key.special -> Palette.KEY_SPECIAL
                else -> Palette.KEY
            }
            setTextColor(if (locked) Palette.ON_PRIMARY else Palette.TEXT)
            background = if (once) context.rounded(fill, 6f, Palette.ACCENT_FG, strokeDp = 1.5f)
            else context.rounded(fill, 6f, Palette.KEY_BORDER, strokeDp = 1f)
            isSelected = latch != Latch.OFF
        }
    }

    private companion object {
        const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        const val REPEAT_MS = 50L

        /** 字符 → (US 布局键码, 是否要 Shift)。 */
        val US_LAYOUT: Map<Char, Pair<Int, Boolean>> = buildMap {
            ('a'..'z').forEachIndexed { i, c -> put(c, KeyEvent.KEYCODE_A + i to false) }
            ('0'..'9').forEachIndexed { i, c -> put(c, KeyEvent.KEYCODE_0 + i to false) }
            "!@#\$%^&*()".forEachIndexed { i, c -> put(c, (if (i == 9) KeyEvent.KEYCODE_0 else KeyEvent.KEYCODE_1 + i) to true) }
            for ((plain, shifted, code) in listOf(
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
            )) {
                put(plain, code to false)
                put(shifted, code to true)
            }
            put(' ', KeyEvent.KEYCODE_SPACE to false)
        }

        val FUNCTION_ROW: List<Key> = listOf(
            Key.Code("ESC", KeyEvent.KEYCODE_ESCAPE),
            Key.Modifier("CTRL", Mod.CTRL),
            Key.Modifier("ALT", Mod.ALT),
            Key.Code("HOME", KeyEvent.KEYCODE_MOVE_HOME),
            Key.Code("END", KeyEvent.KEYCODE_MOVE_END),
            Key.Code("←", KeyEvent.KEYCODE_DPAD_LEFT, repeat = true),
            Key.Code("↑", KeyEvent.KEYCODE_DPAD_UP, repeat = true),
            Key.Code("↓", KeyEvent.KEYCODE_DPAD_DOWN, repeat = true),
            Key.Code("→", KeyEvent.KEYCODE_DPAD_RIGHT, repeat = true),
        )

        /** 符号行 + 数字行 + QWERTY + 底行，照设计稿 01b。成对的键点一下打左边，长按打右边。 */
        val MAIN_ROWS: List<List<Key>> = listOf(
            "!%/+*<>\"-".map { Key.Ch(it) } + listOf(Key.Ch('[', ']'), Key.Ch('{', '}')),
            "1234567890=".map { Key.Ch(it) },
            "qwertyuiop".map { Key.Ch(it) },
            "asdfghjkl".map { Key.Ch(it) } + Key.Ch('(', ')', special = true),
            listOf(Key.Modifier("⇧", Mod.SHIFT, weight = 1.5f, special = true)) + "zxcvbnm".map { Key.Ch(it) } +
                Key.Code("⌫", KeyEvent.KEYCODE_DEL, repeat = true, weight = 1.5f, special = true),
            listOf(
                Key.Code("⇥", KeyEvent.KEYCODE_TAB, weight = 1.4f, special = true),
                Key.Ch('_'), Key.Ch(':'),
                Key.Ch(' ', label = "空格", weight = 4f),
                Key.Ch(','), Key.Ch('.'),
                Key.Code("↵", KeyEvent.KEYCODE_ENTER, weight = 1.4f, special = true),
            ),
            listOf(
                Key.Action("中/EN", Act.LANGUAGE),
                Key.Ch('~', special = true), Key.Ch('|', special = true), Key.Ch('$', special = true),
                Key.Action("复制", Act.COPY), Key.Action("粘贴", Act.PASTE),
            ),
        )
    }
}
