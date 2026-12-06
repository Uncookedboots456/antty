package dev.antty

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.antty.bridge.ApprovalCenter
import dev.antty.sandbox.RootfsInstaller
import dev.antty.session.SessionManager
import dev.antty.ui.AnttyKeyboard
import dev.antty.ui.Fonts
import dev.antty.ui.ApprovalCard
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp
import dev.antty.ui.rounded
import dev.antty.ui.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Properties

/**
 * 主屏（画布 01 / 01b）。
 *
 * - 围绕 Agent：键盘默认收起，输出区占满；有请求要批准时浮出卡片。
 * - 默认屏蔽系统输入法：窗口不和输入法交互，打字只走内置键盘（键盘层）和实体键盘。
 *   内置键盘只发按键事件，和蓝牙 / USB 键盘走同一条管线。
 * - 「插一句」暂时借用系统输入法（兼容方案）：只在这一行输入框里放开，结果插到终端光标处；
 *   终端本身始终屏蔽系统输入法。librime 文字层做好后换掉。
 * - 文字层（librime 中文、候选浮层、语音）、会话菜单都还没做，按钮先占位。
 */
class MainActivity : Activity() {

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var manager: SessionManager
    private lateinit var terminal: TerminalView
    private lateinit var installStatus: TextView
    private lateinit var tabs: LinearLayout
    private lateinit var envLabel: TextView
    private lateinit var sizeLabel: TextView
    private lateinit var collapse: ImageButton
    private lateinit var bottomBar: View
    private lateinit var composeBar: View
    private lateinit var compose: EditText
    private lateinit var keyboard: AnttyKeyboard
    private lateinit var card: ApprovalCard
    private val sessionClient = SessionClient()
    private var current: SessionManager.Entry? = null
    private var fontPx = 0
    /** 最近一次点在终端上的位置，「复制」键从这里开始选择。 */
    private var lastTap: Pair<Float, Float>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = SessionManager.get(this)
        applyTerminalColors()

        // 默认屏蔽系统输入法（画布 05 屏）：窗口不接系统输入法，聚焦终端也不会弹出系统键盘
        window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        setContentView(buildLayout())
        // 深色界面配浅色状态栏图标（insetsController 要在 setContentView 之后才有）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.setSystemBarsAppearance(
                0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
        }
        // 审批通知要通知权限（Android 13 起要运行时申请）；不给也能用，只是人不在 App 里时收不到提醒
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        ui.launch { prepareAndAttach() }
        ui.launch { manager.approvals.pending.collect { showApprovals(it) } }
        // 批准卡片上的倒计时
        ui.launch {
            while (isActive) {
                delay(1000)
                showApprovals(manager.approvals.pending.value)
            }
        }
    }

    // ---------- 布局 ----------

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.SCREEN)
        }
        // targetSdk 35 强制全面屏：自己让出状态栏、导航栏和挖孔
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                // 「插一句」用系统输入法时，底部让出输入法的高度
                val ime = insets.getInsets(WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime.bottom))
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }

        root.addView(topBar(), LinearLayout.LayoutParams(MATCH, dp(56)))
        root.addView(divider())
        root.addView(content(), LinearLayout.LayoutParams(MATCH, 0, 1f))
        root.addView(statusLine(), LinearLayout.LayoutParams(MATCH, WRAP))
        bottomBar = bottomBar()
        root.addView(divider())
        root.addView(bottomBar, LinearLayout.LayoutParams(MATCH, WRAP))
        composeBar = composeBar().apply { visibility = View.GONE }
        root.addView(composeBar, LinearLayout.LayoutParams(MATCH, WRAP))
        keyboard = AnttyKeyboard(this, KeyboardListener()).apply { visibility = View.GONE }
        root.addView(keyboard, LinearLayout.LayoutParams(MATCH, WRAP))
        return root
    }

    /** 顶栏：菜单、会话标签、新建会话（画布 01）。 */
    private fun topBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Palette.BAR)
        setPadding(dp(8), 0, dp(8), 0)
        addView(iconButton(Icon.Kind.MENU, "菜单") { notYet("会话菜单和设置") }, LinearLayout.LayoutParams(dp(44), dp(44)))
        tabs = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(tabs)
        }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(6); marginEnd = dp(6) })
        addView(iconButton(Icon.Kind.PLUS, "新建会话", dashed = true) { newSession() }, LinearLayout.LayoutParams(dp(44), dp(44)))
    }

    /** 输出区：深色终端，圆角，键盘收起时占满；批准卡片浮在它上面。 */
    private fun content(): View = FrameLayout(this).apply {
        val frame = FrameLayout(context).apply {
            background = context.rounded(Palette.TERMINAL_BG, 8f)
            clipToOutline = true
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        // 终端字号用 dp，不跟系统字体缩放走（否则一行只剩三十几列）；双指缩放可调
        fontPx = dp(11)
        terminal = TerminalView(context, null).apply {
            setBackgroundColor(Palette.TERMINAL_BG)
            setTextSize(fontPx)
            // 渲染器在 setTextSize 里才创建，字体要在它之后设
            setTypeface(Fonts.mono(context))
            isFocusable = true
            isFocusableInTouchMode = true
            setTerminalViewClient(ViewClient())
        }
        frame.addView(terminal, FrameLayout.LayoutParams(MATCH, MATCH))
        installStatus = TextView(context).apply {
            setTextColor(Palette.TERMINAL_FG)
            textSize = 13f
            gravity = Gravity.CENTER
            text = getString(R.string.installing)
        }
        frame.addView(installStatus, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(frame, FrameLayout.LayoutParams(MATCH, MATCH).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) })

        card = ApprovalCard(context) { id, d -> Log.i(TAG, "approval #$id -> $d"); manager.approvals.decide(id, d) }.apply { visibility = View.GONE }
        addView(card, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply { setMargins(dp(16), 0, dp(16), dp(16)) })
    }

    /** 状态行：环境 · 运行方式 · 桥接，右边是终端尺寸；键盘展开时多一个收起按钮。 */
    private fun statusLine(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), 0, dp(4), 0)
        envLabel = smallText().apply { text = "Alpine · proot · su 需批准 · adb 未接入" }
        sizeLabel = smallText()
        collapse = iconButton(Icon.Kind.CHEVRON_DOWN, "收起键盘") { setKeyboard(false) }.apply { visibility = View.GONE }
        addView(envLabel, LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(sizeLabel, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(8) })
        addView(collapse, LinearLayout.LayoutParams(dp(36), dp(28)))
        minimumHeight = dp(28)
    }

    /** 键盘收起时的底栏：插一句 / 语音 / 展开键盘（画布 01）。 */
    private fun bottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Palette.BAR)
        setPadding(dp(8), dp(10), dp(8), dp(16))
        addView(TextView(context).apply {
            text = "给 Agent 插一句…"
            textSize = 14f
            setTextColor(Palette.TEXT_DIM)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            background = context.rounded(Palette.BAR, 22f, Palette.OUTLINE)
            contentDescription = "给 Agent 插一句"
            setOnClickListener { setCompose(true) }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        addView(iconButton(Icon.Kind.MIC, "语音输入", outlined = true, round = true) { notYet("语音输入") },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
        addView(iconButton(Icon.Kind.KEYBOARD, "展开键盘", filled = true, round = true) { setKeyboard(true) },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
    }

    /**
     * 「插一句」输入行：暂时借用系统输入法（中文、语音输入都能用），点发送后把文字插到终端光标处，不自动回车。
     * 以后 librime 文字层做好，这一行改用内置的候选浮层。
     */
    private fun composeBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Palette.BAR)
        setPadding(dp(8), dp(10), dp(8), dp(10))
        compose = EditText(context).apply {
            hint = "给 Agent 插一句…"
            textSize = 14f
            setTextColor(Palette.TEXT)
            setHintTextColor(Palette.TEXT_DIM)
            highlightColor = Palette.ACCENT_SOFT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                textCursorDrawable = context.rounded(Palette.ACCENT, 0f).apply { setSize(dp(2), 0) }
            }
            background = context.rounded(Palette.BAR, 22f, Palette.ACCENT)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(44)
            maxLines = 4
            // 多行：输入法的回车是换行，发送用右边的按钮
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            // 点到别处（比如终端）就收起，终端恢复屏蔽系统输入法
            setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) setCompose(false) }
        }
        addView(compose, LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(iconButton(Icon.Kind.ARROW_UP, "插入到光标处", filled = true, round = true) { sendCompose() },
            LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
    }

    private fun setCompose(open: Boolean) {
        if (open == (composeBar.visibility == View.VISIBLE)) return
        val imm = getSystemService(InputMethodManager::class.java)
        if (open) {
            // 只在输入行打开期间放开系统输入法
            window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            bottomBar.visibility = View.GONE
            composeBar.visibility = View.VISIBLE
            compose.requestFocus()
            compose.post { imm.showSoftInput(compose, InputMethodManager.SHOW_IMPLICIT) }
        } else {
            imm.hideSoftInputFromWindow(compose.windowToken, 0)
            composeBar.visibility = View.GONE
            bottomBar.visibility = View.VISIBLE
            window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            terminal.requestFocus()
        }
    }

    /** 把输入行的文字插到光标处。多行走粘贴（程序开了括号粘贴模式时不会被当成逐行回车执行）。 */
    private fun sendCompose() {
        val text = compose.text.toString()
        if (text.isEmpty()) return
        val session = current?.session ?: return
        if ('\n' in text) terminal.mEmulator?.paste(text) else session.write(text)
        compose.text.clear()
        setCompose(false)
    }

    private fun iconButton(
        kind: Icon.Kind, label: String,
        dashed: Boolean = false, outlined: Boolean = false, filled: Boolean = false, round: Boolean = false,
        onClick: () -> Unit,
    ) = ImageButton(this).apply {
        setImageDrawable(Icon(kind, if (filled) Palette.ON_PRIMARY else Palette.TEXT, dp(22)))
        contentDescription = label
        scaleType = android.widget.ImageView.ScaleType.CENTER
        val radius = if (round) 22f else 8f
        background = when {
            filled -> context.rounded(Palette.PRIMARY, radius)
            dashed -> context.rounded(Palette.BAR, radius, Palette.OUTLINE, dashed = true)
            outlined -> context.rounded(Palette.BAR, radius, Palette.OUTLINE)
            else -> context.rounded(0, radius)
        }
        setOnClickListener { onClick() }
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(Palette.BAR_BORDER)
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(1.5f))
    }

    private fun smallText() = TextView(this).apply {
        textSize = 12f
        setTextColor(Palette.TEXT_DIM)
        maxLines = 1
    }

    // ---------- 会话 ----------

    private suspend fun prepareAndAttach() {
        val dirs = manager.dirs
        if (!dirs.nativeReady()) {
            installStatus.text = getString(R.string.unsupported_abi)
            return
        }
        val installer = RootfsInstaller(dirs)
        if (!installer.isInstalled()) {
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    installer.install({ assets.open(RootfsInstaller.ASSET_PATH) }) { n ->
                        ui.launch { installStatus.text = getString(R.string.installing) + " $n" }
                    }
                }.exceptionOrNull()
            }
            if (error != null) {
                Log.e(TAG, "rootfs install failed", error)
                installStatus.text = getString(R.string.install_failed, error.message ?: error.javaClass.simpleName)
                return
            }
        }
        installStatus.visibility = View.GONE
        // 界面被系统销毁又重建时，会话还在服务里跑：把回调换成新界面的
        manager.sessions.forEach { it.session.updateTerminalSessionClient(sessionClient) }
        show(manager.sessions.firstOrNull() ?: manager.create(sessionClient))
    }

    private fun newSession() {
        if (installStatus.visibility == View.VISIBLE) return
        show(manager.create(sessionClient))
    }

    private fun show(entry: SessionManager.Entry) {
        current = entry
        terminal.attachSession(entry.session)
        terminal.requestFocus()
        refreshTabs()
        refreshSize()
    }

    private fun refreshTabs() {
        tabs.removeAllViews()
        manager.sessions.forEachIndexed { i, entry ->
            val active = entry === current
            tabs.addView(TextView(this).apply {
                text = "${i + 1} · Linux"
                textSize = 13f
                maxLines = 1
                setTextColor(if (active) Palette.TEXT else Palette.TEXT_DIM)
                if (active) setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, dp(12), 0)
                background = rounded(if (active) Palette.ACCENT_SOFT else Palette.BAR, 8f, if (active) Palette.ACCENT else Palette.CHIP_BORDER)
                contentDescription = "会话 ${i + 1}，Linux${if (active) "，当前" else ""}"
                setOnClickListener { show(entry) }
            }, LinearLayout.LayoutParams(WRAP, dp(36)).apply { if (i > 0) marginStart = dp(6) })
        }
    }

    private fun refreshSize() {
        val e = terminal.mEmulator
        sizeLabel.text = if (e != null) "${e.mColumns}×${e.mRows}" else ""
    }

    /**
     * 终端配色取设计稿 v0.4：Tokyo Night 16 色，#16161e 底、#c0caf5 字，光标用强调色 Miku。
     * 外观设置（画布 04）做好后从配置文件读。
     */
    private fun applyTerminalColors() {
        val hex = { c: Int -> String.format("#%06X", c and 0xFFFFFF) }
        TerminalColors.COLOR_SCHEME.updateWith(Properties().apply {
            Palette.ANSI.forEachIndexed { i, c -> setProperty("color$i", hex(c)) }
            setProperty("background", hex(Palette.TERMINAL_BG))
            setProperty("foreground", hex(Palette.TERMINAL_FG))
            setProperty("cursor", hex(Palette.ACCENT))
        })
        manager.sessions.forEach { it.session.emulator?.mColors?.reset() }
    }

    // ---------- 键盘 ----------

    private fun setKeyboard(open: Boolean) {
        keyboard.visibility = if (open) View.VISIBLE else View.GONE
        bottomBar.visibility = if (open) View.GONE else View.VISIBLE
        collapse.visibility = if (open) View.VISIBLE else View.GONE
        terminal.requestFocus()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (composeBar.visibility == View.VISIBLE) setCompose(false)
        else if (keyboard.visibility == View.VISIBLE) setKeyboard(false)
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private inner class KeyboardListener : AnttyKeyboard.Listener {
        override fun onKey(keyCode: Int, meta: Int) {
            // 和实体键盘一样，作为按键事件交给终端
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                terminal.dispatchKeyEvent(KeyEvent(now, now, action, keyCode, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD))
            }
        }

        override fun onCopy() {
            if (terminal.isSelectingText) return // 选择模式下用浮出来的「复制」
            val (x, y) = lastTap ?: (terminal.width / 2f to terminal.height / 2f)
            val now = SystemClock.uptimeMillis()
            val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
            terminal.startTextSelectionMode(e)
            e.recycle()
        }

        override fun onPaste() {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return
            val text = clip.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: return
            terminal.mEmulator?.paste(text)
        }

        override fun onToggleLanguage() = notYet("中文输入（librime 文字层）")
    }

    // ---------- 审批 ----------

    private fun showApprovals(list: List<ApprovalCenter.Pending>) {
        val first = list.firstOrNull()
        if (first == null) {
            card.visibility = View.GONE
            return
        }
        card.bind(first, list.size, System.currentTimeMillis())
        card.visibility = View.VISIBLE
    }

    private fun notYet(what: String) = Toast.makeText(this, "$what 还没做", Toast.LENGTH_SHORT).show()

    // 主屏在前台时审批走卡片，不在前台时走通知（SessionManager 里的 ApprovalNotifier）
    override fun onStart() {
        super.onStart()
        manager.visible.value = true
    }

    override fun onStop() {
        manager.visible.value = false
        super.onStop()
    }

    override fun onDestroy() {
        ui.cancel()
        super.onDestroy()
    }

    // ---------- Termux 回调 ----------

    private inner class SessionClient : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            if (changedSession === current?.session) { terminal.onScreenUpdated(); refreshSize() }
        }
        override fun onTitleChanged(changedSession: TerminalSession) = Unit
        override fun onSessionFinished(finishedSession: TerminalSession) {
            manager.finished(finishedSession)
            val next = manager.sessions.firstOrNull()
            if (next == null) finish() else show(next)
        }
        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("antty", text))
        }
        override fun onPasteTextFromClipboard(session: TerminalSession) = KeyboardListener().onPaste()
        override fun onBell(session: TerminalSession) = Unit
        override fun onColorsChanged(session: TerminalSession) = Unit
        override fun onTerminalCursorStateChange(state: Boolean) = Unit
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "error", e) }
    }

    private inner class ViewClient : TerminalViewClient {
        /** 双指缩放调字号，和 Termux 一样每次跨过 10% 改一档。 */
        override fun onScale(scale: Float): Float {
            if (scale in 0.9f..1.1f) return scale
            fontPx = (fontPx + if (scale > 1f) 2 else -2).coerceIn(dp(6), dp(28))
            terminal.setTextSize(fontPx)
            refreshSize()
            return 1.0f
        }
        override fun onSingleTapUp(e: MotionEvent) {
            lastTap = e.x to e.y
            terminal.requestFocus()
        }
        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) = Unit
        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
        override fun onLongPress(event: MotionEvent): Boolean { lastTap = event.x to event.y; return false }
        // 屏幕键盘上亮着的 CTRL / ALT 作用于下一个键，实体键盘也一样
        override fun readControlKey(): Boolean = keyboard.consumeCtrl()
        override fun readAltKey(): Boolean = keyboard.consumeAlt()
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
        override fun onEmulatorSet() { refreshSize() }
        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "error", e) }
    }

    companion object {
        private const val TAG = "antty"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
