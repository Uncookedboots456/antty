package dev.antty.engine

import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.Toast
import android.app.Activity
import dev.antty.sandbox.RootfsInstaller
import dev.antty.session.EngineLaunch
import dev.antty.session.SessionManager
import dev.antty.settings.Settings
import dev.antty.ui.AnttyKeyboard
import dev.antty.ui.Fonts
import dev.antty.ui.Palette
import dev.antty.ui.dp

/**
 * 「新引擎（测试）」页：EngineView（Rust + libghostty-vt + GLES）加内置键盘，验证新终端引擎在真机上的表现。
 * 会话和主屏的 Termux 会话互不相干，但桥接令牌照样一会话一个，su / adb 仍然走 BridgeServer -> ApprovalCenter。
 */
class EngineActivity : Activity() {

    private lateinit var manager: SessionManager
    private lateinit var view: EngineView
    private lateinit var keyboard: AnttyKeyboard
    private lateinit var launch: EngineLaunch
    private var handle = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = SessionManager.get(this)
        if (!RootfsInstaller(manager.dirs).isInstalled()) {
            Toast.makeText(this, "环境还没装好，先在主屏开一个会话", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val settings = manager.settings.settings.value
        Palette.apply(settings.appearance)

        // 和主屏一样：默认屏蔽系统输入法，设置里可以关
        if (settings.keyboard.blockSystemIme) window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        view = EngineView(this) { newRasterizer() }
        keyboard = AnttyKeyboard(this, KeyboardListener())
        keyboard.haptics = settings.keyboard.haptics
        keyboard.keyPreview = settings.keyboard.keyPreview
        view.onError = { Toast.makeText(this, "新引擎初始化失败：$it", Toast.LENGTH_LONG).show() }
        // 点终端：键盘收起时重新展开
        view.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                if (keyboard.visibility != View.VISIBLE) keyboard.visibility = View.VISIBLE
                v.requestFocus()
            }
            false
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.TERMINAL_BG)
            // targetSdk 35 强制全面屏：自己让出状态栏、导航栏和挖孔
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    val ime = insets.getInsets(WindowInsets.Type.ime())
                    v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime.bottom))
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        }
        root.addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(keyboard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        applySystemBars()
        view.requestFocus()

        launch = manager.openEngineSession()
        val h = NativeEngine.sessionStart(
            launch.program, launch.args, launch.env, launch.cwd, 80, 24,
            Palette.TERMINAL_FG, Palette.TERMINAL_BG, Palette.CURSOR, Palette.ANSI,
            object : NativeEngine.SessionListener {
                // 在 native 线程上调用
                override fun onOutput() = view.requestFrame()
                override fun onExit(code: Int) = runOnUiThread { finish() }
            },
        )
        if (h == 0L) {
            Toast.makeText(this, "新引擎会话启动失败（详见 Logcat 的 antty-engine）", Toast.LENGTH_LONG).show()
            manager.closeEngineSession(launch.id)
            finish()
            return
        }
        handle = h
        // 行列数由渲染器拿到 Surface 后自己重新计算
        view.attach(h)
    }

    private fun newRasterizer(): GlyphRasterizer {
        val t = manager.settings.settings.value.terminal
        val regular = Fonts.terminal(this, manager.settings, t.font)
        val bold = if (t.font == Settings.FONT_BUILTIN) Fonts.monoBold(this) else Typeface.create(regular, Typeface.BOLD)
        return GlyphRasterizer(regular, bold, dp(t.fontSize).toFloat())
    }

    private fun applySystemBars() {
        val light = !Palette.DARK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (light) mask else 0, mask)
        } else {
            @Suppress("DEPRECATION")
            val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (window.decorView.systemUiVisibility and mask.inv()) or (if (light) mask else 0)
        }
    }

    /** 一次按键送进引擎。返回 false 表示引擎没处理。 */
    private fun send(keyCode: Int, meta: Int, down: Boolean, repeat: Boolean): Boolean {
        if (handle == 0L) return false
        val action = if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val e = KeyEvent(0, 0, action, keyCode, 0, meta)
        val noMods = meta and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK).inv()
        val text = plain(e.getUnicodeChar(noMods))
        val unshifted = plain(e.getUnicodeChar(0))
        return NativeEngine.sessionKey(handle, keyCode, meta, text, unshifted, down, repeat)
    }

    /** 死键（组合重音）当作没有字符。 */
    private fun plain(c: Int) = if ((c and KeyCharacterMap.COMBINING_ACCENT) != 0) 0 else c

    private fun withOneShot(meta: Int): Int =
        meta or (if (keyboard.consumeCtrl()) KeyEvent.META_CTRL_ON else 0) or (if (keyboard.consumeAlt()) KeyEvent.META_ALT_ON else 0)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN ||
            k == KeyEvent.KEYCODE_VOLUME_MUTE || k == KeyEvent.KEYCODE_POWER || k == KeyEvent.KEYCODE_HOME ||
            k == KeyEvent.KEYCODE_APP_SWITCH || k == KeyEvent.KEYCODE_MENU
        ) return super.dispatchKeyEvent(event)
        val down = event.action == KeyEvent.ACTION_DOWN
        val meta = if (down) withOneShot(event.metaState) else event.metaState
        if (send(k, meta, down, event.repeatCount > 0)) return true
        return super.dispatchKeyEvent(event)
    }

    private inner class KeyboardListener : AnttyKeyboard.Listener {
        override fun onKey(keyCode: Int, meta: Int) {
            // 每次点按只读一次 CTRL / ALT 的一次性状态
            val m = withOneShot(meta)
            send(keyCode, m, down = true, repeat = false)
            send(keyCode, m, down = false, repeat = false)
        }

        override fun onCopy() {
            Toast.makeText(this@EngineActivity, "选择复制还没做", Toast.LENGTH_SHORT).show()
        }

        override fun onPaste() {
            if (handle == 0L) return
            val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return
            val text = clip.getItemAt(0)?.coerceToText(this@EngineActivity)?.toString() ?: return
            val s = text.replace("\r\n", "\r").replace("\n", "\r")
            NativeEngine.sessionWrite(handle, s.toByteArray(Charsets.UTF_8))
        }

        override fun onCollapse() {
            keyboard.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        val h = handle
        handle = 0L
        if (h != 0L) {
            NativeEngine.sessionClose(h)
            manager.closeEngineSession(launch.id)
        }
        // 会话没起来也要放掉渲染线程和渲染器；会话要等渲染器放开它之后才能释放
        if (::view.isInitialized) view.release { if (h != 0L) NativeEngine.sessionFree(h) }
    }
}
