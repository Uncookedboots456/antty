package dev.antty

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.antty.bridge.ApprovalCenter
import dev.antty.engine.EngineView
import dev.antty.engine.GlyphRasterizer
import dev.antty.engine.NativeEngine
import dev.antty.engine.SelectionOverlay
import dev.antty.sandbox.EnvDirs
import dev.antty.sandbox.RootfsInstaller
import dev.antty.session.SessionManager
import dev.antty.settings.GridSize
import dev.antty.settings.Settings
import dev.antty.ui.AnttyKeyboard
import dev.antty.ui.Fonts
import dev.antty.ui.ApprovalCard
import dev.antty.ui.GlassScene
import dev.antty.ui.Icon
import dev.antty.ui.BtnStyle
import dev.antty.ui.LayoutMetrics
import dev.antty.ui.checkboxDrawable
import dev.antty.ui.styledButton
import dev.antty.ui.Palette
import dev.antty.ui.PlusMenu
import dev.antty.ui.SessionTab
import dev.antty.ui.SizeBar
import dev.antty.ui.SizePicker
import dev.antty.ui.SplashView
import dev.antty.ui.TerminalCursor
import dev.antty.ui.UiSpring
import dev.antty.ui.dp
import dev.antty.ui.rounded
import dev.antty.ui.surface
import dev.antty.ui.pageGround
import dev.antty.ui.glassPanel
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
 * 主屏（画布 01 / 01b，2026-12-08 打磨稿 01 / 01b / 01c / 01d / 01f）。
 *
 * - 围绕 Agent：键盘默认收起，输出区占满；有请求要批准时浮出卡片。
 * - 顶栏：会话标签是胶囊（ui/SessionTab），运行中图标光标闪、底边流光；长按露出 × 才能关。
 *   「+」点按新建默认环境，长按展开选单（ui/PlusMenu，画在铺满主屏的浮层里）。
 * - 状态行去掉了：列×行、固定大小、放大在 ui/SizeBar，捏合或点当前标签时浮出来。
 * - 默认屏蔽系统输入法：窗口不和输入法交互，打字只走内置键盘（键盘层）和实体键盘。
 *   内置键盘只发按键事件，和蓝牙 / USB 键盘走同一条管线。
 * - 「插一句」暂时借用系统输入法（兼容方案）：只在这一行输入框里放开，结果插到终端光标处；
 *   终端本身始终屏蔽系统输入法。librime 文字层做好后换掉。
 * - 文字层（librime 中文、候选浮层）还没做；语音交给外置输入法（「插一句」里用）。
 * - 设置（画布 08）：顶栏菜单打开。终端字体、字号、光标、键盘这些设置实时生效；
 *   换主题 / 改终端颜色时整个界面重建（[Palette.version] 变了就 recreate），重建后回到原来的会话。
 */
class MainActivity : Activity() {

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var manager: SessionManager
    private lateinit var terminal: TerminalView
    private lateinit var cursorView: TerminalCursor
    private lateinit var engineView: EngineView
    private lateinit var selectionOverlay: SelectionOverlay
    private lateinit var installStatus: TextView
    private lateinit var topBarView: View
    /** 没有会话时盖在输出区上的引导（新建会话、SSH、设置），关掉最后一个会话后留在主屏显示它。 */
    private lateinit var emptyView: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var tabScroller: HorizontalScrollView
    private lateinit var plusMenu: PlusMenu
    private lateinit var sizeBar: SizeBar
    private lateinit var contentArea: View
    /** 输出区外面的一层：输出区按它的高度铺满，但不超过 [termCap]（多出来的留成终端底色的空白） */
    private lateinit var contentSlot: CappedSlot
    private lateinit var bottomDivider: View
    private lateinit var bottomBar: View
    private lateinit var keyboardToggleBtn: ImageButton
    private lateinit var composeBar: View
    private lateinit var compose: EditText
    private lateinit var composeSpacer: View
    private lateinit var composeSwitch: FrameLayout
    private lateinit var composeSend: View
    private lateinit var imeIcon: android.widget.ImageView
    private lateinit var kbIcon: android.widget.ImageView
    private lateinit var imeGlyph: Icon
    private lateinit var kbGlyph: Icon
    private lateinit var switchShape: dev.antty.ui.CornerShape
    /** 「输入法」按钮的设置（收起时的样子） */
    private var imeButtonCfg = Settings.ImeButton()
    /** 系统输入法输入行展开着（收成按钮贴在内置键盘上方时不算） */
    private var composeOpen = false
    private val composeSpring = UiSpring { layoutCompose(it) }
    /** 输入行是从内置键盘的地球键打开的（发送后回到内置键盘；返回键、点别处收起时不回） */
    private var composeFromKeyboard = false
    /**
     * 输入行占着布局高度（终端让出它）。false 时叠在终端底部、不占高度：收成按钮时，以及和键盘互相切换的过程中——
     * 切换途中终端尺寸不动，只在两头各改一次（逐帧改行列数会让终端内容反复重排、闪）。
     */
    private var composeDocked = false
    /** 从内置键盘换到系统输入法：内置键盘先留着，等输入法升起来盖住它再一次换掉（见 [finishImeSwap]） */
    private var imeSwapPending = false
    /** 从系统输入法换回内置键盘：底边距立刻按没有输入法算，输入法降下去时露出已经铺好的内置键盘 */
    private var imeLeaving = false
    /** 输入法迟迟没开始升起（实体键盘、输入法出错）时不再等 */
    private val imeSwapTimeout = Runnable { if (!imeAnimating) finishImeSwap() }
    /** 换回内置键盘时输入行要滑过的距离（跟着输入法下降的进度走，见 onProgress）；0 = 没在跟 */
    private var composeFollowDy = 0f
    private lateinit var rootLayout: FrameLayout

    /** 界面主题是 Liquid Glass（建界面时定，换了就重建）。终端视图垫在整个窗口最底下，玻璃由它画。 */
    private var glassMode = false
    /** 现在真的有玻璃：当前会话用新引擎、终端看得见。否则各处退回实底。 */
    private var glassOn = false
    private var glassBare = false
    private val glassScene by lazy { GlassScene(resources.displayMetrics.density) }
    /** 有玻璃时要变透明的底：整块背景（视图 → 平时的颜色）和圆角底板（同） */
    private val glassGrounds = ArrayList<Pair<View, Int>>()
    private val glassFaces = ArrayList<Pair<android.graphics.drawable.GradientDrawable, Int>>()
    private lateinit var topActions: View
    private lateinit var windowLayer: FrameLayout
    private lateinit var terminalFrame: FrameLayout
    private lateinit var keyboard: AnttyKeyboard
    private lateinit var card: ApprovalCard
    /** 卡片外面的滚动层（键盘开着、卡片放不下时能滑），显示 / 隐藏跟着卡片。 */
    private lateinit var cardHost: ApprovalCard.Host
    /** 卡片正在滑下去（还看得见，但已经没有请求） */
    private var cardLeaving = false
    /** 当前窗口自适应尺寸（随旋转、折叠展开、分屏拖拽更新）。 */
    private var metrics = LayoutMetrics(412, 892)
    private var sysInsetLeft = 0
    private var sysInsetTop = 0
    private var sysInsetRight = 0
    private var sysInsetBottom = 0
    private var closeDialog: android.app.Dialog? = null

    /** 被别的对话框顶掉、或界面销毁时收起的对话框：不算用户取消（关闭监听是异步的，所以按对话框记） */
    private val quietDialogs = HashSet<android.app.Dialog>()

    /** 正在显示的 SSH 失败和它的对话框 */
    private var shownFailure: SessionManager.Entry? = null
    private var failureDialog: android.app.Dialog? = null

    /** 正在显示的主机公钥确认和它的对话框 */
    private var shownHostKey: SessionManager.HostKeyRequest? = null
    private var hostKeyDialog: android.app.Dialog? = null
    private val sessionClient = SessionClient()
    private var current: SessionManager.Entry? = null
    private var fontPx = 0
    /** 建界面时的配色版本，和 [Palette.version] 不一样了就重建。 */
    private var paletteVersion = 0
    /** 建界面时的界面语言；变了就重建（API 33 以下系统不会替我们重建）。 */
    private var localeTag = ""
    private var recreating = false
    private var started = false
    private var resumed = false
    /** 当前是否屏蔽系统输入法（设置里的 keyboard.blockSystemIme）。 */
    private var blockIme = true
    /** 当前是否连接了外置实体键盘（键盘布局自动切换与软键盘抑制用）。 */
    private var hasHardwareKeyboard = false
    /** 死键组合状态（如重音符 ^ + e -> ê），跨会话切换或 Esc/退格时清零。 */
    private var deadAccent = 0
    /** 把 CapsLock 映射为 Ctrl 时，记录物理 CapsLock 是否按住。 */
    private var remappedCtrlDown = false
    /** 已经被快捷键或弹层返回焦点消费的按下键码，抬起时一并吞掉避免向终端漏出孤立 ACTION_UP。 */
    private val swallowedDownKeys = HashSet<Int>()
    /** 经典引擎最近一次按下的是否为单独修饰键，防止单独按物理修饰键误消耗软键盘 CTRL/ALT。 */
    private var lastClassicKeyIsMod = false
    /** 系统输入法动画期间暂不改变窗口底边距，动画结束后再统一触发终端重算行列。 */
    private var imeAnimating = false
    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = syncPhysicalKeyboardMode(fromAttachChange = true)
        override fun onInputDeviceRemoved(deviceId: Int) = syncPhysicalKeyboardMode(fromAttachChange = true)
        override fun onInputDeviceChanged(deviceId: Int) = syncPhysicalKeyboardMode(fromAttachChange = true)
    }
    /** 已经作用到终端上的终端设置，设置变化时只改变了的那几项。 */
    private var appliedTerminal: Settings.Terminal? = null
    /** 环境装好、会话接上之后才为 true。 */
    private var envReady = false
    /** 正在重置环境（关会话、重新解压）。 */
    private var resetting = false
    /** 设置页要求在新会话里跑的命令（打开配置文件、环境修复），环境还没装好时先记着，装好后再开。 */
    private var pendingCommand: String? = null
    /** 界面重建前显示的会话，接上会话时优先回到它。 */
    private var restoreSessionId: String? = null
    /** 主屏正显示「没有会话」的引导（界面重建时保留）。 */
    private var showingEmpty = false
    /** 最近一次点在终端上的位置，「复制」键从这里开始选择。 */
    private var lastTap: Pair<Float, Float>? = null
    /** 会话 id → 顶栏标签。会话增减时只增删对应的标签，不整排重建。 */
    private val tabViews = LinkedHashMap<String, SessionTab>()
    /** 新引擎输出通知到主线程的去重标记，避免高频输出时刷屏 post。 */
    private val outputQueued = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** 本次主屏实例绑到新引擎会话上的回调，销毁时只清理自己绑的。 */
    private val boundEngineEntries = java.util.IdentityHashMap<SessionManager.Entry, Pair<() -> Unit, (Int) -> Unit>>()
    /** 「运行中」动画的帧回调是否已经排上。 */
    private var tickerPosted = false
    /** 上次冷启动留下的异常（崩溃或未正常完成），首次进入 onResume 时提示一次。 */
    private var startupIssue: dev.antty.diag.Diagnostics.Issue? = null
    private var startupIssueShown = false
    private val exportDiagRequest = 109

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(dev.antty.ui.AppLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            startupIssue = dev.antty.diag.Diagnostics.pendingIssue(this)
            dev.antty.diag.Diagnostics.markBootStarted(this)
        }
        manager = SessionManager.get(this)
        metrics = LayoutMetrics.from(this)
        val settings = manager.settings.settings.value
        // SessionManager 在后台协程里更新配色，这里先按最新的设置同步一次（相同时什么也不做）
        Palette.apply(settings.appearance)
        paletteVersion = Palette.version
        localeTag = dev.antty.ui.AppLocale.effectiveTag(this)
        applyTerminalColors()

        // 默认屏蔽系统输入法（画布 05 屏）：窗口不接系统输入法，聚焦终端也不会弹出系统键盘。设置里可以关掉
        blockIme = settings.keyboard.blockSystemIme
        if (blockIme) window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        // Android 11–14 也和 15 起的强制全面屏一样，由主屏自己让出系统栏和系统输入法（buildLayout 里的 insets 监听）。
        // 否则这些版本上系统替我们缩窗口，主屏收不到输入法的高度和升降动画，和内置键盘互相切换时没法跟它同步
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            @Suppress("DEPRECATION")
            window.statusBarColor = 0
            @Suppress("DEPRECATION")
            window.navigationBarColor = 0
        }

        glassMode = Palette.GLASS
        if (savedInstanceState == null) dev.antty.ui.SnowView.pending = true
        // 主屏的窗口背景是给系统启动画面用的（splash_window），自己的界面建好后换回页面底色
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Palette.SCREEN))
        setContentView(buildLayout())
        if (savedInstanceState == null) startSplash()
        // 首帧投递到窗口后清除启动标记；如果前面卡死/崩溃，下次冷启动能识别并提示导出报告
        window.decorView.post { if (!isFinishing && !isDestroyed) dev.antty.diag.Diagnostics.markBootCompleted(this) }
        applySystemBars()
        engineView.setSelectionColor(Palette.ACCENT)
        engineView.allowSystemIme = !blockIme
        // 字号、字体、光标
        applyTerminalSettings(settings.terminal)
        keyboard.haptics = settings.keyboard.haptics
        keyboard.keyPreview = settings.keyboard.keyPreview
        getSystemService(InputManager::class.java)?.registerInputDeviceListener(inputDeviceListener, null)
        hasHardwareKeyboard = detectHardwareKeyboard()
        syncPhysicalKeyboardMode(fromAttachChange = false)
        // 首次打开按设置决定键盘展开与否；界面重建时保持原样
        if (savedInstanceState?.getBoolean(STATE_KEYBOARD) ?: settings.keyboard.showOnStart) setKeyboard(true)
        restoreSessionId = savedInstanceState?.getString(STATE_SESSION)
        showingEmpty = savedInstanceState?.getBoolean(STATE_EMPTY) ?: false
        // 重建时 getIntent 还是原来那个，只在第一次创建时看它；没做完的「打开配置文件」从存档里接着做
        if (savedInstanceState == null) handleIntent(intent)
        else pendingCommand = savedInstanceState.getString(STATE_PENDING_COMMAND)

        // 审批通知要通知权限（Android 13 起要运行时申请）；不给也能用，只是人不在 App 里时收不到提醒。
        // 只在第一次创建时问：换主题的 recreate 不再弹
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        ui.launch { prepareAndAttach() }
        ui.launch { manager.settings.settings.collect { applySettings(it) } }
        ui.launch { manager.settings.imageVersion.collect { applyTerminalImage(manager.settings.settings.value.appearance.terminalImage) } }
        ui.launch { manager.approvals.pending.collect { showApprovals(it) } }
        ui.launch { manager.hostKeyRequests.collect { syncHostKeys(it) } }
        // 环境检查发现问题：这次启动提醒一次
        ui.launch {
            manager.envCheck.collect { c ->
                // 只有残留文件不提醒（不影响使用），设置里照样列出来
                if (c is SessionManager.EnvCheck.Done && c.report.damagedEnv && !c.report.busy &&
                    manager.envIssueNotified.compareAndSet(false, true)
                ) {
                    Toast.makeText(this@MainActivity, getString(R.string.main_toast_env_damaged), Toast.LENGTH_LONG).show()
                }
            }
        }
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
        // 外层 FrameLayout：下面是主屏的一列，上面是「+」和它的选单（要盖住顶栏和输出区）。
        // 按下时先看要不要收回露出的 ×（点到别处就收）
        val root = object : FrameLayout(this) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) collapseRevealedTabs(ev)
                return super.dispatchTouchEvent(ev)
            }

            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                // 内置键盘下面的导航栏那一条：玻璃模式下外层是透明的，单独补上底色
                if (glassOn && keyboard.visibility == View.VISIBLE && paddingBottom > 0) {
                    canvas.save()
                    canvas.clipRect(0, height - paddingBottom, width, height)
                    canvas.drawColor(Palette.SCREEN)
                    canvas.restore()
                }
                super.dispatchDraw(canvas)
            }
        }.apply { setBackgroundColor(Palette.SCREEN) }
        rootLayout = root
        glassGrounds += root to Palette.SCREEN
        // targetSdk 35 强制全面屏：自己让出状态栏、导航栏和挖孔（外层的内边距对主屏和浮层都生效）
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                sysInsetLeft = b.left; sysInsetTop = b.top; sysInsetRight = b.right; sysInsetBottom = b.bottom
                // 「插一句」用系统输入法时，底部让出输入法的高度；动画过程中不改行列数，动画结束再统一改。
                // 换回内置键盘时输入法还在降，底部已经按没有输入法算（内置键盘铺在它下面）
                val imeShown = insets.isVisible(WindowInsets.Type.ime())
                if (imeLeaving && !imeShown && !imeAnimating) imeLeaving = false
                if (imeLeaving) {
                    v.setPadding(b.left, b.top, b.right, b.bottom)
                } else if (!imeAnimating) {
                    val ime = insets.getInsets(WindowInsets.Type.ime())
                    v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime.bottom))
                } else {
                    v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, v.paddingBottom))
                }
            } else {
                @Suppress("DEPRECATION")
                val l = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                val t = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val r = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                val bt = insets.systemWindowInsetBottom
                sysInsetLeft = l; sysInsetTop = t; sysInsetRight = r; sysInsetBottom = bt
                v.setPadding(l, t, r, bt)
            }
            insets
        }
        // 分屏拖拽、旋转、折叠屏展开时刷新批准卡片限宽与矮屏键盘高度（忽略系统输入法弹起造成的高度变化）
        root.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            val usableW = (right - left) - sysInsetLeft - sysInsetRight
            val usableH = (bottom - top) - sysInsetTop - sysInsetBottom
            if (usableW > 0 && usableH > 0) {
                val next = LayoutMetrics.from(this, usableW, usableH)
                if (kotlin.math.abs(next.widthDp - metrics.widthDp) >= 2 || kotlin.math.abs(next.heightDp - metrics.heightDp) >= 2) {
                    v.post { if (!isDestroyed) applyWindowMetrics(next) }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimation) {
                    if ((animation.typeMask and WindowInsets.Type.ime()) != 0) imeAnimating = true
                }

                override fun onProgress(insets: WindowInsets, runningAnimations: MutableList<WindowInsetsAnimation>): WindowInsets {
                    val a = runningAnimations.firstOrNull { (it.typeMask and WindowInsets.Type.ime()) != 0 } ?: return insets
                    // 内置键盘露在输入法上面的那一截：输入法升起时淡出，降下时淡入
                    if (imeSwapPending) keyboard.alpha = 1f - a.interpolatedFraction
                    else if (imeLeaving) {
                        keyboard.alpha = a.interpolatedFraction
                        // 输入行跟着输入法下降的进度滑回内置键盘上方
                        if (composeFollowDy != 0f) composeBar.translationY = composeFollowDy * (1f - a.interpolatedFraction)
                    }
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimation) {
                    if ((animation.typeMask and WindowInsets.Type.ime()) != 0) {
                        imeAnimating = false
                        keyboard.alpha = 1f
                        if (composeFollowDy != 0f) {
                            composeFollowDy = 0f
                            composeBar.translationY = 0f
                        }
                        // 和下面的边距改动在同一次布局里生效：终端只改一次尺寸
                        if (imeSwapPending) finishImeSwap()
                        root.requestApplyInsets()
                    }
                }
            })
        }

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // 界面 v1.0：顶栏、底栏和页面同一个底色，靠终端的深色分开，不画分隔线
        topBarView = topBar()
        column.addView(topBarView, LinearLayout.LayoutParams(MATCH, dp(52)))
        contentArea = content()
        contentSlot = CappedSlot(this).apply {
            setBackgroundColor(Palette.TERMINAL_BG)
            addView(contentArea, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        glassGrounds += contentSlot to Palette.TERMINAL_BG
        column.addView(contentSlot, LinearLayout.LayoutParams(MATCH, 0, 1f))
        bottomBar = bottomBar()
        // 留着这个占位（键盘展开时和底栏一起藏），高 0 不显示
        bottomDivider = View(this)
        column.addView(bottomDivider, LinearLayout.LayoutParams(MATCH, 0))
        column.addView(bottomBar, LinearLayout.LayoutParams(MATCH, WRAP))
        composeBar = composeBar().apply { visibility = View.GONE }
        column.addView(composeBar, LinearLayout.LayoutParams(MATCH, WRAP))
        keyboard = AnttyKeyboard(this, KeyboardListener()).apply {
            visibility = View.GONE
            applyMetrics(metrics)
        }
        column.addView(keyboard, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))
        if (dev.antty.ui.SnowView.wanted(manager.settings.settings.value.appearance.holidaySnow)) {
            snow = dev.antty.ui.SnowView(this, manager.settings.settings.value.appearance.snowStyle).also { root.addView(it, FrameLayout.LayoutParams(MATCH, MATCH)) }
        }

        // 「+」：选单展开时盖住下面，所以和选单一起放在浮层里，顶栏里只留同样大的空位（见 topBar）
        plusMenu = PlusMenu(this,
            envs = {
                val def = manager.defaultEnv().id
                manager.envs.list().sortedBy { if (it.id == def) 0 else 1 }.map { it.id to it.name }
            },
            onNew = { id -> newSession(id) },
            sshHosts = { manager.ssh.hosts().map { it.id to it.name } },
            onSshHost = { id -> connectSsh(id) },
            onSsh = { openSshSettings() },
            end = if (glassMode) GLASS_BAR_PAD + 46 else PlusMenu.END,
            smallRadius = if (glassMode) GlassScene.RADIUS_BAR.toInt() else 12).apply {
            onCollapsed = { restoreTerminalFocus() }
        }
        root.addView(plusMenu, FrameLayout.LayoutParams(MATCH, MATCH))
        // 读屏顺序：标签 → + → 输出区（浮层在视图树最后，不排的话 + 会被读到最后）
        plusMenu.plus.id = View.generateViewId()
        plusMenu.plus.accessibilityTraversalAfter = tabScroller.id
        contentArea.accessibilityTraversalAfter = plusMenu.plus.id
        if (!glassMode) {
            root.viewTreeObserver.addOnPreDrawListener { syncTerminalImage(); true }
            return root
        }
        // 玻璃模式：终端视图铺满窗口垫在最底下，主屏的一切（透明底）叠在上面
        return FrameLayout(this).apply {
            windowLayer = this
            // 有终端时被它盖住；没有会话的引导页直接露出来
            background = pageGround()
            addView(engineView, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(root, FrameLayout.LayoutParams(MATCH, MATCH))
            // 布局完就先告诉渲染器终端在哪一块，赶在表面建好之前，免得先按整个窗口算一次行列
            viewTreeObserver.addOnGlobalLayoutListener { syncContentRect() }
            viewTreeObserver.addOnPreDrawListener { syncGlass(); syncTerminalImage(); true }
        }
    }

    // ---------- 开屏 ----------

    /** 正在演的开屏动画，演完就是 null */
    private var splash: SplashView? = null
    /** 等终端准备好（提示符出来、光标停住） */
    private var splashWait: Job? = null

    /** 只在进程真的刚启动、从桌面进来时演；有请求等批准、从通知进来、界面重建都不演 */
    private fun startSplash() {
        val fresh = !SplashView.played && manager.sessions.isEmpty() && manager.approvals.pending.value.isEmpty() &&
            (intent?.action == null || intent.action == Intent.ACTION_MAIN)
        SplashView.played = true
        val system = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        if (fresh) {
            val view = SplashView(this, Fonts.mono(this), system)
            splash = view
            view.onTouch = { skipSplash() }
            view.onReveal = { p -> splashChrome(p) }
            view.onLand = { hideCursors(false) }
            view.onEnd = { removeSplash() }
            // 盖住整个窗口（含状态栏、导航栏）
            (window.decorView as ViewGroup).addView(view, ViewGroup.LayoutParams(MATCH, MATCH))
            hideCursors(true)
            splashChrome(0f)
            // 系统没走开屏（有的 ROM、有的启动方式）时自己亮起来
            if (system) view.postDelayed({ view.brighten() }, 600)
        }
        if (system) splashScreen.setOnExitAnimationListener { sys ->
            val icon = sys.iconView
            val mine = splash
            if (mine != null) {
                if (icon != null && icon.width > 0) {
                    val at = IntArray(2)
                    val base = IntArray(2)
                    icon.getLocationInWindow(at)
                    mine.getLocationInWindow(base)
                    mine.takeOver(at[0] - base[0] + icon.width / 2f, at[1] - base[1] + icon.height / 2f, icon.width.toFloat())
                } else mine.brighten()
                sys.remove()
                applySystemBars()
            } else sys.animate().alpha(0f).setDuration(120).withEndAction { sys.remove(); applySystemBars() }.start()
        }
    }

    private fun hideCursors(hidden: Boolean) {
        engineView.hideCursor(hidden)
        cursorView.hidden = hidden
        if (!hidden) engineView.poke()
    }

    /** 顶栏从上、底栏从下就位，[p] 0..1 */
    private fun splashChrome(p: Float) {
        val dy = dp(14) * (1 - p)
        topBarView.translationY = -dy
        plusMenu.translationY = -dy
        bottomBar.translationY = dy
        val dark = p < .5f
        if (dark != splashBars) {
            splashBars = dark
            applySystemBars()
        }
    }

    /** 遮罩还盖着上半边：状态栏图标用浅色 */
    private var splashBars = false

    /** 会话接上了：等提示符出来、光标停住，再让标志飞过去。太久没有动静就直接淡出 */
    private fun watchPrompt() {
        val view = splash ?: return
        splashWait?.cancel()
        splashWait = ui.launch {
            val began = SystemClock.uptimeMillis()
            var before: FloatArray? = null
            while (splash === view && !view.finishing) {
                val now = readCursor().takeIf { view.active }
                val waited = SystemClock.uptimeMillis() - began
                // 停在第一列多半是提示符还没打印出来；有的提示符就停在第一列，多等一会儿也认
                if (now != null && now.contentEquals(before) && (now[0] > firstColumn() || waited > 1500)) {
                    landSplash(view, now)
                    return@launch
                }
                // 会话没了（显示引导页），或者等太久
                if (current == null || waited > SPLASH_LIMIT_MS) return@launch view.fadeOut()
                before = now
                delay(40)
            }
        }
    }

    /** 光标左边超过它，就不在第一列 */
    private fun firstColumn(): Float =
        if (current?.isNewEngine == true) engineView.contentX + engineView.originX + engineView.stepX * .5f else 1f

    private suspend fun readCursor(): FloatArray? {
        if (current?.isNewEngine != true) return cursorView.look()
        return kotlinx.coroutines.suspendCancellableCoroutine { c -> engineView.readCursor { if (c.isActive) c.resumeWith(Result.success(it)) } }
    }

    private fun landSplash(view: SplashView, c: FloatArray) {
        val from: View = if (current?.isNewEngine == true) engineView else cursorView
        val at = IntArray(2)
        val base = IntArray(2)
        from.getLocationInWindow(at)
        view.getLocationInWindow(base)
        val x = at[0] - base[0] + c[0]
        val y = at[1] - base[1] + c[1]
        val color = android.graphics.Color.argb((c[7] * 255).toInt(), c[4].toInt(), c[5].toInt(), c[6].toInt())
        val cell = if (current?.isNewEngine == true) engineView.stepX else maxOf(c[2], c[3] / 2)
        view.landOn(android.graphics.RectF(x, y, x + c[2], y + c[3]), color, dev.antty.ui.TerminalCursor.cornerRadius(cell, c[2], c[3]))
    }

    /** 敲了键、点了屏幕、有请求要批准：不演了，马上露出终端。还在装环境时没有终端可看，不理 */
    private fun skipSplash() {
        if (splash != null && envReady) removeSplash()
    }

    private fun removeSplash() {
        val view = splash ?: return
        splash = null
        splashWait?.cancel()
        (view.parent as? ViewGroup)?.removeView(view)
        splashChrome(1f)
        hideCursors(false)
    }

    // ---------- 圣诞飘雪 ----------

    /** 正在飘的雪 */
    private var snow: dev.antty.ui.SnowView? = null

    /** 敲了一个键、输入行里打了字：默认从第一个字符起就不下了 */
    private fun inputStarted() {
        skipSplash()
        if (snow != null && manager.settings.settings.value.appearance.snowStopsOnInput) endSnow()
    }

    private fun endSnow() {
        dev.antty.ui.SnowView.pending = false
        val s = snow ?: return
        snow = null
        s.end { rootLayout.removeView(s) }
    }

    // ---------- 终端背景图 ----------

    /** 现在的图；null = 没有（关着，或者还在后台读） */
    private var image: dev.antty.ui.TerminalImage.Loaded? = null
    private var imageCfg = Settings.TerminalImage()
    /** 读的是哪一份：换图、改模糊才重新读 */
    private var imageKey: Pair<Int, Int>? = null
    private var imageJob: Job? = null
    /** 图底下玻璃至少掺多少底色，见 [dev.antty.ui.TerminalImage.veilFor] */
    private var imageVeil = 0f
    /** 经典引擎的终端、和新引擎四周留白处的图；玻璃模式下新引擎铺满窗口，用不着它 */
    private val imageBg by lazy { dev.antty.ui.TerminalImageDrawable(Palette.TERMINAL_BG) { v, _, out ->
        imageFrame(out)
        v.getLocationInWindow(imageLoc)
        out.offset(-imageLoc[0].toFloat(), -imageLoc[1].toFloat())
    } }
    private val imageRect = android.graphics.RectF()
    private val imageLoc = IntArray(2)

    private fun applyTerminalImage(cfg: Settings.TerminalImage) {
        imageCfg = cfg
        val key = (manager.settings.imageVersion.value to cfg.blur).takeIf { cfg.enabled }
        if (key != imageKey) {
            imageKey = key
            imageJob?.cancel()
            if (key == null) {
                image = null
                dev.antty.ui.TerminalImage.forget()
            } else dev.antty.ui.TerminalImage.cached(manager.settings.imageFile, cfg.blur)?.let { image = it } ?: run {
                imageJob = ui.launch {
                    val loaded = withContext(Dispatchers.IO) { dev.antty.ui.TerminalImage.load(manager.settings.imageFile, cfg.blur) }
                    image = loaded
                    refreshImageLook()
                }
            }
        }
        refreshImageLook()
    }

    private fun refreshImageLook() {
        val img = image
        imageVeil = if (img == null) 0f else dev.antty.ui.TerminalImage.veilFor(GlassScene.VEIL_BAR, img.extreme(Palette.DARK),
            imageCfg.opacity / 100f, Palette.TERMINAL_BG, GlassScene.VEIL, listOf(Palette.TEXT, Palette.TEXT_DIM))
        rootLayout.invalidate()
    }

    /** 图按哪个框来铺（窗口坐标）：玻璃铺满窗口时是整个窗口，否则是键盘收起时终端的那一块。键盘弹出时框不变，图就不动。 */
    private fun imageFrame(out: android.graphics.RectF) {
        val root = rootLayout.rootView
        if (glassOn) return out.set(0f, 0f, root.width.toFloat(), root.height.toFloat())
        contentSlot.getLocationInWindow(imageLoc)
        out.set(imageLoc[0].toFloat(), imageLoc[1].toFloat(), (imageLoc[0] + contentSlot.width).toFloat(),
            imageLoc[1] + maxOf(restingSlotHeight(), 1).toFloat())
    }

    /** 键盘收起时输出区有多高 */
    private fun restingSlotHeight(): Int {
        contentSlot.getLocationInWindow(slotLoc)
        val bar = if (bottomBar.height > 0) bottomBar.height else dp(64)
        return rootLayout.rootView.height - navInset() - bar - slotLoc[1]
    }
    private val slotLoc = IntArray(2)

    private fun navInset(): Int {
        val i = rootLayout.rootWindowInsets ?: return 0
        return if (Build.VERSION.SDK_INT >= 30) i.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            else @Suppress("DEPRECATION") i.stableInsetBottom
    }

    /** 每次界面重画前：图该画在哪一层、什么位置（没变就什么也不做）。引导页和安装提示上不铺图。 */
    private fun syncTerminalImage() {
        val img = image?.bitmap?.takeIf { emptyView.visibility != View.VISIBLE && installStatus.visibility != View.VISIBLE }
        if (img != null && current?.isNewEngine == true) {
            imageFrame(imageRect)
            val p = dev.antty.ui.TerminalImage.place(imageCfg.fit, img.width, img.height, imageRect.width(), imageRect.height())
            engineView.getLocationInWindow(imageLoc)
            engineView.setWallpaper(img, floatArrayOf(imageRect.left + p[0] - imageLoc[0], imageRect.top + p[1] - imageLoc[1], p[2], p[3], imageCfg.opacity / 100f))
        } else if (image == null) engineView.setWallpaper(null, null)

        val inView = img != null && !glassOn
        if (inView) {
            if (imageBg.image !== img) imageBg.image = img
            if (imageBg.fit != imageCfg.fit) imageBg.fit = imageCfg.fit
            if (imageBg.percent != imageCfg.opacity) imageBg.percent = imageCfg.opacity
        }
        if (inView != (terminalFrame.background === imageBg)) {
            if (inView) terminalFrame.background = imageBg
            else terminalFrame.setBackgroundColor(if (glassOn || glassBare) 0 else frameColor())
            terminal.setBackgroundColor(if (inView) 0 else Palette.TERMINAL_BG)
        }
    }

    // ---------- 界面主题 Liquid Glass ----------

    private val glassRect = android.graphics.RectF()
    private val glassClip = android.graphics.RectF()
    private val glassLoc = IntArray(2)

    /** [v] 在窗口最外层里的位置（算上位移和滚动） */
    private fun placeOf(v: View, out: android.graphics.RectF): android.graphics.RectF {
        windowLayer.getLocationInWindow(glassLoc)
        val (x0, y0) = glassLoc
        v.getLocationInWindow(glassLoc)
        val l = (glassLoc[0] - x0).toFloat()
        val t = (glassLoc[1] - y0).toFloat()
        out.set(l, t, l + v.width, t + v.height)
        return out
    }

    /** 终端占的那一块：和不开玻璃时终端视图的位置一样（[terminalFrame] 去掉内边距） */
    private fun syncContentRect() {
        val f = terminalFrame
        if (f.width == 0) return
        val r = placeOf(f, glassRect)
        engineView.setContentRect(android.graphics.Rect(
            r.left.toInt() + f.paddingLeft, r.top.toInt() + f.paddingTop, r.right.toInt() - f.paddingRight, r.bottom.toInt() - f.paddingBottom))
    }

    /** 每次界面重画前：看现在该不该有玻璃，把每片的位置交给渲染器（没变就不发） */
    private fun syncGlass() {
        syncContentRect()
        val on = current?.isNewEngine == true && engineView.visibility == View.VISIBLE && engineView.error == null && !engineView.glassFailed &&
            emptyView.visibility != View.VISIBLE && installStatus.visibility != View.VISIBLE
        val bare = !on && emptyView.visibility == View.VISIBLE
        if (on != glassOn || bare != glassBare) applyGlass(on, bare)
        engineView.setGlass(if (on) buildGlass() else null)
    }

    /** [bare]：没有会话的引导页，没有终端可折射，露出彩色底图，顶栏按钮用 View 画的玻璃 */
    private fun applyGlass(on: Boolean, bare: Boolean) {
        if (!on) tabScroller.clipBounds = null
        glassOn = on
        glassBare = bare
        for ((v, color) in glassGrounds) v.setBackgroundColor(if (on || bare) 0 else if (v === terminalFrame) frameColor() else color)
        topActions.background = if (bare) surface(14f) else null
        for ((d, color) in glassFaces) d.setColor(if (on) 0 else color)
        card.onGlass = on
        plusMenu.onGlass = on
        if (composeBar.visibility == View.VISIBLE) layoutCompose(composeSpring.value)
        rootLayout.invalidate()
    }

    private fun buildGlass(): FloatArray {
        val s = glassScene
        s.minVeil = imageVeil
        val w = windowLayer.width.toFloat()
        val h = windowLayer.height.toFloat()
        val kb = keyboard.visibility == View.VISIBLE
        val top = placeOf(contentArea, glassRect).top
        // 底边距比导航栏大得多：系统输入法开着，底图只排到它上沿
        val pad = rootLayout.paddingBottom
        val ime = pad > dp(100)
        s.begin(
            height = if (kb) placeOf(keyboard, glassRect).top else if (ime) h - pad else h,
            top = top + dp(12),
            // 键盘开着时底下没有玻璃，不放亮，免得影响最后几行字
            bottom = if (kb) 0f else (if (ime) 0 else pad) + dp(72).toFloat(),
        )
        val all = glassClip.apply { set(0f, 0f, w, h) }
        val bar = dp(GlassScene.RADIUS_BAR).toFloat()
        fun add(v: View, alpha: Float = 1f, radius: Float = bar, veil: Float = GlassScene.VEIL_BAR, tint: Int = GlassScene.VEIL) {
            if (v.isShown) s.pane(placeOf(v, glassRect), radius, veil, alpha, all, tint)
        }
        // 顶栏：标签一条胶囊（跟着标签的总宽），「+」和设置一条
        if (tabs.childCount > 0) {
            val r = placeOf(tabScroller, glassRect)
            r.right = r.left + minOf(tabs.width, tabScroller.width)
            r.inset(0f, (r.height() - dp(44)) / 2)
            s.pane(r, bar, GlassScene.VEIL_BAR, 1f, all)
        }
        add(topActions)
        if (bottomBar.visibility == View.VISIBLE) for (i in 0 until (bottomBar as ViewGroup).childCount) add((bottomBar as ViewGroup).getChildAt(i))
        if (composeBar.visibility == View.VISIBLE) {
            add(compose, compose.alpha)
            // 输入法按钮收起时是强调色的玻璃，展开成输入行时褪成普通的
            val q = composeSpring.value.coerceIn(0f, 1f)
            if (imeButtonCfg.color == Settings.ImeColor.ACCENT) {
                add(composeSwitch, 1f, switchShape.radius, GlassScene.VEIL_ACCENT + (GlassScene.VEIL_BAR - GlassScene.VEIL_ACCENT) * q,
                    dev.antty.ui.Themes.blend(Palette.ACCENT, GlassScene.VEIL, q))
            } else add(composeSwitch, 1f, switchShape.radius)
            add(composeSend, composeSend.alpha, veil = GlassScene.VEIL_ACCENT, tint = Palette.ACCENT)
        }
        // 卡片最后画：压在别的上面。放不下要滚的时候，滚出终端区的部分不画
        if (cardHost.visibility == View.VISIBLE && card.visibility == View.VISIBLE) {
            if (card.height + dp(24) > contentArea.height) {
                val c = placeOf(contentArea, glassRect)
                all.top = c.top
                all.bottom = c.bottom
            }
            s.pane(placeOf(card, glassRect), dp(GlassScene.RADIUS_CARD).toFloat(), GlassScene.VEIL_CARD, cardHost.alpha, all)
        }
        // 加号选单展开时压在最上面
        val menu = plusMenu.glassBox(glassRect)
        if (menu > 0f) {
            val r = android.graphics.RectF(glassRect)
            placeOf(plusMenu, glassRect)
            r.offset(glassRect.left, glassRect.top)
            all.set(0f, 0f, w, h)
            s.pane(r, bar, GlassScene.VEIL_CARD, menu, all)
            // 标签是 View，模糊不到：选单盖住的那一截不画，免得字透出来
            val tabsLeft = placeOf(tabScroller, glassRect).left
            tabScroller.clipBounds = android.graphics.Rect(0, 0, (r.left - tabsLeft).toInt().coerceAtLeast(0), tabScroller.height)
        } else if (tabScroller.clipBounds != null) tabScroller.clipBounds = null
        return s.toArray()
    }

    /** 顶栏（界面 v1.0，画布 01）：会话标签从左排起，右边「+」和设置（滑块图标）。 */
    private fun topBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Palette.SCREEN)
        glassGrounds += this to Palette.SCREEN
        if (glassMode) setPadding(dp(GLASS_BAR_PAD), 0, dp(GLASS_BAR_PAD), 0) else setPadding(dp(8), 0, dp(4), 0)
        tabs = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 标签之间隔 4：由这一排统一留，关掉第一个标签后，新的第一个左边不会多出一截
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = android.graphics.drawable.GradientDrawable().apply { setSize(dp(4), 0); setColor(0) }
            // 胶囊 44 高、标签 36 高：左右也留 4，和上下同心
            if (glassMode) setPadding(dp(4), 0, dp(4), 0)
        }
        tabScroller = HorizontalScrollView(context).apply {
            id = View.generateViewId()
            isHorizontalScrollBarEnabled = false
            addView(tabs)
            // 滚动时标签不冒出胶囊的圆角
            if (glassMode) {
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) {
                        val inset = (v.height - dp(44)) / 2
                        o.setRoundRect(0, inset, minOf(tabs.width, v.width), v.height - inset, dp(GlassScene.RADIUS_BAR).toFloat())
                    }
                }
                tabs.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> invalidateOutline() }
            }
        }
        addView(tabScroller, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(if (glassMode) 8 else 4) })
        // 「+」本体在浮层里（PlusMenu），位置和这个空位重合：上下居中（52 - 44）/ 2 = 4，右边让出设置按钮
        addView(LinearLayout(context).apply {
            topActions = this
            addView(Space(context), LinearLayout.LayoutParams(dp(PlusMenu.PLUS), dp(PlusMenu.PLUS)).apply { marginEnd = dp(2) })
            addView(iconButton(Icon.Kind.SLIDERS, getString(R.string.main_settings)) { startActivity(Intent(context, SettingsActivity::class.java)) },
                LinearLayout.LayoutParams(dp(44), dp(44)))
        }, LinearLayout.LayoutParams(WRAP, WRAP))
    }

    /** 输出区：深色终端铺满（界面 v1.0 不再是卡片套卡片），键盘收起时占满；批准卡片浮在它上面，缩放时浮出尺寸。 */
    private fun content(): View = FrameLayout(this).apply {
        setBackgroundColor(Palette.TERMINAL_BG)
        glassGrounds += this to Palette.TERMINAL_BG
        val frame = FrameLayout(context).apply {
            terminalFrame = this
            setBackgroundColor(Palette.TERMINAL_BG)
            glassGrounds += this to Palette.TERMINAL_BG
            // 左右只留一点：大字号时一格就有十几 dp，边距多一点就少一列
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        // 终端字号用 dp，不跟系统字体缩放走（否则一行只剩三十几列）；双指缩放可调，会写回设置
        terminal = TerminalView(context, null).apply {
            setBackgroundColor(Palette.TERMINAL_BG)
            isFocusable = true
            isFocusableInTouchMode = true
            setTerminalViewClient(ViewClient())
        }
        frame.addView(terminal, FrameLayout.LayoutParams(MATCH, MATCH))
        // 光标由这一层自己画（Termux 的不画），和终端一样大
        cursorView = TerminalCursor(context, terminal)
        frame.addView(cursorView, FrameLayout.LayoutParams(MATCH, MATCH))

        // 新引擎视图（SurfaceView，与经典 TerminalView 并存，按当前会话切换显示）
        engineView = EngineView(context) { newRasterizer() }.apply {
            visibility = View.GONE
            onError = {
                dev.antty.diag.Diagnostics.recordEngineError(it)
                Toast.makeText(this@MainActivity, getString(R.string.main_toast_engine_init_failed, it), Toast.LENGTH_LONG).show()
            }
            onTap = {
                if (composeOpen) setCompose(false)
                showSystemIme()
            }
            onScale = { scale -> handlePinchScale(scale) }
            restingHeight = { restingSlotHeight() - terminalFrame.paddingTop - terminalFrame.paddingBottom }
            onGridChanged = { _, _ -> sizeBar.update(sizeState()) }
            onViewChanged = {
                if (engineView.pinching) showSize()
                viewChanged()
            }
            onSelectionChanged = { bounds -> selectionOverlay.refresh(bounds) }
            onImeText = { text ->
                engineView.poke()
                val entry = current
                if (entry != null) {
                    when {
                        text == "\n" -> entry.writeText("\r")
                        '\n' in text -> entry.withEngineHandle { NativeEngine.sessionPaste(it, text) }
                        else -> entry.writeText(text)
                    }
                }
            }
            onMiddleClickPaste = { KeyboardListener().onPaste() }
            onLink = { uri, shown -> showLink(uri, shown) }
        }
        if (!glassMode) frame.addView(engineView, FrameLayout.LayoutParams(MATCH, MATCH))
        selectionOverlay = SelectionOverlay(context, engineView) { text -> copyToClipboard(text) }
        frame.addView(selectionOverlay, FrameLayout.LayoutParams(MATCH, MATCH))

        installStatus = TextView(context).apply {
            setTextColor(Palette.TERMINAL_FG)
            textSize = 13f
            gravity = Gravity.CENTER
            text = getString(R.string.installing)
            // 重置环境时盖住旧会话留下的画面
            setBackgroundColor(Palette.TERMINAL_BG)
        }
        frame.addView(installStatus, FrameLayout.LayoutParams(MATCH, MATCH))
        emptyView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Palette.TERMINAL_BG)
            glassGrounds += this to Palette.TERMINAL_BG
            visibility = View.GONE
            // 盖住下面已结束的终端：点空白处不落到终端上
            isClickable = true
        }
        frame.addView(emptyView, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(frame, FrameLayout.LayoutParams(MATCH, MATCH))

        sizeBar = SizeBar(context, onSize = { pickSize() }, onFix = {
            applySize(if (engineView.fixedSize != null) null else engineView.screenGrid().let { (c, r) -> GridSize.near(c, r) })
        }, onZoom = { engineView.toggleZoom(); showSize() })
        addView(sizeBar, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply { topMargin = dp(10); marginEnd = dp(10) })

        card = ApprovalCard(context, { manager.settings.bridge.value.allowGlobal },
            sessionName = { id -> manager.sessions.firstOrNull { it.id == id }?.name },
            route = { manager.router.preview(it) }, glass = glassMode) { id, d, prefix ->
            Log.i(TAG, "approval #$id -> $d${if (prefix) " (prefix)" else ""}")
            val session = manager.approvals.pending.value.firstOrNull { it.id == id }?.sessionId
            manager.approvals.decide(id, d, prefix)
            session?.let { tabViews[it] }?.flash(allowed = d != ApprovalCenter.Decision.DENY)
        }.apply {
            visibility = View.GONE
            onDismissFocus = { restoreTerminalFocus() }
            onSettled = { if (!isDestroyed) showApprovals(manager.approvals.pending.value) }
            applyMetrics(metrics)
        }
        // 卡片四周的 12dp 由 Host 的内边距给（阴影画在里面），所以 Host 比卡片宽 24dp、不再要外边距
        cardHost = ApprovalCard.Host(context, card).apply { visibility = View.GONE }
        addView(cardHost, FrameLayout.LayoutParams(approvalCardHostWidth(), WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
    }

    /** 键盘收起时的底栏：插一句 / 展开键盘（界面 v1.0：分组底色的输入框，键盘按钮是次要按钮，不用强调色）。 */
    private fun bottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Palette.SCREEN)
        glassGrounds += this to Palette.SCREEN
        setPadding(dp(12), dp(8), dp(12), dp(12))
        addView(TextView(context).apply {
            text = getString(R.string.main_compose_hint)
            textSize = 15f
            setTextColor(if (glassMode) Palette.TEXT else Palette.TEXT_3)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Palette.RIPPLE), glassFace(Palette.RAISED), context.rounded(android.graphics.Color.WHITE, barRadius))
            contentDescription = getString(R.string.main_compose_desc)
            setOnClickListener { setCompose(true) }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        keyboardToggleBtn = iconButton(Icon.Kind.KEYBOARD, getString(R.string.main_keyboard_expand), tonal = true) { setKeyboard(true) }.apply {
            setOnLongClickListener {
                if (keyboard.physicalMode) {
                    setKeyboard(true, forceFull = true)
                    true
                } else false
            }
        }
        addView(keyboardToggleBtn, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
    }

    /**
     * 输入法输入行：借用系统输入法（中文、语音输入都能用），点发送后把文字插到终端光标处，不自动回车。
     *
     * 内置键盘展开时这一行收成右边一个「输入法」按钮（地球），贴在键盘上方；点它这一行向左展开成输入框 + 发送，
     * 图标转成键盘，内置键盘收起、系统输入法弹出。再点键盘按钮反过来收回。展开程度 [composeSpring] 一个数驱动
     * 输入框宽度、发送按钮、行高和图标，两个方向同一条弹簧（换向时连续）。
     */
    private fun composeBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Palette.SCREEN)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        // 输入框收起时让出的空间：权重 1 - 展开程度
        composeSpacer = View(context)
        addView(composeSpacer, LinearLayout.LayoutParams(0, 0, 0f))
        compose = EditText(context).apply {
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { if (count > 0) inputStarted() }
                override fun afterTextChanged(s: android.text.Editable?) = Unit
            })
            hint = getString(R.string.main_compose_hint)
            textSize = 15f
            setTextColor(Palette.TEXT)
            setHintTextColor(if (glassMode) Palette.TEXT_DIM else Palette.TEXT_3)
            highlightColor = Palette.accentTint()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                textCursorDrawable = context.rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
            }
            // 正在输入：分组底色加一圈 2dp 强调色（焦点）
            background = context.rounded(Palette.RAISED, barRadius, Palette.ACCENT_FG, strokeDp = 2f).also { glassFaces += it to Palette.RAISED }
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = dp(44)
            maxLines = 4
            // 多行：输入法的回车是换行，发送用右边的按钮
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            // 焦点离开整条输入栏时才收起（Tab 切到右边的按钮时不关闭）
            setOnFocusChangeListener { _, _ ->
                composeBar.post {
                    if (composeOpen && !composeBar.hasFocus()) setCompose(false)
                }
            }
        }
        addView(compose, LinearLayout.LayoutParams(0, WRAP, 1f))
        // 切换按钮：收起时是「输入法」（地球或键盘，设置里选），展开时是「内置键盘」；两个图标交叉淡入、跟着转。
        // 收起时的颜色、大小、圆角、转角曲线都按设置（keyboard.imeButton），展开时过渡到输入行按钮的样子
        imeGlyph = Icon(Icon.Kind.GLOBE, Palette.TEXT, dp(22), 1.9f)
        kbGlyph = Icon(Icon.Kind.KEYBOARD, Palette.TEXT, dp(22), 1.9f)
        imeIcon = android.widget.ImageView(context).apply { setImageDrawable(imeGlyph); scaleType = android.widget.ImageView.ScaleType.CENTER }
        kbIcon = android.widget.ImageView(context).apply { setImageDrawable(kbGlyph); scaleType = android.widget.ImageView.ScaleType.CENTER }
        switchShape = dev.antty.ui.CornerShape(Palette.RAISED, dp(12).toFloat(), smooth = true)
        composeSwitch = FrameLayout(context).apply {
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Palette.RIPPLE), switchShape, null)
            clipToOutline = true
            isClickable = true
            isFocusable = true
            addView(imeIcon, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(kbIcon, FrameLayout.LayoutParams(MATCH, MATCH))
            setOnClickListener { if (composeOpen) setCompose(false, toKeyboard = true) else setCompose(true) }
        }
        addView(composeSwitch, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
        composeSend = iconButton(Icon.Kind.ARROW_UP, getString(R.string.main_insert_at_cursor), filled = true) { sendCompose() }
        addView(composeSend, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(8) })
    }

    /** 按展开程度 [p]（0 = 只有右边的输入法按钮，1 = 整行输入框）摆输入行 */
    private fun layoutCompose(p: Float) {
        val q = p.coerceIn(0f, 1f)
        (composeSpacer.layoutParams as LinearLayout.LayoutParams).weight = 1f - q
        val editLp = compose.layoutParams as LinearLayout.LayoutParams
        editLp.weight = q
        // 窄的时候字（和提示）会折成很多行把这一行撑高：动画过程中、叠着的时候固定一行高，展开到位且占位后再放开
        val grow = q > 0.98f && composeDocked
        editLp.height = if (grow) WRAP else dp(44)
        compose.maxLines = if (grow) 4 else 1
        compose.alpha = ((q - 0.25f) / 0.75f).coerceIn(0f, 1f)
        // 完全收起时不占位；打开时 setCompose 先把它显示出来才能拿焦点
        compose.visibility = if (q < 0.01f && !composeOpen) View.GONE else View.VISIBLE
        // 按钮：收起时按设置的颜色 / 大小 / 圆角，展开时是输入行的 44dp、圆角 12、分组底色
        val cfg = imeButtonCfg
        val row = dp(44)
        val small = dp(cfg.sizeDpClamped)
        val size = (small + (row - small) * q).toInt()
        val (bg, ink) = when (cfg.color) {
            Settings.ImeColor.ACCENT -> Palette.PRIMARY to Palette.ON_PRIMARY
            Settings.ImeColor.NEUTRAL -> Palette.RAISED to Palette.TEXT
        }
        val switchLp = composeSwitch.layoutParams as LinearLayout.LayoutParams
        switchLp.width = size
        switchLp.height = size
        switchLp.marginStart = (dp(8) * q).toInt()
        // 有玻璃时底板让给玻璃
        switchShape.color = if (glassOn) 0 else dev.antty.ui.Themes.blend(bg, Palette.RAISED, q)
        switchShape.radius = small * cfg.radiusClamped / 100f * (1 - q) + dp(barRadius) * q
        switchShape.smooth = cfg.corner == Settings.CornerCurve.SMOOTH
        composeSwitch.invalidateOutline()
        imeGlyph.color = dev.antty.ui.Themes.blend(ink, Palette.TEXT, q)
        kbGlyph.color = imeGlyph.color
        val iconScale = size.toFloat() / row
        for (v in listOf(imeIcon, kbIcon)) { v.scaleX = iconScale; v.scaleY = iconScale }
        val sendLp = composeSend.layoutParams as LinearLayout.LayoutParams
        sendLp.width = (dp(44) * q).toInt()
        sendLp.marginStart = (dp(8) * q).toInt()
        composeSend.alpha = q
        composeSend.visibility = if (q < 0.01f) View.GONE else View.VISIBLE
        imeIcon.alpha = 1f - q
        kbIcon.alpha = q
        imeIcon.rotation = 90f * q
        kbIcon.rotation = -90f * (1f - q)
        // 不占位时（收成按钮、切换途中）整行叠在终端底部：负的上边距等于这一行的高度。
        // 高度按子视图算出来（不用上一帧量的），这样终端的尺寸在动画过程中一点都不变
        val pad0 = dp(8)
        val pad = pad0 + ((dp(10) - pad0) * q).toInt()
        composeBar.setPadding(dp(12), pad, dp(12), pad)
        var inner = size
        if (compose.visibility == View.VISIBLE || composeSend.visibility == View.VISIBLE) inner = maxOf(inner, row)
        (composeBar.layoutParams as LinearLayout.LayoutParams).topMargin = if (composeDocked) 0 else -(inner + 2 * pad)
        // 收起时不画底色，只剩按钮本身
        composeBar.setBackgroundColor(if (glassOn) 0 else (Palette.SCREEN and 0x00FFFFFF) or ((255 * q).toInt() shl 24))
        composeSwitch.contentDescription = getString(if (composeOpen) R.string.main_switch_builtin_keyboard else R.string.kb_switch_ime)
        composeBar.requestLayout()
        yieldToCard()
    }

    /**
     * 打开 / 收起输入法输入行。
     * - 打开：内置键盘开着时从右边的按钮展开（动画），否则（从底栏点进来）直接展开；
     * - 收起：[toKeyboard] 时缩回按钮、展开内置键盘，否则整行藏起、回到底栏。
     */
    private fun setCompose(open: Boolean, toKeyboard: Boolean = false) {
        if (open == composeOpen) return
        composeOpen = open
        val imm = getSystemService(InputMethodManager::class.java)
        if (open) {
            val fromKeyboard = keyboard.visibility == View.VISIBLE
            composeFromKeyboard = fromKeyboard
            // 只在输入行打开期间放开系统输入法
            window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            bottomBar.visibility = View.GONE
            composeBar.visibility = View.VISIBLE
            compose.visibility = View.VISIBLE
            if (fromKeyboard && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 内置键盘先留着，输入行叠在终端上展开；输入法升起来盖住内置键盘后再一次换掉（finishImeSwap）
                composeDocked = false
                imeSwapPending = true
                composeBar.removeCallbacks(imeSwapTimeout)
                composeBar.postDelayed(imeSwapTimeout, IME_SWAP_TIMEOUT_MS)
                composeSpring.animateTo(1f, COMPOSE_OMEGA)
            } else {
                keyboard.visibility = View.GONE
                keyboard.alpha = 1f
                composeDocked = true
                if (fromKeyboard) composeSpring.animateTo(1f, COMPOSE_OMEGA) else { composeSpring.snapTo(1f); layoutCompose(1f) }
            }
            compose.requestFocus()
            compose.post { imm.showSoftInput(compose, InputMethodManager.SHOW_IMPLICIT) }
        } else {
            composeFromKeyboard = false
            val swapping = imeSwapPending
            imeSwapPending = false
            composeBar.removeCallbacks(imeSwapTimeout)
            val imeShown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                rootLayout.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
            imm.hideSoftInputFromWindow(compose.windowToken, 0)
            // 设置里关掉了「屏蔽系统输入法」时，终端本来就接系统输入法，不用加回去
            if (blockIme) window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            contentSlot.cap = 0
            if (toKeyboard) {
                val from = composeBar.top + composeBar.translationY
                if (imeShown) {
                    // 内置键盘马上铺好（先透明），输入法降下去时露出来并淡入；终端只改这一次尺寸
                    imeLeaving = true
                    if (!swapping) keyboard.alpha = 0f
                    rootLayout.setPadding(sysInsetLeft, sysInsetTop, sysInsetRight, sysInsetBottom)
                } else {
                    keyboard.alpha = 1f
                }
                composeDocked = false
                composeSpring.animateTo(0f, COMPOSE_OMEGA)
                // 回到切换前的样子（接着实体键盘时也可能是展开的完整键盘）
                showKeyboard(forceFull = !keyboard.barOnly)
                slideComposeFrom(from, followIme = imeShown)
            } else {
                resetComposeBar()
                bottomBar.visibility = View.VISIBLE
            }
            activeTerminalView().requestFocus()
        }
    }

    /** 输入法升到位（或等不到它）：藏起内置键盘、输入行占位，终端只改这一次尺寸；输入行从原处滑到输入法上方。 */
    private fun finishImeSwap() {
        if (!imeSwapPending) return
        imeSwapPending = false
        composeBar.removeCallbacks(imeSwapTimeout)
        if (!composeOpen) return
        val from = composeBar.top + composeBar.translationY
        // 终端高度锁在内置键盘时的高度：输入法那块比内置键盘矮时不给终端加行（加行会让文字整体往下跳、shell 重画），
        // 比它高时照常缩（CappedSlot 取两者较小的）。收起输入行时解开
        contentSlot.cap = contentSlot.height
        keyboard.visibility = View.GONE
        keyboard.alpha = 1f
        composeDocked = true
        layoutCompose(composeSpring.value)
        slideComposeFrom(from)
    }

    /**
     * 下一次布局后输入行换了位置：先停在原来看到的位置 [from]，再滑到新位置，不跳。
     * [followIme]：跟着系统输入法下降的进度滑（输入法要过一会儿才开始降，按时间滑会在它动起来之前就走完）。
     */
    private fun slideComposeFrom(from: Float, followIme: Boolean = false) {
        composeBar.animate().cancel()
        composeFollowDy = 0f
        val bar = composeBar
        bar.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (bar.viewTreeObserver.isAlive) bar.viewTreeObserver.removeOnPreDrawListener(this)
                val dy = from - bar.top
                if (bar.visibility != View.VISIBLE || kotlin.math.abs(dy) < 1f || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    bar.translationY = 0f
                    return true
                }
                bar.translationY = dy
                if (followIme) {
                    composeFollowDy = dy
                    // 输入法的动画万一没来，也不能一直停在半路
                    bar.postDelayed({ if (composeFollowDy == dy && !imeAnimating) { composeFollowDy = 0f; bar.translationY = 0f } }, IME_SWAP_TIMEOUT_MS)
                    return true
                }
                bar.animate().translationY(0f).setDuration(COMPOSE_SLIDE_MS)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
                return true
            }
        })
    }

    /** 输入行整个藏起（回到底栏、没有会话、收起内置键盘时） */
    private fun resetComposeBar() {
        imeSwapPending = false
        composeBar.removeCallbacks(imeSwapTimeout)
        composeBar.animate().cancel()
        composeFollowDy = 0f
        composeBar.translationY = 0f
        composeBar.visibility = View.GONE
        composeDocked = false
        keyboard.alpha = 1f
        contentSlot.cap = 0
        composeSpring.snapTo(0f)
    }

    /** 把输入行的文字插到光标处。多行走粘贴（程序开了括号粘贴模式时不会被当成逐行回车执行）。 */
    private fun sendCompose() {
        val text = compose.text.toString()
        if (text.isEmpty()) return
        val entry = current ?: return
        if (entry.isNewEngine) {
            engineView.poke()
            entry.withEngineHandle { h ->
                if ('\n' in text) NativeEngine.sessionPaste(h, text)
                else NativeEngine.sessionWrite(h, text.toByteArray())
            }
        } else {
            val session = entry.session ?: return
            if ('\n' in text) terminal.mEmulator?.paste(text) else session.write(text)
        }
        compose.text.clear()
        // 从内置键盘换过来的：发完回到内置键盘
        setCompose(false, toKeyboard = composeFromKeyboard)
    }

    private fun activeTerminalView(): View = if (current?.isNewEngine == true) engineView else terminal

    private fun newRasterizer(): GlyphRasterizer {
        val t = manager.settings.settings.value.terminal
        val sizeDp = pinchDp ?: t.fontSize
        val regular = Fonts.terminal(this, manager.settings, t.font)
        val bold = Fonts.terminalBold(this, manager.settings, t.font)
        return GlyphRasterizer(regular, bold, dp(sizeDp).toFloat())
    }

    private fun copyToClipboard(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("antty", text))
    }

    /** 输入行、图标按钮的圆角：玻璃模式是胶囊 / 圆 */
    private val barRadius: Float get() = if (glassMode) GlassScene.RADIUS_BAR else 12f

    /** 圆角底板，有玻璃时变透明 */
    private fun glassFace(color: Int) = rounded(color, barRadius).also { glassFaces += it to color }

    /** 图标按钮（44dp、圆角 12）：[filled] 是主按钮（强调色），[tonal] 是分组底色，都不是就透明。 */
    private fun iconButton(
        kind: Icon.Kind, label: String,
        filled: Boolean = false, tonal: Boolean = false,
        onClick: () -> Unit,
    ) = ImageButton(this).apply {
        setImageDrawable(Icon(kind, if (filled) Palette.ON_PRIMARY else Palette.TEXT, dp(22), if (filled) 2.2f else 1.9f))
        contentDescription = label
        scaleType = android.widget.ImageView.ScaleType.CENTER
        val face = when {
            filled -> glassFace(Palette.PRIMARY)
            tonal -> glassFace(Palette.RAISED)
            else -> null
        }
        background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(Palette.RIPPLE), face,
            if (face == null || glassMode) context.rounded(android.graphics.Color.WHITE, barRadius) else null)
        setOnClickListener { (drawable as? Icon)?.play(); onClick() }
    }


    // ---------- 会话 ----------

    private suspend fun prepareAndAttach() {
        val dirs = manager.dirs
        if (!dirs.nativeReady()) {
            installStatus.text = getString(R.string.unsupported_abi)
            splash?.fadeOut()
            return
        }
        // 老版本的 files/sandbox 搬到 files/envs/debian：要改写根文件系统里的链接，在后台做，可以中断后接着做
        if (manager.envs.needsMigration()) {
            installStatus.text = getString(R.string.env_migrating)
            splash?.waiting(getString(R.string.env_migrating), null)
            val error = withContext(Dispatchers.IO) { runCatching { manager.migrateLegacyEnv() }.exceptionOrNull() }
            if (error != null) {
                Log.e(TAG, "environment migration failed", error)
                splash?.fadeOut()
                installStatus.text = getString(R.string.env_migrate_failed, error.message ?: error.javaClass.simpleName)
                return
            }
        }
        // 上次重置被打断的内置环境先接着做完（不然它不出现在列表里）
        for (broken in manager.envs.interruptedResets()) if (!installEnv(broken)) return
        // 一个装好的环境都没有（新装）时才解压内置的；APK 里的版本变了不重装（环境是用户的数据，设置里提示有新版本）
        val env = manager.defaultEnv()
        if (!manager.envs.isReady(env) && !installEnv(env)) return
        attachSessions()
    }

    /** 把内置的根文件系统装进 [env]（新建，或者重置时保留 /root）。失败时在界面上说原因，返回 false。 */
    private suspend fun installEnv(env: EnvDirs): Boolean {
        installStatus.text = getString(R.string.installing)
        installStatus.visibility = View.VISIBLE
        splash?.waiting(getString(R.string.installing), 0f)
        val error = withContext(Dispatchers.IO) {
            runCatching {
                // 开屏上的进度按压缩包读了多少算
                val read = java.util.concurrent.atomic.AtomicLong()
                var total = 0
                RootfsInstaller(env).install({
                    val asset = assets.open(RootfsInstaller.ASSET_PATH)
                    total = asset.available()
                    object : java.io.FilterInputStream(asset) {
                        override fun read(): Int = super.read().also { if (it >= 0) read.incrementAndGet() }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) read.addAndGet(it.toLong()) }
                    }
                }) { n ->
                    val done = if (total > 0) (read.get().toFloat() / total).coerceAtMost(1f) else null
                    ui.launch {
                        installStatus.text = getString(R.string.installing) + " $n"
                        splash?.waiting(getString(R.string.installing), done)
                    }
                }
            }.exceptionOrNull()
        }
        if (error != null) {
            Log.e(TAG, "rootfs install failed", error)
            splash?.fadeOut()
            installStatus.text = getString(R.string.install_failed, error.message ?: error.javaClass.simpleName)
            return false
        }
        return true
    }

    private fun attachSessions() {
        installStatus.visibility = View.GONE
        splash?.ready()
        // 界面被系统销毁又重建时，会话还在服务里跑：把回调换成新界面的
        manager.sessions.forEach { bindSessionCallbacks(it) }
        envReady = true
        // 每次启动查一次环境有没有被旧版 PRoot 弄坏（后台只读），有问题提醒一次，到设置里修
        manager.checkEnvOnce()
        if (pendingCommand != null) {
            runPendingCommand()
        } else {
            val sessions = manager.sessions
            val restore = sessions.firstOrNull { it.id == restoreSessionId } ?: sessions.firstOrNull()
            when {
                restore != null -> show(restore)
                // 界面重建（换主题、换语言）前已经是空的：仍显示引导，不替用户开会话
                showingEmpty -> showEmpty()
                else -> show(createSession())
            }
        }
        if (current == null) splash?.fadeOut() else watchPrompt()
    }

    /**
     * 没有会话时的引导：新建默认环境（和其他环境）的会话、SSH（还没做）、设置，底下一行 `antty --help`。
     * 终端、底栏、键盘都收起来；会话守护里没有会话、界面重建时也显示它。
     */
    private fun showEmpty() {
        current = null
        showingEmpty = true
        engineView.attach(0L)
        sizeBar.hide()
        if (engineView.visibility == View.VISIBLE) {
            engineView.visibility = View.GONE
            selectionOverlay.refresh(null)
        }
        terminal.visibility = View.GONE
        cursorView.visibility = View.GONE
        if (composeOpen) setCompose(false)
        keyboard.visibility = View.GONE
        resetComposeBar()
        bottomBar.visibility = View.GONE
        buildEmpty()
        emptyView.visibility = View.VISIBLE
        refreshTabs()
        emptyView.getChildAt(1)?.requestFocus()
    }

    private fun buildEmpty() {
        emptyView.removeAllViews()
        fun action(label: String, primary: Boolean, onClick: () -> Unit) =
            styledButton(label, if (primary) BtnStyle.PRIMARY else BtnStyle.TONAL, onClick = onClick).apply {
                minHeight = dp(48)
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
        val width = dp(minOf(320, metrics.widthDp - 48))
        fun lp(top: Int) = LinearLayout.LayoutParams(width, WRAP).apply { topMargin = dp(top) }
        emptyView.addView(TextView(this).apply {
            text = getString(R.string.main_empty_title)
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Palette.TEXT)
            typeface = dev.antty.ui.UiType.SEMIBOLD
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(width, WRAP))
        // 默认环境排第一（强调色），其余装好的环境跟在后面，最多再列三个
        val def = manager.defaultEnv().id
        val envs = manager.envs.list().filter { manager.envs.isReady(it.dirs) }.sortedBy { if (it.id == def) 0 else 1 }
        if (envs.isEmpty()) {
            emptyView.addView(action(getString(R.string.main_new_session), true) { newSession() }, lp(20))
        }
        envs.take(4).forEachIndexed { i, env ->
            emptyView.addView(action(getString(R.string.main_empty_new, env.name), i == 0) { newSession(env.id) }, lp(if (i == 0) 20 else 8))
        }
        manager.ssh.hosts().take(3).forEach { h ->
            emptyView.addView(action(getString(R.string.ssh_connect_to, h.name), false) { connectSsh(h.id) }, lp(8))
        }
        emptyView.addView(action(getString(R.string.main_ssh_host), false) { openSshSettings() }, lp(8))
        emptyView.addView(action(getString(R.string.main_settings), false) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }, lp(8))
        emptyView.addView(TextView(this).apply {
            text = getString(R.string.main_empty_hint)
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Palette.TEXT_3)
            setLineSpacing(0f, 1.3f)
        }, lp(20))
    }

    /**
     * 设置页点了「重置环境」：关掉这个环境的会话，用内置的根文件系统重建（保留 /root，导出包清单），再开一个新会话。
     * 重置期间关会话不退出主屏（见 [onSessionFinishedUi]）。
     */
    private fun resetEnv(id: String) {
        if (resetting || !envReady) return
        resetting = true
        envReady = false
        installStatus.text = getString(R.string.installing)
        installStatus.visibility = View.VISIBLE
        manager.closeEnv(id)
        refreshTabs()
        ui.launch {
            // 关会话是发信号，proot（带 --kill-on-exit）和环境里的进程退出要一点时间，退完再动根文件系统
            delay(RESET_SETTLE_MS)
            val ok = installEnv(manager.dirs.env(id))
            resetting = false
            if (!ok) return@launch
            manager.checkEnv()
            attachSessions()
        }
    }

    /** 按设置的 terminal.engine 在环境 [env]（默认环境）里新建会话；新引擎启动失败时自动回退到经典引擎。 */
    private fun createSession(env: EnvDirs = manager.defaultEnv()): SessionManager.Entry {
        if (manager.settings.settings.value.terminal.engine == Settings.Engine.NEW) {
            val entry = manager.createEngine(env)
            if (entry != null) {
                bindSessionCallbacks(entry)
                return entry
            }
            Toast.makeText(this, getString(R.string.main_toast_engine_fallback), Toast.LENGTH_SHORT).show()
        }
        return manager.create(sessionClient, env)
    }

    private fun bindSessionCallbacks(entry: SessionManager.Entry) {
        val classic = entry.session
        if (classic != null) {
            classic.updateTerminalSessionClient(sessionClient)
            return
        }
        val onOut: () -> Unit = {
            if (current === entry) engineView.requestFrame()
            if (outputQueued.add(entry.id)) {
                runOnUiThread {
                    outputQueued.remove(entry.id)
                    if (!isDestroyed) markOutputById(entry.id)
                }
            }
        }
        val onExit: (Int) -> Unit = {
            runOnUiThread {
                boundEngineEntries.remove(entry)
                if (!isDestroyed) {
                    onSessionFinishedUi()
                    showNextSshFailure()
                }
            }
        }
        entry.onEngineOutput = onOut
        entry.onEngineExit = onExit
        boundEngineEntries[entry] = onOut to onExit
    }

    private fun onSessionFinishedUi() {
        // 重置环境时是我们自己关的会话，重置完会接上新会话
        if (resetting) return
        val next = manager.sessions.firstOrNull()
        if (next == null) {
            // 关掉最后一个会话不退出主屏，显示引导（2026-12-12 用户定）
            showEmpty()
        } else {
            if (current == null || manager.sessions.none { it === current }) show(next)
            else refreshTabs()
        }
    }

    /**
     * 设置页要在新会话里跑命令（「在终端里编辑配置文件」用 $EDITOR 打开 settings.json、环境修复跑 dpkg / apt）：
     * 等环境装好后开一个新会话，把命令打进去。
     */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action == ACTION_RESET_ENV) {
            intent.action = null
            // 和 OPEN_CONFIG 一样：只认设置页在进程内登记过的那一次
            manager.consumeReset()?.let { resetEnv(it) }
            return
        }
        if (intent?.action != ACTION_OPEN_CONFIG) return
        // 处理过就清掉，同一个 intent 不再处理第二次
        intent.action = null
        // MainActivity 是导出的，别的 App 也能发这个 action：只认设置页在进程内先登记过的那一次，命令也只从那里拿。
        // 从最近任务里重新打开时系统会再给一次原来的 intent，那时许可已经用掉了，也不会再开
        pendingCommand = manager.consumeCommand() ?: return
        if (envReady) runPendingCommand()
    }

    private fun runPendingCommand() {
        val command = pendingCommand ?: return
        pendingCommand = null
        val entry = createSession()
        show(entry)
        // shell 还没起来也没关系：写进去的字先排在队列里，shell 起来后照常读到
        entry.writeText("$command\r")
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
        outState.putString(STATE_PENDING_COMMAND, pendingCommand)
        outState.putBoolean(STATE_EMPTY, current == null && showingEmpty)
    }

    /** 新开会话：[envId] 为空是默认环境（「+」点按），否则是选单里选的环境。 */
    private fun newSession(envId: String? = null) {
        if (installStatus.visibility == View.VISIBLE) return
        val env = if (envId == null) manager.defaultEnv() else manager.envs.get(envId)?.dirs?.takeIf { manager.envs.isReady(it) }
        if (env == null || !manager.envs.isReady(env)) {
            Toast.makeText(this, getString(R.string.env_missing), Toast.LENGTH_SHORT).show()
            return
        }
        show(createSession(env))
    }

    private fun show(entry: SessionManager.Entry) {
        current = entry
        deadAccent = 0
        showingEmpty = false
        if (emptyView.visibility == View.VISIBLE) {
            emptyView.visibility = View.GONE
            if (keyboard.visibility != View.VISIBLE) bottomBar.visibility = View.VISIBLE
        }
        if (entry.isNewEngine) {
            terminal.visibility = View.GONE
            cursorView.visibility = View.GONE
            engineView.visibility = View.VISIBLE
            val h = entry.retainEngineHandle()
            manager.syncSizes()
            try {
                engineView.attach(h, entry.view)
            } finally {
                if (h != 0L) NativeEngine.sessionRelease(h)
            }
            engineView.requestFocus()
        } else {
            if (engineView.visibility == View.VISIBLE) {
                engineView.attach(0L)
                engineView.visibility = View.GONE
                selectionOverlay.refresh(null)
            }
            terminal.visibility = View.VISIBLE
            cursorView.visibility = View.VISIBLE
            entry.session?.let { terminal.attachSession(it) }
            terminal.requestFocus()
        }
        viewChanged()
        refreshTabs()
    }

    /**
     * 会话标签（打磨稿 01 / 01d）：和会话列表对齐。已有的标签只更新选中态，新会话才建标签、
     * 关掉的会话才删标签（输出很频繁，标签的「运行中」动画不能每次都重建）。
     * 平时没有 ×，长按露出 × 再点才关；关之前确认，因为会结束会话里正在跑的程序（包括 Agent），
     * 这个会话记住的授权也一起作废。
     */
    private fun refreshTabs() {
        val sessions = manager.sessions
        val ids = sessions.mapTo(HashSet()) { it.id }
        // 主屏刚建好、把已有会话摆上去时不演「+ 变 >_」
        val live = tabViews.isNotEmpty() || showingEmpty
        val waiting = manager.approvals.pending.value.mapTo(HashSet()) { it.sessionId }
        tabViews.entries.removeAll { (id, tab) ->
            (id !in ids).also { gone ->
                if (gone) tabs.removeView(tab)
            }
        }
        sessions.forEachIndexed { i, entry ->
            val tab = tabViews.getOrPut(entry.id) {
                SessionTab(this, entry.name, onSelect = { selectTab(entry) }, onClose = { confirmClose(entry) }, glass = glassMode).also { if (live) it.bornFromPlus() }
            }
            // 顺序和会话列表一致（新会话排在最后）
            if (tabs.indexOfChild(tab) != i) {
                (tab.parent as? ViewGroup)?.removeView(tab)
                tabs.addView(tab, i, LinearLayout.LayoutParams(WRAP, dp(SessionTab.TOUCH_DP)))
            }
            tab.active = entry === current
            tab.waiting = entry.id in waiting
        }
        tabs.requestLayout()
        // 当前标签滚到看得见的地方
        current?.let { tabViews[it.id] }?.let { t -> t.post { t.requestRectangleOnScreen(android.graphics.Rect(0, 0, t.width, t.height), false) } }
    }

    /** 点标签：切过去；已经在这个会话上就浮出大小条 */
    private fun selectTab(entry: SessionManager.Entry) {
        if (entry === current) showSize()
        show(entry)
    }

    /** 手指按下时：露出 × 的标签，点的不是它的 × 就收回去。 */
    private fun collapseRevealedTabs(ev: MotionEvent) {
        for (tab in tabViews.values) {
            if (!tab.revealed) continue
            val loc = IntArray(2)
            tab.closeButton.getLocationOnScreen(loc)
            val b = tab.closeButton
            val inside = ev.rawX >= loc[0] && ev.rawX < loc[0] + b.width && ev.rawY >= loc[1] && ev.rawY < loc[1] + b.height
            if (!inside) tab.collapse()
        }
    }

    /** 有输出的会话进入「运行中」：标签上光标闪、底边流光，2 秒没输出就停。 */
    private fun markOutputById(id: String) {
        val tab = tabViews[id] ?: return
        if (tab.markOutput(SystemClock.uptimeMillis())) startTicker()
    }

    private fun markOutput(session: TerminalSession) {
        val id = manager.sessions.firstOrNull { it.session === session }?.id ?: return
        markOutputById(id)
    }

    /** 「运行中」动画按帧走，只在主屏看得见时走；没有运行中的标签就停。 */
    private val ticker = Choreographer.FrameCallback {
        tickerPosted = false
        if (!started || isDestroyed) return@FrameCallback
        val now = SystemClock.uptimeMillis()
        var any = false
        for (tab in tabViews.values) if (tab.tick(now)) any = true
        if (any) startTicker()
    }

    private fun startTicker() {
        if (tickerPosted || !started) return
        tickerPosted = true
        Choreographer.getInstance().postFrameCallback(ticker)
    }

    private fun stopTicker() {
        if (!tickerPosted) return
        tickerPosted = false
        Choreographer.getInstance().removeFrameCallback(ticker)
    }

    private fun confirmClose(entry: SessionManager.Entry) {
        showDialog(getString(R.string.main_close_title, entry.name), getString(R.string.main_close_body), mono = false,
            DialogButton(getString(R.string.common_cancel), BtnStyle.TONAL) {},
            DialogButton(getString(R.string.main_close_session), BtnStyle.DANGER) { closeSession(entry) })
    }

    /**
     * 点到了终端里的链接：先确认再打开。链接来自终端输出（可能是 Agent 写的，OSC 8 显示的文字也可以和地址不一样），
     * 所以框里显示完整地址；只有 http(s) 和 mailto 能直接打开，别的（file:// 等）只能复制。
     *
     * 屏幕上直接看得见地址的 http(s) 链接可以选「本会话不再询问」（记在 [SessionManager.Entry] 上，会话关了就没了）。
     * [shown] 不为 null 是 OSC 8 链接、显示的文字和地址不一样：两样都写出来，每次都问。
     */
    private fun showLink(uri: String, shown: String?) {
        val scheme = uri.substringBefore(':').lowercase(java.util.Locale.ROOT)
        val openable = scheme in setOf("http", "https", "mailto")
        val entry = current
        val canTrust = shown == null && entry != null && (scheme == "http" || scheme == "https")
        if (canTrust && entry?.openLinksDirectly == true) {
            openLink(uri)
            return
        }
        val trust = if (!canTrust) null else checkRow(getString(R.string.main_link_dont_ask))
        val buttons = buildList {
            add(DialogButton(getString(R.string.common_copy), if (openable) BtnStyle.TONAL else BtnStyle.PRIMARY) {
                copyToClipboard(uri)
                Toast.makeText(this@MainActivity, getString(R.string.main_link_copied), Toast.LENGTH_SHORT).show()
            })
            if (openable) add(DialogButton(getString(R.string.main_link_open), BtnStyle.PRIMARY) {
                if (trust?.isChecked == true) entry?.openLinksDirectly = true
                openLink(uri)
            })
        }
        showDialog(getString(if (openable) R.string.main_link_title else R.string.main_link_title_copy), uri, mono = true, *buttons.toTypedArray(),
            lead = shown?.takeIf { it.isNotBlank() }?.let { getString(R.string.main_link_shown_as, it) }, extra = trust)
    }

    private fun openLink(uri: String) {
        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE)
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, getString(R.string.main_link_no_app), Toast.LENGTH_SHORT).show()
        }
    }

    /** 对话框里的一行复选框 */
    private fun checkRow(label: String) = android.widget.CheckBox(this).apply {
        text = label
        textSize = 14f
        setTextColor(Palette.TEXT)
        background = null
        buttonTintList = null
        buttonDrawable = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_checked), checkboxDrawable(true))
            addState(intArrayOf(), checkboxDrawable(false))
        }
        // 换勾选图时系统会把最小高度改成图的高度，所以放在它后面
        minHeight = dp(48)
        setPadding(dp(12), 0, 0, 0)
    }

    private class DialogButton(val label: String, val style: BtnStyle, val onClick: () -> Unit) {
        var view: TextView? = null
    }

    /** 主屏的居中对话框（关会话确认、链接）：OVERLAY 底、圆角 20，按钮一排平分。 */
    private fun showDialog(
        title: String, body: String, mono: Boolean, vararg buttons: DialogButton,
        lead: String? = null, extra: View? = null, onCancel: (() -> Unit)? = null,
        /** 对话框关了（参数：是不是静默收起的，见 [dismissQuietly]） */
        onDismissed: ((quiet: Boolean) -> Unit)? = null,
    ): android.app.Dialog {
        closeDialog?.let { dismissQuietly(it) }
        val dialog = android.app.Dialog(this, R.style.AnttyDialog)
        var decided = false
        fun button(b: DialogButton) = styledButton(b.label, b.style) { decided = true; dialog.dismiss(); b.onClick() }.also { b.view = it }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (!Palette.GLASS) background = rounded(Palette.OVERLAY, 20f)
            setPadding(dp(24), dp(24), dp(24), dp(20))
            addView(TextView(context).apply {
                text = title
                textSize = 18f
                setTextColor(Palette.TEXT)
                typeface = dev.antty.ui.UiType.SEMIBOLD
                isAccessibilityHeading = true
            })
            if (lead != null) addView(TextView(context).apply {
                text = lead
                textSize = 14f
                setTextColor(Palette.TEXT_DIM)
                setLineSpacing(0f, 1.4f)
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
            if (body.isNotEmpty()) addView(TextView(context).apply {
                text = body
                setTextColor(if (mono) Palette.TEXT else Palette.TEXT_DIM)
                if (mono) {
                    textSize = 13f
                    typeface = dev.antty.ui.Fonts.mono(context)
                    // 长地址最多显示 6 行，中间省略；完整地址在复制里
                    maxLines = 6
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setTextIsSelectable(true)
                } else {
                    textSize = 14f
                }
                setLineSpacing(0f, if (mono) 1.25f else 1.4f)
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(if (lead != null) 12 else 8) })
            // 能滚动的内容放不下时自己变矮，按钮总在屏幕里
            if (extra != null) addView(extra, LinearLayout.LayoutParams(MATCH, WRAP, if (extra is android.widget.ScrollView) 1f else 0f).apply { topMargin = dp(16) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                buttons.forEachIndexed { i, b ->
                    addView(button(b), LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) marginStart = dp(8) })
                }
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(20) })
        }
        dialog.setContentView(android.widget.FrameLayout(this).apply {
            if (!Palette.GLASS) setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(content)
        })
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener {
            if (closeDialog === dialog) closeDialog = null
            val quiet = quietDialogs.remove(dialog)
            onDismissed?.invoke(quiet)
            if (quiet) return@setOnDismissListener
            if (!decided) onCancel?.invoke()
            restoreTerminalFocus()
            // 被这个顶掉过的主机公钥确认、SSH 失败：这个关了再接着报（点按钮已经开了新对话框时不抢）
            if (closeDialog == null) showNextHostKey()
            if (closeDialog == null) showNextSshFailure()
        }
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setDimAmount(0.6f)
        }
        closeDialog = dialog
        dialog.show()
        updateCloseDialogWidth(dialog)
        return dialog
    }

    // ---------- SSH ----------

    /** 打开设置里的「SSH 主机与密钥」 */
    private fun openSshSettings() {
        startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SCREEN, "SSH"))
    }

    /** 连一台 SSH 主机：用密钥的直接连，密码登录的先问密码（不保存） */
    private fun connectSsh(hostId: String) {
        val host = manager.ssh.host(hostId) ?: return
        if (host.keyId != null) {
            if (manager.ssh.privateKey(host.keyId) == null) {
                Toast.makeText(this, getString(R.string.ssh_key_locked), Toast.LENGTH_SHORT).show()
                return
            }
            startSsh(host, null)
            return
        }
        val input = android.widget.EditText(this).apply {
            textSize = 15f
            setTextColor(Palette.TEXT)
            typeface = dev.antty.ui.Fonts.mono(context)
            background = rounded(Palette.FILL, 12f)
            setPadding(dp(12), 0, dp(12), 0)
            isSingleLine = true
            // setSingleLine 会把最小高度改回一行，所以放在它后面
            minHeight = dp(44)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            contentDescription = getString(R.string.ssh_password_title, host.address)
        }
        val dialog = showDialog(getString(R.string.ssh_password_title, host.address), "", mono = false,
            DialogButton(getString(R.string.common_cancel), BtnStyle.TONAL) {},
            DialogButton(getString(R.string.ssh_connect), BtnStyle.PRIMARY) { startSsh(host, input.text.toString()) },
            extra = input)
        input.setOnEditorActionListener { _, _, _ ->
            val pw = input.text.toString()
            dialog.dismiss()
            startSsh(host, pw)
            true
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        input.requestFocus()
    }

    private fun startSsh(host: dev.antty.ssh.SshHost, password: String?) {
        val (cols, rows) = engineView.shellGrid()
        val entry = manager.openSsh(host, password, cols, rows)
        if (entry == null) {
            Toast.makeText(this, getString(R.string.ssh_start_failed), Toast.LENGTH_SHORT).show()
            return
        }
        bindSessionCallbacks(entry)
        show(entry)
    }

    /** 收起对话框，不算用户取消（被别的对话框顶掉、请求已经不用答了、界面要销毁） */
    private fun dismissQuietly(dialog: android.app.Dialog) {
        // 已经在关（用户点了按钮，关闭回调还没到）：照常走完，不改成静默
        if (dialog.isShowing) quietDialogs += dialog
        if (dialog === hostKeyDialog) {
            hostKeyDialog = null
            shownHostKey = null
        }
        if (dialog === failureDialog) {
            failureDialog = null
            shownFailure = null
        }
        dialog.dismiss()
    }

    /** 等确认的主机公钥变了：答过 / 超时 / 会话关了的收起，还有没问的就问 */
    private fun syncHostKeys(list: List<SessionManager.HostKeyRequest>) {
        val shown = shownHostKey
        if (shown != null && (shown.answered || shown !in list)) {
            hostKeyDialog?.let { dismissQuietly(it) }
            shownHostKey = null
        }
        showNextHostKey()
    }

    private fun showNextHostKey() {
        if (isFinishing || isDestroyed || shownHostKey != null) return
        val req = manager.hostKeyRequests.value.firstOrNull { !it.answered } ?: return
        showHostKeyPrompt(req)
    }

    /**
     * 主机公钥要人确认（连接线程在等）：新的用主按钮，变了的用危险色。用户关掉对话框算拒绝；
     * 被别的对话框顶掉、界面重建时不算，请求还在 [SessionManager.hostKeyRequests] 里，之后接着问。
     */
    private fun showHostKeyPrompt(req: SessionManager.HostKeyRequest) {
        val changed = req.status == dev.antty.ssh.HostKeyStatus.CHANGED
        val addr = req.host.address
        var self: android.app.Dialog? = null
        self = showDialog(
            getString(if (changed) R.string.ssh_hostkey_changed_title else R.string.ssh_hostkey_new_title, addr),
            "${req.algorithm}\n${req.fingerprint}", mono = true,
            DialogButton(getString(R.string.common_deny), BtnStyle.TONAL) { req.respond(false) },
            DialogButton(getString(if (changed) R.string.ssh_hostkey_replace else R.string.ssh_hostkey_trust),
                if (changed) BtnStyle.DANGER else BtnStyle.PRIMARY) { req.respond(true) },
            lead = getString(if (changed) R.string.ssh_hostkey_changed_lead else R.string.ssh_hostkey_new_lead),
            onCancel = { req.respond(false) },
            // 按对话框比：同一个请求被顶掉后重新弹出时，旧对话框迟到的关闭回调不清掉新的
            onDismissed = { _ ->
                if (hostKeyDialog === self) {
                    shownHostKey = null
                    hostKeyDialog = null
                }
            },
        )
        // showDialog 顶掉旧对话框时会清掉这两个，所以放在它后面
        hostKeyDialog = self
        shownHostKey = req
    }

    /** 报最新一条用户还没看过的 SSH 失败（已经在报就不动） */
    private fun showNextSshFailure() {
        if (isFinishing || isDestroyed || shownFailure != null) return
        val entry = manager.pendingSshFailure() ?: return
        val reason = entry.exitReason ?: return manager.ackSshFailure(entry)
        shownFailure = entry
        showSshFailure(entry, reason)
    }

    /** SSH 会话失败：按机器码给一句话，细节（英文）放在下面。用户关掉才算看过，静默收起（界面重建、被顶掉）的之后再报 */
    private fun showSshFailure(entry: SessionManager.Entry, reason: String) {
        val parts = reason.split(":", limit = 3)
        val msg = when (parts.getOrNull(1)) {
            "connect" -> R.string.ssh_fail_connect
            "host_key" -> R.string.ssh_fail_host_key
            "auth" -> R.string.ssh_fail_auth
            else -> R.string.ssh_fail_session
        }
        var self: android.app.Dialog? = null
        self = showDialog(getString(R.string.ssh_failed_title), parts.getOrNull(2).orEmpty(), mono = true,
            DialogButton(getString(R.string.common_close), BtnStyle.TONAL) {},
            DialogButton(getString(R.string.common_retry), BtnStyle.PRIMARY) { entry.sshHostId?.let { connectSsh(it) } },
            lead = getString(msg),
            onDismissed = { quiet ->
                if (failureDialog === self) {
                    failureDialog = null
                    shownFailure = null
                }
                if (!quiet) manager.ackSshFailure(entry)
            })
        failureDialog = self
    }

    private fun approvalCardHostWidth(): Int =
        if (metrics.widthDp > LayoutMetrics.APPROVAL_CARD_MAX_WIDTH_DP + 24) dp(LayoutMetrics.APPROVAL_CARD_MAX_WIDTH_DP + 24) else MATCH

    private fun updateCloseDialogWidth(dialog: android.app.Dialog) {
        val maxDp = LayoutMetrics.SHEET_CENTER_MAX_WIDTH_DP
        if (Palette.GLASS) return dialog.glassPanel(dp(minOf(metrics.widthDp - 48, maxDp)), null)
        dialog.window?.setLayout(if (metrics.widthDp > maxDp) dp(maxDp) else MATCH, WRAP)
    }

    private fun applyWindowMetrics(next: LayoutMetrics) {
        if (kotlin.math.abs(next.widthDp - metrics.widthDp) < 2 && kotlin.math.abs(next.heightDp - metrics.heightDp) < 2) return
        metrics = next
        if (::card.isInitialized) {
            val lp = cardHost.layoutParams as FrameLayout.LayoutParams
            val w = approvalCardHostWidth()
            if (lp.width != w) {
                lp.width = w
                cardHost.layoutParams = lp
            }
            card.applyMetrics(next)
        }
        if (::keyboard.isInitialized) {
            keyboard.applyMetrics(next)
            // 竖屏键盘比横屏窗口还高：转过去的那一次布局里终端高度是 0，系统会清掉它的焦点。换好尺寸后还给它
            if (keyboard.visibility == View.VISIBLE) keyboard.post { if (currentFocus == null) restoreTerminalFocus() }
        }
        closeDialog?.let { updateCloseDialogWidth(it) }
    }

    /** 结束会话的进程；结束后切到下一个会话（没有了就显示引导）。 */
    private fun closeSession(entry: SessionManager.Entry) {
        // 确认框开着时会话可能已经自己结束了（exit），那时已经切走，不要再结束一次
        if (manager.sessions.none { it === entry }) return
        val classic = entry.session
        if (classic != null) {
            if (classic.isRunning) classic.finishIfRunning()
            else sessionClient.onSessionFinished(classic)
        } else {
            manager.closeEngine(entry)
        }
    }

    // ---------- 终端大小和放大 ----------

    /** 终端四周留白的颜色：大小固定时和网格外面一样压暗 */
    private fun frameColor(): Int =
        dev.antty.ui.Themes.blend(Palette.TERMINAL_BG, android.graphics.Color.BLACK, if (engineView.visibility == View.VISIBLE) engineView.shade else 0f)

    /** 大小、放大状态变了：大小条和终端四周跟着变 */
    private fun viewChanged() {
        sizeBar.update(sizeState())
        if (!glassOn && !glassBare && terminalFrame.background !== imageBg) terminalFrame.setBackgroundColor(frameColor())
    }

    /** 双指缩放、点当前标签时浮出大小条。 */
    private fun showSize() {
        val s = sizeState()
        if (s.cols > 0) sizeBar.show(s)
    }

    private fun sizeState(): SizeBar.State {
        if (current?.isNewEngine != true) {
            val e = if (current == null) null else terminal.mEmulator
            return SizeBar.State(e?.mColumns ?: 0, e?.mRows ?: 0, fixed = false, zoom = null, controls = false)
        }
        val f = engineView.fixedSize
        return SizeBar.State(f?.cols ?: engineView.gridCols, f?.rows ?: engineView.gridRows, f != null,
            if (engineView.zoomed) engineView.zoomFactor else null, controls = true)
    }

    /** 「终端大小」对话框 */
    private fun pickSize() {
        val wide = resources.configuration.screenWidthDp >= 600
        val picker = SizePicker(this, engineView.fixedSize, engineView.screenGrid().let { (c, r) -> GridSize.of(c, r) }, columns = if (wide) 6 else 3)
        val all = checkRow(getString(R.string.size_all)).apply {
            isChecked = manager.settings.settings.value.terminal.sizeScope == Settings.SizeScope.ALL
        }
        val extra = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(picker, LinearLayout.LayoutParams(MATCH, WRAP))
                addView(all, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
            })
        }
        showDialog(getString(R.string.size_title), "", mono = false,
            DialogButton(getString(R.string.common_cancel), BtnStyle.TONAL) {},
            DialogButton(getString(R.string.common_apply), BtnStyle.PRIMARY) {
                if (picker.valid) applySize(picker.picked, all.isChecked)
            }.also { b -> picker.onChange = { b.view?.apply { isEnabled = picker.valid; alpha = if (picker.valid) 1f else .4f } } },
            extra = extra)
    }

    /** 改终端大小（null 跟随屏幕）：只改当前会话，或者写进设置、所有会话一起改 */
    private fun applySize(size: GridSize?, all: Boolean = manager.settings.settings.value.terminal.sizeScope == Settings.SizeScope.ALL) {
        val entry = current?.takeIf { it.isNewEngine } ?: return
        val shared = manager.settings.settings.value.terminal.sizeScope == Settings.SizeScope.ALL
        ui.launch {
            if (all || shared) withContext(Dispatchers.IO) {
                manager.settings.update { s ->
                    s.copy(terminal = if (all) s.terminal.copy(sizeScope = Settings.SizeScope.ALL, size = size?.toString() ?: Settings.SIZE_AUTO)
                    else s.terminal.copy(sizeScope = Settings.SizeScope.SESSION))
                }
            }
            if (!all) entry.view.size = size
            manager.syncSizes()
            if (entry === current) {
                engineView.sizeChanged()
                showSize()
            }
        }
    }

    /**
     * 终端配色跟着主题走（设计稿 v0.4 默认 Tokyo Night 16 色，光标用主题自己的光标色），已经包含配置文件里的逐项覆盖。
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
        manager.sessions.forEach { it.session?.emulator?.mColors?.reset() }
        manager.applyThemeToEngineSessions()
    }

    /** 状态栏 / 导航栏图标：深色主题用浅色图标，浅色主题用深色图标（insetsController 要在 setContentView 之后才有）。 */
    private fun applySystemBars() {
        val light = !Palette.DARK && !splashBars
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
        applyTerminalImage(s.appearance.terminalImage)
        if (!s.appearance.holidaySnow) endSnow() else snow?.style = s.appearance.snowStyle
    }

    /**
     * 配色变了就重建整个界面（简单可靠：所有颜色都在建界面时读）。界面看不见时先不重建，
     * 回到前台（onResume）再比，免得在设置页里连换几个主题时后台白白重建几次。返回 true 表示要重建了。
     */
    private fun checkPalette(): Boolean {
        if (recreating) return true
        val langChanged = Build.VERSION.SDK_INT < 33 && dev.antty.ui.AppLocale.effectiveTag(this) != localeTag
        if ((Palette.version == paletteVersion && !langChanged) || !started) return false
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

    /** 终端设置实时生效，不重建界面。回滚行数和终端引擎只对新会话生效。 */
    private fun applyTerminalSettings(t: Settings.Terminal) {
        val old = appliedTerminal
        appliedTerminal = t
        // 先设字号：渲染器在 setTextSize 里才创建，字体要在它之后设
        val px = dp(pinchDp ?: t.fontSize)
        val sizeChanged = old == null || px != fontPx
        val fontChanged = old == null || old.font != t.font
        if (sizeChanged) {
            fontPx = px
            terminal.setTextSize(px)
        }
        if (fontChanged) terminal.setTypeface(Fonts.terminal(this, manager.settings, t.font))
        if (old != null && (sizeChanged || fontChanged)) {
            engineView.setRasterizer(newRasterizer())
        }
        engineView.pinch = t.pinch
        engineView.zoomDrag = t.zoomDrag
        engineView.fullscreenCols = t.fullscreenCols
        manager.syncSizes()
        engineView.sizeChanged()
        // 经典引擎：自绘光标；新引擎：GPU 弹簧光标（形状与 DECSCUSR 同步）
        cursorView.style = t.cursorStyle
        cursorView.blink = t.cursorBlink
        cursorView.blinkPeriodMs = t.cursorBlinkPeriodMs.toLong()
        // 新引擎：任何光标相关设置变了都整体同步（形状、闪烁、速度、移动动画、拖尾、特效）
        if (old == null || old.cursorStyle != t.cursorStyle || old.cursorBlink != t.cursorBlink ||
            old.cursorBlinkPeriodMs != t.cursorBlinkPeriodMs || old.cursorAnimation != t.cursorAnimation ||
            old.cursorTrail != t.cursorTrail || old.cursorTrailLength != t.cursorTrailLength ||
            old.cursorEffect != t.cursorEffect || old.cursorGlow != t.cursorGlow
        ) {
            engineView.setCursor(t)
        }
    }

    private fun applyKeyboardSettings(k: Settings.Keyboard) {
        if (::imeGlyph.isInitialized && k.imeButton != imeButtonCfg) {
            imeButtonCfg = k.imeButton
            imeGlyph.kind = if (k.imeButton.icon == Settings.ImeIcon.KEYBOARD) Icon.Kind.KEYBOARD else Icon.Kind.GLOBE
            if (composeBar.visibility == View.VISIBLE) layoutCompose(composeSpring.value)
        }
        if (k.capsLockAction != Settings.CapsLockAction.CTRL) remappedCtrlDown = false
        keyboard.haptics = k.haptics
        keyboard.keyPreview = k.keyPreview
        engineView.allowSystemIme = !k.blockSystemIme
        syncPhysicalKeyboardMode(fromAttachChange = false)
        if (k.blockSystemIme == blockIme) return
        blockIme = k.blockSystemIme
        // 「插一句」开着时窗口本来就放开了系统输入法，收起时按新设置处理
        if (composeOpen) return
        if (blockIme) {
            // 已经弹出来的系统键盘先收起，再恢复屏蔽
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(activeTerminalView().windowToken, 0)
            window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        }
    }

    /** 检测是否接有外置字母实体键盘（蓝牙 / USB / 平板触点键盘；排除音量键、触控笔等非字母键盘）。 */
    private fun detectHardwareKeyboard(): Boolean {
        val cfg = resources.configuration
        if (cfg.keyboard != Configuration.KEYBOARD_NOKEYS && cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO) {
            return true
        }
        return InputDevice.getDeviceIds().any { id ->
            val d = InputDevice.getDevice(id) ?: return@any false
            !d.isVirtual && d.isExternal &&
                (d.sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                d.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
        }
    }

    private fun syncPhysicalKeyboardMode(fromAttachChange: Boolean) {
        val hw = detectHardwareKeyboard()
        hasHardwareKeyboard = hw
        val k = manager.settings.settings.value.keyboard
        val physical = k.layout == Settings.KeyboardLayout.PHYSICAL || (k.autoPhysicalKeyboard && hw)
        val wasPhysical = keyboard.physicalMode
        keyboard.physicalMode = physical
        if (::keyboardToggleBtn.isInitialized) {
            keyboardToggleBtn.contentDescription = if (physical) getString(R.string.main_keyboard_expand_physical) else getString(R.string.main_keyboard_expand)
        }
        if (fromAttachChange && k.autoPhysicalKeyboard && keyboard.visibility == View.VISIBLE) {
            if (physical && !wasPhysical) keyboard.barOnly = true
            else if (!physical && wasPhysical) keyboard.barOnly = keyboard.defaultBarOnly()
        }
        if (hw && !blockIme && !composeOpen) {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(activeTerminalView().windowToken, 0)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转、分屏后原来锁的终端高度没意义了
        contentSlot.cap = 0
        applyWindowMetrics(LayoutMetrics.from(this))
        syncPhysicalKeyboardMode(fromAttachChange = true)
    }

    /** 不屏蔽系统输入法时，点终端弹出系统键盘（已连接实体键盘、内置键盘展开或输入栏打开时不弹）。 */
    private fun showSystemIme() {
        if (blockIme || hasHardwareKeyboard || keyboard.visibility == View.VISIBLE || composeOpen) return
        getSystemService(InputMethodManager::class.java).showSoftInput(activeTerminalView(), 0)
    }

    // ---------- 键盘 ----------

    private fun setKeyboard(open: Boolean, forceFull: Boolean = false) {
        if (open) {
            // 输入法输入行开着：收回成按钮再展开内置键盘
            if (composeOpen) setCompose(false, toKeyboard = true) else showKeyboard(forceFull)
            return
        }
        if (composeOpen) setCompose(false)
        keyboard.visibility = View.GONE
        resetComposeBar()
        bottomBar.visibility = View.VISIBLE
        bottomDivider.visibility = View.VISIBLE
        activeTerminalView().requestFocus()
    }

    /** 展开内置键盘，上方右侧留着收成按钮的输入行（点它换系统输入法） */
    private fun showKeyboard(forceFull: Boolean = false) {
        // 展开内置键盘时收起系统键盘（不屏蔽系统输入法时可能开着）
        if (!blockIme) getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(activeTerminalView().windowToken, 0)
        keyboard.barOnly = !forceFull && keyboard.defaultBarOnly()
        keyboard.visibility = View.VISIBLE
        bottomBar.visibility = View.GONE
        // 打磨稿 01b：键盘直接接在输出区下面，中间没有分隔线
        bottomDivider.visibility = View.GONE
        composeBar.visibility = View.VISIBLE
        composeDocked = false
        layoutCompose(composeSpring.value)
        activeTerminalView().requestFocus()
    }

    private fun restoreTerminalFocus() {
        if (isDestroyed || !envReady) return
        if (composeOpen || plusMenu.isOpen) return
        activeTerminalView().requestFocus()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (plusMenu.isOpen) plusMenu.collapse()
        else if (tabViews.values.any { it.revealed }) {
            tabViews.values.forEach { it.collapse() }
            restoreTerminalFocus()
        }
        else if (engineView.selecting) {
            engineView.clearSelection()
            restoreTerminalFocus()
        }
        else if (composeOpen) setCompose(false)
        else if (keyboard.visibility == View.VISIBLE) setKeyboard(false)
        // 关了「关闭界面后继续运行」：返回就是退出（Android 12 起默认只是退到后台），onDestroy 里结束会话
        else if (!manager.settings.settings.value.session.keepRunning) finish()
        else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun unicodeChar(event: KeyEvent, keyCode: Int, meta: Int): Int {
        val target = if (keyCode == event.keyCode) event else KeyEvent(
            event.downTime, event.eventTime, event.action, keyCode,
            event.repeatCount, meta, event.deviceId, event.scanCode, event.flags, event.source,
        )
        return target.getUnicodeChar(meta)
    }

    private fun codepointToString(cp: Int): String? =
        if (cp > 0 && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else null

    private fun isModifierOrLockKey(keyCode: Int): Boolean =
        KeyEvent.isModifierKey(keyCode) ||
            keyCode == KeyEvent.KEYCODE_CAPS_LOCK ||
            keyCode == KeyEvent.KEYCODE_NUM_LOCK ||
            keyCode == KeyEvent.KEYCODE_SCROLL_LOCK ||
            keyCode == KeyEvent.KEYCODE_FUNCTION ||
            keyCode == KeyEvent.KEYCODE_SYM

    private fun isSystemPassThrough(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_MUTE,
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_APP_SWITCH,
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_REWIND,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        KeyEvent.KEYCODE_CAMERA,
        KeyEvent.KEYCODE_CALL,
        KeyEvent.KEYCODE_ENDCALL,
        KeyEvent.KEYCODE_ASSIST,
        KeyEvent.KEYCODE_VOICE_ASSIST,
        KeyEvent.KEYCODE_BRIGHTNESS_DOWN,
        KeyEvent.KEYCODE_BRIGHTNESS_UP,
        KeyEvent.KEYCODE_SLEEP,
        KeyEvent.KEYCODE_WAKEUP -> true
        else -> false
    }

    private fun withOneShot(meta: Int): Int =
        meta or (if (keyboard.consumeCtrl()) KeyEvent.META_CTRL_ON else 0) or (if (keyboard.consumeAlt()) KeyEvent.META_ALT_ON else 0)

    /** 按外置键盘设置改写 CapsLock / Meta / Back 键码与修饰状态；返回 null 表示忽略该键。 */
    private fun remapHardwareKey(event: KeyEvent, k: Settings.Keyboard): Pair<Int, Int>? {
        var code = event.keyCode
        var meta = event.metaState
        val down = event.action == KeyEvent.ACTION_DOWN

        if (code == KeyEvent.KEYCODE_BACK && k.backAsEscape &&
            activeTerminalView().hasFocus() && !engineView.selecting && !terminal.isSelectingText
        ) {
            code = KeyEvent.KEYCODE_ESCAPE
        }

        when (k.capsLockAction) {
            Settings.CapsLockAction.NONE -> Unit
            Settings.CapsLockAction.CTRL -> {
                if (code == KeyEvent.KEYCODE_CAPS_LOCK) {
                    remappedCtrlDown = down
                    code = KeyEvent.KEYCODE_CTRL_LEFT
                }
                meta = meta and KeyEvent.META_CAPS_LOCK_ON.inv()
                if (remappedCtrlDown) {
                    meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                }
            }
            Settings.CapsLockAction.ESC -> {
                if (code == KeyEvent.KEYCODE_CAPS_LOCK) code = KeyEvent.KEYCODE_ESCAPE
                meta = meta and KeyEvent.META_CAPS_LOCK_ON.inv()
            }
        }

        when (k.metaKeyMode) {
            Settings.MetaKeyMode.SUPER -> Unit
            Settings.MetaKeyMode.ALT -> {
                if (code == KeyEvent.KEYCODE_META_LEFT || code == KeyEvent.KEYCODE_META_RIGHT) {
                    code = KeyEvent.KEYCODE_ALT_LEFT
                }
                if ((meta and KeyEvent.META_META_MASK) != 0) {
                    meta = (meta and KeyEvent.META_META_MASK.inv()) or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
                }
            }
            Settings.MetaKeyMode.IGNORE -> {
                if (code == KeyEvent.KEYCODE_META_LEFT || code == KeyEvent.KEYCODE_META_RIGHT) return null
                meta = meta and KeyEvent.META_META_MASK.inv()
            }
        }

        return code to meta
    }

    private fun handleAppShortcut(keyCode: Int, meta: Int, repeatCount: Int): Boolean {
        val ctrl = (meta and KeyEvent.META_CTRL_MASK) != 0
        val shift = (meta and KeyEvent.META_SHIFT_MASK) != 0
        val alt = (meta and KeyEvent.META_ALT_MASK) != 0

        if (!ctrl && !shift && !alt) {
            when (keyCode) {
                KeyEvent.KEYCODE_COPY -> {
                    if (repeatCount == 0) copySelectionOrWord()
                    return true
                }
                KeyEvent.KEYCODE_PASTE -> {
                    if (repeatCount == 0) KeyboardListener().onPaste()
                    return true
                }
            }
            return false
        }

        if (!ctrl || alt) return false

        return when (keyCode) {
            KeyEvent.KEYCODE_C -> if (shift && repeatCount == 0) { copySelectionOrWord(); true } else false
            KeyEvent.KEYCODE_V -> if (shift && repeatCount == 0) { KeyboardListener().onPaste(); true } else false
            KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD -> {
                stepSize(+1); true
            }
            KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
                stepSize(-1); true
            }
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> if (!shift) {
                if (engineView.zoomed) engineView.endZoom() else setFontSizeDp(Settings.Terminal().fontSize)
                true
            } else false
            KeyEvent.KEYCODE_TAB -> {
                switchTabRelative(if (shift) -1 else +1); true
            }
            in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> if (!shift) {
                if (repeatCount == 0) switchTabIndex(keyCode - KeyEvent.KEYCODE_1)
                true
            } else false
            KeyEvent.KEYCODE_T -> if (shift) { if (repeatCount == 0) newSession(); true } else false
            KeyEvent.KEYCODE_W -> if (shift) { if (repeatCount == 0) current?.let { confirmClose(it) }; true } else false
            KeyEvent.KEYCODE_I -> if (shift) { if (repeatCount == 0) setCompose(true); true } else false
            KeyEvent.KEYCODE_COMMA -> if (shift) {
                if (repeatCount == 0) startActivity(Intent(this, SettingsActivity::class.java))
                true
            } else false
            KeyEvent.KEYCODE_A -> if (shift && card.visibility == View.VISIBLE) {
                if (repeatCount == 0) card.focusSafeDefault()
                true
            } else false
            else -> false
        }
    }

    private fun copySelectionOrWord() {
        if (current?.isNewEngine == true) {
            if (engineView.selecting) {
                val text = engineView.selectedText()
                engineView.clearSelection()
                if (!text.isNullOrEmpty()) copyToClipboard(text)
            } else {
                KeyboardListener().onCopy()
            }
        } else if (terminal.isSelectingText) {
            // 经典引擎处于选区模式时通过复制按钮或触发 onCopy 行为
            KeyboardListener().onCopy()
        }
    }

    /** Ctrl +/-：放大时调倍数，否则调字号 */
    private fun stepSize(delta: Int) {
        if (engineView.zoomed) {
            engineView.stepZoom(delta)
            showSize()
        } else stepFontSize(delta)
    }

    private fun stepFontSize(delta: Int) {
        val now = pinchDp ?: manager.settings.settings.value.terminal.fontSize
        val next = (now + delta).coerceIn(Settings.FONT_SIZE_MIN, Settings.FONT_SIZE_MAX)
        if (fontStepShows(now, next)) setFontSizeDp(next) else showSize()
    }

    /** 固定大小的终端改字号看不出变化时不改，只浮出大小条（上面有放大） */
    private fun fontStepShows(now: Int, next: Int): Boolean = current?.isNewEngine != true || engineView.fontStepShows(now, next)

    private fun setFontSizeDp(dpSize: Int) {
        val target = dpSize.coerceIn(Settings.FONT_SIZE_MIN, Settings.FONT_SIZE_MAX)
        pinchDp = target
        fontPx = dp(target)
        terminal.setTextSize(fontPx)
        engineView.setRasterizer(newRasterizer())
        savePinchLater()
        showSize()
    }

    private fun switchTabRelative(delta: Int) {
        val list = manager.sessions
        if (list.size <= 1) return
        val idx = list.indexOfFirst { it === current }.let { if (it < 0) 0 else it }
        val next = (idx + delta).mod(list.size)
        show(list[next])
    }

    private fun switchTabIndex(index: Int) {
        val list = manager.sessions
        if (index in list.indices) show(list[index])
    }

    private fun sendEngineKey(
        event: KeyEvent,
        keyCode: Int,
        meta: Int,
        down: Boolean,
        repeat: Boolean,
        isMod: Boolean,
    ): Boolean {
        val entry = current?.takeIf { it.isNewEngine } ?: return false
        if (down && !isMod && engineView.selecting) engineView.clearSelection()
        if (down && !isMod) engineView.poke()

        val k = manager.settings.settings.value.keyboard
        val hasLeftAlt = (meta and KeyEvent.META_ALT_LEFT_ON) != 0 ||
            ((meta and KeyEvent.META_ALT_ON) != 0 && (meta and KeyEvent.META_ALT_RIGHT_ON) == 0)
        val altGr = k.rightAltAsAltGr && (meta and KeyEvent.META_ALT_RIGHT_ON) != 0 && !hasLeftAlt
        val hasShortcutMod = (meta and (KeyEvent.META_CTRL_MASK or KeyEvent.META_META_MASK)) != 0 ||
            ((meta and KeyEvent.META_ALT_MASK) != 0 && !altGr)
        val lookupMeta = if (altGr) {
            meta and (KeyEvent.META_CTRL_MASK or KeyEvent.META_META_MASK).inv()
        } else {
            meta and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK).inv()
        }

        val raw = if (isMod) 0 else unicodeChar(event, keyCode, lookupMeta)
        val rawUnshifted = if (isMod) 0 else unicodeChar(event, keyCode, 0)
        val unshifted = if ((rawUnshifted and KeyCharacterMap.COMBINING_ACCENT) != 0) 0 else rawUnshifted

        var text: String? = null
        var composing = deadAccent != 0 && !hasShortcutMod
        if (!isMod) {
            if (down) {
                if (hasShortcutMod) {
                    // 带 Ctrl / 非 AltGr 的 Alt / Meta 时不进入或不参与死键组合（如 Ctrl+C 不该变成 ^ĉ）
                    deadAccent = 0
                    composing = false
                    val plainRaw = if ((raw and KeyCharacterMap.COMBINING_ACCENT) != 0) 0 else raw
                    text = codepointToString(plainRaw)
                } else if ((raw and KeyCharacterMap.COMBINING_ACCENT) != 0) {
                    val accent = raw and KeyCharacterMap.COMBINING_ACCENT_MASK
                    if (deadAccent != 0) {
                        val spacing = KeyCharacterMap.getDeadChar(deadAccent, ' '.code).takeIf { it > 0 } ?: deadAccent
                        codepointToString(spacing)?.let { entry.writeText(it) }
                    }
                    deadAccent = accent
                    composing = true
                    text = null
                } else if (deadAccent != 0) {
                    val accent = deadAccent
                    deadAccent = 0
                    composing = false
                    if (raw > 0) {
                        val combined = KeyCharacterMap.getDeadChar(accent, raw)
                        text = codepointToString(if (combined > 0) combined else raw)
                    } else if (keyCode != KeyEvent.KEYCODE_DEL && keyCode != KeyEvent.KEYCODE_ESCAPE) {
                        text = null
                    }
                } else {
                    composing = false
                    text = codepointToString(raw)
                }
            } else {
                val plainRaw = if ((raw and KeyCharacterMap.COMBINING_ACCENT) != 0) 0 else raw
                text = codepointToString(plainRaw)
            }
        }

        val handled = entry.withEngineHandle { h ->
            NativeEngine.sessionKey(h, keyCode, meta, text, unshifted, down, repeat, composing)
        } ?: false
        return handled || (down && composing)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN && !isSystemPassThrough(k) && k != KeyEvent.KEYCODE_BACK && !KeyEvent.isModifierKey(k)) inputStarted()
        val kbSettings = manager.settings.settings.value.keyboard
        if (k == KeyEvent.KEYCODE_CAPS_LOCK && kbSettings.capsLockAction == Settings.CapsLockAction.CTRL) {
            remappedCtrlDown = event.action == KeyEvent.ACTION_DOWN
        }

        if (event.action == KeyEvent.ACTION_UP && swallowedDownKeys.remove(k)) {
            return true
        }

        if (composeOpen) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (k == KeyEvent.KEYCODE_ESCAPE) {
                    swallowedDownKeys += k
                    setCompose(false)
                    return true
                }
                if ((k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
                    (event.isCtrlPressed || remappedCtrlDown || event.isShiftPressed)
                ) {
                    swallowedDownKeys += k
                    sendCompose()
                    return true
                }
            }
            return super.dispatchKeyEvent(event)
        }
        if (plusMenu.isOpen) {
            val hadTermFocus = activeTerminalView().hasFocus()
            val handled = super.dispatchKeyEvent(event)
            if (handled && event.action == KeyEvent.ACTION_DOWN && !hadTermFocus && activeTerminalView().hasFocus()) {
                swallowedDownKeys += k
            }
            return handled
        }
        if (isSystemPassThrough(k)) return super.dispatchKeyEvent(event)

        if (k == KeyEvent.KEYCODE_BACK &&
            (!kbSettings.backAsEscape || !activeTerminalView().hasFocus() || engineView.selecting || terminal.isSelectingText)
        ) {
            return super.dispatchKeyEvent(event)
        }

        val remapped = remapHardwareKey(event, kbSettings) ?: return true
        val effCode = remapped.first
        val effMeta = remapped.second

        if (kbSettings.appShortcuts && current != null) {
            if (event.action == KeyEvent.ACTION_DOWN && handleAppShortcut(effCode, effMeta, event.repeatCount)) {
                swallowedDownKeys += k
                return true
            }
        }

        if (!activeTerminalView().hasFocus()) {
            if (event.action == KeyEvent.ACTION_DOWN && effCode == KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0 &&
                !card.hasFocus() && !selectionOverlay.hasFocus()
            ) {
                swallowedDownKeys += k
                if (engineView.selecting) engineView.clearSelection()
                tabViews.values.forEach { if (it.revealed) it.collapse() }
                restoreTerminalFocus()
                return true
            }
            val hadTermFocus = activeTerminalView().hasFocus()
            val handled = super.dispatchKeyEvent(event)
            if (handled && event.action == KeyEvent.ACTION_DOWN && !hadTermFocus && activeTerminalView().hasFocus()) {
                swallowedDownKeys += k
            }
            return handled
        }

        if (current?.isNewEngine == true) {
            if (event.action == KeyEvent.ACTION_MULTIPLE) {
                if (k == KeyEvent.KEYCODE_UNKNOWN) {
                    val chars = event.characters
                    if (!chars.isNullOrEmpty()) {
                        engineView.poke()
                        current?.writeText(chars)
                        return true
                    }
                } else {
                    val count = event.repeatCount.coerceAtLeast(1)
                    val isMod = isModifierOrLockKey(effCode)
                    repeat(count) {
                        val m = if (!isMod) withOneShot(effMeta) else effMeta
                        sendEngineKey(event, effCode, m, down = true, repeat = it > 0, isMod = isMod)
                        sendEngineKey(event, effCode, m, down = false, repeat = false, isMod = isMod)
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
            if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                val down = event.action == KeyEvent.ACTION_DOWN
                val isMod = isModifierOrLockKey(effCode)
                val finalMeta = if (down && !isMod) withOneShot(effMeta) else effMeta
                if (sendEngineKey(event, effCode, finalMeta, down, event.repeatCount > 0, isMod)) return true
                if (effCode != k) return true
            }
            return super.dispatchKeyEvent(event)
        }

        // 经典引擎：若发生键位或修饰键重映射（CapsLock/Meta/Back），转发改写后的 KeyEvent（保留原 deviceId）
        if (effCode != k || effMeta != event.metaState) {
            val rewritten = KeyEvent(
                event.downTime, event.eventTime, event.action, effCode,
                event.repeatCount, effMeta, event.deviceId, event.scanCode, event.flags, event.source,
            )
            return terminal.dispatchKeyEvent(rewritten)
        }
        return super.dispatchKeyEvent(event)
    }

    /** 经典与新引擎共用的双指缩放调字号逻辑（每跨过 10% 改 ±1dp，停手后防抖落盘）。 */
    private fun handlePinchScale(scale: Float): Float {
        showSize()
        if (scale in 0.9f..1.1f) return scale
        val now = pinchDp ?: manager.settings.settings.value.terminal.fontSize
        val next = (now + if (scale > 1f) 1 else -1).coerceIn(Settings.FONT_SIZE_MIN, Settings.FONT_SIZE_MAX)
        if (next != now && fontStepShows(now, next)) {
            pinchDp = next
            fontPx = dp(next)
            terminal.setTextSize(fontPx)
            engineView.setRasterizer(newRasterizer())
            savePinchLater()
            showSize()
        }
        return 1.0f
    }

    private inner class KeyboardListener : AnttyKeyboard.Listener {
        override fun onKey(keyCode: Int, meta: Int) {
            inputStarted()
            val now = SystemClock.uptimeMillis()
            if (current?.isNewEngine == true) {
                val m = withOneShot(meta)
                val downEv = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, m, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                val upEv = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, m, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                sendEngineKey(downEv, keyCode, m, down = true, repeat = false, isMod = false)
                sendEngineKey(upEv, keyCode, m, down = false, repeat = false, isMod = false)
                return
            }
            // 和实体键盘一样，作为按键事件交给终端
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                terminal.dispatchKeyEvent(KeyEvent(now, now, action, keyCode, 0, meta, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
            }
        }

        override fun onCopy() {
            if (current?.isNewEngine == true) {
                if (engineView.selecting) {
                    val text = engineView.selectedText()
                    engineView.clearSelection()
                    if (!text.isNullOrEmpty()) copyToClipboard(text)
                } else {
                    val (x, y) = engineView.lastTap ?: (engineView.contentW / 2f to engineView.contentH / 2f)
                    engineView.startSelectionAt(x, y)
                }
                return
            }
            if (terminal.isSelectingText) return // 选择模式下用浮出来的「复制」
            val (x, y) = lastTap ?: (terminal.width / 2f to terminal.height / 2f)
            val now = SystemClock.uptimeMillis()
            val e = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
            terminal.startTextSelectionMode(e)
            e.recycle()
        }

        override fun onPaste() {
            inputStarted()
            val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return
            val text = clip.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: return
            val entry = current ?: return
            if (entry.isNewEngine) {
                engineView.poke()
                entry.withEngineHandle { NativeEngine.sessionPaste(it, text) }
            } else {
                terminal.mEmulator?.paste(text)
            }
        }

        // 收起键盘在键盘工具行最后一个键（打磨稿 01b）
        override fun onCollapse() = setKeyboard(false)
    }

    // ---------- 审批 ----------

    /** 批准卡片开着时收起的输入法按钮让开：它叠在终端右下角，会压住卡片、挨着「允许一次」。 */
    private fun yieldToCard() {
        if (!::cardHost.isInitialized) return
        val hide = cardHost.visibility == View.VISIBLE && !cardLeaving && !composeOpen
        composeSwitch.visibility = if (hide) View.INVISIBLE else View.VISIBLE
    }

    private fun showApprovals(list: List<ApprovalCenter.Pending>) {
        val waiting = list.mapTo(HashSet()) { it.sessionId }
        for ((id, tab) in tabViews) tab.waiting = id in waiting
        if (waiting.isNotEmpty()) {
            skipSplash()
            startTicker()
        }
        // 要人看清命令：有请求等着时先把雪藏起来
        snow?.visibility = if (waiting.isEmpty()) View.VISIBLE else View.INVISIBLE
        // 用户刚点完，盾牌还在变成 ✓ / ×：演完由 onSettled 再来一次
        if (card.settling) return
        val first = list.firstOrNull()
        if (first == null) {
            if (cardHost.visibility != View.VISIBLE || cardLeaving) return
            val hadFocus = card.hasFocus()
            cardLeaving = true
            yieldToCard()
            cardHost.animate().translationY(dp(40).toFloat()).alpha(0f).setDuration(CARD_OUT_MS)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction {
                    cardLeaving = false
                    card.visibility = View.GONE
                    cardHost.visibility = View.GONE
                }.start()
            if (hadFocus) restoreTerminalFocus()
            return
        }
        val entering = cardHost.visibility != View.VISIBLE || cardLeaving
        if (cardLeaving) { cardLeaving = false; cardHost.animate().cancel() }
        // 换了一个请求就从头（标题、命令）开始看；每秒刷新倒计时不动滚动位置
        val fresh = card.visibility != View.VISIBLE || cardHost.tag != first.id
        card.bind(first, list.size, System.currentTimeMillis())
        card.visibility = View.VISIBLE
        cardHost.visibility = View.VISIBLE
        cardHost.tag = first.id
        if (fresh) cardHost.scrollTo(0, 0)
        yieldToCard()
        if (entering) {
            cardHost.translationY = dp(40).toFloat()
            cardHost.alpha = 0f
            cardHost.animate().translationY(0f).alpha(1f).setDuration(CARD_IN_MS)
                .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        }
    }



    // 主屏在前台时审批走卡片，不在前台时走通知（SessionManager 里的 ApprovalNotifier）
    override fun onStart() {
        super.onStart()
        started = true
        manager.visible.value = true
        // 看不见时停掉的「运行中」动画接着走（tick 里会顺便停掉已经过了 2 秒的）
        startTicker()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // 从设置页回来：主题在那边换过就重建
        Palette.apply(manager.settings.settings.value.appearance)
        if (checkPalette()) return
        // 回到前台才闪烁（设置里关了闪烁时光标常亮）
        cursorView.active = true
        // 引导页上的 SSH 主机可能在设置里改过
        if (showingEmpty) buildEmpty()
        if (card.visibility != View.VISIBLE) restoreTerminalFocus()
        maybeShowStartupIssue()
        // 界面不在时断开的 SSH 会话、框弹出后界面重建过的：回来接着报
        showNextSshFailure()
    }

    private fun maybeShowStartupIssue() {
        val issue = startupIssue ?: return
        if (startupIssueShown || isFinishing || isDestroyed) return
        startupIssueShown = true
        val title = getString(
            if (issue == dev.antty.diag.Diagnostics.Issue.CRASH) R.string.main_diag_crash_title
            else R.string.main_diag_boot_title
        )
        showDialog(title, getString(R.string.main_diag_msg), mono = false,
            DialogButton(getString(R.string.main_diag_continue), BtnStyle.TONAL) { clearStartupIssue() },
            DialogButton(getString(R.string.home_diag_save), BtnStyle.PRIMARY) { launchSaveDiagnostic() },
            // 三个按钮一行放不下：复制单独一行，点了不关，接着还能保存
            extra = styledButton(getString(R.string.home_diag_copy)) {
                copyDiagnosticReport(issue == dev.antty.diag.Diagnostics.Issue.BOOT_INCOMPLETE)
            },
            onCancel = { clearStartupIssue() })
    }

    private fun clearStartupIssue() {
        startupIssue = null
        dev.antty.diag.Diagnostics.clearPendingIssue(this)
    }

    private fun copyDiagnosticReport(bootIncomplete: Boolean) {
        val report = dev.antty.diag.Diagnostics.buildReport(this, if (::manager.isInitialized) manager else null, bootIncomplete)
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("antty diagnostic report", report))
        Toast.makeText(this, getString(R.string.home_diag_copied), Toast.LENGTH_SHORT).show()
    }

    private fun launchSaveDiagnostic() {
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown" }.getOrDefault("unknown")
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, dev.antty.diag.Diagnostics.suggestedFileName(version))
        }
        runCatching { startActivityForResult(intent, exportDiagRequest) }
            .onFailure {
                Toast.makeText(this, getString(R.string.home_diag_save_failed), Toast.LENGTH_LONG).show()
                clearStartupIssue()
            }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != exportDiagRequest) return
        val bootIncomplete = startupIssue == dev.antty.diag.Diagnostics.Issue.BOOT_INCOMPLETE
        val uri = data?.data
        if (resultCode == RESULT_OK && uri != null) {
            val report = dev.antty.diag.Diagnostics.buildReport(this, if (::manager.isInitialized) manager else null, bootIncomplete)
            val ok = runCatching {
                contentResolver.openOutputStream(uri)?.use { it.write(report.toByteArray(Charsets.UTF_8)) } ?: error("no stream")
            }.isSuccess
            Toast.makeText(this, getString(if (ok) R.string.home_diag_saved else R.string.home_diag_save_failed), Toast.LENGTH_LONG).show()
            if (ok) clearStartupIssue()
        } else {
            clearStartupIssue()
        }
    }

    private fun clearTransientKeyStates() {
        remappedCtrlDown = false
        deadAccent = 0
        swallowedDownKeys.clear()
        lastClassicKeyIsMod = false
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) clearTransientKeyStates()
    }

    override fun onPause() {
        resumed = false
        cursorView.active = false
        clearTransientKeyStates()
        super.onPause()
    }

    override fun onStop() {
        started = false
        stopTicker()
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
        // 对话框跟着界面收起，不算拒绝：等确认的主机公钥由重建后的界面接着问
        closeDialog?.let { dismissQuietly(it) }
        ui.cancel()
        getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(inputDeviceListener)
        // 解绑新引擎会话上指向本界面的回调，避免会话后台继续运行时泄漏旧 Activity
        boundEngineEntries.forEach { (entry, pair) ->
            if (entry.onEngineOutput === pair.first) entry.onEngineOutput = null
            if (entry.onEngineExit === pair.second) entry.onEngineExit = null
        }
        boundEngineEntries.clear()
        if (::engineView.isInitialized) engineView.release {}
        // 会话守护（画布 09）：关了「关闭界面后继续运行」时，真正退出主屏就结束所有会话。
        // 换主题的 recreate、配置变化不算 finishing，不会误杀
        if (isFinishing && !manager.settings.settings.value.session.keepRunning) manager.closeAll()
        super.onDestroy()
    }

    // ---------- Termux 回调 ----------

    private inner class SessionClient : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            if (changedSession === current?.session) terminal.onScreenUpdated()
            markOutput(changedSession)
        }
        override fun onTitleChanged(changedSession: TerminalSession) = Unit
        override fun onSessionFinished(finishedSession: TerminalSession) {
            manager.finished(finishedSession)
            if (isDestroyed) return
            onSessionFinishedUi()
        }
        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            copyToClipboard(text)
        }
        override fun onPasteTextFromClipboard(session: TerminalSession) = KeyboardListener().onPaste()
        override fun onBell(session: TerminalSession) = Unit
        override fun onColorsChanged(session: TerminalSession) = Unit
        override fun onTerminalCursorStateChange(state: Boolean) = Unit
        /**
         * 模拟器 reset 时来问的初始光标形状。光标由 TerminalCursor 按设置画，这里的值只对「自动」有用：
         * 程序没用 DECSCUSR 设过时是块。固定形状时模拟器记的是什么都无所谓。
         */
        override fun getTerminalCursorStyle(): Int = TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "error", e) }
    }

    private inner class ViewClient : TerminalViewClient {
        override fun onScale(scale: Float): Float = handlePinchScale(scale)
        override fun onSingleTapUp(e: MotionEvent) {
            lastTap = e.x to e.y
            terminal.requestFocus()
            showSystemIme()
        }
        override fun shouldBackButtonBeMappedToEscape(): Boolean =
            manager.settings.settings.value.keyboard.backAsEscape
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) = Unit
        // 有按键：光标常亮、闪烁重新计时（打字时不闪）
        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean {
            lastClassicKeyIsMod = isModifierOrLockKey(keyCode)
            cursorView.touch()
            return false
        }
        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean {
            lastClassicKeyIsMod = false
            return false
        }
        override fun onLongPress(event: MotionEvent): Boolean { lastTap = event.x to event.y; return false }
        // 屏幕键盘上亮着的 CTRL / ALT 作用于下一个键，实体键盘也一样；单独按物理修饰键时不消耗
        override fun readControlKey(): Boolean =
            if (lastClassicKeyIsMod) false else keyboard.consumeCtrl()
        override fun readAltKey(): Boolean =
            if (lastClassicKeyIsMod) false else keyboard.consumeAlt()
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean {
            lastClassicKeyIsMod = false
            cursorView.touch()
            return false
        }
        override fun onEmulatorSet() {
            cursorView.touch()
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
        /** 批准卡片滑进来 / 滑下去的时长。 */
        private const val CARD_IN_MS = 320L
        private const val CARD_OUT_MS = 200L
        /** 设置页要在终端里跑命令（编辑配置文件、环境修复）：打开主屏，新开一个会话跑 [SessionManager.consumeCommand] 给的命令。 */
        const val ACTION_OPEN_CONFIG = "dev.antty.action.OPEN_CONFIG"
        /** 设置页要重置环境：打开主屏，重置 [SessionManager.consumeReset] 给的环境。 */
        const val ACTION_RESET_ENV = "dev.antty.action.RESET_ENV"
        /** 重置前等会话里的进程退出。 */
        private const val RESET_SETTLE_MS = 1500L
        /** 会话接上后最多等这么久提示符，再没有就不等了 */
        private const val SPLASH_LIMIT_MS = 4000L

        private const val TAG = "antty"
        /** 输入行展开 / 收回的弹簧角频率（临界阻尼，约 0.25 秒到位） */
        private const val COMPOSE_OMEGA = 22f
        /** 换到系统输入法时最多等它开始升起多久 */
        private const val IME_SWAP_TIMEOUT_MS = 800L
        /** 输入行换位置时滑过去的时长 */
        private const val COMPOSE_SLIDE_MS = 220L
        private const val PINCH_SAVE_MS = 500L
        /** 玻璃顶栏左右的留白（dp） */
        private const val GLASS_BAR_PAD = 12
        private const val STATE_SESSION = "session"
        private const val STATE_KEYBOARD = "keyboard"
        private const val STATE_PENDING_COMMAND = "pending_command"
        private const val STATE_EMPTY = "empty"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}

/**
 * 只装输出区的一层：子视图贴顶，高度是自己的高度和 [cap] 里较小的一个（cap = 0 不限）。
 * 内置键盘和系统输入法互相切换时用它锁住终端的行数。
 */
private class CappedSlot(context: android.content.Context) : FrameLayout(context) {
    var cap = 0
        set(v) {
            if (field == v) return
            field = v
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val inner = if (cap in 1 until h) MeasureSpec.makeMeasureSpec(cap, MeasureSpec.EXACTLY) else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, inner)
        setMeasuredDimension(measuredWidth, resolveSize(h, heightMeasureSpec))
    }
}
