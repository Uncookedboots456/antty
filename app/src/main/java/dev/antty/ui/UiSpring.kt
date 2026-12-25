package dev.antty.ui

import android.animation.ValueAnimator
import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 弹簧（界面动画用，默认临界阻尼；damping 小于 1 时带一点回弹）：目标随时可以改，改的时候位置和速度都连续，连按、按到一半松手都不会跳。
 * 「+」选单（按下的底、形变、加号转角）和标签露出 × 都用它：几样东西从同一个进度算出来，速度天然一致。
 *
 * [animateTo] 的 omega 是固有频率（1/秒）：从静止走完一段，90% 约在 3.9/omega 秒，99% 约在 6.6/omega 秒。
 * 系统关掉动画时（开发者选项、无障碍「移除动画」）直接跳到目标。只在主线程用。
 */
class UiSpring(private val onUpdate: (Float) -> Unit) : Choreographer.FrameCallback {
    var value = 0f
        private set
    var target = 0f
        private set
    private var velocity = 0f
    private var omega = 20f
    private var damping = 1f
    private var lastFrame = 0L
    private var running = false

    fun animateTo(target: Float, omega: Float, damping: Float = 1f) {
        this.damping = damping
        this.target = target
        this.omega = omega
        if (!ValueAnimator.areAnimatorsEnabled()) { snapTo(target); return }
        if (!running) {
            running = true
            lastFrame = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun snapTo(target: Float) {
        stop()
        this.target = target
        value = target
        velocity = 0f
        onUpdate(value)
    }

    /** 停在当前位置（视图离开窗口时调）。 */
    fun stop() {
        if (!running) return
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        // 第一帧没有上一帧的时间：按 1/60 秒算，免得开头空等一帧；掉帧时一步最多走 50 ms
        val dt = if (lastFrame == 0L) 1f / 60 else ((frameTimeNanos - lastFrame) / 1e9f).coerceIn(0f, 0.05f)
        lastFrame = frameTimeNanos
        val next = step(value, velocity, target, omega, dt, damping)
        value = next[0]
        velocity = next[1]
        if (abs(value - target) < SETTLE_X && abs(velocity) < SETTLE_V) {
            value = target
            velocity = 0f
            running = false
        } else {
            Choreographer.getInstance().postFrameCallback(this)
        }
        onUpdate(value)
    }

    companion object {
        private const val SETTLE_X = 0.002f
        private const val SETTLE_V = 0.02f

        /**
         * 临界阻尼弹簧走 [dt] 秒（解析解，步长多大都稳定，不会越过目标）；[damping] 小于 1 是欠阻尼，会越过目标再回来。返回 [位置, 速度]。
         * x(t) = 目标 + (c1 + c2·t)·e^(−ωt)，c1 = x0 − 目标，c2 = v0 + ω·c1。
         */
        fun step(x: Float, v: Float, target: Float, omega: Float, dt: Float, damping: Float = 1f): FloatArray {
            if (damping < 1f) {
                val wd = omega * sqrt(1f - damping * damping)
                val x0 = x - target
                val k = (v + damping * omega * x0) / wd
                val e = exp(-damping * omega * dt)
                val c = cos(wd * dt)
                val s = sin(wd * dt)
                val y = e * (x0 * c + k * s)
                return floatArrayOf(target + y, -damping * omega * y + e * wd * (k * c - x0 * s))
            }
            val c1 = x - target
            val c2 = v + omega * c1
            val e = exp(-omega * dt)
            val a = c1 + c2 * dt
            return floatArrayOf(target + a * e, (c2 - omega * a) * e)
        }
    }
}
