package dev.antty.ui

import android.graphics.RectF

/**
 * 界面主题 Liquid Glass：把主屏上玻璃片的位置收成一串数，交给渲染器画（`antty-render` 的 `glass.rs`，
 * 顺序和那边的 `GlassScene::from_floats` 一致）。
 *
 * 分工：玻璃的材质（折射、磨砂、高光、阴影）画在终端那层 Surface 上，字、图标、按钮仍由 View 画在它上面；
 * View 层读不到 Surface 的像素，所以材质不能在 View 里做。
 */
class GlassScene(private val density: Float) {
    private var out = FloatArray(HEAD + PANE * 8)
    private var n = 0
    /** 底下是用户的图时，掺底色的那些片至少掺这么多（见 [TerminalImage.veilFor]） */
    var minVeil = 0f

    /**
     * 开始一帧。[height] 光带按多高来排（键盘盖住下面时只算到键盘上沿），[top] / [bottom] 是上下放亮的两段，单位像素。
     */
    fun begin(height: Float, top: Float, bottom: Float) {
        n = 0
        val dark = Palette.DARK
        put(density); put(if (dark) 0.75f else 0.55f)
        put(top); put(bottom); put(height)
        put(if (dark) 0.32f else 0.16f)
        for (c in intArrayOf(Palette.ACCENT, Palette.ANSI[4], Palette.ANSI[5])) rgb(c)
    }

    /** 加一片。[veil] 是掺多少底色进去（上面的字越小、越要紧就越大），[tint] 是掺的颜色，[clip] 之外不画。 */
    fun pane(r: RectF, radius: Float, veil: Float, alpha: Float, clip: RectF, tint: Int = VEIL) {
        if (alpha <= 0f || r.isEmpty) return
        if (n + PANE > out.size) out = out.copyOf(out.size * 2)
        put(r.left); put(r.top); put(r.width()); put(r.height())
        put(radius); put(1f)
        rgb(tint); put(if (tint == VEIL) maxOf(veil, minVeil) else veil)
        put(alpha)
        put(clip.left); put(clip.top); put(clip.width()); put(clip.height())
    }

    fun toArray(): FloatArray = out.copyOf(n)

    private fun put(v: Float) { out[n++] = v }

    private fun rgb(c: Int) {
        put((c shr 16 and 0xFF) / 255f); put((c shr 8 and 0xFF) / 255f); put((c and 0xFF) / 255f)
    }

    companion object {
        const val HEAD = 15
        const val PANE = 15
        /** 平常掺的底色：深色主题是页面底色，浅色主题是白 */
        val VEIL: Int get() = if (Palette.DARK) Palette.SCREEN else 0xFFFFFFFF.toInt()
        /** 顶栏、输入行 / 批准卡片掺的底色 */
        const val VEIL_BAR = 0.42f
        const val VEIL_CARD = 0.55f
        /** 强调色的玻璃按钮（发送、输入法按钮）：图标的颜色按实底强调色挑的，所以掺得多 */
        const val VEIL_ACCENT = 0.75f
        /** 胶囊和圆按钮的圆角（44dp 高的一半）、卡片的圆角（按钮圆角 12 + 内边距 16） */
        const val RADIUS_BAR = 22f
        const val RADIUS_CARD = 28f
    }
}
