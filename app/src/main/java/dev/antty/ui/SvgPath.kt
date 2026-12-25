package dev.antty.ui

import android.graphics.Path
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * 读 SVG 的 path 数据（`d` 属性），让 [Icon] 直接用画布里的原始路径，不用再手工描一遍。
 * 只认画布用到的命令：M L H V C S A Z 和它们的小写；圆弧换成三次贝塞尔。
 */
object SvgPath {
    /** 一段：`M x y`、`L x y`、`C x1 y1 x2 y2 x y`、`Z`，都是绝对坐标。 */
    class Seg(val op: Char, val v: FloatArray)

    private val TOKEN = Regex("""[A-Za-z]|-?(?:\d+\.?\d*|\.\d+)""")

    fun parse(d: String): List<Seg> {
        val out = ArrayList<Seg>()
        val t = TOKEN.findAll(d).map { it.value }.toList()
        var i = 0
        var cmd = ' '
        var x = 0f; var y = 0f; var sx = 0f; var sy = 0f
        // 上一段 C / S 的第二个控制点，给 S 用
        var cx = 0f; var cy = 0f
        fun n() = t[i++].toFloat()
        while (i < t.size) {
            if (t[i][0].isLetter()) cmd = t[i++][0]
            val rel = cmd.isLowerCase()
            val ox = if (rel) x else 0f
            val oy = if (rel) y else 0f
            var curve = false
            when (cmd.uppercaseChar()) {
                'M' -> {
                    x = ox + n(); y = oy + n(); sx = x; sy = y
                    out += Seg('M', floatArrayOf(x, y))
                    // M 后面接着的坐标按 L 算
                    cmd = if (rel) 'l' else 'L'
                }
                'L' -> { x = ox + n(); y = oy + n(); out += Seg('L', floatArrayOf(x, y)) }
                'H' -> { x = ox + n(); out += Seg('L', floatArrayOf(x, y)) }
                'V' -> { y = oy + n(); out += Seg('L', floatArrayOf(x, y)) }
                'C', 'S' -> {
                    val smooth = cmd.uppercaseChar() == 'S'
                    val prev = out.lastOrNull()?.op == 'C'
                    val x1 = if (!smooth) ox + n() else if (prev) 2 * x - cx else x
                    val y1 = if (!smooth) oy + n() else if (prev) 2 * y - cy else y
                    cx = ox + n(); cy = oy + n(); x = ox + n(); y = oy + n()
                    curve = true
                    out += Seg('C', floatArrayOf(x1, y1, cx, cy, x, y))
                }
                'A' -> {
                    val rx = n(); val ry = n(); n()
                    val large = n() != 0f; val sweep = n() != 0f
                    val ex = ox + n(); val ey = oy + n()
                    arc(out, x, y, rx, ry, large, sweep, ex, ey)
                    x = ex; y = ey
                }
                'Z' -> { out += Seg('Z', FloatArray(0)); x = sx; y = sy }
                else -> throw IllegalArgumentException("不认识的命令 $cmd：$d")
            }
            if (!curve) { cx = x; cy = y }
        }
        return out
    }

    /** 端点式圆弧（不转角）→ 每段不超过 90° 的贝塞尔，见 SVG 规范 B.2.4。 */
    private fun arc(out: MutableList<Seg>, x0: Float, y0: Float, rx0: Float, ry0: Float, large: Boolean, sweep: Boolean, x: Float, y: Float) {
        val hx = (x0 - x) / 2.0; val hy = (y0 - y) / 2.0
        var rx = abs(rx0).toDouble(); var ry = abs(ry0).toDouble()
        val grow = hx * hx / (rx * rx) + hy * hy / (ry * ry)
        if (grow > 1) { rx *= sqrt(grow); ry *= sqrt(grow) }
        val den = rx * rx * hy * hy + ry * ry * hx * hx
        val k = sqrt(((rx * rx * ry * ry - den) / den).coerceAtLeast(0.0)) * if (large == sweep) -1 else 1
        val ux = k * rx * hy / ry; val uy = -k * ry * hx / rx
        val cx = ux + (x0 + x) / 2.0; val cy = uy + (y0 + y) / 2.0
        val a0 = atan2((hy - uy) / ry, (hx - ux) / rx)
        var da = atan2((-hy - uy) / ry, (-hx - ux) / rx) - a0
        if (sweep && da < 0) da += 2 * PI
        if (!sweep && da > 0) da -= 2 * PI
        val steps = ceil(abs(da) / (PI / 2) - 1e-6).toInt().coerceAtLeast(1)
        val s = da / steps
        val h = 4.0 / 3 * tan(s / 4)
        for (j in 0 until steps) {
            val a = a0 + j * s; val b = a + s
            out += Seg('C', floatArrayOf(
                (cx + rx * (cos(a) - h * sin(a))).toFloat(), (cy + ry * (sin(a) + h * cos(a))).toFloat(),
                (cx + rx * (cos(b) + h * sin(b))).toFloat(), (cy + ry * (sin(b) - h * cos(b))).toFloat(),
                (cx + rx * cos(b)).toFloat(), (cy + ry * sin(b)).toFloat(),
            ))
        }
    }

    fun toPath(d: String) = Path().apply {
        for (s in parse(d)) when (s.op) {
            'M' -> moveTo(s.v[0], s.v[1])
            'L' -> lineTo(s.v[0], s.v[1])
            'C' -> cubicTo(s.v[0], s.v[1], s.v[2], s.v[3], s.v[4], s.v[5])
            else -> close()
        }
    }
}
