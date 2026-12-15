package dev.antty.ui

import android.view.KeyEvent
import dev.antty.ui.AnttyKeyboard.Act
import dev.antty.ui.AnttyKeyboard.Companion.SHIFT
import dev.antty.ui.AnttyKeyboard.Does
import dev.antty.ui.AnttyKeyboard.KeyState
import dev.antty.ui.AnttyKeyboard.Latch
import dev.antty.ui.AnttyKeyboard.Mod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnttyKeyboardTest {

    private fun KeyState.tap(does: Does, long: Boolean = false): Pair<Int, Int>? {
        var sent: Pair<Int, Int>? = null
        press(does, long, onKey = { code, meta -> sent = code to meta }, onAction = {})
        return sent
    }

    private fun KeyState.lockShift() {
        tap(Does.Modifier(Mod.SHIFT))
        tap(Does.Modifier(Mod.SHIFT))
        assertEquals(Latch.LOCKED, latch(Mod.SHIFT))
    }

    private fun KeyState.onceShift() {
        tap(Does.Modifier(Mod.SHIFT))
        assertEquals(Latch.ONCE, latch(Mod.SHIFT))
    }

    @Test
    fun shift状态机三段循环_ctrl与alt不锁定() {
        val s = KeyState()
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))
        s.tap(Does.Modifier(Mod.SHIFT))
        assertEquals(Latch.ONCE, s.latch(Mod.SHIFT))
        s.tap(Does.Modifier(Mod.SHIFT))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))
        s.tap(Does.Modifier(Mod.SHIFT))
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))

        for (m in listOf(Mod.CTRL, Mod.ALT)) {
            s.tap(Does.Modifier(m))
            assertEquals(Latch.ONCE, s.latch(m))
            s.tap(Does.Modifier(m))
            assertEquals(Latch.OFF, s.latch(m))
        }
        s.tap(Does.Modifier(Mod.CTRL))
        assertTrue(s.consume(Mod.CTRL))
        assertFalse(s.consume(Mod.CTRL))
    }

    @Test
    fun shift锁定时回车与esc和退格与tab不带shift且保持锁定() {
        val s = KeyState()
        s.lockShift()

        assertEquals(KeyEvent.KEYCODE_ENTER to 0, s.tap(Does.Code(KeyEvent.KEYCODE_ENTER)))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))

        assertEquals(KeyEvent.KEYCODE_ESCAPE to 0, s.tap(Does.Code(KeyEvent.KEYCODE_ESCAPE)))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))

        assertEquals(KeyEvent.KEYCODE_DEL to 0, s.tap(Does.Code(KeyEvent.KEYCODE_DEL, repeat = true)))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))

        assertEquals(KeyEvent.KEYCODE_TAB to 0, s.tap(Does.Code(KeyEvent.KEYCODE_TAB)))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))

        assertEquals(KeyEvent.KEYCODE_DPAD_UP to 0, s.tap(Does.Code(KeyEvent.KEYCODE_DPAD_UP, repeat = true)))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))

        assertEquals(KeyEvent.KEYCODE_MOVE_HOME to 0, s.tap(Does.Code(KeyEvent.KEYCODE_MOVE_HOME)))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))

        // 字母仍然带 Shift，空格在锁定大写下不带 Shift
        assertEquals(KeyEvent.KEYCODE_A to SHIFT, s.tap(Does.Ch('a')))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))
        assertEquals(KeyEvent.KEYCODE_SPACE to 0, s.tap(Does.Ch(' ')))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))
    }

    @Test
    fun 单次shift时回车与tab和方向键带shift并消费_esc与退格永不带shift() {
        val s = KeyState()

        // 单次 Shift + 回车：保留 Shift+Enter（Agent/编辑器换行）并消费 Shift
        s.onceShift()
        assertEquals(KeyEvent.KEYCODE_ENTER to SHIFT, s.tap(Does.Code(KeyEvent.KEYCODE_ENTER)))
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))

        // 单次 Shift + Tab：保留 Shift+Tab (Backtab) 并消费 Shift
        s.onceShift()
        assertEquals(KeyEvent.KEYCODE_TAB to SHIFT, s.tap(Does.Code(KeyEvent.KEYCODE_TAB)))
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))

        // 单次 Shift + 方向键：保留 Shift+方向键 并消费 Shift
        s.onceShift()
        assertEquals(KeyEvent.KEYCODE_DPAD_UP to SHIFT, s.tap(Does.Code(KeyEvent.KEYCODE_DPAD_UP, repeat = true)))
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))

        // 单次 Shift + ESC / 退格：不带 Shift（避免发 CSI 27;2;...~ 或 Kitty CSI u），并消费掉误按的单次 Shift
        s.onceShift()
        assertEquals(KeyEvent.KEYCODE_ESCAPE to 0, s.tap(Does.Code(KeyEvent.KEYCODE_ESCAPE)))
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))

        s.onceShift()
        assertEquals(KeyEvent.KEYCODE_DEL to 0, s.tap(Does.Code(KeyEvent.KEYCODE_DEL, repeat = true)))
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))

        // 单次 Shift + 空格：与锁定 Shift 保持一致，不带 Shift 并消费单次 Shift
        s.onceShift()
        assertEquals(KeyEvent.KEYCODE_SPACE to 0, s.tap(Does.Ch(' ')))
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))
    }

    @Test
    fun 符号键与成对键长按保持原有shift行为() {
        val s = KeyState()
        // 本身需要 Shift 的符号在 OFF 时也带 SHIFT
        assertEquals(KeyEvent.KEYCODE_1 to SHIFT, s.tap(Does.Ch('!')))
        // 单次 Shift + 本身需要 Shift 的符号：消费单次 Shift 并带 SHIFT
        s.onceShift()
        assertEquals(KeyEvent.KEYCODE_0 to SHIFT, s.tap(Does.Ch('(', ')'), long = true))
        assertEquals(Latch.OFF, s.latch(Mod.SHIFT))
        // 锁定 Shift + 字母：持续带 SHIFT
        s.lockShift()
        assertEquals(KeyEvent.KEYCODE_Z to SHIFT, s.tap(Does.Ch('z')))
        assertEquals(Latch.LOCKED, s.latch(Mod.SHIFT))
    }

    @Test
    fun 布局里的回车与esc键经keyState派发正确() {
        val allKeys = AnttyKeyboard.ROWS.flatMap { it.keys }
        val enter = allKeys.single { (it.does as? Does.Code)?.code == KeyEvent.KEYCODE_ENTER }
        val esc = allKeys.single { (it.does as? Does.Code)?.code == KeyEvent.KEYCODE_ESCAPE }
        val del = allKeys.single { (it.does as? Does.Code)?.code == KeyEvent.KEYCODE_DEL }

        val s = KeyState()
        s.lockShift()
        assertEquals(KeyEvent.KEYCODE_ENTER to 0, s.tap(enter.does))
        assertEquals(KeyEvent.KEYCODE_ESCAPE to 0, s.tap(esc.does))
        assertEquals(KeyEvent.KEYCODE_DEL to 0, s.tap(del.does))

        var act: Act? = null
        s.press(Does.Action(Act.COLLAPSE), long = false, onKey = { _, _ -> }, onAction = { act = it })
        assertEquals(Act.COLLAPSE, act)
    }

    @Test
    fun 预览文本反映修饰键() {
        val s = KeyState()
        assertEquals("a", s.previewText(Does.Ch('a'), long = false))
        s.onceShift()
        assertEquals("A", s.previewText(Does.Ch('a'), long = false))
        s.tap(Does.Modifier(Mod.CTRL))
        assertEquals("^A", s.previewText(Does.Ch('a'), long = false))
        s.tap(Does.Modifier(Mod.ALT))
        assertEquals("M-^A", s.previewText(Does.Ch('a'), long = false))
    }
}
