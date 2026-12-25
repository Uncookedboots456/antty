package dev.antty.ui

import android.annotation.TargetApi
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.WindowManager
import java.lang.ref.WeakReference
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/*
 * 界面主题 Liquid Glass 在 View 里的那一半：设置页、引导页、对话框、按钮。
 * 主屏的玻璃盖在终端上，要折射终端的像素，由渲染器画（见 GlassScene）；这里的玻璃底下只有彩色底图，
 * 底图在自己手里，所以不用渲染器：Android 13+ 用 AGSL 画折射，更老的画半透明底 + 高光边。
 *
 * 折射和高光的公式同 native/crates/antty-render/src/glass.rs，改编自 QWEA0/Liquid-Glass-Android 的
 * GlassLensRenderer.kt（MIT，见 licenses/MIT-liquid-glass-android.txt）。
 */

/** 分组、卡片、输入框的底：Classic 是 RAISED 实底，Liquid Glass 是一片玻璃（圆角大一些）。[ring] 是选中 / 焦点的圈。 */
fun Context.surface(radiusDp: Float, ring: Int? = null, tint: Int? = null): Drawable =
    if (Palette.GLASS) GlassDrawable(dp(glassRadius(radiusDp)).toFloat(), resources.displayMetrics.density, ring, tint)
    else rounded(tint ?: Palette.RAISED, radiusDp, ring, strokeDp = 2f)

/** 玻璃的圆角比实底大：14 → 22，刚好和 44 高的胶囊一样圆 */
fun glassRadius(radiusDp: Float): Float = if (Palette.GLASS) radiusDp + 8f else radiusDp

/** 整页的底：Classic 是 SCREEN，Liquid Glass 是配色推出来的彩色光带。 */
fun Context.pageGround(): Drawable =
    if (Palette.GLASS) BackdropDrawable() else android.graphics.drawable.ColorDrawable(Palette.SCREEN)

/**
 * 彩色底图：和渲染器的底图同一组光带（强调色、蓝、紫），压暗一些，字可以直接写在上面。
 * 很柔和，所以只算 1/8 大小；配色和窗口大小没变就用上一张。
 */
internal object GlassBackdrop {
    const val SCALE = 8
    private var key: Triple<Int, Int, Int>? = null
    private var cached: Bitmap? = null

    fun of(w: Int, h: Int): Bitmap {
        val k = Triple(Palette.version, w, h)
        cached?.takeIf { key == k }?.let { return it }
        val bw = max(w / SCALE, 1)
        val bh = max(h / SCALE, 1)
        return Bitmap.createBitmap(pixels(bw, bh), bw, bh, Bitmap.Config.ARGB_8888).also { cached = it; key = k }
    }

    /** 按当前配色算出每个像素（纯计算，单元测试拿它核对字的对比度） */
    fun pixels(bw: Int, bh: Int): IntArray {
        val px = IntArray(bw * bh)
        val bg = floats(Palette.TERMINAL_BG)
        val a = floats(Palette.ACCENT)
        val b = floats(Palette.ANSI[4])
        val c = floats(Palette.ANSI[5])
        val tall = bh.toFloat() / bw
        // 中线高、起伏、相位、往下多厚、浓度、颜色
        val bands = listOf(
            Band(-0.03f, 0.03f, 0.4f, 0.34f, 0.55f, b),
            Band(0.10f, 0.045f, 2.2f, 0.20f, 0.60f, a),
            Band(tall * 0.42f, 0.05f, 1.1f, 0.34f, 0.60f, c),
            Band(tall * 0.68f, 0.05f, 3.7f, 0.30f, 0.60f, a),
            Band(tall - 0.17f, 0.04f, 5.2f, 0.30f, 0.65f, b),
        )
        val lines = bands.map { d -> FloatArray(bw) { x ->
            val u = (x + 0.5f) / bw
            d.y + d.amp * (sin(u * 4.2f + d.phase) + 0.4f * sin(u * 7.7f - d.phase))
        } }
        val soft = 1.5f / bw
        for (y in 0 until bh) {
            val v = (y + 0.5f) / bw
            for (x in 0 until bw) {
                var r = bg[0]; var g = bg[1]; var l = bg[2]
                for (i in bands.indices) {
                    val d = v - lines[i][x]
                    if (d <= -soft) continue
                    val t = ((d + soft) / (2 * soft)).coerceIn(0f, 1f)
                    val m = bands[i].amount * t * t * (3 - 2 * t) * exp(-max(d, 0f) / bands[i].thick)
                    val o = bands[i].color
                    r += (o[0] - r) * m; g += (o[1] - g) * m; l += (o[2] - l) * m
                }
                px[y * bw + x] = rgb(bg[0] + (r - bg[0]) * STRENGTH, bg[1] + (g - bg[1]) * STRENGTH, bg[2] + (l - bg[2]) * STRENGTH)
            }
        }
        return px
    }

    private class Band(val y: Float, val amp: Float, val phase: Float, val thick: Float, val amount: Float, val color: FloatArray)

    private fun floats(c: Int) = floatArrayOf((c shr 16 and 0xFF) / 255f, (c shr 8 and 0xFF) / 255f, (c and 0xFF) / 255f)
    private fun rgb(r: Float, g: Float, b: Float) =
        (0xFF shl 24) or ((r * 255 + 0.5f).toInt() shl 16) or ((g * 255 + 0.5f).toInt() shl 8) or (b * 255 + 0.5f).toInt()

    /** 光带有多浓。改它要同时看 [Palette.glassGrounds]：次要文字按最亮处保证对比度 */
    const val STRENGTH = 0.48f
}

private class BackdropDrawable : Drawable() {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    override fun draw(canvas: Canvas) {
        if (!bounds.isEmpty) canvas.drawBitmap(GlassBackdrop.of(bounds.width(), bounds.height()), null, bounds, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}

/** 半透明的一片加一圈高光（上亮下次之，两侧几乎没有）：玻璃上的按钮、对话框，以及画不了折射时的分组。 */
open class RimDrawable(private val fill: Int, private val radius: Float, private val density: Float, private val ring: Int? = null) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    protected val box = RectF()

    override fun draw(canvas: Canvas) {
        box.set(bounds)
        val r = minOf(radius, box.width() / 2, box.height() / 2)
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = fill
        canvas.drawRoundRect(box, r, r, paint)
        val w = density
        box.inset(w / 2, w / 2)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = w
        paint.color = 0xFFFFFFFF.toInt()
        paint.shader = LinearGradient(0f, box.top, 0f, box.bottom, intArrayOf(0x73FFFFFF, 0x1AFFFFFF, 0x1AFFFFFF, 0x47FFFFFF),
            floatArrayOf(0f, 0.35f, 0.65f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(box, r - w / 2, r - w / 2, paint)
        drawRing(canvas, r)
    }

    protected fun drawRing(canvas: Canvas, r: Float) {
        val c = ring ?: return
        val w = 2 * density
        box.set(bounds)
        box.inset(w / 2, w / 2)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = w
        paint.color = c
        canvas.drawRoundRect(box, r - w / 2, r - w / 2, paint)
    }

    override fun getOutline(outline: Outline) {
        outline.setRoundRect(bounds, minOf(radius, bounds.width() / 2f, bounds.height() / 2f))
        outline.alpha = 0f
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** 设置行图标的底：一个小圆玻璃片，左上亮、右下淡，上沿一道高光（画布 `.lq .tile`）。 */
class GlassTileDrawable(private val density: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    override fun draw(canvas: Canvas) {
        box.set(bounds)
        val lean = box.height() * 0.13f
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(box.centerX() - lean, box.top, box.centerX() + lean, box.bottom, 0x61FFFFFF, 0x1FFFFFFF, Shader.TileMode.CLAMP)
        canvas.drawOval(box, paint)
        box.inset(density / 2, density / 2)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density
        paint.shader = LinearGradient(0f, box.top, 0f, box.centerY(), 0xA6FFFFFF.toInt(), 0x00FFFFFF, Shader.TileMode.CLAMP)
        canvas.drawOval(box, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 一片玻璃：折射窗口底下那张 [GlassBackdrop]。按自己在窗口里的位置取样，所以滚动时要重画：
 * 页面在每帧之前调 [refreshMoved]。
 */
class GlassDrawable(
    private val radius: Float, private val density: Float,
    ring: Int?, private val tint: Int? = null,
) : RimDrawable(tint ?: Palette.GLASS_VEIL, radius, density, ring) {
    private val loc = IntArray(2)
    private var drawnX = Int.MIN_VALUE
    private var drawnY = Int.MIN_VALUE

    init { live += WeakReference(this) }

    /** 画在哪个视图上（中间可能隔着水波纹） */
    private fun host(): View? {
        var c = callback
        while (c is Drawable) c = c.callback
        return c as? View
    }

    override fun draw(canvas: Canvas) {
        val v = host()
        if (Build.VERSION.SDK_INT < 33 || v == null || !canvas.isHardwareAccelerated) return super.draw(canvas)
        v.getLocationInWindow(loc)
        drawnX = loc[0]; drawnY = loc[1]
        val root = v.rootView
        val r = minOf(radius, bounds.width() / 2f, bounds.height() / 2f)
        if (!Lens.draw(canvas, bounds, r, density, loc[0], loc[1], root.width, root.height, tint ?: Palette.GLASS_VEIL)) return super.draw(canvas)
        drawRing(canvas, r)
    }

    private fun moved(): Boolean {
        val v = host()?.takeIf { it.isAttachedToWindow } ?: return false
        if (drawnX == Int.MIN_VALUE) return false
        v.getLocationInWindow(loc)
        return loc[0] != drawnX || loc[1] != drawnY
    }

    companion object {
        /** 还在用的玻璃（只在界面线程上读写） */
        private val live = ArrayList<WeakReference<GlassDrawable>>()

        /** 滚动、展开之后位置变了的重画 */
        fun refreshMoved() {
            if (live.isEmpty() || Build.VERSION.SDK_INT < 33) return
            live.removeAll { ref ->
                val d = ref.get()
                if (d != null && d.moved()) d.invalidateSelf()
                d == null
            }
        }
    }
}

/** AGSL 的折射。着色器全进程一份：画的时候设好参数，录进显示列表的是当时那份 */
@TargetApi(33)
private object Lens {
    private val shader = runCatching { RuntimeShader(SRC) }.getOrNull()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val matrix = Matrix()

    fun draw(canvas: Canvas, b: Rect, r: Float, density: Float, x: Int, y: Int, w: Int, h: Int, veil: Int): Boolean {
        val s = shader ?: return false
        if (w <= 0 || h <= 0 || b.isEmpty) return false
        val bmp = GlassBackdrop.of(w, h)
        matrix.setScale(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
        matrix.postTranslate(-x.toFloat(), -y.toFloat())
        s.setInputShader("bg", BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            filterMode = BitmapShader.FILTER_MODE_LINEAR
            setLocalMatrix(matrix)
        })
        s.setFloatUniform("center", b.exactCenterX(), b.exactCenterY())
        s.setFloatUniform("half_size", b.width() / 2f, b.height() / 2f)
        s.setFloatUniform("corner", r)
        s.setFloatUniform("lens", minOf(18f * density, minOf(b.width(), b.height()) / 2f), 26f * density)
        s.setFloatUniform("veil", (veil shr 16 and 0xFF) / 255f, (veil shr 8 and 0xFF) / 255f, (veil and 0xFF) / 255f, (veil ushr 24) / 255f)
        paint.shader = s
        canvas.drawRoundRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), r, r, paint)
        return true
    }

    private const val SRC = """
uniform shader bg;
uniform float2 center;
uniform float2 half_size;
uniform float corner;
uniform float2 lens;   // 斜面宽、偏移
uniform float4 veil;
float sd(float2 p) {
    float2 q = abs(p) - half_size + corner;
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - corner;
}
half4 main(float2 px) {
    float2 p = px - center;
    float d = sd(p);
    float edge = 1.0 - clamp(-d / max(lens.x, 1.0), 0.0, 1.0);
    float slope = edge * edge;
    float2 n = float2(sd(p + float2(1.0, 0.0)) - sd(p - float2(1.0, 0.0)), sd(p + float2(0.0, 1.0)) - sd(p - float2(0.0, 1.0)));
    n /= max(length(n), 1e-4);
    float2 off = -n * slope * lens.y;
    float disp = 0.05 * slope;
    float3 c = float3(bg.eval(px + off * (1.0 - disp)).r, bg.eval(px + off).g, bg.eval(px + off * (1.0 + disp)).b);
    float lum = dot(c, float3(0.2126, 0.7152, 0.0722));
    c = clamp(mix(float3(lum), c, 1.35), 0.0, 1.0);
    // 边缘更清透
    c = mix(c, veil.rgb, veil.a * (1.0 - 0.5 * slope));
    float facing = dot(n, normalize(float2(-0.35, -1.0)));
    float front = pow(max(facing, 0.0), 3.0);
    float back = pow(max(-facing, 0.0), 3.0);
    float w = max(lens.x * 0.055, 1.5);
    float hair = clamp(1.0 - abs(d + w * 0.6) / w, 0.0, 1.0);
    c += hair * (0.10 + 0.50 * (front + back)) + slope * slope * front * 0.12;
    return half4(half3(clamp(c, 0.0, 1.0)), 1.0);
}
"""
}

/**
 * 对话框 / 面板做成悬浮的玻璃：窗口缩到面板大小，系统把窗口后面（设置页、终端）模糊掉（Android 12+）。
 * 系统关了窗口模糊（省电、部分机型）时退回实底。[content] 自己不要再画底。
 */
fun Dialog.glassPanel(widthPx: Int, bottomGapPx: Int?) {
    val w = window ?: return
    val c = context
    val blur = Build.VERSION.SDK_INT >= 31 && c.getSystemService(WindowManager::class.java).isCrossWindowBlurEnabled
    val fill = if (blur) (Palette.OVERLAY and 0xFFFFFF) or ((if (Palette.DARK) 0xB8 else 0xD6) shl 24) else Palette.OVERLAY
    w.setBackgroundDrawable(RimDrawable(fill, c.dp(GlassScene.RADIUS_CARD).toFloat(), c.resources.displayMetrics.density))
    if (Build.VERSION.SDK_INT >= 31) w.setBackgroundBlurRadius(if (blur) c.dp(24) else 0)
    w.setDimAmount(if (Palette.DARK) 0.4f else 0.25f)
    w.setLayout(widthPx, WindowManager.LayoutParams.WRAP_CONTENT)
    if (bottomGapPx != null) w.attributes = w.attributes.apply { y = bottomGapPx }
}
