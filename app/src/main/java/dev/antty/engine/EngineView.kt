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
import dev.antty.settings.GridSize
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
        if (renderer != 0L && hasSurface && !altSwitched()) {
            // 返回 <0：不用再画；0：下一个 vsync；>0：过这么多毫秒再画（闪烁平台期、低帧率特效）
            val next = NativeEngine.rendererFrame(renderer)
            reportCursor()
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
    /** 跟随屏幕时第 0 列离左边多远：边距加上不够一列的零头的一半 */
    @Volatile private var gridLeft = 8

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
        val oldH = contentH
        content = c
        contentResized(oldH)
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
    /** 双指缩放调字号的回调（捏合不是放大画面时）：传入累积比例，返回重置后的累积比例（和 TerminalViewClient.onScale 约定一致） */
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
            val step = stepY.coerceAtLeast(1f)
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
            pinchZooms = view.zoomed || pinchAutoZooms
            if (pinchZooms) beginPinch() else onScale?.invoke(1f)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (pinchZooms) {
                pinchTo(detector.focusX, detector.focusY, detector.scaleFactor)
                return true
            }
            scaleAccum *= detector.scaleFactor
            scaleAccum = onScale?.invoke(scaleAccum) ?: 1f
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scaleAccum = 1f
            if (pinchZooms) endPinch()
            pinchZooms = false
        }
    }).apply {
        // 关掉双击后上下滑动缩放（quick scale），免得快速双击被误判成缩放
        isQuickScaleEnabled = false
    }

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            abortFling()
            scrollRemainderPx = 0f
            drag = Drag.UNDECIDED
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
                mouse(h, NativeEngine.MOUSE_PRESS, NativeEngine.MOUSE_BTN_LEFT, 0, e.x, e.y, false)
                mouse(h, NativeEngine.MOUSE_RELEASE, NativeEngine.MOUSE_BTN_LEFT, 0, e.x, e.y, false)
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
            if (drag == Drag.UNDECIDED) drag = decideDrag(-distanceX, -distanceY)
            if (drag == Drag.PAN) {
                panBy(-distanceX, -distanceY)
                return true
            }
            scrollRemainderPx += distanceY
            val step = stepY.coerceAtLeast(1f)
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
            if (drag == Drag.PAN) {
                panFlingX = 0
                panFlingY = 0
                scroller.fling(0, 0, velocityX.toInt(), velocityY.toInt(), -200_000, 200_000, -200_000, 200_000)
                postOnAnimation(panFlingTick)
                return true
            }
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
        removeCallbacks(panFlingTick)
        panX.stop()
        panY.stop()
        if (!scroller.isFinished) scroller.forceFinished(true)
    }

    /** 滚动指定行数（负向上看回滚，正向下），并同步选区手柄位置 */
    fun scrollRows(rows: Int, x: Float, y: Float) {
        val h = uiSession
        if (h == 0L || rows == 0) return
        if (canvas) {
            val (pw, ph) = reportedCell()
            NativeEngine.sessionScroll(h, rows, vp.colAt(x) * pw + pw / 2f, vp.rowAt(y) * ph + ph / 2f, vp.cols * pw, vp.rows * ph, pw, ph, 0)
        } else NativeEngine.sessionScroll(h, rows, x - gridLeft + paddingPx, y, contentW, contentH, cellW, cellH, paddingPx)
        if (selecting) notifySelectionBounds()
    }

    /** 鼠标上报。画面缩放、移动过时先换回程序眼里的坐标（按告诉它的格子像素算）；按在网格外面不报 */
    private fun mouse(h: Long, action: Int, button: Int, meta: Int, x: Float, y: Float, pressed: Boolean): Boolean {
        if (!canvas) return NativeEngine.sessionMouse(h, action, button, meta, x - gridLeft + paddingPx, y, pressed, contentW, contentH, cellW, cellH, paddingPx)
        if (action == NativeEngine.MOUSE_PRESS && !vp.inGrid(x, y)) return false
        val (pw, ph) = reportedCell()
        val w = vp.cols * pw
        val hh = vp.rows * ph
        val px = ((x - vp.x) / vp.cellW * pw).coerceIn(0f, w - 1f)
        val py = ((y - vp.y) / vp.cellH * ph).coerceIn(0f, hh - 1f)
        return NativeEngine.sessionMouse(h, action, button, meta, px, py, pressed, w, hh, pw, ph, 0)
    }

    /** 像素坐标 → 视口网格 (col, row) */
    fun pixelToCell(x: Float, y: Float): Pair<Int, Int> {
        if (canvas) return vp.colAt(x) to vp.rowAt(y)
        val col = ((x - gridLeft) / cellW.coerceAtLeast(1)).toInt().coerceIn(0, (gridCols - 1).coerceAtLeast(0))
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
                        mouse(h, NativeEngine.MOUSE_PRESS, NativeEngine.MOUSE_BTN_LEFT, event.metaState, event.x, event.y, true)
                    }
                    // 非主键（右键/中键）由 onGenericMotionEvent 的 ACTION_BUTTON_PRESS/RELEASE 处理，不落进 GestureDetector 误发左键
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (mousePressed) {
                        mouse(h, NativeEngine.MOUSE_MOTION, NativeEngine.MOUSE_BTN_LEFT, event.metaState, event.x, event.y, true)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (mousePressed) {
                        mousePressed = false
                        mouse(h, NativeEngine.MOUSE_RELEASE, NativeEngine.MOUSE_BTN_LEFT, event.metaState, event.x, event.y, false)
                    }
                    return true
                }
            }
        }
        // 先平移再缩放：缩放以新的两指中点为中心，手指底下的字跟着手指走
        if (canvas && event.pointerCount > 1) twoFingerPan(event) else twoFingers = 0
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
                mouse(h, NativeEngine.MOUSE_MOTION, NativeEngine.MOUSE_BTN_NONE, event.metaState, event.x, event.y, false)
                return true
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                val btn = mouseButtonOf(event.actionButton)
                if (btn != 0) {
                    requestFocus()
                    if (h != 0L && NativeEngine.sessionMouseTracking(h)) {
                        mouse(h, NativeEngine.MOUSE_PRESS, btn, event.metaState, event.x, event.y, true)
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
                    mouse(h, NativeEngine.MOUSE_RELEASE, btn, event.metaState, event.x, event.y, false)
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
        if (m.size < 6) return
        cellW = m[0].coerceAtLeast(1)
        cellH = m[1].coerceAtLeast(1)
        val prevCols = gridCols
        val prevRows = gridRows
        gridCols = m[2].coerceAtLeast(1)
        gridRows = m[3].coerceAtLeast(1)
        paddingPx = m[4].coerceAtLeast(0)
        gridLeft = m[5].coerceAtLeast(0)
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

    /**
     * 把会话接上来（0 = 断开）。[session] 应为调用方已 retain 的新引用，或直接由本方法独立 retain。
     * [view] 是这个会话自己的终端大小和画面。
     */
    fun attach(session: Long, view: TermView = TermView()) {
        abortFling()
        stopZooming()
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

        this.view = view
        cursor = null
        val full = session != 0L && NativeEngine.sessionAltScreen(session)
        alt = full
        var place: (() -> Unit)? = null
        sender = { place = it }
        relayout(load = true)
        sender = ::postToRenderer

        val renderRef = if (session != 0L) NativeEngine.sessionRetain(session) else 0L
        // 先断开、换画面、再接上：不能让上一个会话按这个的大小改一次。一次投递里做完，中间不出空白帧
        handler.post {
            sentCursor = NO_CURSOR
            sentAlt = full
            if (renderer != 0L) {
                NativeEngine.rendererAttach(renderer, 0)
                place?.invoke()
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
        base = raster
        if (canvas || base() !== raster) return relayout()
        shown = raster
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

    /** 有按键 / 文字提交 / 粘贴：光标常亮、闪烁重新计时，画面跟到光标处。界面线程调。 */
    fun poke() {
        if (released) return
        following = true
        revealCursor()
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
        base = rasterizer()
        relayout()
        val raster = shown ?: return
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
                    reportCursor()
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
        stopZooming()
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

    // ---------- 画面：终端大小固定、放大、移动（仅 UI 线程） ----------

    /** 界面上双指捏合、单指拖动做什么（设置里选） */
    var pinch = Settings.Pinch.ZOOM_FIXED
    var zoomDrag = Settings.ZoomDrag.PAN
    /** 画面放多大、大小固不固定变了 */
    var onViewChanged: (() -> Unit)? = null

    private val vp = Viewport()
    private var view = TermView()
    private val fixed: GridSize? get() = view.size
    /** 上次摆画面时的固定大小 */
    private var laidOut: GridSize? = null
    /** 字号对应的光栅器，和画面现在用的光栅器（放大时是另一个字号） */
    private var base: GlyphRasterizer? = null
    private var shown: GlyphRasterizer? = null
    private var shownDirty = false

    /** 网格和画面由这边定（大小固定、正在放大、全屏程序里缩小了字）；false 时渲染器按表面大小和字号自己排，和原来一样 */
    @Volatile private var canvas = false

    /** 第 0 格左上角在内容区里的位置、一格在屏幕上的大小：选区手柄、读屏、开屏动画照它们算 */
    val originX: Float get() = if (canvas) vp.x else gridLeft.toFloat()
    val originY: Float get() = if (canvas) vp.y else paddingPx.toFloat()
    val stepX: Float get() = if (canvas) vp.cellW else cellW.toFloat()
    val stepY: Float get() = if (canvas) vp.cellH else cellH.toFloat()

    /** 网格外面压暗多少（大小固定时才有，看得出终端到哪为止） */
    val shade: Float get() = when {
        fixed == null -> 0f
        !dev.antty.ui.Palette.DARK -> SHADE_LIGHT
        dev.antty.ui.Palette.GLASS -> SHADE_GLASS
        else -> SHADE_DARK
    }

    val zoomed: Boolean get() = view.zoomed
    /** 手指正在捏着放大画面 */
    val pinching: Boolean get() = pinchZooms && pinchActive
    val fixedSize: GridSize? get() = fixed
    /** 现在是不放大时的几倍 */
    val zoomFactor: Float get() = if (canvas) vp.cellW / vp.restCell(baseCell()) else 1f
    /** 字号从 [now] 改成 [next] 看得出来吗；大小固定、全屏程序里字已经缩过时看不出，要看清楚得放大画面 */
    fun fontStepShows(now: Int, next: Int): Boolean {
        if (fixed != null) return vp.fontStepShows(baseCell(), now, next)
        val f = font().cellW
        val cap = fullscreenCell()
        return f < cap || Math.round(f.toFloat() * next / now) < cap
    }

    /** 设置里的字号对应的光栅器 */
    private fun font(): GlyphRasterizer = base ?: rasterizer().also { base = it }

    /** 不放大时用的光栅器：字号的，或者全屏程序里缩小过的 */
    private fun base(): GlyphRasterizer {
        val f = font()
        val w = fullscreenCell()
        if (w >= f.cellW) return f
        if (shrunkFrom !== f || shrunkTo != w) {
            shrunk = f.withCellWidth(w)
            shrunkFrom = f
            shrunkTo = w
        }
        return shrunk ?: f
    }
    private fun baseCell(): Int = base().cellW

    // 全屏程序：大字号放不下它要的列数时，自动用小一点的字，仍然铺满

    /** 全屏程序至少要有几列，0 是不管 */
    var fullscreenCols = 0
        set(v) {
            if (field == v) return
            if (base == null) {
                field = v
                return
            }
            val was = base()
            field = v
            if (base() !== was) refit()
        }
    /** 键盘收起时终端有多高。按它算字号，弹出键盘时字才不会跟着变 */
    var restingHeight: () -> Int = { contentH }

    /** 现在是全屏程序（备用屏） */
    private var alt = false
    private var shrunk: GlyphRasterizer? = null
    private var shrunkFrom: GlyphRasterizer? = null
    private var shrunkTo = 0

    /** 全屏程序里一格最多多宽；不用管的时候是 Int.MAX_VALUE */
    private fun fullscreenCell(): Int {
        if (!alt || fullscreenCols <= 0 || fixed != null || contentW <= 0) return Int.MAX_VALUE
        val f = font()
        return Viewport.fullscreenCell(contentW - 2 * paddingPx, maxOf(restingHeight(), contentH) - 2 * paddingPx,
            fullscreenCols, FULLSCREEN_ROWS, f.cellH.toFloat() / f.cellW, (LEAST_CELL_DP * resources.displayMetrics.density).toInt())
    }

    /** 捏合时直接放大画面：调字号看不出变化的时候 */
    private val pinchAutoZooms: Boolean
        get() = pinch == Settings.Pinch.ZOOM || (pinch == Settings.Pinch.ZOOM_FIXED && (fixed != null || fullscreenCell() <= font().cellW))

    /** 只在渲染线程上读写 */
    private var sentAlt = false

    /** 画之前看一眼：刚进出全屏程序的话先不画，等界面线程换好字号再画，不然会闪一帧不对的字 */
    private fun altSwitched(): Boolean {
        val now = NativeEngine.rendererAltScreen(renderer)
        if (now == sentAlt) return false
        sentAlt = now
        return post { altChanged() }
    }

    private fun altChanged() {
        val h = uiSession
        val was = base()
        alt = h != 0L && NativeEngine.sessionAltScreen(h)
        if (base() !== was) refit()
        requestFrame()
    }

    /** 不放大时的字变大变小了：重新排，放大也收回去（倍数是按原来的字算的） */
    private fun refit() {
        abortFling()
        stopZooming()
        pinchZooms = false
        view.zoomed = false
        view.cellW = 0
        relayout()
        onViewChanged?.invoke()
    }

    /** 跟随屏幕时该有的行列数（当前会话可能是固定大小的） */
    fun screenGrid(): Pair<Int, Int> = gridFor(base())

    /** 新开的会话该有的行列数：先是命令行，用设置里的字号 */
    fun shellGrid(): Pair<Int, Int> = gridFor(font())

    private fun gridFor(b: GlyphRasterizer): Pair<Int, Int> {
        if (contentW <= 0 || contentH <= 0) return gridCols to gridRows
        return ((contentW - 2 * paddingPx) / b.cellW).coerceAtLeast(1) to ((contentH - 2 * paddingPx) / b.cellH).coerceAtLeast(1)
    }

    /**
     * 告诉程序的格子像素，图片按它排版。总是设置里字号的，全屏程序里缩小的字、放大的画面都不算进来：
     * 有的程序（yazi）只在启动时问一次，之后变了图就排错。固定大小时定在固定的那一刻，改字号也不变。
     */
    private fun reportedCell(): Pair<Int, Int> {
        val f = font()
        if (fixed == null) return f.cellW to f.cellH
        return view.cellPx ?: (f.cellW to f.cellH).also { view.cellPx = it }
    }

    /** 会话的 [TermView.size] 改过之后调 */
    fun sizeChanged() {
        if (fixed == laidOut) return
        stopZooming()
        following = true
        relayout()
        revealCursor(animate = false)
        onViewChanged?.invoke()
    }

    /** 按现在的窗口、字号、大小、放大倍数重新摆一次。[load]：换了会话，位置也取它自己的 */
    private fun relayout(load: Boolean = false) {
        val b = base()
        laidOut = fixed
        // 还没布局时算不出跟随屏幕的行列数，放大先等等
        if (fixed == null && b === font() && (!view.zoomed || contentW <= 0 || contentH <= 0)) {
            if (canvas || shown !== b) {
                canvas = false
                shown = b
                shownDirty = false
                send(null, b)
            }
            return
        }
        vp.width = contentW
        vp.height = contentH
        val f = fixed
        if (f != null) {
            vp.cols = f.cols
            vp.rows = f.rows
        } else {
            // 只是放大，或者全屏程序里缩小了字：行列数照跟随屏幕时的算法，放大不改它
            val (c, r) = screenGrid()
            vp.cols = c
            vp.rows = r
        }
        val entering = !canvas
        canvas = true
        val rest = vp.restCell(b.cellW)
        val target = if (view.zoomed && view.cellW > 0) view.cellW.coerceIn(vp.minCell(b.cellW), vp.maxCell(b.cellW)) else rest
        use(b.withCellWidth(target))
        if (entering || load) {
            vp.x = view.x
            vp.y = view.y
        }
        place(1f)
    }

    private fun use(r: GlyphRasterizer) {
        if (r === shown) return
        shown = r
        shownDirty = true
    }

    /** 画面放到 [shown] 的 [k] 倍（位置不变，超出去的收回来） */
    private fun place(k: Float) {
        val r = shown ?: return
        vp.cellW = r.cellW * k
        vp.cellH = r.cellH * k
        vp.clamp()
        push()
    }

    /** 把画面交给渲染器 */
    private fun push() {
        val r = shown ?: return
        view.x = vp.x
        view.y = vp.y
        val (pw, ph) = reportedCell()
        val k = vp.cellW / r.cellW
        send(
            floatArrayOf(vp.cols.toFloat(), vp.rows.toFloat(), pw.toFloat(), ph.toFloat(), vp.x, vp.y, k, shade),
            if (shownDirty) r else null,
        )
        shownDirty = false
        if (selecting) notifySelectionBounds()
        a11y.contentChanged()
    }

    private fun send(spec: FloatArray?, raster: GlyphRasterizer?) {
        if (released) return
        sender {
            if (renderer != 0L) {
                NativeEngine.rendererSetCanvas(renderer, spec, raster)
                syncMetricsOnRenderThread()
                schedule()
            }
        }
    }

    private fun postToRenderer(job: () -> Unit) { handler.post(job) }
    /** 换画面怎么交给渲染线程；[attach] 时先收着，和接会话一起做 */
    private var sender: (() -> Unit) -> Unit = ::postToRenderer

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (content == null) contentResized(oldh)
    }

    /** 内容区变了（键盘弹出、转屏）：固定的终端不改大小，变矮时把光标那几行露出来 */
    private fun contentResized(oldHeight: Int) {
        if (!canvas && fixed == null && !view.zoomed && !alt) return
        stopZooming()
        relayout()
        if (!canvas || contentH >= oldHeight || !vp.overflowY) return
        if (cursor != null) {
            following = true
            revealCursor(animate = false)
        } else {
            // 全屏程序常把光标藏起来：露出最下面几行，和跟随屏幕时变矮的样子一致
            vp.pan(0f, -1e6f)
            push()
        }
    }

    // 光标：渲染线程画完一帧发现它换了格子就报上来

    /** 只在渲染线程上读写 */
    private var sentCursor = NO_CURSOR
    /** 看得见的光标在哪一格；程序藏起了光标、翻到历史里时是 null */
    private var cursor: Pair<Int, Int>? = null
    private var following: Boolean
        get() = view.following
        set(v) { view.following = v }

    private fun reportCursor() {
        val c = NativeEngine.rendererCursorCell(renderer)
        if (c == sentCursor) return
        sentCursor = c
        post {
            cursor = if (c < 0 || c shr 32 == 0L) null else (c and 0xFFFF).toInt() to (c shr 16 and 0xFFFF).toInt()
            revealCursor()
        }
    }

    /** 光标在画面外就移过去。返回有没有动 */
    private fun revealCursor(animate: Boolean = true): Boolean {
        val (col, row) = cursor ?: return false
        return following && reveal(col, row, animate)
    }

    /** 读屏念到了第 [row] 行 */
    fun revealRow(row: Int) {
        following = false
        reveal(0, row, animate = false)
    }

    private fun reveal(col: Int, row: Int, animate: Boolean): Boolean {
        if (!canvas || pinchActive || zooming || !(vp.overflowX || vp.overflowY)) return false
        val (x, y) = vp.reveal(col, row)
        if (x == vp.x && y == vp.y) {
            panX.stop()
            panY.stop()
            return false
        }
        if (animate) {
            if (panX.value != vp.x) panX.snapTo(vp.x)
            if (panY.value != vp.y) panY.snapTo(vp.y)
            panX.animateTo(x, PAN_OMEGA)
            panY.animateTo(y, PAN_OMEGA)
        } else {
            vp.x = x
            vp.y = y
            push()
        }
        return true
    }

    private val panX = dev.antty.ui.UiSpring { if (canvas && vp.x != it) { vp.x = it; push() } }
    private val panY = dev.antty.ui.UiSpring { if (canvas && vp.y != it) { vp.y = it; push() } }

    // 拖动

    private enum class Drag { UNDECIDED, PAN, SCROLL }
    /** 这次单指拖动在移画面还是滚内容：第一下就定，中途不换——移到边之后接着滚，会给程序发一串它没料到的滚轮或方向键 */
    private var drag = Drag.UNDECIDED

    private fun decideDrag(dx: Float, dy: Float): Drag = when {
        !canvas -> Drag.SCROLL
        kotlin.math.abs(dx) > kotlin.math.abs(dy) -> if (vp.overflowX) Drag.PAN else Drag.SCROLL
        zoomDrag == Settings.ZoomDrag.PAN && vp.canPan(0f, dy) -> Drag.PAN
        else -> Drag.SCROLL
    }

    private fun panBy(dx: Float, dy: Float) {
        following = false
        vp.pan(dx, dy)
        push()
    }

    private var panFlingX = 0
    private var panFlingY = 0
    private val panFlingTick = object : Runnable {
        override fun run() {
            if (!canvas || !scroller.computeScrollOffset()) return
            val dx = scroller.currX - panFlingX
            val dy = scroller.currY - panFlingY
            panFlingX = scroller.currX
            panFlingY = scroller.currY
            if (!vp.canPan(dx.toFloat(), dy.toFloat()) && (dx != 0 || dy != 0)) return abortFling()
            panBy(dx.toFloat(), dy.toFloat())
            if (!scroller.isFinished) postOnAnimation(this)
        }
    }

    /** 选区手柄拖到边上：先移画面，返回移动了没有 */
    fun panForEdge(dx: Int, dy: Int): Boolean {
        val sx = -dx * vp.cellW * 2
        val sy = -dy * vp.cellH
        if (!canvas || !vp.canPan(sx, sy)) return false
        panBy(sx, sy)
        return true
    }

    /** 上一个事件里的手指数和两指中点 */
    private var twoFingers = 0
    private var midX = 0f
    private var midY = 0f

    private fun twoFingerPan(e: MotionEvent) {
        val n = e.pointerCount
        val x = (0 until n).sumOf { e.getX(it).toDouble() }.toFloat() / n
        val y = (0 until n).sumOf { e.getY(it).toDouble() }.toFloat() / n
        // 手指数变了中点会跳：这一下只记位置。抬起的那根还算在 pointerCount 里
        val lifting = e.actionMasked == MotionEvent.ACTION_POINTER_UP
        if (twoFingers == n && !lifting && (x != midX || y != midY)) panBy(x - midX, y - midY)
        twoFingers = if (lifting) 0 else n
        midX = x
        midY = y
    }

    // 放大

    private var pinchZooms = false
    /** 手势或动画的中心，它底下的字不动 */
    private var anchorX = 0f
    private var anchorY = 0f

    /** 开关放大：打开时以光标（看不见就以画面中间）为中心放大到看得清的大小，关掉时回到整宽 */
    fun toggleZoom() {
        abortFling()
        if (view.zoomed) return endZoom()
        view.zoomed = true
        view.cellW = 0
        relayout()
        val b = baseCell()
        val rest = vp.restCell(b)
        val target = maxOf(b, (rest * 1.6f).toInt()).coerceAtMost(vp.maxCell(b))
        anchorX = contentW / 2f
        anchorY = contentH / 2f
        following = true
        animateCell(target, cursor)
    }

    /** 实体键盘 Ctrl +/-：放大时调倍数 */
    fun stepZoom(direction: Int) {
        if (!view.zoomed) return
        abortFling()
        anchorX = contentW / 2f
        anchorY = contentH / 2f
        val b = baseCell()
        val now = Math.round(vp.cellW)
        val step = maxOf(1, now / 5)
        following = true
        animateCell((now + if (direction > 0) step else -step).coerceIn(vp.minCell(b), vp.maxCell(b)), cursor)
    }

    fun endZoom() {
        if (!view.zoomed) return
        abortFling()
        // 状态马上改（切走会话也算关了），画面慢慢回去
        view.zoomed = false
        view.cellW = 0
        animateCell(vp.restCell(baseCell()))
    }

    private fun beginPinch() {
        stopZooming()
        if (view.zoomed && canvas) return
        view.zoomed = true
        view.cellW = 0
        relayout()
        onViewChanged?.invoke()
    }

    private fun pinchTo(fx: Float, fy: Float, factor: Float) {
        following = false
        anchorX = fx
        anchorY = fy
        val b = baseCell()
        val w = (vp.cellW * factor).coerceIn(vp.minCell(b).toFloat(), vp.maxCell(b).toFloat())
        val now = shown ?: return
        // 和现在的字差得多了才重新画一遍，其余时候靠着色器缩放
        if (w / now.cellW !in RERASTER_BELOW..RERASTER_ABOVE) use(base().withCellWidth(w.toInt().coerceAtLeast(1)))
        zoomNow(w)
        onViewChanged?.invoke()
    }

    private fun zoomNow(w: Float) {
        val r = shown ?: return
        vp.zoom(anchorX, anchorY, w, r.cellH * w / r.cellW)
        push()
    }

    private fun endPinch() {
        val b = baseCell()
        val rest = vp.restCell(b)
        val target = Math.round(vp.cellW).coerceIn(vp.minCell(b), vp.maxCell(b))
        if (target == rest) {
            view.cellW = 0
            // 捏合就能放大时，捏回原来大小就是关了；从按钮开的留着，免得下一次捏合变成调字号
            if (pinchAutoZooms) view.zoomed = false
        } else view.cellW = target
        animateCell(target)
    }

    /** 动画的起点和终点：一格宽、画布左上角。三样按同一个进度走 */
    private val zoomFrom = FloatArray(3)
    private val zoomTo = FloatArray(3)
    private val zoomSpring = dev.antty.ui.UiSpring { p ->
        val r = shown
        if (r != null && canvas) {
            fun at(i: Int) = if (p >= 1f) zoomTo[i] else zoomFrom[i] + (zoomTo[i] - zoomFrom[i]) * p
            vp.cellW = at(0)
            vp.cellH = r.cellH * vp.cellW / r.cellW
            vp.x = at(1)
            vp.y = at(2)
            if (p < 1f) push() else {
                zooming = false
                // 停在整像素上，手势里的小数到这里归整
                vp.x = Math.round(vp.x).toFloat()
                vp.y = Math.round(vp.y).toFloat()
                relayout()
                revealCursor()
            }
            onViewChanged?.invoke()
        }
    }
    private var zooming = false

    private fun stopZooming() {
        zoomSpring.stop()
        zooming = false
    }

    /** 一格走到 [target] 像素宽，以手势中心为准；给了光标就停在看得见它的地方。字先按终点的大小画好，途中靠着色器缩放 */
    private fun animateCell(target: Int, cursor: Pair<Int, Int>? = null) {
        if (view.zoomed) view.cellW = if (target == vp.restCell(baseCell())) 0 else target
        val r = base().withCellWidth(target)
        val (x, y) = vp.zoomTarget(anchorX, anchorY, r.cellW.toFloat(), r.cellH.toFloat(), cursor)
        zoomFrom[0] = vp.cellW
        zoomFrom[1] = vp.x
        zoomFrom[2] = vp.y
        zoomTo[0] = r.cellW.toFloat()
        zoomTo[1] = x
        zoomTo[2] = y
        use(r)
        zooming = true
        if (zoomFrom.contentEquals(zoomTo)) return zoomSpring.snapTo(1f)
        zoomSpring.snapTo(0f)
        zoomSpring.animateTo(1f, ZOOM_OMEGA)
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
        /** 还没有报过光标（渲染器报的 -1 是「看不到光标那一屏」） */
        private const val NO_CURSOR = -2L
        private const val ZOOM_OMEGA = 26f
        private const val PAN_OMEGA = 26f
        /** 手势途中的缩放超出这个范围就重新画字 */
        private const val RERASTER_BELOW = 0.6f
        private const val RERASTER_ABOVE = 1.7f
        /** 全屏程序至少要有几行：横屏时大字号只剩几行，和列数一样靠缩小字来补 */
        private const val FULLSCREEN_ROWS = 12
        /** 字号 6 的一格大约这么宽，再小就看不清了 */
        private const val LEAST_CELL_DP = 3.6f
        /** 固定的终端比屏幕小时，外面压暗多少 */
        private const val SHADE_DARK = 0.28f
        private const val SHADE_LIGHT = 0.05f
        /** 玻璃底图上硬边太显眼，压得轻一点 */
        private const val SHADE_GLASS = 0.12f
        /** 停下来多久后撤回高刷新率的申请 */
        private const val RATE_HOLD_MS = 1000L

        /**
         * 全进程共用一个渲染线程，一直留着：避免每个视图建退 Choreographer / Looper 泄漏 vsync socket 和 eventfd。
         */
        private val renderLooper by lazy { HandlerThread("antty-render").apply { start() }.looper }
    }
}
