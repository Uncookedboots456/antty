package dev.antty.ui

import kotlin.math.PI
import kotlin.math.cos

/**
 * 光标闪烁的节奏：照 Tern 做成平滑的渐隐渐现，不是硬切。纯函数，有单元测试。
 *
 * 时间从「最近一次活动」（按键、光标移动）算起，一个周期是：常亮 [ON_MS] → 渐隐 [FADE_MS] → 暗 [OFF_MS] → 渐现 [FADE_MS]。
 * 一直在打字时计时不断从头开始，光标就一直亮着。闲置 [IDLE_STOP_MS] 后停在常亮、不再重画，省电（GNOME 终端也这样）。
 */
object CursorBlink {
    const val ON_MS = 500L
    const val FADE_MS = 200L
    const val OFF_MS = 300L
    const val PERIOD_MS = ON_MS + FADE_MS + OFF_MS + FADE_MS
    /** 周期的整数倍，停下时正好在常亮段开头，不会突然跳亮。 */
    const val IDLE_STOP_MS = PERIOD_MS * 25

    /** 距最近一次活动 [sinceMs] 毫秒时光标的不透明度（0..1）。 */
    fun alpha(sinceMs: Long): Float {
        if (sinceMs <= 0 || sinceMs >= IDLE_STOP_MS) return 1f
        val t = sinceMs % PERIOD_MS
        return when {
            t < ON_MS -> 1f
            t < ON_MS + FADE_MS -> ease(1f - (t - ON_MS).toFloat() / FADE_MS)
            t < ON_MS + FADE_MS + OFF_MS -> 0f
            else -> ease((t - ON_MS - FADE_MS - OFF_MS).toFloat() / FADE_MS)
        }
    }

    /**
     * 画完这一帧后多久再画：0 表示正在渐变，下一帧就画；正数表示在常亮或暗的平台上，到点再画；
     * -1 表示已经停在常亮，不用再画（直到下一次活动）。
     */
    fun nextFrameDelay(sinceMs: Long): Long {
        val since = sinceMs.coerceAtLeast(0)
        if (since >= IDLE_STOP_MS) return -1
        val t = since % PERIOD_MS
        return when {
            t < ON_MS -> ON_MS - t
            t < ON_MS + FADE_MS -> 0
            t < ON_MS + FADE_MS + OFF_MS -> ON_MS + FADE_MS + OFF_MS - t
            else -> 0
        }
    }

    /** 余弦缓动：两端平缓，0 → 0，1 → 1。 */
    private fun ease(x: Float): Float = (0.5 - 0.5 * cos(PI * x.coerceIn(0f, 1f))).toFloat()
}
