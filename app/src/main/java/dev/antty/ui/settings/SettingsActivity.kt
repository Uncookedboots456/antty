package dev.antty.ui.settings

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.antty.MainActivity
import dev.antty.R
import dev.antty.session.SessionManager
import dev.antty.settings.ConfigError
import dev.antty.settings.Settings
import dev.antty.settings.SettingsStore
import dev.antty.ui.Icon
import dev.antty.ui.LayoutMetrics
import dev.antty.ui.Palette
import dev.antty.ui.Themes
import dev.antty.ui.dp
import dev.antty.ui.rounded
import dev.antty.ui.surface
import dev.antty.ui.pageGround
import dev.antty.ui.GlassDrawable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 设置里的各个页面，栈里放的就是它们。 */
internal enum class Screen(val titleRes: Int) {
    HOME(R.string.settings_title_home),
    APPEARANCE(R.string.settings_title_appearance),
    FONT(R.string.settings_title_font),
    CURSOR(R.string.settings_title_cursor),
    SIZE(R.string.home_row_size),
    KEYBOARD(R.string.settings_title_keyboard),
    DAEMON(R.string.settings_title_daemon),
    ENV(R.string.settings_title_env),
    ENV_DETAIL(R.string.env_title),
    ENV_COMPAT(R.string.env_compat),
    BRIDGE(R.string.settings_title_bridge),
    REPAIR(R.string.settings_title_repair),
    ABOUT(R.string.settings_title_about),
    SSH(R.string.home_row_ssh),
}

/**
 * 设置（画布 08 首页，以及 04 / 05 / 06 / 09 各子页）。
 *
 * - 一个 Activity，里面用屏幕栈切换子页面：返回键 / 顶栏返回出栈，栈空时关掉。
 * - 页面内容全由当前状态画出来：设置、审批设置、配置文件错误、已记住的授权、会话数任何一个变了，
 *   就重画当前页（保留滚动位置）。换主题后 [Palette.version] 变了，整页按新配色重建。
 * - 普通设置（外观、终端、键盘、会话守护）写进 settings.json，环境里也能改；
 *   审批相关（超时、允许全局）只在 [dev.antty.settings.BridgeConfig]，只能在这里改。
 * - 这个界面允许系统输入法（搜索框、十六进制输入要用），和主屏不一样。
 * - 设计稿里有、现在还做不了的项也列出来，灰色虚线，点了提示「还没做」。
 */
class SettingsActivity : Activity() {

    internal lateinit var manager: SessionManager
    internal val store: SettingsStore get() = manager.settings
    internal val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    /** 屏幕栈和每一层离开时的滚动位置、焦点（出栈时恢复，方向键 / 读屏返回后回到进去的那一行）。 */
    private val stack = ArrayList<Screen>()
    private val scrolls = ArrayList<Int>()
    private val focuses = ArrayList<FocusTags?>()
    internal val screen: Screen get() = stack.last()

    private lateinit var titleView: TextView
    private lateinit var topBarInner: LinearLayout
    private lateinit var header: LinearLayout
    private lateinit var banner: FrameLayout
    private lateinit var search: EditText
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout
    /** 固定在页面底部的操作区，见 [pinFooter]。 */
    private lateinit var footer: LinearLayout
    private lateinit var footerContent: FrameLayout
    /** 整页的根视图：刚进来时由它拿焦点，搜索框不会自动聚焦、不弹输入法。 */
    private lateinit var pageRoot: View
    /** 当前窗口的自适应布局尺寸（随旋转、折叠展开、分屏拖拽实时更新）。 */
    internal var metrics: LayoutMetrics = LayoutMetrics(412, 892)
        private set
    private var sysInsetLeft = 0
    private var sysInsetTop = 0
    private var sysInsetRight = 0
    private var sysInsetBottom = 0
    private var builtVersion = -1
    private var renderQueued = false

    /** 上一次画内容区时的页面；同一页重画时才找回焦点（换页不找）。 */
    private var renderedScreen: Screen? = null

    /**
     * 页面可以暂时挡住重画（比如字号滑条正在拖、或者有焦点 / 读屏焦点时，重建会把它换掉）。
     * 挡住期间的重画记在 [renderDeferred]，页面调 [releaseRender] 后补画。每次画内容区前清空，由页面重新设。
     */
    internal var holdRender: (() -> Boolean)? = null
    private var renderDeferred = false

    /** 防抖的动作（比如读屏调字号），按名字记，离开界面前补做。 */
    private val debounced = HashMap<String, Runnable>()

    /** 首页搜索框里的字；非空时首页只列搜索结果。 */
    internal var query = ""
        private set

    private val dialogs = mutableSetOf<Dialog>()
    private val sheets = mutableSetOf<Sheet>()

    /** 环境检查与修复页：用户取消勾选的修复项（默认全选）。 */
    internal val repairUnchecked = mutableSetOf<dev.antty.sandbox.EnvDoctor.Fix>()
    /** 正在修（按钮变灰，防止连点）。 */
    internal var repairing = false
    /** 主题页正在看深色还是浅色那一组；null = 跟当前主题。每次进主题页时重置。 */
    internal var themeTabDark: Boolean? = null

    /** 字体页导入字体：选文件的请求码。 */
    internal val pickFontRequest = 41
    /** 环境：导入 rootfs 选文件、备份建文件的请求码。 */
    internal val pickRootfsRequest = 42
    internal val backupRequest = 43
    /** 导出诊断报告：建文件（会写入选中的文件）。 */
    internal val exportDiagRequest = 44
    /** SSH 导入私钥：选文件。请求码不能和上面重复：44 曾经撞上诊断导出，选中的私钥文件被报告覆盖。 */
    internal val pickSshKeyRequest = 45
    /** 终端背景：选图片。 */
    internal val pickImageRequest = 46
    /** 主题页：正在读预览用的背景图、要的模糊程度、「图片」卡片上的缩略图。 */
    internal var previewJob: kotlinx.coroutines.Job? = null
    internal var previewBlur = 0
    internal var imageThumb: dev.antty.ui.TerminalImageDrawable? = null

    /** 环境详情页看的是哪个环境（id）。 */
    internal var selectedEnv: String? = null
    /** 等系统文件选择器建好备份文件的环境。 */
    internal var pendingBackup: String? = null
    /** 已经为哪个导入副本弹过确认框（重画时不再弹）。 */
    internal var shownImportConfirm: String? = null

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(dev.antty.ui.AppLocale.wrap(newBase))
    }

    /** 建界面时的界面语言；变了就重建（API 33 以下系统不会替我们重建）。 */
    private var localeTag = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = SessionManager.get(this)
        metrics = LayoutMetrics.from(this)
        localeTag = dev.antty.ui.AppLocale.effectiveTag(this)
        val saved = savedInstanceState?.getStringArrayList(KEY_STACK)?.mapNotNull { n -> Screen.entries.firstOrNull { it.name == n } }
        stack += saved?.takeIf { it.isNotEmpty() && it.first() == Screen.HOME } ?: listOf(Screen.HOME)
        while (scrolls.size < stack.size) scrolls += 0
        while (focuses.size < stack.size) focuses += null
        query = savedInstanceState?.getString(KEY_QUERY).orEmpty()
        selectedEnv = savedInstanceState?.getString(KEY_ENV)
        pendingBackup = savedInstanceState?.getString(KEY_BACKUP)
        // 主屏直接打开某一页（只有进程内的 intent 能到这里：Activity 没导出）
        if (saved == null) intent.getStringExtra(EXTRA_SCREEN)?.let { n -> Screen.entries.firstOrNull { it.name == n } }
            ?.takeIf { it != Screen.HOME }?.let { stack += it; scrolls += 0; focuses += null }
        build()

        // 任何一项状态变了就重画当前页；连着变几次只画一次
        ui.launch {
            store.settings.collect {
                // 配色由 SessionManager 在后台线程套用；这里再套一次（一样时什么也不做），
                // 保证重画时 Palette 已经是新的，不会差一拍
                Palette.apply(it.appearance)
                requestRender()
            }
        }
        ui.launch { store.bridge.collect { requestRender() } }
        ui.launch { store.imageVersion.collect { requestRender() } }
        ui.launch { store.error.collect { requestRender() } }
        ui.launch { manager.approvals.remembered.collect { requestRender() } }
        ui.launch { manager.count.collect { requestRender() } }
        ui.launch { manager.envCheck.collect { requestRender() } }
        // 特权来源的状态（连上、断开、授权）变了重画「权限与桥接」
        manager.router.sources.forEach { src -> ui.launch { src.status.collect { requestRender() } } }
        ui.launch { manager.jobs.state.collect { requestRender() } }
        ui.launch { manager.envsVersion.collect { requestRender() } }
        ui.launch { manager.ssh.version.collect { requestRender() } }
        // 主屏还没查过（比如直接从设置进来）就在这里查
        manager.checkEnvOnce()
    }

    override fun onResume() {
        super.onResume()
        // 电池优化的状态、导入的字体、特权来源（Shizuku 刚装上 / 启动）可能在别处改了
        manager.router.sources.forEach { runCatching { it.probe() } }
        requestRender()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(KEY_STACK, ArrayList(stack.map { it.name }))
        outState.putString(KEY_QUERY, query)
        outState.putString(KEY_ENV, selectedEnv)
        outState.putString(KEY_BACKUP, pendingBackup)
    }

    override fun onPause() {
        // 还在防抖里的保存（字号）立即做掉，免得离开界面就丢
        flushDebounced()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshMetrics(LayoutMetrics.from(this))
    }

    override fun onDestroy() {
        ui.cancel()
        handler.removeCallbacksAndMessages(null)
        dialogs.toList().forEach { runCatching { it.dismiss() } }
        sheets.clear()
        super.onDestroy()
    }

    // ---------- 骨架 ----------

    /** 按当前配色建整个界面：顶栏、首页的提示条和搜索框、可滚动的内容区。 */
    private fun build() {
        builtVersion = Palette.version
        // 换主题后整页重建，滚动位置照旧
        val oldY = if (::scroll.isInitialized) scroll.scrollY else scrolls.last()
        // 换主题时整页换掉，焦点要在旧内容区还在时记下
        val focus = captureFocus()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (!Palette.GLASS) setBackgroundColor(Palette.SCREEN)
        }
        // targetSdk 35 强制全面屏：自己让出状态栏、导航栏、挖孔和输入法
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                sysInsetLeft = b.left; sysInsetTop = b.top; sysInsetRight = b.right; sysInsetBottom = b.bottom
                v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime.bottom))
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
        // 分屏拖拽、旋转、折叠屏展开时按实际可用宽高度刷新单栏宽与网格列数（忽略输入法弹出导致的高度变化）
        root.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
            val usableW = (right - left) - sysInsetLeft - sysInsetRight
            val usableH = (bottom - top) - sysInsetTop - sysInsetBottom
            if (usableW > 0 && usableH > 0) {
                val next = LayoutMetrics.from(this, usableW, usableH)
                if (kotlin.math.abs(next.widthDp - metrics.widthDp) >= 2 || kotlin.math.abs(next.heightDp - metrics.heightDp) >= 2) {
                    v.post { if (!isDestroyed) refreshMetrics(next) }
                }
            }
        }
        val colW = settingsColumnLayoutWidth()
        val hPad = dp(metrics.settingsHorizontalPaddingDp)
        // 界面 v1.0：顶栏和页面同一个底色，不画分隔线；宽屏下内容居中对齐到统一单栏宽
        root.addView(topBar(colW), lp(height = dp(56)))

        header = column().apply { setPadding(hPad, 0, hPad, 0) }
        banner = FrameLayout(this)
        header.addView(banner, lp())
        search = searchField()
        header.addView(search, lp(height = dp(44), top = dp(12)))
        root.addView(header, lp(width = colW).apply { gravity = Gravity.CENTER_HORIZONTAL })

        body = column().apply {
            setPadding(hPad, dp(4), hPad, dp(24))
            // 主题缩略图的选中圈往两边多出 4dp，默认会被边距裁掉（最左、最右一列缺一截）
            clipToPadding = false
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            if (Palette.GLASS) {
                // 顶栏是透明的：内容滚到顶上时淡出，不硬切
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(20))
            }
            addView(body, FrameLayout.LayoutParams(colW, WRAP, Gravity.CENTER_HORIZONTAL))
        }
        root.addView(scroll, lp(height = 0, weight = 1f))
        // 固定在底部的操作区（比如修复页的「修复所选」）：顶部细线通栏，内容居中限宽
        footerContent = FrameLayout(this)
        footer = column().apply {
            visibility = View.GONE
            if (!Palette.GLASS) setBackgroundColor(Palette.SCREEN)
            addView(View(context).apply { setBackgroundColor(Palette.FILL) }, lp(height = dp(1)))
            addView(footerContent, lp(width = colW).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        root.addView(footer, lp())

        // 一进来先让根视图拿焦点，搜索框不自动聚焦、不弹输入法
        root.isFocusableInTouchMode = true
        pageRoot = root
        setContentView(root)
        root.requestFocus()
        window.decorView.background = pageGround()
        if (Palette.GLASS) root.viewTreeObserver.addOnPreDrawListener { GlassDrawable.refreshMoved(); true }
        // 状态栏 / 导航栏图标深浅跟着主题（insetsController 要在 setContentView 之后才有）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (Palette.DARK) 0 else light, light)
        }
        render(oldY, focus)
    }

    /** 宽屏居中限宽 680dp，手机/窄屏直接铺满不留 1px 舍入缝。 */
    private fun settingsColumnLayoutWidth(): Int =
        if (metrics.widthDp > LayoutMetrics.SETTINGS_MAX_WIDTH_DP) dp(LayoutMetrics.SETTINGS_MAX_WIDTH_DP) else MATCH

    /** 窗口尺寸变化时更新单栏容器宽度、内边距与已打开的面板，再按需重画网格/选项。 */
    private fun refreshMetrics(next: LayoutMetrics) {
        if (kotlin.math.abs(next.widthDp - metrics.widthDp) < 2 && kotlin.math.abs(next.heightDp - metrics.heightDp) < 2) return
        val prev = metrics
        metrics = next
        if (::body.isInitialized) {
            val colW = settingsColumnLayoutWidth()
            val hPad = dp(metrics.settingsHorizontalPaddingDp)
            val topPad = if (metrics.widthClass == LayoutMetrics.WidthClass.NARROW) dp(4) else dp(8)
            (topBarInner.layoutParams as FrameLayout.LayoutParams).width = colW
            topBarInner.setPadding(topPad, 0, topPad, 0)
            topBarInner.requestLayout()

            (header.layoutParams as LinearLayout.LayoutParams).width = colW
            header.setPadding(hPad, 0, hPad, 0)
            header.requestLayout()

            (body.layoutParams as FrameLayout.LayoutParams).width = colW
            body.setPadding(hPad, dp(4), hPad, dp(24))
            body.requestLayout()

            (footerContent.layoutParams as LinearLayout.LayoutParams).width = colW
            footerContent.requestLayout()
        }
        sheets.toList().forEach { it.updateLayout() }
        // 内容区宽度或高度档位变化时重画当前页（刷新主题列数、选项卡片换行、预览高、行数值最大宽）
        if (prev.settingsContentWidthDp != next.settingsContentWidthDp || prev.isShort != next.isShort) {
            requestRender()
        }
    }

    private fun topBar(colW: Int): View = FrameLayout(this).apply {
        if (!Palette.GLASS) setBackgroundColor(Palette.SCREEN)
        val sidePad = if (metrics.widthClass == LayoutMetrics.WidthClass.NARROW) dp(4) else dp(8)
        topBarInner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(sidePad, 0, sidePad, 0)
            addView(ImageButton(context).apply {
                setImageDrawable(Icon(Icon.Kind.BACK, Palette.TEXT, dp(24), strokeWidth = 1.75f))
                scaleType = ImageView.ScaleType.CENTER
                contentDescription = getString(R.string.common_back)
                background = if (Palette.GLASS) pressable(surface(14f), 22f) else pressable(null, 12f)
                setOnClickListener { back() }
            }, lp(dp(44), dp(44)))
            titleView = text(null, 20f, Palette.TEXT, weight = 600).apply { isAccessibilityHeading = true; maxLines = 1 }
            addView(titleView, lp(0, WRAP, 1f, start = dp(if (Palette.GLASS) 12 else 4)))
        }
        addView(topBarInner, FrameLayout.LayoutParams(colW, MATCH, Gravity.CENTER_HORIZONTAL))
    }

    private fun searchField(): EditText = EditText(this).apply {
        hint = getString(R.string.settings_search)
        textSize = 15f
        setTextColor(Palette.TEXT)
        setHintTextColor(Palette.TEXT_3)
        highlightColor = Palette.accentTint()
        textCursorDrawable = rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
        // 分组底色、不描边；有焦点时一圈 2dp 强调色
        background = surface(12f)
        setCompoundDrawablesRelativeWithIntrinsicBounds(Icon(Icon.Kind.SEARCH, Palette.TEXT_3, dp(18), strokeWidth = 1.75f), null, null, null)
        compoundDrawablePadding = dp(10)
        setPadding(dp(14), 0, dp(14), 0)
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        contentDescription = getString(R.string.settings_search)
        setText(query)
        setOnFocusChangeListener { v, has ->
            background = surface(12f, ring = if (has) Palette.ACCENT_FG else null)
            if (!has) hideIme(v)
        }
        setOnEditorActionListener { v, _, _ -> hideIme(v); true }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                if (q == query) return
                query = q
                renderBody(0)
            }
        })
    }

    // ---------- 重画 ----------

    /** 状态变了：下一帧重画（同一帧里变了好几样只画一次）。 */
    internal fun requestRender() {
        if (renderQueued) return
        renderQueued = true
        handler.post {
            renderQueued = false
            if (isDestroyed) return@post
            if (Build.VERSION.SDK_INT < 33 && dev.antty.ui.AppLocale.effectiveTag(this) != localeTag) { recreate(); return@post }
            if (holdRender?.invoke() == true) { renderDeferred = true; return@post }
            renderDeferred = false
            if (Palette.version != builtVersion) build() else render()
        }
    }

    /** 页面不再挡重画了：挡住期间有过重画请求就补画。 */
    internal fun releaseRender() {
        if (renderDeferred) {
            renderDeferred = false
            requestRender()
        }
    }

    /** [delayMs] 内再调用同名的就重新计时，只做最后一次。 */
    internal fun debounce(key: String, delayMs: Long, block: () -> Unit) {
        debounced.remove(key)?.let { handler.removeCallbacks(it) }
        val r = Runnable { debounced.remove(key); block() }
        debounced[key] = r
        handler.postDelayed(r, delayMs)
    }

    /** 立即做掉还在等的防抖动作；[key] 为空时全部。 */
    internal fun flushDebounced(key: String? = null) {
        val keys = if (key == null) debounced.keys.toList() else listOf(key)
        for (k in keys) {
            val r = debounced.remove(k) ?: continue
            handler.removeCallbacks(r)
            r.run()
        }
    }

    /** 取消还在等的防抖动作（比如拖动结束要立即保存时）。 */
    internal fun cancelDebounced(key: String) {
        debounced.remove(key)?.let { handler.removeCallbacks(it) }
    }

    /** 重画当前页：顶栏标题、首页的提示条和搜索框、内容区。默认保留滚动位置。 */
    private fun render(scrollY: Int = scroll.scrollY, focus: FocusTags? = captureFocus()) {
        titleView.text = if (screen == Screen.ENV_DETAIL) selectedEnv?.let { manager.envs.get(it)?.name } ?: getString(screen.titleRes)
            else getString(screen.titleRes)
        val home = screen == Screen.HOME
        header.visibility = if (home) View.VISIBLE else View.GONE
        if (home) fillBanner()
        renderBody(scrollY, focus)
    }

    /** 有输入焦点（方向键）和读屏焦点的控件的 tag。 */
    private class FocusTags(val input: String?, val a11y: String?)

    /** 同一页重画前记下焦点，重建后按 tag 找回；换页时不记。 */
    private fun captureFocus(): FocusTags? {
        if (!::body.isInitialized || renderedScreen != screen) return null
        return FocusTags(body.findFocus()?.let { tagOf(it) }, findAccessibilityFocused(body)?.let { tagOf(it) })
    }

    private fun renderBody(scrollY: Int, focus: FocusTags? = captureFocus()) {
        renderedScreen = screen
        holdRender = null
        renderDeferred = false
        body.removeAllViews()
        footerContent.removeAllViews()
        footer.visibility = View.GONE
        when (screen) {
            Screen.HOME -> buildHome(body)
            Screen.APPEARANCE -> buildAppearance(body)
            Screen.FONT -> buildFont(body)
            Screen.CURSOR -> buildCursor(body)
            Screen.SIZE -> buildSize(body)
            Screen.KEYBOARD -> buildKeyboard(body)
            Screen.DAEMON -> buildDaemon(body)
            Screen.ENV -> buildEnv(body)
            Screen.ENV_DETAIL -> buildEnvDetail(body)
            Screen.ENV_COMPAT -> buildEnvCompat(body)
            Screen.BRIDGE -> buildBridge(body)
            Screen.REPAIR -> buildRepair(body)
            Screen.ABOUT -> buildAbout(body)
            Screen.SSH -> buildSsh(body)
        }
        scroll.scrollTo(0, scrollY)
        scroll.post { scroll.scrollTo(0, scrollY) }
        if (focus != null) restoreFocus(focus.input, focus.a11y)
    }

    /** 从 [v] 往上找第一个带字符串 tag 的控件（不出内容区）。 */
    private fun tagOf(v: View): String? {
        var cur: View? = v
        while (cur != null && cur !== body) {
            (cur.tag as? String)?.let { return it }
            cur = cur.parent as? View
        }
        return null
    }

    private fun findAccessibilityFocused(v: View): View? {
        if (v.isAccessibilityFocused) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findAccessibilityFocused(v.getChildAt(i))?.let { return it }
        return null
    }

    /** 重建后找回焦点。读屏焦点要等布局完成再给，和恢复滚动位置在同一帧之后。 */
    private fun restoreFocus(focusTag: String?, a11yTag: String?) {
        if (focusTag != null) body.findViewWithTag<View>(focusTag)?.let { v ->
            v.requestFocus()
            // requestFocus 可能让 ScrollView 滚到它那里；它本来就在屏幕上，滚动位置仍按原来的
        }
        if (a11yTag != null) scroll.post {
            body.findViewWithTag<View>(a11yTag)?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }

    /** 滚到内容区里 tag 为 [anchor] 的控件（比如某一节的标题），读屏焦点也移过去。 */
    private fun scrollToAnchor(anchor: String) {
        scroll.post {
            val v = body.findViewWithTag<View>(anchor) ?: return@post
            // 分组标题是内容区的直接子控件，top 就是它在内容区里的位置
            scroll.scrollTo(0, (v.top - dp(8)).coerceAtLeast(0))
            v.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }

    /** 首页顶部的危险色提示条：配置文件格式错误（画布 08 顶部）、环境检查发现问题。 */
    private fun fillBanner() {
        banner.removeAllViews()
        // 两条可能同时有：上下排
        val list = column()
        store.error.value?.let { error ->
            list.addView(callout(Tone.DANGER, getString(R.string.settings_error_title),
                getString(R.string.settings_error_body, configErrorText(error)),
                action = getString(R.string.settings_open_config) to { openConfig() }), lp(top = dp(12)))
        }
        val check = manager.envCheck.value
        if (check is SessionManager.EnvCheck.Done && !check.report.ok && !check.report.busy) {
            val r = check.report
            val message = if (r.damagedEnv) issueSummary(r)
                else if (r.orphanBytes >= 1024) getString(R.string.settings_repair_harmless_size, formatBytes(r.orphanBytes))
                else getString(R.string.settings_repair_harmless)
            list.addView(callout(if (r.damagedEnv) Tone.DANGER else Tone.NEUTRAL,
                getString(if (r.damagedEnv) R.string.settings_env_damaged else R.string.settings_env_leftovers), message,
                action = getString(R.string.settings_view_repair) to { push(Screen.REPAIR) }), lp(top = dp(12)))
        }
        if (list.childCount > 0) banner.addView(list, FrameLayout.LayoutParams(MATCH, WRAP))
    }

    /** 把 [view] 固定在页面底部（滚动区下面，居中限宽与正文对齐），换页或重画时自动清掉。 */
    internal fun pinFooter(view: View) {
        footerContent.removeAllViews()
        footerContent.addView(view, FrameLayout.LayoutParams(MATCH, WRAP))
        footer.visibility = View.VISIBLE
    }

    // ---------- 导航 ----------

    /** 进入子页；[anchor] 不为空时进去后滚到那一节（见 [section] 的 tag）。 */
    internal fun push(next: Screen, anchor: String? = null) {
        clearSearchFocus()
        if (next == Screen.APPEARANCE) themeTabDark = null
        scrolls[scrolls.size - 1] = scroll.scrollY
        focuses[focuses.size - 1] = captureFocus()
        stack += next
        scrolls += 0
        focuses += null
        render(0)
        if (anchor != null) scrollToAnchor(anchor)
    }

    internal fun back() {
        clearSearchFocus()
        if (screen == Screen.HOME && query.isNotEmpty()) {
            // 首页先清空搜索
            search.setText("")
            return
        }
        if (stack.size <= 1) { finish(); return }
        stack.removeAt(stack.size - 1)
        scrolls.removeAt(scrolls.size - 1)
        focuses.removeAt(focuses.size - 1)
        render(scrolls.last(), focuses.last())
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = back()

    /**
     * 焦点在根视图上（刚进来、换页后）时按方向键：从内容区第一项开始走。
     * 否则系统按几何位置从整页的矩形出发找，会直接跳到屏幕最下面那一项。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode in NAV_KEYS &&
            ::pageRoot.isInitialized && (currentFocus == null || currentFocus === pageRoot) && focusFirstVisible()
        ) return true
        return super.dispatchKeyEvent(event)
    }

    /** 让内容区里第一个露在屏幕上的控件拿焦点（页面可能滚过，最上面那项不一定看得见）。 */
    private fun focusFirstVisible(): Boolean {
        val r = android.graphics.Rect()
        val first = body.getFocusables(View.FOCUS_DOWN).firstOrNull { it.getGlobalVisibleRect(r) && r.height() >= it.height / 2 }
        return first?.requestFocus() ?: body.requestFocus(View.FOCUS_DOWN)
    }

    private fun clearSearchFocus() {
        if (search.hasFocus()) search.clearFocus()
        hideIme(search)
    }

    private fun hideIme(v: View) {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0)
    }

    // ---------- 公用动作 ----------

    internal fun notYet(what: String) = Toast.makeText(this, getString(R.string.settings_not_yet_toast, what), Toast.LENGTH_SHORT).show()

    /** 配置文件错误转成给人看的文字（SettingsStore 只给种类和参数）。 */
    private fun configErrorText(e: ConfigError): String = when (e.kind) {
        ConfigError.Kind.EMPTY -> getString(R.string.settings_cfg_empty)
        ConfigError.Kind.SYMLINK -> getString(R.string.settings_cfg_symlink)
        ConfigError.Kind.OPEN_FAILED -> getString(R.string.settings_cfg_open_failed, e.detail.orEmpty())
        ConfigError.Kind.NOT_REGULAR -> getString(R.string.settings_cfg_not_regular)
        ConfigError.Kind.TOO_BIG -> getString(R.string.settings_cfg_too_big, e.limitKb)
        ConfigError.Kind.INVALID -> getString(R.string.settings_cfg_invalid, e.detail.orEmpty())
        ConfigError.Kind.WRITE_FAILED -> getString(R.string.settings_cfg_write_failed, e.detail.orEmpty())
        ConfigError.Kind.READ_FAILED -> getString(R.string.settings_cfg_read_failed, e.detail.orEmpty())
    }

    internal fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    /** 打开 settings.json：交给别的 App，或者回到主屏新开一个会话用 vim / nano 打开（没装的先装）。 */
    internal fun openConfig() {
        ui.launch {
            val editors = SessionManager.EDITORS
            val installed = withContext(Dispatchers.IO) { editors.map { manager.hasCommand(it) } }
            if (isFinishing || isDestroyed) return@launch
            val labels = editors.mapIndexed { i, e -> if (installed[i]) e else getString(R.string.settings_editor_install, e) }
            choose(getString(R.string.settings_open_config), null, listOf(getString(R.string.settings_open_other_app)) + labels, -1) { i ->
                if (i == 0) openConfigElsewhere() else runInTerminal(manager.openConfigCommand(editors[i - 1]))
            }
        }
    }

    private fun openConfigElsewhere() {
        val uri = dev.antty.settings.ConfigProvider.URI
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        fun intent(action: String) = Intent(action).setDataAndType(uri, "text/plain").addFlags(flags)
        // 有的编辑器只登记了「编辑」，有的只登记了「查看」：两种都列出来
        val chooser = Intent.createChooser(intent(Intent.ACTION_VIEW), null)
            .putExtra(Intent.EXTRA_ALTERNATE_INTENTS, arrayOf(intent(Intent.ACTION_EDIT))).addFlags(flags)
        runCatching { startActivity(chooser) }.onFailure { toast(getString(R.string.settings_no_editor_app)) }
    }

    /** 回到主屏，新开一个会话跑 [command]（人看得见输出，可以随时 Ctrl+C）。 */
    internal fun runInTerminal(command: String) {
        // 连点两下只开一次：第一下已经在关了
        if (isFinishing) return
        // 主屏只认进程内先登记过的请求（外部 App 发同样的 action 不会开会话）
        manager.requestCommand(command)
        startActivity(
            Intent(this, MainActivity::class.java)
                .setAction(MainActivity.ACTION_OPEN_CONFIG)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }

    internal fun updateSettings(transform: (Settings) -> Settings) = store.update(transform)

    internal fun dialogOpened(d: Dialog) { dialogs += d }
    internal fun dialogClosed(d: Dialog) { dialogs -= d }
    internal fun sheetOpened(s: Sheet) { sheets += s }
    internal fun sheetClosed(s: Sheet) { sheets -= s }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // 一个请求码只进一个分支（以前是一串 if，请求码撞了会把选中的文件交给两个处理）
        val uri = data?.data
        when (requestCode) {
            pickFontRequest -> if (resultCode == RESULT_OK && uri != null) importFont(uri)
            pickImageRequest -> if (resultCode == RESULT_OK && uri != null) importImage(uri)
            pickRootfsRequest -> if (resultCode == RESULT_OK && uri != null) onRootfsPicked(uri)
            pickSshKeyRequest -> if (resultCode == RESULT_OK && uri != null) onSshKeyPicked(uri)
            backupRequest -> if (resultCode == RESULT_OK && uri != null) onBackupTarget(uri) else pendingBackup = null
            exportDiagRequest -> if (resultCode == RESULT_OK && uri != null) {
                val report = dev.antty.diag.Diagnostics.buildReport(this, manager)
                val ok = runCatching {
                    contentResolver.openOutputStream(uri)?.use { it.write(report.toByteArray(Charsets.UTF_8)) } ?: error("no stream")
                }.isSuccess
                toast(getString(if (ok) R.string.home_diag_saved else R.string.home_diag_save_failed))
            }
        }
    }

    /** 弹出本地脱敏诊断报告操作框：复制或保存为文本文件（不申请存储权限、不联网）。 */
    internal fun showDiagnosticReport() {
        choose(getString(R.string.home_diag_title), getString(R.string.home_diag_desc),
            listOf(getString(R.string.home_diag_copy), getString(R.string.home_diag_save)), selected = -1) { i ->
            if (i == 0) {
                val report = dev.antty.diag.Diagnostics.buildReport(this, manager)
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("antty diagnostic report", report))
                toast(getString(R.string.home_diag_copied))
            } else {
                val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown" }.getOrDefault("unknown")
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE, dev.antty.diag.Diagnostics.suggestedFileName(version))
                }
                runCatching { startActivityForResult(intent, exportDiagRequest) }
                    .onFailure { toast(getString(R.string.home_diag_save_failed)) }
            }
        }
    }

    companion object {
        private const val KEY_STACK = "stack"
        private const val KEY_QUERY = "query"
        private const val KEY_ENV = "env"
        private const val KEY_BACKUP = "backup"
        /** 主屏打开设置时直接进的页（[Screen] 的名字） */
        const val EXTRA_SCREEN = "dev.antty.extra.SCREEN"
        private val NAV_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_TAB,
        )
    }
}
