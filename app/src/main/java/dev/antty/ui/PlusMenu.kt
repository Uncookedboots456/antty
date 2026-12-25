package dev.antty.ui

import dev.antty.R
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 顶栏右边的「+」和它长按展开的选单。
 *
 * - 没有边框，只有一个 24dp 的加号（描边 2.2）。点按：直接新建默认环境 [onNew]。
 * - 按下：强调色淡底的圆角块 0.6→1 放大淡入，加号变强调色；加号**不转**（点按是新建，转成 × 会误导，
 *   连按时来回转也乱）。
 * - 按住 350 ms 判定长按，轻振一下；圆角块 → 选单，加号转 45° 成 ×。宽、高、圆角、底色、阴影、
 *   加号转角、选项淡入全部从同一个形变进度算出来（[UiSpring]），所以转和展开一样快、同时停。
 * - 收起原路返回。点加号、点选单外面、返回键都收起。中途再按会从当前位置和速度接着走，不跳。
 *
 * 这一层铺满主屏（主屏外层 FrameLayout 的浮层），加号也画在这一层里，顶栏只留一个同样大的空位：
 * 选单要盖住顶栏和输出区，加号又得在选单上面。没展开时，加号以外的地方不接触摸，照常传给下面。
 *
 * 读屏 / 方向键：点击 = 新建，长按（操作名「选择环境」）= 展开选单，展开后焦点落到第一项。
 */
class PlusMenu(
    context: Context,
    /** 所有装好的环境（id → 名字），展开时取一次；默认环境排第一。 */
    private val envs: () -> List<Pair<String, String>>,
    /** 新建会话：null 是默认环境（点按），否则是选单里选的环境。 */
    private val onNew: (String?) -> Unit,
    /** 存好的 SSH 主机（id → 名字），展开时取一次 */
    private val sshHosts: () -> List<Pair<String, String>>,
    private val onSshHost: (String) -> Unit,
    /** 「SSH 主机」：打开设置里的主机与密钥 */
    private val onSsh: () -> Unit,
    /** 加号右边离窗口多远（dp），和顶栏里的空位对上。 */
    private val end: Int = END,
    /** 没展开时的圆角（dp）。 */
    private val smallRadius: Int = 12,
) : FrameLayout(context) {

    private enum class Phase { IDLE, PRESS, OPEN }
    private var phase = Phase.IDLE
    val isOpen: Boolean get() = phase == Phase.OPEN

    /** 加号（顶栏里留出同样位置的空位）。 */
    val plus = ImageButton(context)
    private val plusIcon = Icon(Icon.Kind.PLUS, Palette.TEXT, dp(24), 2.2f)
    private val box = FrameLayout(context)
    private val items = LinearLayout(context)
    /** 选项多了放不下时能滚。 */
    private val scroller = android.widget.ScrollView(context)
    private var firstItem: View? = null

    /** 底下有渲染器画的玻璃：选单自己不画底，位置由 [glassBox] 告诉主屏 */
    var onGlass = false
        set(v) { if (field != v) { field = v; render() } }
    private val bigRadius = if (Palette.GLASS) 22 else 16

    private var boxW = dp(BOX_W)
    private var boxH = dp(BOX_PAD + ITEM_H * 2)
    private val small = dp(PLUS)
    /** 按下的底：0 = 没有，1 = 完全出来。 */
    private var press = 0f
    /** 形变进度：0 = 44 的圆角块，1 = 展开的选单。加号转角 = 45° × 它。 */
    private var morph = 0f
    private val pressSpring = UiSpring { press = it; render() }
    private val morphSpring = UiSpring { morph = it; render() }

    private val longPress = Runnable { open(fromTouch = true) }
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    /** 展开时按下加号是「收起」，这一下的抬起不再算点按。 */
    private var swallowGesture = false

    init {
        // 选单：固定 220×148 的视图，靠轮廓（outline）裁出当前大小，右上角对齐加号
        box.apply {
            visibility = INVISIBLE
            setBackgroundColor(Palette.accentTint(Palette.SCREEN))
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    val boxH = this@PlusMenu.boxH
                    val w = lerp(small, boxW, morph)
                    val h = lerp(small, boxH, morph)
                    val r = lerp(dp(smallRadius).toFloat(), dp(bigRadius).toFloat(), morph)
                    outline.setRoundRect(boxW - w, 0, boxW, h, r)
                }
            }
            // 按下时的圆从加号中心放大
            pivotX = boxW - small / 2f
            pivotY = small / 2f
            // 展开时点在选单的空白处不算「点到外面」；收起动画途中不挡下面
            setOnTouchListener { _, _ -> phase == Phase.OPEN }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        items.apply {
            orientation = LinearLayout.VERTICAL
            alpha = 0f
            visibility = INVISIBLE
        }
        rebuildItems()
        // 选单外圆角 16dp，选项左右与底部统一内缩 6dp，水波纹圆角 10dp（16 - 6 = 10 精确同心）
        scroller.isVerticalScrollBarEnabled = false
        scroller.overScrollMode = OVER_SCROLL_NEVER
        scroller.addView(items, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        box.addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.TOP).apply {
            topMargin = dp(48)
            bottomMargin = dp(ITEM_INSET)
            marginStart = dp(ITEM_INSET)
            marginEnd = dp(ITEM_INSET)
        })
        addView(box, LayoutParams(boxW, boxH, Gravity.TOP or Gravity.END).apply { topMargin = dp(TOP); marginEnd = dp(end) })

        plus.apply {
            setImageDrawable(plusIcon)
            scaleType = ImageView.ScaleType.CENTER
            // 方向键焦点的反馈（手指按下的反馈是下面那个圆，不走水波纹：触摸由 onPlusTouch 自己处理）
            background = RippleDrawable(
                ColorStateList.valueOf(Palette.RIPPLE), null,
                GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(smallRadius).toFloat() },
            )
            // 选单有阴影（elevation），加号要画在它上面，自己不要阴影
            outlineProvider = null
            translationZ = dp(12).toFloat()
            contentDescription = context.getString(R.string.main_new_session)
            setOnClickListener { if (isOpen) collapse() else { plusIcon.play(); onNew(null) } }
            setOnLongClickListener { if (!isOpen) open(fromTouch = false); true }
            setOnTouchListener { _, e -> onPlusTouch(e) }
            accessibilityDelegate = object : AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    if (isOpen) {
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.main_collapse_menu)))
                        info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK)
                    } else {
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, context.getString(R.string.main_new_session)))
                        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_LONG_CLICK, context.getString(R.string.main_choose_env)))
                    }
                }
            }
        }
        addView(plus, LayoutParams(small, small, Gravity.TOP or Gravity.END).apply { topMargin = dp(TOP); marginEnd = dp(end) })
    }

    // ---------- 触摸 ----------

    private fun onPlusTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (phase == Phase.OPEN) {
                    swallowGesture = true
                    collapse()
                } else {
                    swallowGesture = false
                    press()
                    postDelayed(longPress, LONG_PRESS_MS)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val out = e.x < -touchSlop || e.y < -touchSlop || e.x > plus.width + touchSlop || e.y > plus.height + touchSlop
                if (out && phase == Phase.PRESS) cancelPress()
            }
            MotionEvent.ACTION_UP -> {
                if (!swallowGesture && phase == Phase.PRESS) {
                    // 松手早于 350 ms = 点按：底色收回，新建默认环境
                    removeCallbacks(longPress)
                    release()
                    plus.performClick()
                }
                swallowGesture = false
            }
            MotionEvent.ACTION_CANCEL -> {
                if (phase == Phase.PRESS) cancelPress()
                swallowGesture = false
            }
        }
        return true
    }

    /** 展开时点到选单外面：收起，这一下不再传给下面。没展开时不接。 */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (phase != Phase.OPEN && !swallowOutside) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) { swallowOutside = true; collapse() }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) swallowOutside = false
        return true
    }
    private var swallowOutside = false
    /** 收起后恢复焦点（通常交还给当前终端视图）。 */
    var onCollapsed: (() -> Unit)? = null

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (isOpen && event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0
        ) {
            collapse()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------- 动画 ----------

    /** 按下：底色 0.6→1 放大淡入，加号变强调色（不转）。 */
    private fun press() {
        phase = Phase.PRESS
        pressSpring.animateTo(1f, PRESS_OMEGA)
        // 上一次收起还没走完时，形变接着往回收，不突然清零
        morphSpring.animateTo(0f, CLOSE_OMEGA)
    }

    private fun cancelPress() {
        removeCallbacks(longPress)
        release()
    }

    /** 回到静止：底色缩回淡出。 */
    private fun release() {
        phase = Phase.IDLE
        pressSpring.animateTo(0f, PRESS_OMEGA)
        morphSpring.animateTo(0f, CLOSE_OMEGA)
    }

    /**
     * 按当前的环境列表重建选项：每个环境一项（默认的排第一、图标是强调色），接着是存好的 SSH 主机，最后是「SSH 主机」（打开设置里的主机与密钥）。
     * 选单高度跟着项数变，屏幕放不下时封顶、选项可以滚。
     */
    private fun rebuildItems() {
        items.removeAllViews()
        val list = envs()
        list.forEachIndexed { i, (id, label) ->
            val v = item(Icon.Kind.TERMINAL, label, todo = false, accent = i == 0) { collapse(); onNew(id) }
            if (i == 0) firstItem = v
            items.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(ITEM_H)))
        }
        val hosts = sshHosts()
        hosts.forEachIndexed { i, (id, label) ->
            val v = item(Icon.Kind.KEY, label, todo = false) { collapse(); onSshHost(id) }
            if (list.isEmpty() && i == 0) firstItem = v
            items.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(ITEM_H)))
        }
        val ssh = item(Icon.Kind.SLIDERS, context.getString(R.string.main_ssh_host), todo = false) { collapse(); onSsh() }
        if (list.isEmpty() && hosts.isEmpty()) firstItem = ssh
        items.addView(ssh, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(ITEM_H)))
        val count = list.size + hosts.size + 1
        val full = dp(BOX_PAD + ITEM_H * count)
        val room = if (height > 0) height - dp(TOP) - dp(24) else full
        boxH = full.coerceAtMost(room.coerceAtLeast(dp(BOX_PAD + ITEM_H)))
        (box.layoutParams as? LayoutParams)?.let { it.height = boxH; box.layoutParams = it }
        box.invalidateOutline()
    }

    /** 展开选单。[fromTouch] 是手指长按（轻振）；方向键 / 读屏时把焦点放到第一项。 */
    private fun open(fromTouch: Boolean) {
        if (phase == Phase.OPEN) return
        rebuildItems()
        scroller.scrollTo(0, 0)
        phase = Phase.OPEN
        if (fromTouch) plus.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        // 方向键 / 读屏的长按没有按下阶段：底色和形变一起出来
        pressSpring.animateTo(1f, PRESS_OMEGA)
        morphSpring.animateTo(1f, OPEN_OMEGA)
        render()
        // 选项的图标跟着展开依次动一下
        for (i in 0 until items.childCount) (items.getChildAt(i).tag as? Icon)?.play(120L + i * 60L)
        plus.contentDescription = context.getString(R.string.main_collapse_menu)
        if (!fromTouch) post {
            val first = firstItem ?: return@post
            first.requestFocus()
            val am = context.getSystemService(AccessibilityManager::class.java)
            if (am?.isTouchExplorationEnabled == true) {
                first.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
            }
        }
    }

    /** 收起：原路返回，选单缩回圆角块的同时淡出，× 转回加号。 */
    fun collapse() {
        if (phase != Phase.OPEN) return
        phase = Phase.IDLE
        val focusInside = items.hasFocus() || plus.hasFocus()
        plus.contentDescription = context.getString(R.string.main_new_session)
        pressSpring.animateTo(0f, CLOSE_OMEGA)
        morphSpring.animateTo(0f, CLOSE_OMEGA)
        if (onCollapsed != null) onCollapsed?.invoke()
        else if (focusInside) plus.requestFocus()
        render()
    }

    /**
     * 按两个进度画出当前的样子（每帧调）：
     * - 底的可见度 = max(按下, 形变)：收起时选单一边缩一边淡，缩回圆角块时正好消失；
     * - 宽、高、圆角、底色、阴影、加号转角都只看形变进度，所以转和展开同速、同时停；
     * - 选项在形变走过 45% 之后才淡入，收起时最先消失。
     */
    /** 选单这一刻的位置（相对自己）、圆角写进 [out]，返回不透明度；没展开时返回 0 */
    fun glassBox(out: android.graphics.RectF): Float {
        if (box.visibility != VISIBLE || morph <= 0.01f) return 0f
        val s = box.scaleX
        val px = box.left + box.pivotX
        val py = box.top + box.pivotY
        val l = box.left + boxW - lerp(small, boxW, morph)
        out.set(px + (l - px) * s, py + (box.top - py) * s, px + (box.right - px) * s, py + (box.top + lerp(small, boxH, morph) - py) * s)
        return (morph * 3f).coerceIn(0f, 1f)
    }

    private fun render() {
        val shown = maxOf(press, morph)
        box.visibility = if (shown > 0.001f) VISIBLE else INVISIBLE
        box.alpha = shown
        val s = 0.6f + 0.4f * shown
        box.scaleX = s
        box.scaleY = s
        // 按下：强调色淡底；展开：浮层底色。有玻璃时展开后完全让给玻璃
        val pressed = Themes.blend(Palette.SCREEN, Palette.ACCENT, if (Palette.DARK) 0.16f else 0.2f)
        box.setBackgroundColor(when {
            onGlass -> (Palette.ACCENT and 0xFFFFFF) or ((0x33 * (1 - morph).coerceIn(0f, 1f)).toInt() shl 24)
            else -> Themes.blend(pressed, Palette.OVERLAY, morph)
        })
        box.elevation = if (onGlass) 0f else dp(8) * morph
        box.invalidateOutline()
        val itemsAlpha = ((morph - 0.45f) / 0.55f).coerceIn(0f, 1f)
        items.alpha = itemsAlpha
        // 方向键 / 读屏展开时一开始就要能把焦点放进去
        items.visibility = if (phase == Phase.OPEN || itemsAlpha > 0f) VISIBLE else INVISIBLE
        plus.rotation = 45f * morph
        plusIcon.color = Themes.blend(Palette.TEXT, Palette.ACCENT_FG, shown)
    }

    // ---------- 选项 ----------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 极窄小窗下收缩选单宽度，避免左缘顶出窗口
        val nextW = dp(BOX_W).coerceAtMost((w - dp(end + 12)).coerceAtLeast(dp(180)))
        if (nextW != boxW && w > 0) {
            boxW = nextW
            box.layoutParams = (box.layoutParams as LayoutParams).apply { width = boxW }
            box.pivotX = boxW - small / 2f
            box.invalidateOutline()
        }
    }

    /** 一项：32dp 图标格（默认环境 [accent] 是强调色淡底）和名字，一行；还没做的整项变灰，右边「还没做」。 */
    private fun item(kind: Icon.Kind, text: String, todo: Boolean, accent: Boolean = false, onClick: () -> Unit): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(10), 0)
            background = RippleDrawable(
                ColorStateList.valueOf(Palette.RIPPLE), null,
                GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(bigRadius - ITEM_INSET).toFloat() },
            )
            isFocusable = true
            contentDescription = if (todo) context.getString(R.string.main_item_not_yet_desc, text) else text
            setOnClickListener { onClick() }
            val icon = Icon(kind, if (todo) Palette.TEXT_DIM else if (accent) Palette.ACCENT_FG else Palette.TEXT_DIM, dp(18), 1.75f)
            tag = icon
            addView(ImageView(context).apply {
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.CENTER
                background = context.rounded(if (accent && !todo) Palette.accentTint(Palette.OVERLAY) else Palette.FILL, 9f)
                if (todo) alpha = 0.5f
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(32), dp(32)))
            addView(TextView(context).apply {
                this.text = text
                textSize = 16f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                typeface = UiType.REGULAR
                setTextColor(if (todo) Palette.TEXT_3 else Palette.TEXT)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            if (todo) addView(TextView(context).apply {
                this.text = context.getString(R.string.common_not_yet)
                textSize = 12f
                maxLines = 1
                typeface = UiType.MEDIUM
                setTextColor(Palette.TEXT_3)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPress)
        // 离开窗口时直接落到静止，重新挂上时不会停在半路
        phase = Phase.IDLE
        pressSpring.snapTo(0f)
        morphSpring.snapTo(0f)
        super.onDetachedFromWindow()
    }

    private fun lerp(a: Int, b: Int, f: Float) = (a + (b - a) * f).toInt()
    private fun lerp(a: Float, b: Float, f: Float) = a + (b - a) * f

    companion object {
        const val PLUS = 44
        /** 加号在顶栏里的位置：上下居中（52 - 44）/ 2，右边让出设置按钮（顶栏右内边距 4 + 设置 44 + 间距 2）。 */
        const val TOP = 4
        const val END = 50
        const val BOX_W = 240
        /** 选项行与选单边框的同心内缩（外圆角 16 - 内缩 6 = 10）。 */
        const val ITEM_INSET = 6
        /** 选单高 = 48（顶部让出加号）+ 每项 52 + 底 6（与左右同心内缩一致）。 */
        const val BOX_PAD = 54
        const val ITEM_H = 52
        const val LONG_PRESS_MS = 350L
        /** 弹簧的固有频率（见 [UiSpring]）：按下的底约 130 ms 到九成；展开约 160 ms、收起约 130 ms 到九成。 */
        private const val PRESS_OMEGA = 30f
        private const val OPEN_OMEGA = 24f
        private const val CLOSE_OMEGA = 30f
    }
}
