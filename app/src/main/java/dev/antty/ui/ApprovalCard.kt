package dev.antty.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.InsetDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.bridge.ApprovalCenter
import dev.antty.R
import dev.antty.bridge.ApprovalCenter.Decision
import dev.antty.bridge.Operation
import dev.antty.priv.HostRouter
import dev.antty.priv.Identity

/**
 * 批准卡片（界面 v1.0，画布 01 / 01e）：浮在终端上，拒绝 / 允许并记住 / 允许一次。
 *
 * - 浮层底色、圆角 18、阴影，不描强调色边。每样东西有固定位置：
 *   头部（图标格 + 标题 + 会话和编号，排队时右边「1 / 2」）、命令、风险或记住范围、三个按钮、倒计时。
 * - 记住范围默认「仅本会话」。「全局」是危险项：设置里没打开时是灰字、点不了；
 *   打开后可以选，选中时分段和「允许并记住」都变成危险色。每个新请求都重新从「仅本会话」开始。
 * - 高风险操作不能记住：不出现「允许并记住」，盾牌是危险色，写明「每次都要批准，不能记住」。
 *   只读的盾牌用中性色（强调色只做信号）。
 * - 命令下面是操作摘要（「安装 app-debug.apk · 12.3 MB」）和身份行（「shell · Shizuku」「shell · KernelSU · 经 root 降权」），
 *   身份按 [HostRouter.preview] 预告的真实来源写。
 * - 能记成前缀规则时（[ApprovalCenter.Pending.prefix]），点「允许并记住」先展开两项：「只这一条」和「所有 pm list packages …」。
 * - 底部倒计时（分:秒），超时由 [ApprovalCenter] 自动拒绝，卡片随之消失。
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class ApprovalCard(
    context: Context,
    /** 设置里「允许记住为全局」是否打开（审批设置只在 App 里，见 BridgeConfig）。 */
    private val allowGlobal: () -> Boolean,
    /** 会话 id → 标签上的名字（「Debian 2」）；找不到返回 null。 */
    private val sessionName: (String) -> String? = { null },
    /** 现在执行这个身份的命令会走哪个特权来源（不连、不弹授权）。 */
    private val route: (Identity) -> HostRouter.Preview? = { null },
    /** 界面主题是 Liquid Glass：圆角更大，次要按钮是半透明的。底板是不是玻璃另由 [onGlass] 定。 */
    private val glass: Boolean = false,
    /** 第三个参数：记成前缀规则（只在请求提供了前缀时为 true）。 */
    private val onDecide: (Int, Decision, Boolean) -> Unit,
) : LinearLayout(context) {

    /** 盾牌：外圈是剩下的时间，点了按钮后 `!` 变成 `✓` / `×`。 */
    private val shield = StrokeIcon(StrokeIcon.Shape.SHIELD, Palette.TEXT_DIM, dp(40), 1.6f)
    private val iconTile = ImageView(context)

    /** 用户点完、结果还在演：这段时间不换请求，按钮也不起作用（命令已经照常放行 / 拒绝，不等动画）。 */
    var settling = false
        private set
    /** 演完了：主屏按最新的待批准列表接着显示或收起。 */
    var onSettled: (() -> Unit)? = null
    private val settled = Runnable { settling = false; onSettled?.invoke() }
    private val title = text(16f, Palette.TEXT, 600)
    private val meta = text(13f, Palette.TEXT_DIM)
    private val queue = text(12f, Palette.TEXT_DIM, 500).apply {
        background = context.rounded(Palette.FILL, 6f)
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }
    private val command = text(13f, Palette.TEXT).apply {
        typeface = Fonts.mono(context)
        background = context.rounded(Palette.CODE_BG, 10f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setLineSpacing(0f, 1.25f)
        setTextIsSelectable(true)
        isVerticalScrollBarEnabled = true
    }
    private val summary = text(14f, Palette.TEXT, 500)
    private val identity = text(13f, Palette.TEXT_DIM)
    private val scope = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    /** 「允许并记住」展开的两项：只这一条 / 所有 … */
    private val rememberPanel = LinearLayout(context).apply { orientation = VERTICAL; visibility = View.GONE }
    private val rememberExact = button(context.getString(R.string.approval_remember_exact), primary = false)
    private val rememberPrefix = button("", primary = false).apply {
        typeface = Fonts.mono(context)
        // 前缀可能很长：小一号、可以两行，不缩到看不清
        setAutoSizeTextTypeWithDefaults(android.widget.TextView.AUTO_SIZE_TEXT_TYPE_NONE)
        textSize = 13f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(12), 0, dp(12), 0)
    }
    private val deny = button(context.getString(R.string.common_deny), primary = false)
    // 窄屏上英文「Allow & remember」缩到 11sp 一行也放不下（一加 12 上只剩「Allow &」）：有空格的文案允许在空格处折成两行；
    // 中文没有空格，仍然一行、自动缩字号（允许两行时自动缩字号会挑大字号折行，「允许并记住」会被拆成「允许并记 / 住」）
    private val remember = button(context.getString(R.string.approval_remember), primary = false).apply {
        // 折行的地方写死：交给系统挑，自动缩字号会用大字号从单词中间断开（一加 12 上是「Allow & re / member」）
        if (' ' in text) { maxLines = 2; text = text.toString().replaceRange(text.lastIndexOf(' '), text.lastIndexOf(' ') + 1, "\n") }
    }
    private val once = button(context.getString(R.string.approval_allow_once), primary = true)
    private val footer = text(12f, Palette.TEXT_3).apply { gravity = Gravity.CENTER }

    /** 在卡片内部按 Esc 退出焦点时回调，交还焦点给终端。 */
    var onDismissFocus: (() -> Unit)? = null

    /** 「允许并记住」展开了两项：外面的 [Host] 滚到底，别让它们落在键盘后面看不见。 */
    var onExpanded: (() -> Unit)? = null

    private var current: ApprovalCenter.Pending? = null
    /** 记住范围当前选的是不是「全局」。 */
    private var scopeGlobal = false
    /** 上次画记住范围时「全局」开没开；变了才重画，免得每秒刷新时冲掉用户的选择。 */
    private var shownAllowGlobal: Boolean? = null

    init {
        orientation = VERTICAL
        applyFace()
        // 卡片吃掉触摸，不漏到下面的终端；底板不接键盘焦点
        isClickable = true
        isFocusable = false

        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(iconTile.apply {
                setImageDrawable(shield)
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(40), dp(40)))
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(title)
                addView(meta, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1) })
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            addView(queue, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        })
        addView(command, gap(14))
        addView(summary, gap(10))
        addView(identity, gap(4))
        addView(scope, gap(10))
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            // 不按文字基线对齐：自动缩字号的按钮基线不同，会被推下去半截（真机上「允许并记住」掉出了按钮行）
            isBaselineAligned = false
            addView(deny, LayoutParams(0, dp(44), 1f))
            addView(remember, LayoutParams(0, dp(44), 1f).apply { marginStart = dp(8) })
            addView(once, LayoutParams(0, dp(44), 1f).apply { marginStart = dp(8) })
        }, gap(10))
        rememberPanel.addView(rememberExact, LayoutParams(LayoutParams.MATCH_PARENT, dp(44)))
        rememberPanel.addView(rememberPrefix, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        rememberPrefix.minHeight = dp(44)
        rememberPrefix.minimumHeight = dp(44)
        addView(rememberPanel, gap(8))
        addView(footer, gap(10))

        deny.setOnClickListener { decide(Decision.DENY) }
        remember.setOnClickListener {
            // 能记成前缀时先展开两项，再点一下收起；不能时直接按精确命令记住
            if (current?.prefix != null) setExpanded(rememberPanel.visibility != View.VISIBLE)
            else decide(rememberDecision())
        }
        rememberExact.setOnClickListener { decide(rememberDecision()) }
        rememberPrefix.setOnClickListener { decide(rememberDecision(), prefix = true) }
        once.setOnClickListener { decide(Decision.ALLOW_ONCE) }
    }

    /** 底下有渲染器画的玻璃：卡片自己不画底和阴影。没有玻璃时（经典引擎的会话）是实底。 */
    var onGlass = false
        set(v) { if (field != v) { field = v; applyFace() } }

    private fun applyFace() {
        background = if (onGlass) null else context.rounded(Palette.OVERLAY, if (glass) GlassScene.RADIUS_CARD else 18f,
            Themes.blend(Palette.OVERLAY, Palette.TEXT, 0.07f), strokeDp = 1f)
        elevation = if (onGlass) 0f else dp(12).toFloat()
        // 去掉底板时系统会把它带的内边距一起清掉
        setPadding(dp(16), dp(16), dp(16), dp(12))
        for (v in listOf(meta, identity)) v.setTextColor(if (onGlass) Palette.TEXT else Palette.TEXT_DIM)
        footer.setTextColor(if (onGlass) Palette.TEXT else Palette.TEXT_3)
    }

    private fun rememberDecision() = if (scopeGlobal && allowGlobal()) Decision.ALLOW_GLOBAL else Decision.ALLOW_SESSION

    private fun setExpanded(on: Boolean) {
        rememberPanel.visibility = if (on) View.VISIBLE else View.GONE
        remember.isSelected = on
        if (on) {
            rememberExact.requestFocus()
            onExpanded?.invoke()
        }
    }

    /** 显示 [p]，它是 [total] 个待批准请求里的第一个。 */
    fun bind(p: ApprovalCenter.Pending, total: Int, nowMs: Long) {
        val changed = current?.id != p.id
        current = p
        val risky = !p.assessment.rememberable
        // 高风险时「允许一次」和「拒绝」一样是灰底，不做卡片上最亮的一块（2026-12-21 用户定）
        if (changed) once.applyBtnStyle(if (risky) BtnStyle.TONAL else BtnStyle.PRIMARY)
        title.text = when (p.target) {
            "su" -> context.getString(R.string.approval_title_su)
            "adb" -> context.getString(R.string.approval_title_adb)
            else -> context.getString(R.string.approval_title_other, p.target)
        }
        val session = sessionName(p.sessionId) ?: context.getString(R.string.approval_session_fallback, p.sessionId.take(8))
        meta.text = context.getString(R.string.approval_meta, session, p.target, p.id)
        queue.text = context.getString(R.string.approval_queue, total)
        queue.visibility = if (total > 1) View.VISIBLE else View.GONE
        queue.contentDescription = context.getString(R.string.approval_queue_desc, total)
        // 只读用中性色：强调色只做信号，高风险是危险色
        shield.signal = when {
            risky -> Palette.DANGER
            p.risk == ApprovalCenter.Risk.READ -> Palette.TEXT_DIM
            else -> Palette.ACCENT_FG
        }
        if (changed) shield.setState(StrokeIcon.State.WAITING, animate = false)
        command.text = SpannableString("$ " + p.display).apply {
            setSpan(ForegroundColorSpan(Palette.TEXT_3), 0, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (changed) {
            val sum = summaryOf(context, p)
            summary.text = sum
            summary.visibility = if (sum == null) View.GONE else View.VISIBLE
            setExpanded(false)
            p.prefix?.let {
                val words = it.words.joinToString(" ") + " …"
                rememberPrefix.text = context.getString(R.string.approval_remember_prefix, words)
                rememberPrefix.contentDescription = context.getString(R.string.approval_remember_prefix_desc, words)
            }
        }
        // 身份行每次都重算：来源可能刚连上、断开或在设置里换了
        identity.text = identityOf(context, route(p.op.identity))
        val global = allowGlobal()
        if (changed) scopeGlobal = false
        if (changed || global != shownAllowGlobal) {
            if (!global) scopeGlobal = false
            bindScope(p, global)
        }
        remember.visibility = if (risky) View.GONE else View.VISIBLE
        val left = (p.timeoutSec - (nowMs - p.createdAt) / 1000).coerceAtLeast(0)
        footer.text = context.getString(R.string.approval_countdown, left / 60, left % 60)
        shield.remaining = 1f - (nowMs - p.createdAt) / (p.timeoutSec * 1000f)
        footer.contentDescription = context.getString(R.string.approval_countdown_desc, left / 60, left % 60)
    }

    private fun bindScope(p: ApprovalCenter.Pending, global: Boolean) {
        shownAllowGlobal = global
        scope.removeAllViews()
        styleRemember(global = false)
        if (!p.assessment.rememberable) {
            // 高风险：一行危险色的说明，su 的原因标题里已经写了
            scope.addView(ImageView(context).apply {
                setImageDrawable(Icon(Icon.Kind.ALERT, Palette.DANGER, dp(16), 2f))
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(16), dp(16)))
            val why = riskReason(context, p.assessment)?.takeIf { p.target != "su" }
            scope.addView(text(13f, Palette.DANGER, 500).apply {
                text = if (why != null) context.getString(R.string.approval_high_risk_why, why) else context.getString(R.string.approval_high_risk)
            },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
            return
        }
        scope.addView(text(13f, Palette.TEXT_DIM).apply { text = context.getString(R.string.approval_scope_label) })
        // 分段：终端底色的槽里两格，选中的格 FILL_2（选了全局是危险色淡底）
        val seg = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = InsetDrawable(context.rounded(Palette.CODE_BG, 10f), 0, dp(4), 0, dp(4))
            setPadding(dp(2), 0, dp(2), 0)
        }
        val labelSession = context.getString(R.string.approval_scope_session)
        val labelAll = context.getString(if (global) R.string.approval_scope_global else R.string.approval_scope_global_off)
        val session = segment(labelSession)
        val all = segment(labelAll)
        seg.addView(session, LayoutParams(0, dp(44), 1f))
        seg.addView(all, LayoutParams(0, dp(44), 1f).apply { marginStart = dp(2) })
        scope.addView(seg, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
        fun select(g: Boolean) {
            scopeGlobal = g
            style(session, labelSession, if (g) Seg.OFF else Seg.ON)
            style(all, labelAll, when {
                !global -> Seg.DISABLED
                g -> Seg.DANGER
                else -> Seg.OFF
            })
            styleRemember(g)
        }
        select(scopeGlobal && global)
        if (global) {
            session.setOnClickListener { select(false) }
            all.setOnClickListener { select(true) }
        }
    }

    /** 选了全局时，「允许并记住」和展开的两项也变成危险色淡底，按下去之前再提醒一次。 */
    private fun styleRemember(global: Boolean) {
        for (b in listOf(remember, rememberExact, rememberPrefix)) {
            b.background = context.buttonFace(if (global) Palette.dangerTint(Palette.OVERLAY) else Palette.FILL_2)
            b.setTextColor(if (global) Palette.DANGER else Palette.TEXT)
        }
        remember.contentDescription = if (global) context.getString(R.string.approval_remember_global_desc) else context.getString(R.string.approval_remember_session_desc)
    }

    /** 按窗口尺寸调整命令区最大高度（手机横屏等矮窗下避免长命令把按钮顶出屏幕）。 */
    fun applyMetrics(metrics: LayoutMetrics) {
        command.maxHeight = dp(metrics.approvalCommandMaxHeightDp)
    }

    /** 键盘导航进入审批卡片时默认聚焦到「拒绝」，防止误触「允许」。 */
    fun focusSafeDefault() {
        deny.requestFocus()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (visibility == VISIBLE && event.action == android.view.KeyEvent.ACTION_DOWN &&
            event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0
        ) {
            onDismissFocus?.invoke()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun decide(d: Decision, prefix: Boolean = false) {
        val p = current ?: return
        current = null
        setExpanded(false)
        if (ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow) {
            settling = true
            shield.signal = Palette.ACCENT_FG
            shield.setState(if (d == Decision.DENY) StrokeIcon.State.OFF else StrokeIcon.State.DONE)
            if (d == Decision.DENY) shake() else pop()
            postDelayed(settled, SETTLE_MS)
        }
        onDecide(p.id, d, prefix)
    }

    /** 批准：盾牌缩一下弹回来。 */
    private fun pop() {
        ObjectAnimator.ofPropertyValuesHolder(iconTile,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 0.86f, 1.06f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 0.86f, 1.06f, 1f)).setDuration(440).start()
    }

    /** 拒绝：左右晃一下。 */
    private fun shake() {
        val d = dp(4).toFloat()
        ObjectAnimator.ofFloat(iconTile, View.TRANSLATION_X, 0f, -d, d, -d / 2, 0f).setDuration(420).start()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(settled)
        settling = false
        shield.settle()
        super.onDetachedFromWindow()
    }

    /** 记住范围的一格：选中、可选、选中「全局」（危险色）、不可用（灰字）。 */
    private enum class Seg { ON, OFF, DANGER, DISABLED }

    private fun segment(label: String) = text(13f, Palette.TEXT).apply {
        text = label
        gravity = Gravity.CENTER
        // 系统字号调大时也不换行
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** 看得见的格子只有 32dp 高，上下各留 6dp 透明边，触控目标凑够 44dp。 */
    private fun style(v: TextView, label: String, state: Seg) {
        v.text = label
        v.setTextColor(when (state) {
            Seg.ON -> Palette.TEXT
            Seg.DANGER -> Palette.DANGER
            Seg.OFF -> Palette.TEXT_DIM
            Seg.DISABLED -> Palette.TEXT_3
        })
        v.typeface = if (state == Seg.ON || state == Seg.DANGER) UiType.MEDIUM else UiType.REGULAR
        v.background = when (state) {
            Seg.ON -> InsetDrawable(context.rounded(Palette.FILL_2, 8f), 0, dp(6), 0, dp(6))
            Seg.DANGER -> InsetDrawable(context.rounded(Palette.dangerTint(Palette.CODE_BG, 0.2f), 8f), 0, dp(6), 0, dp(6))
            Seg.OFF, Seg.DISABLED -> null
        }
        v.setPadding(dp(8), 0, dp(8), 0)
        v.isClickable = state != Seg.DISABLED
        v.isEnabled = state != Seg.DISABLED
        v.isSelected = state == Seg.ON || state == Seg.DANGER
        v.contentDescription = context.getString(R.string.approval_scope_desc, label) + when (state) {
            Seg.ON, Seg.DANGER -> context.getString(R.string.approval_scope_selected_suffix)
            Seg.DISABLED -> context.getString(R.string.approval_scope_disabled_suffix)
            Seg.OFF -> ""
        }
    }

    /** 共用按钮；窄分屏或英文文案放不下时自动微缩字号，避免折行撑破按钮高度。 */
    private fun button(label: String, primary: Boolean) =
        context.styledButton(label, if (primary) BtnStyle.PRIMARY else BtnStyle.TONAL).apply {
            setLineSpacing(0f, 0.9f)
            setAutoSizeTextTypeUniformWithConfiguration(11, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            minWidth = 0
            minHeight = 0
            setPadding(dp(6), 0, dp(6), 0)
        }

    private fun text(sizeSp: Float, color: Int, weight: Int = 400) = TextView(context).apply {
        textSize = sizeSp
        setTextColor(color)
        typeface = UiType.weight(weight)
    }

    companion object {
        /** 点完以后结果停多久再收起。 */
        private const val SETTLE_MS = 560L

        /** 操作摘要：install / uninstall / push / pull / logcat / reboot 一句话；shell 命令卡片上已经有了，返回 null。 */
        fun summaryOf(context: Context, p: ApprovalCenter.Pending): String? {
            val op = p.op
            val size = p.fileSize?.let { android.text.format.Formatter.formatShortFileSize(context, it) }
            fun withSize(s: String) = if (size == null) s else context.getString(R.string.approval_sum_with_size, s, size)
            return when (op.kind) {
                Operation.Kind.INSTALL -> withSize(context.getString(R.string.approval_sum_install, op.label.orEmpty().substringAfterLast('/')))
                Operation.Kind.UNINSTALL -> context.getString(R.string.approval_sum_uninstall, op.hostArgv.lastOrNull().orEmpty())
                Operation.Kind.PUSH -> withSize(context.getString(R.string.approval_sum_push, op.remote.orEmpty()))
                Operation.Kind.PULL -> context.getString(R.string.approval_sum_pull, op.remote.orEmpty())
                Operation.Kind.LOGCAT -> context.getString(R.string.approval_sum_logcat)
                Operation.Kind.REBOOT -> op.hostArgv.getOrNull(3)?.let { context.getString(R.string.approval_sum_reboot_to, it) }
                    ?: context.getString(R.string.approval_sum_reboot)
                else -> null
            }
        }

        /** 身份行：「shell · Shizuku」「root · KernelSU」「shell · KernelSU · 经 root 降权」「root · Shizuku 不可用」；没有能用的来源时说明一句。 */
        fun identityOf(context: Context, r: HostRouter.Preview?): String {
            if (r == null) return context.getString(R.string.approval_identity_none)
            val who = if (r.identity == Identity.ROOT) "root" else "shell"
            val name = r.source.label() ?: sourceName(context, r.source.id)
            // 设置里选了这个来源、它现在用不了：不回退，批准后会是 69
            if (!r.available) return context.getString(R.string.approval_identity_unavailable, who, name)
            return context.getString(if (r.downgraded == true) R.string.approval_identity_downgraded else R.string.approval_identity, who, name)
        }

        /** 来源的界面名（来源自己认不出具体哪家时用）。 */
        fun sourceName(context: Context, id: String): String = when (id) {
            "shizuku" -> context.getString(R.string.bridge_source_shizuku)
            "root" -> context.getString(R.string.bridge_source_root)
            else -> id
        }

        /** 风险原因：按 code 查 approval_risk_<code>，没有就退回 reason（英文）。 */
        fun riskReason(context: Context, a: ApprovalCenter.Assessment): String? {
            val code = a.code
            if (!code.isNullOrEmpty()) {
                val id = context.resources.getIdentifier("approval_risk_$code", "string", context.packageName)
                if (id != 0) return context.getString(id)
            }
            return a.reason
        }
    }

    private fun gap(topDp: Int) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(topDp) }

    /**
     * 卡片外面套的滚动层：内置键盘开着时终端区很矮，展开「只这一条 / 所有 …」后卡片比终端区高，
     * 原来下半截（展开的两项、倒计时）直接被裁掉、点不到（真机发现）。放不下时可以上下滑。
     * 四周留 12dp（卡片阴影要画在里面，clipToPadding = false）；这一圈不接触摸，点到的仍是下面的终端。
     */
    class Host(context: Context, val card: ApprovalCard) : android.widget.ScrollView(context) {
        init {
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            isFocusable = false
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
            addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            card.onExpanded = { post { smoothScrollTo(0, Int.MAX_VALUE / 2) } }
        }

        override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
            // 按下的点不在卡片上（四周留白）：不接，交给下面的终端
            if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                val y = ev.y + scrollY
                if (ev.x < card.left || ev.x >= card.right || y < card.top || y >= card.bottom) return false
            }
            return super.dispatchTouchEvent(ev)
        }
    }
}
