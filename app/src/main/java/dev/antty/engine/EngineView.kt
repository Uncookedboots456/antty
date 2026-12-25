package dev.antty.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.text.Editable
import android.text.InputType
import android.util.Log
import android.view.Choreographer
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.OverScroller
import dev.antty.settings.Settings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 新引擎的终端视图：SurfaceView + 专用渲染线程 + 触屏交互（点按、滚动与惯性飞滑、双指缩放、鼠标上报、长按选区）。
 *
 * 线程模型（CLAUDE.md「终端引擎」）：Surface 的创建 / 尺寸变化 / 销毁、会话接入、光栅器与光标切换都投递到渲染线程
 * 串行处理，只有渲染线程碰 EGL。出帧由渲染线程自己的 Choreographer 按 vsync 驱动：有新输出或动画没停才请求下一帧，
 * 否则不请求，线程就闲着（0% GPU）。
 *
 * 引用计数安全：视图在 UI 线程自己额外持有一份 [uiSession] 引用（[attach] 时 retain，切走或 [release] 时 release），
 * 渲染器在渲染线程持有另一份引用，因此即使会话在后台线程退出并被 [SessionManager] 释放，UI 触摸也不会访问悬空指针。
 */
@SuppressLint("ViewConstructor")
class EngineView(context: Context, private val rasterizer: () -> GlyphRasterizer) : SurfaceView(context), SurfaceHolder.Callback2 {

    private val handler = Handler(renderLooper)

    // 以下只在渲染线程上读写
    private var renderer = 0L
    private var hasSurface = false
    private var frameScheduled = false
    private val frame = Choreographer.FrameCallback {
        frameScheduled = false
        if (renderer != 0L && hasSurface) {
            // 返回 <0：不用再画；0：下一个 vsync；>0：过这么多毫秒再画（闪烁平台期、低帧率特效）
            val next = NativeEngine.rendererFrame(renderer)
            if (glassSent && !glassFailed && NativeEngine.rendererGlassFailed(renderer)) {
                glassFailed = true
                post { rootView.invalidate() }
            }
            // 光标动画在跑，或者连续出帧（大量输出、飞滑）：申请屏幕的最高刷新率；停下来一阵后撤回
            val now = System.nanoTime()
            val busy = next == 0L || now - lastFrameNs < BUSY_GAP_NS
            lastFrameNs = now
            if (busy) wantHighRate() else if (highRate) dropRateLater()
            when {
                next == 0L -> schedule()
                next > 0L -> scheduleAfter(next)
            }
        }
    }

    // ---------- 刷新率（只在渲染线程上读写） ----------
    /** 当前 Surface（申请刷新率用）；没有 Surface 时为 null */
    private var surface: Surface? = null
    private var highRate = false
    private var lastFrameNs = 0L
    /** 屏幕支持的最高刷新率（UI 线程在 Surface 建好时取，0 = 不知道） */
    @Volatile private var maxRefreshRate = 0f
    private val dropRate = Runnable { setRate(false) }

    private fun wantHighRate() {
        handler.removeCallbacks(dropRate)
        if (!highRate) setRate(true)
    }

    private fun dropRateLater() {
        handler.removeCallbacks(dropRate)
        handler.postDelayed(dropRate, RATE_HOLD_MS)
    }

    /** 投票：动画时要最高刷新率，闲下来撤回（0 = 没有偏好，交给系统）。只在不会闪屏的情况下切换。 */
    private fun setRate(high: Boolean) {
        highRate = high
        val s = surface ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !s.isValid) return
        val rate = if (high) maxRefreshRate else 0f
        if (high && rate <= 0f) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                s.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
            } else {
                s.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        }.onFailure { Log.w(TAG, "setFrameRate failed", it) }
    }

    /** 定时唤醒：到点再排一帧。同一时刻只挂一个。 */
    private val wake = Runnable {
        wakePending = false
        schedule()
    }
    private var wakePending = false

    /** UI 线程持有的会话引用（与渲染器内部那份相互独立） */
    private var uiSession = 0L

    /** 已经 [release]：之后不再往渲染线程投递这个视图的工作 */
    @Volatile private var released = false

    /** Surface 初始化失败的原因（在渲染线程上设，界面线程读） */
    @Volatile var error: String? = null
        private set

    /** 渲染线程同步出来的网格几何参数，UI 线程换算触摸坐标时无锁读取 */
    @Volatile var cellW = 1
        private set
    @Volatile var cellH = 1
        private set
    @Volatile var gridCols = 80
        private set
    @Volatile var gridRows = 24
        private set
    @Volatile var paddingPx = 8
        private set

    // ---------- 玻璃模式：视图铺满窗口，终端只占其中一块（仅 UI 线程） ----------

    /** 终端那一块在视图里的位置；null = 整个视图。对外的坐标（触摸、选区、[lastTap]）都以它的左上角为原点 */
    private var content: android.graphics.Rect? = null
    val contentX: Int get() = content?.left ?: 0
    val contentY: Int get() = content?.top ?: 0
    val contentW: Int get() = content?.width() ?: width
    val contentH: Int get() = content?.height() ?: height

    fun setContentRect(r: android.graphics.Rect) {
        if (r.isEmpty || r == content || released) return
        val c = android.graphics.Rect(r)
        content = c
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererSetContent(renderer, c.left, c.top, c.width(), c.height())
                syncMetricsOnRenderThread()
                schedule()
            }
        }
    }

    private var glass: FloatArray? = null
    /** 只在渲染线程上读写 */
    private var glassSent = false
    /** 这台设备画不了玻璃：主屏看到后退回实底 */
    @Volatile var glassFailed = false
        private set

    /** 换玻璃场景（见 [dev.antty.ui.GlassScene]），和上次一样时什么也不做。null = 不要玻璃 */
    fun setGlass(scene: FloatArray?) {
        if (released || scene.contentEquals(glass)) return
        glass = scene
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererSetGlass(renderer, scene)
                glassSent = scene != null
                schedule()
            }
        }
    }

    // ---------- 背景图 ----------
    private var wallpaper: android.graphics.Bitmap? = null
    /** x、y、宽、高（视图里的像素，可以超出去）、不透明度 0..1 */
    private var wallpaperPlace: FloatArray? = null
    /** 渲染线程上的一份，Surface 重建后照它再交一次 */
    private var sentWallpaper: android.graphics.Bitmap? = null
    private var sentPlace: FloatArray? = null

    /** 换背景图或它的位置，和上次一样时什么也不做；[bitmap] 为 null 就不要图。位图交过来之后不能再改、不能回收 */
    fun setWallpaper(bitmap: android.graphics.Bitmap?, place: FloatArray?) {
        if (released || (bitmap === wallpaper && place.contentEquals(wallpaperPlace))) return
        wallpaper = bitmap
        wallpaperPlace = place
        handler.post {
            if (renderer == 0L) return@post
            val changed = bitmap !== sentWallpaper
            sentWallpaper = bitmap
            sentPlace = place
            if (hasSurface) sendWallpaper(changed)
            schedule()
        }
    }

    /** 渲染线程上调，要有 Surface */
    private fun sendWallpaper(pixels: Boolean) {
        val b = sentWallpaper
        if (pixels) {
            val buf = b?.let { java.nio.ByteBuffer.allocateDirect(it.byteCount).also(it::copyPixelsToBuffer) }
            NativeEngine.rendererSetWallpaper(renderer, buf, b?.width ?: 0, b?.height ?: 0)
        }
        sentPlace?.let { p -> NativeEngine.rendererPlaceWallpaper(renderer, p[0], p[1], p[2], p[3], p[4]) }
    }

    /** 把事件坐标换到终端那一块里交给 [block]，再换回来（事件是父视图的，不能留着改动） */
    private inline fun <T> inContent(e: MotionEvent, block: () -> T): T {
        val dx = contentX.toFloat()
        val dy = contentY.toFloat()
        e.offsetLocation(-dx, -dy)
        try {
            return block()
        } finally {
            e.offsetLocation(dx, dy)
        }
    }

    /** 设置里关掉「屏蔽系统输入法」时设为 true，让终端直接接受系统输入法文字 */
    var allowSystemIme = false
        set(v) {
            if (field == v) return
            field = v
            imeEditable.clear()
        }

    /** 当前是否处于选区模式（UI 线程读写） */
    var selecting = false
        private set

    /** 最近一次点按坐标，供内置键盘「复制」键定位起点 */
    var lastTap: Pair<Float, Float>? = null
        private set

    var onError: ((String) -> Unit)? = null
    var onGridChanged: ((cols: Int, rows: Int) -> Unit)? = null
    var onTap: ((MotionEvent) -> Unit)? = null
    /** 点到了链接（终端程序没开鼠标上报时）：交给界面确认后再打开 */
    var onLink: ((uri: String, shown: String?) -> Unit)? = null
    /** 双指缩放回调：传入累积比例，返回重置后的累积比例（和 TerminalViewClient.onScale 约定一致） */
    var onScale: ((scale: Float) -> Float)? = null
    /** 选区端点变化回调（null 表示已退出选区） */
    var onSelectionChanged: ((IntArray?) -> Unit)? = null
    /** 未屏蔽系统输入法时，系统输入法提交的文字 */
    var onImeText: ((String) -> Unit)? = null
    /** 鼠标中键点击且终端未开启鼠标追踪时的粘贴回调 */
    var onMiddleClickPaste: (() -> Unit)? = null

    private val imeEditable: Editable = Editable.Factory.getInstance().newEditable("")

    // ---------- 触屏手势与惯性飞滑（仅 UI 线程） ----------

    private val scroller = OverScroller(context)
    private var scrollRemainderPx = 0f
    private var flingRemainderPx = 0f
    private var wheelRemainder = 0f
    private var mousePressed = false
    private var lastFlingY = 0
    private var flingX = 0f
    private var flingY = 0f
    private var pinchActive = false
    private var scaleAccum = 1f

    private val flingTick = object : Runnable {
        override fun run() {
            if (uiSession == 0L || !scroller.computeScrollOffset()) return
            val y = scroller.currY
            val dy = y - lastFlingY
            lastFlingY = y
            flingRemainderPx += dy
            val step = cellH.coerceAtLeast(1).toFloat()
            val rows = (flingRemainderPx / step).toInt()
            if (rows != 0) {
                flingRemainderPx -= rows * step
                scrollRows(rows, flingX, flingY)
            }
            if (!scroller.isFinished) postOnAnimation(this)
        }
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinchActive = true
            scaleAccum = 1f
            abortFling()
            onScale?.invoke(1f)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleAccum *= detector.scaleFactor
            scaleAccum = onScale?.invoke(scaleAccum) ?: 1f
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scaleAccum = 1f
        }
    }).apply {
        // 关掉双击后上下滑动缩放（quick scale），免得快速双击被误判成缩放
        isQuickScaleEnabled = false
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            abortFling()
            scrollRemainderPx = 0f
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            lastTap = e.x to e.y
            if (selecting) {
                clearSelection()
                return true
            }
            requestFocus()
            val h = uiSession
            // 程序没要鼠标事件时，点到链接就问要不要打开（不弹输入法）；程序要鼠标时点击照常交给它
            if (h != 0L && onLink != null && !NativeEngine.sessionMouseTracking(h)) {
                val (col, row) = pixelToCell(e.x, e.y)
                val link = NativeEngine.sessionLinkAt(h, col, row)
                if (link != null) {
                    onLink?.invoke(link.substringBefore('\n'), if ('\n' in link) link.substringAfter('\n') else null)
                    return true
                }
            }
            onTap?.invoke(e)
            if (h != 0L && NativeEngine.sessionMouseTracking(h) &&
                (!e.isFromSource(InputDevice.SOURCE_MOUSE) || (e.buttonState and MotionEvent.BUTTON_PRIMARY) != 0)
            ) {
                val pad = paddingPx
                NativeEngine.sessionMouse(h, NativeEngine.MOUSE_PRESS, NativeEngine.MOUSE_BTN_LEFT, 0, e.x, e.y, false, contentW, contentH, cellW, cellH, pad)
                NativeEngine.sessionMouse(h, NativeEngine.MOUSE_RELEASE, NativeEngine.MOUSE_BTN_LEFT, 0, e.x, e.y, false, contentW, contentH, cellW, cellH, pad)
            }
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (pinchActive || uiSession == 0L) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            lastTap = e.x to e.y
            startSelectionAt(e.x, e.y)
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (pinchActive || uiSession == 0L) return true
            scrollRemainderPx += distanceY
            val step = cellH.coerceAtLeast(1).toFloat()
            val rows = (scrollRemainderPx / step).toInt()
            if (rows != 0) {
                scrollRemainderPx -= rows * step
                scrollRows(rows, e2.x, e2.y)
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (pinchActive || uiSession == 0L) return false
            abortFling()
            lastFlingY = 0
            flingRemainderPx = 0f
            flingX = e2.x
            flingY = e2.y
            scroller.fling(0, 0, 0, (-velocityY).toInt(), 0, 0, -200_000, 200_000)
            postOnAnimation(flingTick)
            return true
        }
    })

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        handler.post { renderer = NativeEngine.rendererNew() }
    }

    private fun abortFling() {
        removeCallbacks(flingTick)
        if (!scroller.isFinished) scroller.forceFinished(true)
    }

    /** 滚动指定行数（负向上看回滚，正向下），并同步选区手柄位置 */
    fun scrollRows(rows: Int, x: Float, y: Float) {
        val h = uiSession
        if (h == 0L || rows == 0) return
        NativeEngine.sessionScroll(h, rows, x, y, contentW, contentH, cellW, cellH, paddingPx)
        if (selecting) notifySelectionBounds()
    }

    /** 像素坐标 → 视口网格 (col, row) */
    fun pixelToCell(x: Float, y: Float): Pair<Int, Int> {
        val col = ((x - paddingPx) / cellW.coerceAtLeast(1)).toInt().coerceIn(0, (gridCols - 1).coerceAtLeast(0))
        val row = ((y - paddingPx) / cellH.coerceAtLeast(1)).toInt().coerceIn(0, (gridRows - 1).coerceAtLeast(0))
        return col to row
    }

    /** 在视图像素坐标 (x, y) 处按词开启选区（长按或按内置键盘「复制」键调用） */
    fun startSelectionAt(x: Float, y: Float): Boolean {
        val h = uiSession
        if (h == 0L) return false
        val (col, row) = pixelToCell(x, y)
        val ok = NativeEngine.sessionSelectWord(h, col, row)
        selecting = ok
        notifySelectionBounds()
        requestFrame()
        return ok
    }

    /** 拖动选区起止手柄到视口 (col, row)，返回起止端是否交叉互换 */
    fun updateSelectionHandle(isStart: Boolean, col: Int, row: Int): Boolean {
        val h = uiSession
        if (h == 0L) return false
        val swapped = NativeEngine.sessionUpdateSelection(h, isStart, col, row)
        notifySelectionBounds()
        requestFrame()
        return swapped
    }

    fun selectAll() {
        val h = uiSession
        if (h == 0L) return
        selecting = NativeEngine.sessionSelectAll(h)
        notifySelectionBounds()
        requestFrame()
    }

    fun selectedText(): String? {
        val h = uiSession
        if (h == 0L) return null
        return NativeEngine.sessionSelectedText(h)
    }

    fun clearSelection() {
        val h = uiSession
        if (h != 0L) NativeEngine.sessionClearSelection(h)
        if (selecting) {
            selecting = false
            onSelectionChanged?.invoke(null)
        }
        requestFrame()
    }

    private fun notifySelectionBounds() {
        val h = uiSession
        val bounds = if (h != 0L && selecting) NativeEngine.sessionSelectionBounds(h) else null
        if (bounds == null) selecting = false
        onSelectionChanged?.invoke(bounds)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 按在终端以外（玻璃顶栏、底栏的空处）：不接
        if (content != null && event.actionMasked == MotionEvent.ACTION_DOWN && (event.y < contentY || event.y >= contentY + contentH)) return false
        return inContent(event) { onContentTouch(event) }
    }

    private fun onContentTouch(event: MotionEvent): Boolean {
        val h = uiSession
        if (h != 0L && event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            !pinchActive && event.pointerCount == 1 && !selecting && NativeEngine.sessionMouseTracking(h)
        ) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if ((event.buttonState and MotionEvent.BUTTON_PRIMARY) != 0) {
                        requestFocus()
                        onTap?.invoke(event)
                        mousePressed = true
                        NativeEngine.sessionMouse(h, NativeEngine.MOUSE_PRESS, NativeEngine.MOUSE_BTN_LEFT, event.metaState, event.x, event.y, true, contentW, contentH, cellW, cellH, paddingPx)
                    }
                    // 非主键（右键/中键）由 onGenericMotionEvent 的 ACTION_BUTTON_PRESS/RELEASE 处理，不落进 GestureDetector 误发左键
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (mousePressed) {
                        NativeEngine.sessionMouse(h, NativeEngine.MOUSE_MOTION, NativeEngine.MOUSE_BTN_LEFT, event.metaState, event.x, event.y, true, contentW, contentH, cellW, cellH, paddingPx)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (mousePressed) {
                        mousePressed = false
                        NativeEngine.sessionMouse(h, NativeEngine.MOUSE_RELEASE, NativeEngine.MOUSE_BTN_LEFT, event.metaState, event.x, event.y, false, contentW, contentH, cellW, cellH, paddingPx)
                    }
                    return true
                }
            }
        }
        scaleDetector.onTouchEvent(event)
        if (event.pointerCount > 1) pinchActive = true
        if (!scaleDetector.isInProgress && !pinchActive) {
            gestureDetector.onTouchEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            pinchActive = false
            scaleAccum = 1f
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean =
        inContent(event) { onContentMotion(event) } || super.onGenericMotionEvent(event)

    private fun onContentMotion(event: MotionEvent): Boolean {
        val h = uiSession
        when (event.actionMasked) {
            MotionEvent.ACTION_SCROLL -> if (h != 0L) {
                val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                if (v != 0f) {
                    // 滚轮向上（v > 0）对应负行数（向回滚看历史），每格约 3 行并累计小数
                    wheelRemainder += -v * 3f
                    val rows = wheelRemainder.toInt()
                    if (rows != 0) {
                        wheelRemainder -= rows
                        scrollRows(rows, event.x, event.y)
                    }
                    return true
                }
                if (event.getAxisValue(MotionEvent.AXIS_HSCROLL) != 0f) return true
            }
            MotionEvent.ACTION_HOVER_MOVE -> if (h != 0L && NativeEngine.sessionMouseTracking(h)) {
                NativeEngine.sessionMouse(h, NativeEngine.MOUSE_MOTION, NativeEngine.MOUSE_BTN_NONE, event.metaState, event.x, event.y, false, contentW, contentH, cellW, cellH, paddingPx)
                return true
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                val btn = mouseButtonOf(event.actionButton)
                if (btn != 0) {
                    requestFocus()
                    if (h != 0L && NativeEngine.sessionMouseTracking(h)) {
                        NativeEngine.sessionMouse(h, NativeEngine.MOUSE_PRESS, btn, event.metaState, event.x, event.y, true, contentW, contentH, cellW, cellH, paddingPx)
                        return true
                    } else if (event.actionButton == MotionEvent.BUTTON_TERTIARY) {
                        onMiddleClickPaste?.invoke()
                        return true
                    }
                }
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                val btn = mouseButtonOf(event.actionButton)
                if (btn != 0 && h != 0L && NativeEngine.sessionMouseTracking(h)) {
                    NativeEngine.sessionMouse(h, NativeEngine.MOUSE_RELEASE, btn, event.metaState, event.x, event.y, false, contentW, contentH, cellW, cellH, paddingPx)
                    return true
                }
            }
        }
        return false
    }

    private fun mouseButtonOf(actionButton: Int): Int = when (actionButton) {
        MotionEvent.BUTTON_SECONDARY -> NativeEngine.MOUSE_BTN_RIGHT
        MotionEvent.BUTTON_TERTIARY -> NativeEngine.MOUSE_BTN_MIDDLE
        else -> 0
    }

    // ---------- 渲染线程通信 ----------

    /** 在渲染线程上：同步格子与网格尺寸到 UI 可见字段 */
    private fun syncMetricsOnRenderThread() {
        if (renderer == 0L || !hasSurface) return
        val m = NativeEngine.rendererMetrics(renderer) ?: return
        if (m.size < 5) return
        cellW = m[0].coerceAtLeast(1)
        cellH = m[1].coerceAtLeast(1)
        val prevCols = gridCols
        val prevRows = gridRows
        gridCols = m[2].coerceAtLeast(1)
        gridRows = m[3].coerceAtLeast(1)
        paddingPx = m[4].coerceAtLeast(0)
        if (gridCols != prevCols || gridRows != prevRows) {
            val c = gridCols
            val r = gridRows
            post { onGridChanged?.invoke(c, r); a11y.contentChanged() }
        }
    }

    /** 在渲染线程上：过 [delayMs] 毫秒再排一帧（先撤掉旧的唤醒，免得越积越多） */
    private fun scheduleAfter(delayMs: Long) {
        handler.removeCallbacks(wake)
        wakePending = true
        handler.postDelayed(wake, delayMs)
    }

    /** 在渲染线程上：还没排就排下一帧；有新的帧请求时旧的唤醒作废 */
    private fun schedule() {
        if (wakePending) {
            handler.removeCallbacks(wake)
            wakePending = false
        }
        if (!frameScheduled) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(frame)
        }
    }

    /** 任何线程都能调：请求画一帧（会话有新输出时） */
    fun requestFrame() {
        if (!released) handler.post { schedule() }
        a11y.contentChanged()
    }

    // ---------- 读屏 ----------
    private val a11y by lazy { TerminalA11y(this) { uiSession } }

    override fun getAccessibilityNodeProvider(): android.view.accessibility.AccessibilityNodeProvider = a11y

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = a11y.onHover(event) || super.dispatchHoverEvent(event)

    /** 把会话接上来（0 = 断开）。[session] 应为调用方已 retain 的新引用，或直接由本方法独立 retain。 */
    fun attach(session: Long) {
        abortFling()
        imeEditable.clear()
        mousePressed = false
        wheelRemainder = 0f
        if (selecting) {
            selecting = false
            onSelectionChanged?.invoke(null)
        }
        val oldUi = uiSession
        uiSession = if (session != 0L) NativeEngine.sessionRetain(session) else 0L
        if (oldUi != 0L) NativeEngine.sessionRelease(oldUi)
        a11y.contentChanged()

        val renderRef = if (session != 0L) NativeEngine.sessionRetain(session) else 0L
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererAttach(renderer, renderRef)
                syncMetricsOnRenderThread()
            } else if (renderRef != 0L) {
                NativeEngine.sessionRelease(renderRef)
            }
            schedule()
        }
    }

    /** 字体或字号变化时热更新光栅器与网格尺寸 */
    fun setRasterizer(raster: GlyphRasterizer) {
        if (released) return
        handler.post {
            if (renderer != 0L && hasSurface && NativeEngine.rendererSetRasterizer(renderer, raster)) {
                syncMetricsOnRenderThread()
                schedule()
            }
        }
    }

    /** 同步光标设置（形状、闪烁、移动动画、拖尾、特效、光晕）。 */
    fun setCursor(t: Settings.Terminal) {
        if (released) return
        val code = when (t.cursorStyle) {
            Settings.CursorStyle.AUTO -> NativeEngine.CURSOR_AUTO
            Settings.CursorStyle.BLOCK -> NativeEngine.CURSOR_BLOCK
            Settings.CursorStyle.SOFT -> NativeEngine.CURSOR_SOFT
            Settings.CursorStyle.BAR -> NativeEngine.CURSOR_BAR
            Settings.CursorStyle.UNDERLINE -> NativeEngine.CURSOR_UNDERLINE
        }
        val effect = when (t.cursorEffect) {
            Settings.CursorEffect.NONE -> NativeEngine.CURSOR_EFFECT_NONE
            Settings.CursorEffect.RAINBOW -> NativeEngine.CURSOR_EFFECT_RAINBOW
            Settings.CursorEffect.PULSE -> NativeEngine.CURSOR_EFFECT_PULSE
        }
        val blink = t.cursorBlink
        val period = t.cursorBlinkPeriodMs
        val animate = t.cursorAnimation
        val trail = if (t.cursorTrail) t.cursorTrailLength / 100f else 0f
        val glow = t.cursorGlow / 100f
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererSetCursor(renderer, code, blink, period, animate, trail, effect, glow)
                schedule()
            }
        }
    }

    /** 先不画光标 / 恢复（开屏动画的标志落下前） */
    fun hideCursor(hidden: Boolean) {
        if (released) return
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererHideCursor(renderer, hidden)
                schedule()
            }
        }
    }

    /** 问光标现在在哪、什么颜色（见 [NativeEngine.rendererCursor]），在界面线程上回答 */
    fun readCursor(done: (FloatArray?) -> Unit) {
        if (released) return done(null)
        handler.post {
            val c = if (renderer != 0L && hasSurface) NativeEngine.rendererCursor(renderer) else null
            post { done(c) }
        }
    }

    /** 有按键 / 文字提交 / 粘贴：光标常亮、闪烁重新计时。任何线程都能调。 */
    fun poke() {
        if (released) return
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererPoke(renderer)
                schedule()
            }
        }
    }

    /** 设置选区高亮颜色（ARGB） */
    fun setSelectionColor(argb: Int) {
        if (released) return
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererSetSelectionColor(renderer, argb)
                schedule()
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val surface = holder.surface
        val raster = rasterizer()
        // 同分辨率下屏幕支持的最高刷新率（动画时申请它）
        maxRefreshRate = display?.let { d ->
            val cur = d.mode
            d.supportedModes.filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                .maxOfOrNull { it.refreshRate }
        } ?: 0f
        handler.post {
            val err = NativeEngine.rendererSurfaceCreated(renderer, surface, raster)
            hasSurface = err == null
            this.surface = if (err == null) surface else null
            highRate = false
            if (err != null) {
                Log.e(TAG, "Surface init failed: $err")
                error = err
                post { onError?.invoke(err) }
            } else {
                syncMetricsOnRenderThread()
                if (sentWallpaper != null) sendWallpaper(pixels = true)
            }
            schedule()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        handler.post {
            if (hasSurface) {
                NativeEngine.rendererSurfaceChanged(renderer, width, height)
                syncMetricsOnRenderThread()
            }
            schedule()
        }
    }

    override fun surfaceRedrawNeeded(holder: SurfaceHolder) {}

    /**
     * 尺寸变了（键盘切换时终端变高变矮）：窗口等渲染线程按新尺寸画完这一帧再一起上屏，
     * 新露出来的那一块不会先黑一两帧。排在 [surfaceChanged] 投递的改尺寸后面执行；无论如何都要回调 [drawingFinished]，否则窗口一直等。
     */
    override fun surfaceRedrawNeededAsync(holder: SurfaceHolder, drawingFinished: Runnable) {
        val posted = !released && handler.post {
            try {
                if (renderer != 0L && hasSurface) {
                    val next = NativeEngine.rendererFrame(renderer)
                    when {
                        next == 0L -> schedule()
                        next > 0L -> scheduleAfter(next)
                    }
                }
            } finally {
                drawingFinished.run()
            }
        }
        if (!posted) drawingFinished.run()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        val done = CountDownLatch(1)
        val posted = handler.post {
            hasSurface = false
            handler.removeCallbacks(dropRate)
            surface = null
            highRate = false
            NativeEngine.rendererSurfaceDestroyed(renderer)
            done.countDown()
        }
        if (posted) done.await(2, TimeUnit.SECONDS)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererFocus(renderer, gainFocus)
                schedule()
            }
        }
    }

    /** 不再用这个视图时调用：断开会话、释放渲染器与 UI 侧引用。 */
    fun release(after: () -> Unit) {
        released = true
        abortFling()
        val oldUi = uiSession
        uiSession = 0L
        if (oldUi != 0L) NativeEngine.sessionRelease(oldUi)
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererAttach(renderer, 0)
                NativeEngine.rendererFree(renderer)
                renderer = 0L
            }
            Choreographer.getInstance().removeFrameCallback(frame)
            handler.removeCallbacks(wake)
            handler.removeCallbacks(dropRate)
            wakePending = false
            after()
        }
    }

    // 默认屏蔽系统输入法；用户在设置里关掉「屏蔽系统输入法」后走可编辑 InputConnection 以支持中文预编辑与实体键盘 IME
    override fun onCheckIsTextEditor(): Boolean = allowSystemIme

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!allowSystemIme) return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            override fun getEditable(): Editable = imeEditable

            private fun flushCommitted() {
                // 还有预编辑区间时不急着发；已无预编辑时把上屏结果一次交给终端
                if (getComposingSpanStart(imeEditable) >= 0) return
                if (imeEditable.isNotEmpty()) {
                    val s = imeEditable.toString()
                    imeEditable.clear()
                    onImeText?.invoke(s)
                }
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val ok = super.commitText(text, newCursorPosition)
                flushCommitted()
                return ok
            }

            override fun finishComposingText(): Boolean {
                val ok = super.finishComposingText()
                flushCommitted()
                return ok
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                flushCommitted()
                if (actionCode == EditorInfo.IME_ACTION_DONE || actionCode == EditorInfo.IME_ACTION_GO ||
                    actionCode == EditorInfo.IME_ACTION_SEND || actionCode == EditorInfo.IME_ACTION_NEXT
                ) {
                    onImeText?.invoke("\r")
                    return true
                }
                return super.performEditorAction(actionCode)
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val beforeEditable = imeEditable.length
                val ok = super.deleteSurroundingText(beforeLength, afterLength)
                val deletedFromBuf = (beforeEditable - imeEditable.length).coerceAtLeast(0)
                val remain = beforeLength - deletedFromBuf
                if (remain > 0) {
                    repeat(remain) {
                        sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                        sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                    }
                }
                return ok
            }
        }
    }

    companion object {
        private const val TAG = "antty-engine"
        /** 两帧相隔不到这么久就算在连续出帧（大量输出、飞滑），要高刷新率 */
        private const val BUSY_GAP_NS = 50_000_000L
        /** 停下来多久后撤回高刷新率的申请 */
        private const val RATE_HOLD_MS = 1000L

        /**
         * 全进程共用一个渲染线程，一直留着：避免每个视图建退 Choreographer / Looper 泄漏 vsync socket 和 eventfd。
         */
        private val renderLooper by lazy { HandlerThread("antty-render").apply { start() }.looper }
    }
}
