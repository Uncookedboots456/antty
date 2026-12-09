package dev.antty.engine

import android.view.Surface

/**
 * 新终端引擎（Rust + libghostty-vt）的 JNI 入口，库是 libantty_engine.so（native/crates/antty-android）。
 *
 * - 会话（session*）：libghostty 终端 + PTY（里面跑 proot）+ 读线程。句柄由 [sessionStart] 返回，[sessionFree] 释放。任何线程都能调。
 * - 渲染器（renderer*）：EGL + GLES 3。**只能在渲染线程上调**（[EngineView] 的 HandlerThread）。
 */
object NativeEngine {
    init {
        System.loadLibrary("antty_engine")
    }

    /** 读线程回调：[onOutput] 表示有新输出该画了，[onExit] 表示程序结束了（都在 native 的读线程上调用）。 */
    interface SessionListener {
        fun onOutput()
        fun onExit(code: Int)
    }

    /** 引擎和 libghostty-vt 的版本 */
    external fun version(): String

    /** 把 [input] 当作程序输出喂给 80x24 的终端，返回屏幕上的纯文本 */
    external fun smoke(input: String): String

    /** 起一个会话。颜色是 ARGB，[ansi] 是 16 色。失败返回 0（原因在 Logcat 的 antty-engine 标签下）。 */
    external fun sessionStart(
        program: String, argv: Array<String>, env: Array<String>, cwd: String,
        cols: Int, rows: Int, fg: Int, bg: Int, cursor: Int, ansi: IntArray,
        listener: SessionListener,
    ): Long

    /** 一次按键。[text] / [unshifted] 是 KeyEvent.getUnicodeChar 的结果（0 表示没有）。返回 false 表示没处理。 */
    external fun sessionKey(h: Long, keyCode: Int, meta: Int, text: Int, unshifted: Int, down: Boolean, repeat: Boolean): Boolean
    external fun sessionWrite(h: Long, bytes: ByteArray)
    external fun sessionText(h: Long): String
    /** 结束程序（之后回调 onExit），句柄还要 [sessionFree]。 */
    external fun sessionClose(h: Long)
    external fun sessionFree(h: Long)

    external fun rendererNew(): Long
    external fun rendererFree(r: Long)
    /** 成功返回 null，失败返回原因 */
    external fun rendererSurfaceCreated(r: Long, surface: Surface, rasterizer: GlyphRasterizer): String?
    external fun rendererSurfaceChanged(r: Long, width: Int, height: Int)
    external fun rendererSurfaceDestroyed(r: Long)
    /** 把会话接到渲染器上（0 = 断开） */
    external fun rendererAttach(r: Long, session: Long)
    external fun rendererFocus(r: Long, focused: Boolean)
    /** 画一帧，返回是否还要下一帧 */
    external fun rendererFrame(r: Long): Boolean
    /** 高 32 位是格子宽、低 32 位是格子高（像素），还没有 Surface 时为 0 */
    external fun rendererCellSize(r: Long): Long
}
