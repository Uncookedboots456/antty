package dev.antty.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 新引擎的终端视图：SurfaceView + 专用渲染线程。
 *
 * 线程模型（CLAUDE.md「终端引擎」）：Surface 的创建 / 尺寸变化 / 销毁、会话接入、焦点都投递到渲染线程串行处理，
 * 只有渲染线程碰 EGL。出帧由渲染线程自己的 Choreographer 按 vsync 驱动：有新输出或动画没停才请求下一帧，
 * 否则不请求，线程就闲着（0% GPU）。
 *
 * [rasterizer] 在 Surface 建好时取一次（字体、字号在那时生效）。
 */
@SuppressLint("ViewConstructor")
class EngineView(context: Context, private val rasterizer: () -> GlyphRasterizer) : SurfaceView(context), SurfaceHolder.Callback {

    private val handler = Handler(renderLooper)

    // 以下只在渲染线程上读写
    private var renderer = 0L
    private var hasSurface = false
    private var frameScheduled = false
    private val frame = Choreographer.FrameCallback {
        frameScheduled = false
        if (renderer != 0L && hasSurface && NativeEngine.rendererFrame(renderer)) schedule()
    }

    /** 已经 [release]：之后不再往渲染线程投递这个视图的工作 */
    @Volatile private var released = false

    /** Surface 初始化失败的原因（在渲染线程上设，界面线程读） */
    @Volatile var error: String? = null
        private set
    var onError: ((String) -> Unit)? = null

    init {
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        handler.post { renderer = NativeEngine.rendererNew() }
    }

    /** 在渲染线程上：还没排就排下一帧 */
    private fun schedule() {
        if (!frameScheduled) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(frame)
        }
    }

    /** 任何线程都能调：请求画一帧（会话有新输出时） */
    fun requestFrame() {
        // 释放后会话还可能报一次输出（程序被结束时），渲染线程已经退出，不再投递
        if (!released) handler.post { schedule() }
    }

    /** 把会话接上来（0 = 断开） */
    fun attach(session: Long) {
        // 渲染器自己持有一份会话引用：会话那边先释放也不会用到已释放的内存
        val ref = NativeEngine.sessionRetain(session)
        handler.post {
            if (renderer != 0L) NativeEngine.rendererAttach(renderer, ref) else NativeEngine.sessionRelease(ref)
            schedule()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val surface = holder.surface
        val raster = rasterizer()
        handler.post {
            val err = NativeEngine.rendererSurfaceCreated(renderer, surface, raster)
            hasSurface = err == null
            if (err != null) {
                Log.e(TAG, "Surface 初始化失败：$err")
                error = err
                post { onError?.invoke(err) }
            }
            schedule()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        handler.post {
            if (hasSurface) NativeEngine.rendererSurfaceChanged(renderer, width, height)
            schedule()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // 必须等渲染线程放掉 EGL 表面再返回，否则系统会回收窗口而渲染线程还在往上画
        val done = CountDownLatch(1)
        val posted = handler.post {
            hasSurface = false
            NativeEngine.rendererSurfaceDestroyed(renderer)
            done.countDown()
        }
        // 投递失败（渲染线程不在了）就不等
        if (posted) done.await(2, TimeUnit.SECONDS)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        handler.post {
            NativeEngine.rendererFocus(renderer, gainFocus)
            schedule()
        }
    }

    /** 不再用这个视图时调用：断开会话、释放渲染器、结束渲染线程。[after] 在渲染线程上、渲染器放掉之后执行（这时放掉调用方自己的会话引用）。 */
    fun release(after: () -> Unit) {
        released = true
        handler.post {
            if (renderer != 0L) {
                NativeEngine.rendererAttach(renderer, 0)
                NativeEngine.rendererFree(renderer)
                renderer = 0L
            }
            // 还排着的帧回调撤掉（它看到 renderer == 0 也会直接返回）
            Choreographer.getInstance().removeFrameCallback(frame)
            after()
        }
    }

    // 新引擎自己处理按键，不接系统输入法
    override fun onCheckIsTextEditor(): Boolean = false

    companion object {
        private const val TAG = "antty-engine"

        /**
         * 全进程共用一个渲染线程，一直留着：每个线程第一次用 Choreographer 时会建一个 vsync 接收器（一对 socket）
         * 和 Looper 的 eventfd / epoll，线程退出后要等 GC 才回收，每开关一次界面就漏一组 fd。
         * 以后多个会话、会话守护也都在这一个线程上画。
         */
        private val renderLooper by lazy { HandlerThread("antty-render").apply { start() }.looper }
    }
}
