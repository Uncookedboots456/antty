package dev.antty.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import dev.antty.settings.Settings.SnowStyle
import java.time.LocalDate
import java.time.Month
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * 圣诞飘雪：[inSeason] 这些天打开 App 时飘在主屏最上面，默认输入第一个字符就淡出、不再画。
 * 只是装饰：不接触摸、读屏看不见；系统关了动画时不放。
 *
 * [preview] 是设置页选项卡里的小样：片数少、一开始就铺满，关了动画时画一张静止的。
 */
class SnowView(context: Context, style: SnowStyle, private val preview: Boolean = false) : View(context) {
    /** 位置都按视图宽高的比例存，转屏、改尺寸不用重排。[z] 0..1：越近越大、越快、越亮。 */
    private class Flake(var x: Float, var y: Float, val z: Float, val phase: Float, val pick: Float)

    var style = style
        set(v) { if (v != field) { field = v; flakes = scatter() } }
    private var flakes = scatter()

    private fun scatter() = List(if (preview) 9 else if (style == SnowStyle.FLAKES) 60 else 34) { i ->
        val z = Random.nextFloat()
        val phase = Random.nextFloat() * 2 * PI.toFloat()
        // 先都在屏幕上沿以外，一片片落进来；小样排成 3×3 再错开一点，不挤成一团
        if (preview) Flake((i % 3 + 0.25f + Random.nextFloat() * 0.5f) / 3, (i / 3 + Random.nextFloat() * 0.7f) / 3, z, phase, (i + Random.nextFloat()) / 9)
        else Flake(Random.nextFloat(), -Random.nextFloat() * 1.1f, z, phase, Random.nextFloat())
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // 浅色主题上白雪看不见，掺一点字的颜色
        color = if (Palette.DARK) 0xFFFFFFFF.toInt() else Themes.blend(0xFFFFFFFF.toInt(), Palette.TEXT_DIM, 0.55f)
        strokeCap = Paint.Cap.ROUND
        strokeWidth = resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
    }
    private val mono = Fonts.mono(context)
    private var last = 0L
    private var time = 0f
    private var ending = false

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }

    /** 淡出，完了调 [done]（把自己拿掉）。重复调用没有影响。 */
    fun end(done: () -> Unit) {
        if (ending) return
        ending = true
        animate().alpha(0f).setDuration(FADE_MS).withEndAction(done)
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        // 从后台回来时不跳一大步
        val dt = if (last == 0L) 0f else min(now - last, 50L) / 1000f
        last = now
        time += dt
        val d = resources.displayMetrics.density
        val hDp = height / d
        for (f in flakes) {
            f.y += (24 + 46 * f.z) * dt / hDp
            if (f.y > 1.03f) { f.y = -0.03f; f.x = Random.nextFloat() }
            val y = f.y * height
            if (y < -8 * d) continue
            val x = f.x * width + sin(time * (0.4f + 0.5f * f.z) + f.phase) * (6 + 12 * f.z) * d
            paint.alpha = (70 + 130 * f.z).toInt()
            if (style != SnowStyle.FLAKES) {
                val set = if (style == SnowStyle.EMOJI) EMOJI else ASCII
                val s = set[(f.pick * set.size).toInt().coerceAtMost(set.size - 1)]
                paint.typeface = if (style == SnowStyle.ASCII) mono else null
                paint.textSize = (if (preview) 9 + 3 * f.z else 11 + 9 * f.z) * d
                val turn = canvas.save()
                canvas.rotate(sin(time * 0.8f + f.phase) * 16, x, y)
                canvas.drawText(s, x, y + paint.textSize * 0.35f, paint)
                canvas.restoreToCount(turn)
            } else if (f.z > 0.75f) crystal(canvas, x, y, (3 + 2.5f * f.z) * d, time * 0.35f + f.phase)
            else canvas.drawCircle(x, y, (0.9f + 1.7f * f.z) * d, paint)
        }
        if (preview && !ValueAnimator.areAnimatorsEnabled()) return
        // 看不见时系统不画，这里也就停了；回来重画时接着走
        postInvalidateOnAnimation()
    }

    /** 六个角的小雪花 */
    private fun crystal(canvas: Canvas, x: Float, y: Float, r: Float, turn: Float) {
        for (i in 0 until 3) {
            val a = turn + i * PI.toFloat() / 3
            canvas.drawLine(x - cos(a) * r, y - sin(a) * r, x + cos(a) * r, y + sin(a) * r, paint)
        }
    }

    companion object {
        val EMOJI = listOf("❄️", "🎄", "🎁", "⛄", "🦌", "🔔", "⭐", "🎅", "🍪")
        /** 后几个是花环、圣诞老人、驯鹿、礼物 */
        val ASCII = listOf("*", "+", "*", ".", "x", "o", "*", "{@}", "*<:-)", "3:o)", "[+]")
        private const val FADE_MS = 600L

        /** 12 月 18 日到 1 月 2 日（含两头） */
        fun inSeason(d: LocalDate): Boolean =
            (d.month == Month.DECEMBER && d.dayOfMonth >= 18) || (d.month == Month.JANUARY && d.dayOfMonth <= 2)

        /** 这次打开还该不该下雪：开始输入后为 false，换主题重建界面时不会又下起来 */
        var pending = false

        fun wanted(enabled: Boolean): Boolean =
            pending && enabled && inSeason(LocalDate.now()) && ValueAnimator.areAnimatorsEnabled()
    }
}
