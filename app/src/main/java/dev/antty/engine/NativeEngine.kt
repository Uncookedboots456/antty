package dev.antty.engine

import android.view.Surface

/**
 * 新终端引擎（Rust + libghostty-vt）的 JNI 入口，库是 libantty_engine.so（native/crates/antty-android）。
 *
 * - 会话（session*）：libghostty 终端 + PTY（里面跑 proot）+ 读写线程。句柄是引用计数的：[sessionStart] 给一份引用，
 *   [sessionRetain] 多拿一份，[sessionRelease] 放掉一份，最后一份放掉时释放。任何线程都能调。
 * - 渲染器（renderer*）：EGL + GLES 3。**只能在渲染线程上调**（[EngineView] 的 HandlerThread）。
 */
object NativeEngine {
    init {
        System.loadLibrary("antty_engine")
    }

    const val CURSOR_AUTO = 0
    const val CURSOR_BLOCK = 1
    const val CURSOR_SOFT = 2
    const val CURSOR_BAR = 3
    const val CURSOR_UNDERLINE = 4

    const val CURSOR_EFFECT_NONE = 0
    const val CURSOR_EFFECT_RAINBOW = 1
    const val CURSOR_EFFECT_PULSE = 2

    const val MOUSE_PRESS = 0
    const val MOUSE_RELEASE = 1
    const val MOUSE_MOTION = 2

    const val MOUSE_BTN_NONE = 0
    const val MOUSE_BTN_LEFT = 1
    const val MOUSE_BTN_RIGHT = 2
    const val MOUSE_BTN_MIDDLE = 3

    /** 读线程回调：[onOutput] 表示有新输出该画了，[onExit] 表示程序结束了（都在 native 的读线程上调用）。 */
    interface SessionListener {
        fun onOutput()
        fun onExit(code: Int)
    }

    /** SSH 会话的监听者：多一个主机公钥确认（在连接线程上阻塞调用，返回是否信任） */
    interface SshListener : SessionListener {
        fun onHostKey(algorithm: String, fingerprint: String, openssh: String): Boolean
    }

    /** 引擎和 libghostty-vt 的版本 */
    external fun version(): String

    /** 把 [input] 当作程序输出喂给 80x24 的终端，返回屏幕上的纯文本 */
    external fun smoke(input: String): String

    /** 起一个会话。颜色是 ARGB，[ansi] 是 16 色。失败返回 0（原因在 Logcat 的 antty-engine 标签下）。 */
    external fun sessionStart(
        program: String, argv: Array<String>, env: Array<String>, cwd: String,
        cols: Int, rows: Int, scrollbackRows: Int, fg: Int, bg: Int, cursor: Int, ansi: IntArray,
        listener: SessionListener,
    ): Long

    /**
     * 内置 SSH 客户端开一个会话（连接在后台进行，连上前按的键排队）。[password] 和 [keyPem]（解开的 OpenSSH 私钥）给一个。
     * 失败返回 0。连接失败时 onExit(-1)，原因用 [sessionExitReason] 读。
     */
    external fun sshStart(
        host: String, port: Int, user: String, password: String?, keyPem: String?,
        cols: Int, rows: Int, scrollbackRows: Int, fg: Int, bg: Int, cursor: Int, ansi: IntArray,
        listener: SshListener,
    ): Long

    /** SSH 会话失败的原因 `failed:<connect|host_key|auth|session>:<英文细节>`，其余 null */
    external fun sessionExitReason(h: Long): String?

    /** 新的 Ed25519 密钥：`["ok", 私钥, 公钥, 算法, 指纹]` 或 `["err", 机器码, 细节]` */
    external fun sshGenerateKey(comment: String): Array<String?>?

    /** 读私钥（OpenSSH / PEM / PuTTY），格式同 [sshGenerateKey]；机器码 need_passphrase / bad_passphrase / invalid */
    external fun sshImportKey(text: String, passphrase: String?): Array<String?>?

    /** 一次按键。[text] 是输入字符（null 表示没有），[unshifted] 是不带修饰键的码点（0 表示没有），[composing] 表示死键组合中。返回 false 表示没处理。 */
    external fun sessionKey(
        h: Long, keyCode: Int, meta: Int, text: String?, unshifted: Int,
        down: Boolean, repeat: Boolean, composing: Boolean,
    ): Boolean
    external fun sessionWrite(h: Long, bytes: ByteArray)
    external fun sessionText(h: Long): String
    /** 粘贴：程序开了括号粘贴就包起来，没开就把换行换成回车；控制字符换成空格 */
    external fun sessionPaste(h: Long, text: String)
    /** 换主题（颜色是 ARGB，[ansi] 是 16 色） */
    external fun sessionSetTheme(h: Long, fg: Int, bg: Int, cursor: Int, ansi: IntArray)
    /** 结束程序（先 SIGHUP，1 秒后 SIGKILL；之后回调 onExit）。不放掉引用。 */
    external fun sessionClose(h: Long)
    /** 多拿一份引用，返回同一个句柄值 */
    external fun sessionRetain(h: Long): Long
    /** 放掉一份引用，之后不能再用这份 */
    external fun sessionRelease(h: Long)

    /** 滚动：主屏滚回滚，鼠标模式发滚轮，备用屏发上下方向键 */
    external fun sessionScroll(
        h: Long, rows: Int, x: Float, y: Float,
        screenW: Int, screenH: Int, cellW: Int, cellH: Int, padding: Int,
    )
    /** 鼠标上报：程序开了鼠标追踪时编码写入 PTY 并返回 true */
    external fun sessionMouse(
        h: Long, action: Int, button: Int, meta: Int, x: Float, y: Float, anyPressed: Boolean,
        screenW: Int, screenH: Int, cellW: Int, cellH: Int, padding: Int,
    ): Boolean
    external fun sessionMouseTracking(h: Long): Boolean
    /** 现在是不是全屏程序（备用屏：vim、yazi、less 这类） */
    external fun sessionAltScreen(h: Long): Boolean
    /** 高 32 位列，低 32 位行 */
    external fun sessionGridSize(h: Long): Long

    /** 选区：按词选中 / 指定范围 / 全选 / 拖动起止端（返回是否发生交叉交换）/ 清空 / 取文本 / 取视口端点坐标 */
    external fun sessionSelectWord(h: Long, col: Int, row: Int): Boolean
    /** 视口 (col, row) 上的链接地址（OSC 8 超链接或认出来的网址），不在链接上返回 null。
     * 显示的文字和地址不一样时（只有 OSC 8 会）是「地址 \n 显示的文字」，文字可能是空的。 */
    external fun sessionLinkAt(h: Long, col: Int, row: Int): String?
    /** 视口每一行的文字（`\n` 分隔，读屏用）；会话已经没了返回 null */
    external fun sessionViewportLines(h: Long): String?
    external fun sessionSelectRange(h: Long, startCol: Int, startRow: Int, endCol: Int, endRow: Int): Boolean
    external fun sessionSelectAll(h: Long): Boolean
    external fun sessionUpdateSelection(h: Long, isStart: Boolean, col: Int, row: Int): Boolean
    external fun sessionClearSelection(h: Long)
    external fun sessionSelectedText(h: Long): String?
    /** `[startCol, startRow, endCol, endRow]`（滚出视口的端点为 -1）；无选区返回 null */
    external fun sessionSelectionBounds(h: Long): IntArray?

    external fun rendererNew(): Long
    external fun rendererFree(r: Long)
    /** 成功返回 null，失败返回原因 */
    external fun rendererSurfaceCreated(r: Long, surface: Surface, rasterizer: GlyphRasterizer): String?
    external fun rendererSurfaceChanged(r: Long, width: Int, height: Int)
    external fun rendererSurfaceDestroyed(r: Long)
    /** 把会话接到渲染器上（0 = 断开）。渲染器拿走传进来的这份引用，调用方要先 [sessionRetain]。 */
    external fun rendererAttach(r: Long, session: Long)
    external fun rendererFocus(r: Long, focused: Boolean)
    /** 画一帧。返回 <0：不用再画（直到有新输出或设置变化）；0：下一个 vsync 再画；>0：过这么多毫秒再画。 */
    external fun rendererFrame(r: Long): Long
    /** 有按键 / 粘贴等用户活动：光标常亮、闪烁重新计时、闲置计时清零 */
    external fun rendererPoke(r: Long)
    /** 高 32 位是格子宽、低 32 位是格子高（像素），还没有 Surface 时为 0 */
    external fun rendererCellSize(r: Long): Long
    /** 字体或字号变化时替换光栅器并重算行列 */
    external fun rendererSetRasterizer(r: Long, rasterizer: GlyphRasterizer): Boolean
    /**
     * 设置光标：[style] 为 [CURSOR_AUTO]..[CURSOR_UNDERLINE]；[blink] 闪烁，[blinkPeriodMs] 一个完整周期的毫秒数；
     * [animate] 为 false 时光标直接到位；[trail] 0..1（0 没有拖尾）；[effect] 为 [CURSOR_EFFECT_NONE]..[CURSOR_EFFECT_PULSE]；
     * [glow] 光晕强度 0..1（0 不画）。
     */
    external fun rendererSetCursor(r: Long, style: Int, blink: Boolean, blinkPeriodMs: Int, animate: Boolean, trail: Float, effect: Int, glow: Float)
    /** 设置选区高亮色（ARGB） */
    external fun rendererSetSelectionColor(r: Long, argb: Int)
    /** 网格只排在表面里的这一块（像素），变了就重算行列；宽或高不是正数 = 整个表面 */
    external fun rendererSetContent(r: Long, x: Int, y: Int, w: Int, h: Int)
    /**
     * 行列数和画面由界面给定（终端大小固定，或者正在放大）：`[列, 行, 告诉程序的格宽, 格高, x, y, 缩放, 网格外压暗]`，
     * x、y 是网格左上角在内容区里的位置，缩放是在光栅器的格子上再放大几倍。null 回到按表面大小和字号算。
     * [rasterizer] 不为 null 时同时换字号，两样一起生效，中间不会按错的大小通知程序。没有 Surface 时只记下网格，返回 false。
     */
    external fun rendererSetCanvas(r: Long, canvas: FloatArray?, rasterizer: GlyphRasterizer?): Boolean
    /** 上一帧光标在视口的哪一格：`列 | 行 << 16 | 看得见 << 32`，看不到光标那一屏时 -1 */
    external fun rendererCursorCell(r: Long): Long
    /** 接着的会话现在是不是全屏程序，渲染线程上调，不等终端的锁 */
    external fun rendererAltScreen(r: Long): Boolean
    /** 换玻璃场景（格式见 [dev.antty.ui.GlassScene]），null = 不要玻璃 */
    external fun rendererSetGlass(r: Long, scene: FloatArray?)
    /** 玻璃画不了（画过一帧之后才知道），界面要退回实底 */
    external fun rendererGlassFailed(r: Long): Boolean
    /** 换终端背景图：直接缓冲、预乘 alpha 的 RGBA，null = 不要图。Surface 重建后要再交一次 */
    external fun rendererSetWallpaper(r: Long, pixels: java.nio.ByteBuffer?, w: Int, h: Int): Boolean
    /** 背景图放在表面里的哪一块（像素，可以超出去），opacity 0..1 */
    external fun rendererPlaceWallpaper(r: Long, x: Float, y: Float, w: Float, h: Float, opacity: Float)
    /** 返回 `[cellW, cellH, cols, rows, padding]`，没有 Surface 时为 null */
    external fun rendererMetrics(r: Long): IntArray?
    /** 先不画光标 / 恢复 */
    external fun rendererHideCursor(r: Long, hidden: Boolean)
    /** 上一帧的光标 `[x, y, 宽, 高, r, g, b, 不透明度]`（表面里的像素），没有时为 null */
    external fun rendererCursor(r: Long): FloatArray?
}
