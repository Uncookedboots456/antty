package dev.antty

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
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
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.antty.bridge.ApprovalCenter
import dev.antty.sandbox.RootfsInstaller
import dev.antty.session.SessionManager
import dev.antty.settings.Settings
import dev.antty.settings.SettingsStore
import dev.antty.ui.AnttyKeyboard
import dev.antty.ui.Fonts
import dev.antty.ui.ApprovalCard
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp
import dev.antty.ui.rounded
import dev.antty.ui.settings.SettingsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * - 文字层（librime 中文、候选浮层、语音）还没做，按钮先占位。
 * - 设置（画布 08）：顶栏菜单打开。终端字体、字号、光标、键盘这些设置实时生效；
 *   换主题 / 改终端颜色时整个界面重建（[Palette.version] 变了就 recreate），重建后回到原来的会话。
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
    /** 建界面时的配色版本，和 [Palette.version] 不一样了就重建。 */
    private var paletteVersion = 0
    private var recreating = false
    private var started = false
    private var resumed = false
    /** 当前是否屏蔽系统输入法（设置里的 keyboard.blockSystemIme）。 */
    private var blockIme = true
    /** 已经作用到终端上的终端设置，设置变化时只改变了的那几项。 */
    private var appliedTerminal: Settings.Terminal? = null
    /** 环境装好、会话接上之后才为 true。 */
    private var envReady = false
    /** 收到「在终端里打开配置文件」但环境还没装好：装好后再开。 */
    private var openConfigPending = false
    /** 界面重建前显示的会话，接上会话时优先回到它。 */
    private var restoreSessionId: String? = null
    /** 最近一次点在终端上的位置，「复制」键从这里开始选择。 */
    private var lastTap: Pair<Float, Float>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = SessionManager.get(this)
        val settings = manager.settings.settings.value
        // SessionManager 在后台协程里更新配色，这里先按最新的设置同步一次（相同时什么也不做）
        Palette.apply(settings.appearance)
        paletteVersion = Palette.version
        applyTerminalColors()

        // 默认屏蔽系统输入法（画布 05 屏）：窗口不接系统输入法，聚焦终端也不会弹出系统键盘。设置里可以关掉
        blockIme = settings.keyboard.blockSystemIme
        if (blockIme) window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)

        setContentView(buildLayout())
        applySystemBars()
        // 字号、字体、光标（要在状态行建好之后：会刷新尺寸标签）
        applyTerminalSettings(settings.terminal)
        keyboard.haptics = settings.keyboard.haptics
        // 首次打开按设置决定键盘展开与否；界面重建时保持原样
        if (savedInstanceState?.getBoolean(STATE_KEYBOARD) ?: settings.keyboard.showOnStart) setKeyboard(true)
        restoreSessionId = savedInstanceState?.getString(STATE_SESSION)
        // 重建时 getIntent 还是原来那个，只在第一次创建时看它；没做完的「打开配置文件」从存档里接着做
        if (savedInstanceState == null) handleIntent(intent)
        else openConfigPending = savedInstanceState.getBoolean(STATE_OPEN_CONFIG)

        // 审批通知要通知权限（Android 13 起要运行时申请）；不给也能用，只是人不在 App 里时收不到提醒。
        // 只在第一次创建时问：换主题的 recreate 不再弹
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        ui.launch { prepareAndAttach() }
        ui.launch { manager.settings.settings.collect { applySettings(it) } }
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
        addView(iconButton(Icon.Kind.MENU, "设置") { startActivity(Intent(context, SettingsActivity::class.java)) },
            LinearLayout.LayoutParams(dp(44), dp(44)))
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
        // 终端字号用 dp，不跟系统字体缩放走（否则一行只剩三十几列）；双指缩放可调，会写回设置
        terminal = TerminalView(context, null).apply {
            setBackgroundColor(Palette.TERMINAL_BG)
            isFocusable = true
            isFocusableInTouchMode = true
            // 光标闪烁的设置要用到 client，先设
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

        card = ApprovalCard(context, { manager.settings.bridge.value.allowGlobal }) { id, d ->
            Log.i(TAG, "approval #$id -> $d")
            manager.approvals.decide(id, d)
        }.apply { visibility = View.GONE }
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
                textCursorDrawable = context.rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
            }
            background = context.rounded(Palette.BAR, 22f, Palette.ACCENT_FG)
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
            // 设置里关掉了「屏蔽系统输入法」时，终端本来就接系统输入法，不用加回去
            if (blockIme) window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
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
        envReady = true
        if (openConfigPending) {
            openConfig()
        } else {
            val sessions = manager.sessions
            show(sessions.firstOrNull { it.id == restoreSessionId } ?: sessions.firstOrNull() ?: manager.create(sessionClient))
        }
    }

    /** 设置页「在终端里编辑配置文件」：等环境装好后开一个新会话，用 $EDITOR（默认 vi）打开 settings.json。 */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != ACTION_OPEN_CONFIG) return
        // 处理过就清掉，同一个 intent 不再处理第二次
        intent.action = null
        // MainActivity 是导出的，别的 App 也能发这个 action：只认设置页在进程内先登记过的那一次。
        // 从最近任务里重新打开时系统会再给一次原来的 intent，那时许可已经用掉了，也不会再开
        if (!manager.consumeOpenConfig()) return
        openConfigPending = true
        if (envReady) openConfig()
    }

    private fun openConfig() {
        openConfigPending = false
        val entry = manager.create(sessionClient)
        show(entry)
        // shell 还没起来也没关系：写进去的字先排在队列里，shell 起来后照常读到
        entry.session.write("\${EDITOR:-vi} ${SettingsStore.ENV_CONFIG_PATH}\r")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        current?.let { outState.putString(STATE_SESSION, it.id) }
        outState.putBoolean(STATE_KEYBOARD, keyboard.visibility == View.VISIBLE)
        outState.putBoolean(STATE_OPEN_CONFIG, openConfigPending)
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

    /**
     * 会话标签（画布 01）。当前标签右边有 ×，任何标签长按也能关；关之前确认，
     * 因为会结束会话里正在跑的程序（包括 Agent），这个会话记住的授权也一起作废。
     */
    private fun refreshTabs() {
        tabs.removeAllViews()
        manager.sessions.forEachIndexed { i, entry ->
            val active = entry === current
            val n = i + 1
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(if (active) Palette.ACCENT_SOFT else Palette.BAR, 8f, if (active) Palette.ACCENT_FG else Palette.CHIP_BORDER)
                setPadding(dp(12), 0, if (active) dp(2) else dp(12), 0)
                contentDescription = "会话 $n，Linux${if (active) "，当前" else ""}。长按关闭"
                setOnClickListener { show(entry) }
                setOnLongClickListener { confirmClose(entry, n); true }
            }
            tab.addView(TextView(this).apply {
                text = "$n · Linux"
                textSize = 13f
                maxLines = 1
                setTextColor(if (active) Palette.TEXT else Palette.TEXT_DIM)
                if (active) setTypeface(typeface, Typeface.BOLD)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
            if (active) tab.addView(ImageButton(this).apply {
                setImageDrawable(Icon(Icon.Kind.CLOSE, Palette.TEXT_DIM, dp(16)))
                scaleType = android.widget.ImageView.ScaleType.CENTER
                background = rounded(0, 6f)
                contentDescription = "关闭会话 $n"
                setOnClickListener { confirmClose(entry, n) }
            }, LinearLayout.LayoutParams(dp(36), dp(40)))
            tabs.addView(tab, LinearLayout.LayoutParams(WRAP, dp(40)).apply { if (i > 0) marginStart = dp(6) })
        }
    }

    private fun confirmClose(entry: SessionManager.Entry, n: Int) {
        val dialog = android.app.Dialog(this, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        fun button(label: String, danger: Boolean, onClick: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            minHeight = dp(44)
            setTextColor(if (danger) Palette.ON_DANGER else Palette.TEXT)
            if (danger) setTypeface(typeface, Typeface.BOLD)
            background = if (danger) rounded(Palette.DANGER, 10f) else rounded(Palette.BAR, 10f, Palette.OUTLINE)
            setOnClickListener { dialog.dismiss(); onClick() }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Palette.BAR, 16f, Palette.BAR_BORDER)
            setPadding(dp(16), dp(16), dp(16), dp(12))
            addView(TextView(context).apply {
                text = "关闭会话 $n？"
                textSize = 16f
                setTextColor(Palette.TEXT)
                setTypeface(typeface, Typeface.BOLD)
                isAccessibilityHeading = true
            })
            addView(TextView(context).apply {
                text = "会话里正在运行的程序（包括 Agent）会被结束，这个会话记住的授权也一起作废。"
                textSize = 13f
                setTextColor(Palette.TEXT_DIM)
                setLineSpacing(0f, 1.3f)
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(button("取消", false) {}, LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(button("关闭", true) { closeSession(entry) }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(8) })
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(16) })
        }
        dialog.setContentView(android.widget.FrameLayout(this).apply {
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(content)
        })
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setDimAmount(0.5f)
        }
        dialog.show()
        dialog.window?.setLayout(minOf(resources.displayMetrics.widthPixels, dp(440)), WRAP)
    }

    /** 结束会话的进程；之后 Termux 回调 onSessionFinished，由那里清理并切到下一个会话（没有了就退出主屏）。 */
    private fun closeSession(entry: SessionManager.Entry) {
        if (entry.session.isRunning) entry.session.finishIfRunning()
        else sessionClient.onSessionFinished(entry.session)
    }

    private fun refreshSize() {
        val e = terminal.mEmulator
        sizeLabel.text = if (e != null) "${e.mColumns}×${e.mRows}" else ""
    }

    /**
     * 终端配色跟着主题走（设计稿 v0.4 默认 Tokyo Night 16 色，光标用强调色 Miku），已经包含配置文件里的逐项覆盖。
     * 配色一变整个界面就重建，重建时在这里把所有会话的颜色重置成新方案（程序用 OSC 改过的颜色也一起回到方案）。
     */
    private fun applyTerminalColors() {
        val hex = { c: Int -> String.format("#%06X", c and 0xFFFFFF) }
        TerminalColors.COLOR_SCHEME.updateWith(Properties().apply {
            Palette.ANSI.forEachIndexed { i, c -> setProperty("color$i", hex(c)) }
            setProperty("background", hex(Palette.TERMINAL_BG))
            setProperty("foreground", hex(Palette.TERMINAL_FG))
            setProperty("cursor", hex(Palette.CURSOR))
        })
        manager.sessions.forEach { it.session.emulator?.mColors?.reset() }
    }

    /** 状态栏 / 导航栏图标：深色主题用浅色图标，浅色主题用深色图标（insetsController 要在 setContentView 之后才有）。 */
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

    // ---------- 设置 ----------

    /** 设置变了（设置页、或者有人在终端里改了 settings.json）。 */
    private fun applySettings(s: Settings) {
        // 和 SessionManager 里的更新谁先谁后都一样，apply 相同的值什么也不做
        Palette.apply(s.appearance)
        if (checkPalette()) return
        applyTerminalSettings(s.terminal)
        applyKeyboardSettings(s.keyboard)
    }

    /**
     * 配色变了就重建整个界面（简单可靠：所有颜色都在建界面时读）。界面看不见时先不重建，
     * 回到前台（onResume）再比，免得在设置页里连换几个主题时后台白白重建几次。返回 true 表示要重建了。
     */
    private fun checkPalette(): Boolean {
        if (recreating) return true
        if (Palette.version == paletteVersion || !started) return false
        recreating = true
        recreate()
        return true
    }

    /**
     * 双指缩放中的字号（dp）。缩放时只改终端，停手 [PINCH_SAVE_MS] 后才在后台写一次设置，
     * 免得每一档都在主线程写文件；还没写进设置之前，设置里的旧字号不能把它改回去。
     */
    private var pinchDp: Int? = null
    private var pinchSave: Job? = null

    private fun savePinchLater() {
        pinchSave?.cancel()
        pinchSave = ui.launch {
            delay(PINCH_SAVE_MS)
            val n = pinchDp ?: return@launch
            // 配置文件正有格式错误（人在 vi 里改到一半）时不写：字号只在这次界面里生效，不覆盖人的文件
            if (manager.settings.error.value != null) return@launch
            withContext(Dispatchers.IO) { manager.settings.update { it.copy(terminal = it.terminal.copy(fontSize = n)) } }
            if (pinchDp == n) pinchDp = null
        }
    }

    /** 终端设置实时生效，不重建界面。回滚行数只对新会话生效（SessionManager.create 里读）。 */
    private fun applyTerminalSettings(t: Settings.Terminal) {
        val old = appliedTerminal
        appliedTerminal = t
        // 先设字号：渲染器在 setTextSize 里才创建，字体要在它之后设
        val px = dp(pinchDp ?: t.fontSize)
        if (old == null || px != fontPx) {
            fontPx = px
            terminal.setTextSize(px)
            refreshSize()
        }
        if (old == null || old.font != t.font) terminal.setTypeface(Fonts.terminal(this, manager.settings, t.font))
        if (old != null && old.cursorStyle != t.cursorStyle) {
            // 模拟器在 reset 时会来问 getTerminalCursorStyle，新会话不用单独处理；这里只管已经开着的会话
            manager.sessions.forEach { it.session.emulator?.setCursorStyle() }
            terminal.onScreenUpdated()
        }
        if (old == null || old.cursorBlink != t.cursorBlink) {
            // 照 termux-app：先设频率（0 = 不闪），再按前后台开关闪烁；不闪时光标常亮
            terminal.setTerminalCursorBlinkerRate(if (t.cursorBlink) CURSOR_BLINK_MS else 0)
            terminal.setTerminalCursorBlinkerState(resumed, true)
            terminal.invalidate()
        }
    }

    private fun applyKeyboardSettings(k: Settings.Keyboard) {
        keyboard.haptics = k.haptics
        if (k.blockSystemIme == blockIme) return
        blockIme = k.blockSystemIme
        // 「插一句」开着时窗口本来就放开了系统输入法，收起时按新设置处理
        if (composeBar.visibility == View.VISIBLE) return
        if (blockIme) {
            // 已经弹出来的系统键盘先收起，再恢复屏蔽
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(terminal.windowToken, 0)
            window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        }
    }

    /** 不屏蔽系统输入法时，点终端弹出系统键盘（内置键盘展开时不弹，免得两个键盘叠在一起）。 */
    private fun showSystemIme() {
        if (blockIme || keyboard.visibility == View.VISIBLE || composeBar.visibility == View.VISIBLE) return
        getSystemService(InputMethodManager::class.java).showSoftInput(terminal, 0)
    }

    // ---------- 键盘 ----------

    private fun setKeyboard(open: Boolean) {
        // 展开内置键盘时收起系统键盘（不屏蔽系统输入法时可能开着）
        if (open && !blockIme) getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(terminal.windowToken, 0)
        keyboard.visibility = if (open) View.VISIBLE else View.GONE
        bottomBar.visibility = if (open) View.GONE else View.VISIBLE
        collapse.visibility = if (open) View.VISIBLE else View.GONE
        terminal.requestFocus()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (composeBar.visibility == View.VISIBLE) setCompose(false)
        else if (keyboard.visibility == View.VISIBLE) setKeyboard(false)
        // 关了「关闭界面后继续运行」：返回就是退出（Android 12 起默认只是退到后台），onDestroy 里结束会话
        else if (!manager.settings.settings.value.session.keepRunning) finish()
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
        started = true
        manager.visible.value = true
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // 从设置页回来：主题在那边换过就重建
        Palette.apply(manager.settings.settings.value.appearance)
        if (checkPalette()) return
        // 照 termux-app：回到前台开始闪烁（设置里没开时频率是 0，这里只会让光标常亮）
        terminal.setTerminalCursorBlinkerState(true, true)
    }

    override fun onPause() {
        resumed = false
        terminal.setTerminalCursorBlinkerState(false, true)
        super.onPause()
    }

    override fun onStop() {
        started = false
        // 换主题的 recreate 中间也会走 onStop：这时不算离开主屏，否则待批准的请求会多推一条通知
        if (!isChangingConfigurations) manager.visible.value = false
        // 缩放后马上离开主屏：没来得及写的字号交给后台写掉
        pinchSave?.cancel()
        pinchDp?.let { n ->
            if (manager.settings.error.value == null) manager.scope.launch {
                manager.settings.update { it.copy(terminal = it.terminal.copy(fontSize = n)) }
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        ui.cancel()
        // 会话守护（画布 09）：关了「关闭界面后继续运行」时，真正退出主屏就结束所有会话。
        // 换主题的 recreate、配置变化不算 finishing，不会误杀
        if (isFinishing && !manager.settings.settings.value.session.keepRunning) manager.closeAll()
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
            if (isDestroyed) return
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
        /** 光标样式按设置（模拟器 reset 和 setCursorStyle() 时来问）。 */
        override fun getTerminalCursorStyle(): Int? = when (manager.settings.settings.value.terminal.cursorStyle) {
            // TODO(自绘光标，进行中)：AUTO / SOFT 暂时按块处理，等 TerminalCursor 做好后由它自己画
            Settings.CursorStyle.AUTO, Settings.CursorStyle.SOFT,
            Settings.CursorStyle.BLOCK -> TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
            Settings.CursorStyle.BAR -> TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR
            Settings.CursorStyle.UNDERLINE -> TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE
        }
        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "error", e) }
    }

    private inner class ViewClient : TerminalViewClient {
        /**
         * 双指缩放调字号，和 Termux 一样每次跨过 10% 改一档（±1dp），并写回设置。
         * 先在这里设好字号再写设置，设置变化回来时字号已经一样，不会再设一次。
         */
        override fun onScale(scale: Float): Float {
            if (scale in 0.9f..1.1f) return scale
            val now = pinchDp ?: manager.settings.settings.value.terminal.fontSize
            val next = (now + if (scale > 1f) 1 else -1).coerceIn(Settings.FONT_SIZE_MIN, Settings.FONT_SIZE_MAX)
            if (next != now) {
                pinchDp = next
                fontPx = dp(next)
                terminal.setTextSize(fontPx)
                refreshSize()
                savePinchLater()
            }
            return 1.0f
        }
        override fun onSingleTapUp(e: MotionEvent) {
            lastTap = e.x to e.y
            terminal.requestFocus()
            showSystemIme()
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
        override fun onEmulatorSet() {
            refreshSize()
            // 闪烁计时器绑在模拟器上，换了会话要重新开（照 termux-app）
            terminal.setTerminalCursorBlinkerState(resumed, true)
        }
        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "error", e) }
    }

    companion object {
        /** 设置页「在终端里编辑配置文件」：打开主屏，新开一个会话用编辑器打开 settings.json。 */
        const val ACTION_OPEN_CONFIG = "dev.antty.action.OPEN_CONFIG"

        private const val TAG = "antty"
        private const val PINCH_SAVE_MS = 500L
        private const val STATE_SESSION = "session"
        private const val STATE_KEYBOARD = "keyboard"
        private const val STATE_OPEN_CONFIG = "open_config"
        /** 光标闪烁间隔（毫秒），termux 允许 100..2000。 */
        private const val CURSOR_BLINK_MS = 600
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
