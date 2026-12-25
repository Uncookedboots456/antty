package dev.antty.ui

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.net.Uri
import android.view.View
import dev.antty.settings.Settings
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 终端背景图（设置 › 主题与配色 › 背景）。
 *
 * 选中的图重新编码后存成 App 私有目录里的一个文件（[dev.antty.settings.SettingsStore.imageFile]）：
 * 拍摄位置之类的附加信息不留，环境里看不到这张图，settings.json 里也只有怎么铺，没有路径。
 *
 * 画法有两份，位置都由 [place] 算，保证对得上：新引擎由渲染器贴图（`antty-render` 的 `wallpaper.rs`，
 * 玻璃折射的就是它），经典引擎、终端四周的留白和设置页的预览用 [TerminalImageDrawable]。
 */
object TerminalImage {
    /** 存下来的图最长边：再大只多占显存（GLES 3 的设备都能放下） */
    private const val MAX_SIDE = 2560
    /** 设置页里预览用的大小 */
    const val PREVIEW_SIDE = 480

    /** 模糊滑到头时的 σ，占图短边的比例。按图算，所以预览和终端里一样糊 */
    private const val MAX_SIGMA = 0.05f

    /** 图放在 [frameW]×[frameH] 的框里的位置：`[x, y, 宽, 高]`，相对框的左上角（填充时会超出框） */
    fun place(fit: Settings.ImageFit, imageW: Int, imageH: Int, frameW: Float, frameH: Float): FloatArray {
        val sx = frameW / max(imageW, 1)
        val sy = frameH / max(imageH, 1)
        val (kx, ky) = when (fit) {
            Settings.ImageFit.FILL -> max(sx, sy).let { it to it }
            Settings.ImageFit.FIT -> min(sx, sy).let { it to it }
            Settings.ImageFit.STRETCH -> sx to sy
        }
        val w = imageW * kx
        val h = imageH * ky
        return floatArrayOf((frameW - w) / 2, (frameH - h) / 2, w, h)
    }

    /** 读入选中的图，缩到 [MAX_SIDE] 以内，存到 [target]（先写 [tmp] 再改名）。读不了抛 IOException。IO 线程上调。 */
    fun import(resolver: ContentResolver, uri: Uri, tmp: File, target: File) {
        val bmp = decode(ImageDecoder.createSource(resolver, uri), MAX_SIDE)
        try {
            tmp.outputStream().use { out ->
                val ok = if (bmp.hasAlpha()) bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    else bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                if (!ok) throw IOException("encode failed")
            }
            if (!tmp.renameTo(target)) throw IOException("rename failed")
        } finally {
            tmp.delete()
            bmp.recycle()
        }
    }

    private fun decode(source: ImageDecoder.Source, maxSide: Int): Bitmap = try {
        ImageDecoder.decodeBitmap(source) { d, info, _ ->
            // 要读像素（模糊、交给渲染器），不能是硬件位图
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val k = maxSide.toFloat() / max(info.size.width, info.size.height)
            if (k < 1f) d.setTargetSize(max((info.size.width * k).roundToInt(), 1), max((info.size.height * k).roundToInt(), 1))
        }.let { b ->
            // 16 位色、宽色域的图：统一成一种格式，后面按字节处理
            if (b.config == Bitmap.Config.ARGB_8888) b
            else b.copy(Bitmap.Config.ARGB_8888, false).also { b.recycle() }
        }
    } catch (e: OutOfMemoryError) {
        throw IOException("image too large", e)
    }

    /** 处理好的图和它的明暗两头（[dark] 主题看最亮处、浅色主题看最暗处，算玻璃要掺多少底色） */
    class Loaded(val bitmap: Bitmap, private val brightest: Int, private val darkest: Int) {
        fun extreme(dark: Boolean): Int = if (dark) brightest else darkest
    }

    private data class Key(val modified: Long, val length: Long, val blur: Int, val maxSide: Int)
    @Volatile private var full: Pair<Key, Loaded>? = null

    private fun keyOf(file: File, blur: Int, maxSide: Int) = Key(file.lastModified(), file.length(), blur, maxSide)

    /** 终端用的那份已经处理好了就直接给，不用等后台：换主题重建界面时第一帧就有图。界面线程上调，不等锁。 */
    fun cached(file: File, blur: Int): Loaded? = full?.takeIf { it.first == keyOf(file, blur, MAX_SIDE) }?.second
    /** 预览用的小图，留最近几份 */
    private val previews = ArrayDeque<Pair<Key, Loaded>>()

    /**
     * 读存下来的图并模糊；没有图或读不了返回 null。后台线程上调。终端用的（[maxSide] 不给）留一份、预览用的留几份，
     * 界面重建、来回拖滑条时不用从头来。
     */
    @Synchronized
    fun load(file: File, blur: Int, maxSide: Int = MAX_SIDE): Loaded? {
        if (!file.isFile) return null
        val key = keyOf(file, blur, maxSide)
        val small = maxSide != MAX_SIDE
        (if (small) previews.find { it.first == key } else full?.takeIf { it.first == key })?.let { return it.second }
        return runCatching {
            val bmp = blurred(decode(ImageDecoder.createSource(file), maxSide), blur)
            val (hi, lo) = extremes(bmp)
            Loaded(bmp, hi, lo)
        }.getOrNull()?.also {
            if (small) {
                previews.addLast(key to it)
                if (previews.size > 3) previews.removeFirst()
            } else full = key to it
        }
    }

    /** 不再用图了：放掉大的那份（界面手里的不受影响，不回收） */
    @Synchronized
    fun forget() { full = null }

    private fun blurred(src: Bitmap, blur: Int): Bitmap {
        if (blur <= 0) return src
        val sigma = blur / 100f * MAX_SIGMA * min(src.width, src.height)
        // 缩小后再糊：看不出差别，快得多。缩放比例跟着 σ 连续变，滑条没有台阶
        val k = min(1f, 2f / sigma)
        val small = shrink(src, max((src.width * k).roundToInt(), 1), max((src.height * k).roundToInt(), 1))
        val buf = ByteBuffer.allocate(small.byteCount)
        small.copyPixelsToBuffer(buf)
        val out = gaussian(buf.array(), small.width, small.height, sigma * k)
        return Bitmap.createBitmap(small.width, small.height, Bitmap.Config.ARGB_8888).apply {
            setHasAlpha(src.hasAlpha())
            copyPixelsFromBuffer(ByteBuffer.wrap(out))
        }
    }

    /** 每次最多缩一半：一步缩太多会漏掉像素、出锯齿 */
    private fun shrink(src: Bitmap, w: Int, h: Int): Bitmap {
        var b = src
        while (b.width > w || b.height > h) {
            b = Bitmap.createScaledBitmap(b, max(w, (b.width + 1) / 2), max(h, (b.height + 1) / 2), true)
        }
        return b
    }

    /** 可分离高斯模糊，[px] 是预乘 alpha 的 RGBA 字节；边上重复最外一圈的像素。 */
    fun gaussian(px: ByteArray, w: Int, h: Int, sigma: Float): ByteArray {
        val r = ceil(sigma * 2.5f).toInt().coerceAtLeast(1)
        // 权重用 16 位定点，凑满 65536：纯色糊完还是原来的颜色
        val raw = FloatArray(r + 1) { exp(-(it * it) / (2 * sigma * sigma)) }
        val sum = raw[0] + 2 * raw.drop(1).sum()
        val k = IntArray(r + 1) { (raw[it] / sum * 65536).roundToInt() }
        k[0] = 65536 - 2 * k.drop(1).sum()
        fun pass(src: ByteArray, count: Int, lines: Int, step: Int, lineStep: Int): ByteArray {
            val dst = ByteArray(src.size)
            for (l in 0 until lines) for (i in 0 until count) for (c in 0 until 4) {
                val base = l * lineStep + c
                var v = 32768 + k[0] * (src[base + i * step].toInt() and 0xFF)
                for (j in 1..r) {
                    v += k[j] * ((src[base + max(i - j, 0) * step].toInt() and 0xFF) +
                        (src[base + min(i + j, count - 1) * step].toInt() and 0xFF))
                }
                dst[base + i * step] = (v ushr 16).coerceIn(0, 255).toByte()
            }
            return dst
        }
        return pass(pass(px, w, h, 4, w * 4), h, w, w * 4, 4)
    }

    /** 缩到十几格看大块的明暗：玻璃底下是磨砂的，细节糊掉了，不用管单个像素 */
    private fun extremes(b: Bitmap): Pair<Int, Int> {
        val s = shrink(b, min(16, b.width), min(16, b.height))
        val px = IntArray(s.width * s.height)
        s.getPixels(px, 0, s.width, 0, 0, s.width, s.height)
        return px.maxBy { Themes.luminance(it) } to px.minBy { Themes.luminance(it) }
    }

    /**
     * 玻璃片要掺多少底色（不低于 [base]），[texts] 压在图最亮（浅色主题最暗）的地方也有 4.5:1。
     * [extreme] 见 [Loaded.extreme]，[opacity] 是图的不透明度 0..1。
     */
    fun veilFor(base: Float, extreme: Int, opacity: Float, bg: Int, veil: Int, texts: List<Int>): Float {
        val a = (extreme ushr 24) / 255f * opacity
        val ground = Themes.blend(bg, extreme or 0xFF000000.toInt(), a)
        var v = base
        while (v < 1f && texts.any { Themes.contrast(it, Themes.blend(ground, veil, v)) < 4.5 }) v += 0.02f
        return min(v, 1f)
    }
}

/**
 * 底色加背景图。[frame] 给出图按哪个框来铺（窗口坐标），这个视图只露出其中自己占的那一块，
 * 所以键盘弹出、终端变矮时图不动。[radius] 是圆角（设置页的预览）。
 */
class TerminalImageDrawable(
    private val bg: Int, private val radius: Float = 0f, private val frame: (View, Rect, RectF) -> Unit = LOCAL,
) : Drawable() {
    var image: Bitmap? = null
        set(v) { field = v; invalidateSelf() }
    var fit = Settings.ImageFit.FILL
        set(v) { field = v; invalidateSelf() }
    /** 图的不透明度 0..100 */
    var percent = 100
        set(v) { field = v; invalidateSelf() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val box = RectF()
    private val dst = RectF()
    private val clip = android.graphics.Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val save = canvas.save()
        if (radius > 0f) {
            clip.rewind()
            clip.addRoundRect(RectF(b), radius, radius, android.graphics.Path.Direction.CW)
            canvas.clipPath(clip)
        } else canvas.clipRect(b)
        canvas.drawColor(bg)
        val img = image
        val v = callback as? View
        if (img != null && v != null) {
            frame(v, b, box)
            val p = TerminalImage.place(fit, img.width, img.height, box.width(), box.height())
            dst.set(box.left + p[0], box.top + p[1], box.left + p[0] + p[2], box.top + p[1] + p[3])
            paint.alpha = (percent * 2.55f).roundToInt()
            canvas.drawBitmap(img, null, dst, paint)
        }
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        /** 就按自己的大小铺 */
        val LOCAL: (View, Rect, RectF) -> Unit = { _, b, out -> out.set(b) }

        /** 按窗口的长宽比铺，宽度对齐，露出中间一段：设置页里的终端预览，裁切和实际差不多 */
        val WINDOW_SLICE: (View, Rect, RectF) -> Unit = { v, b, out ->
            val root = v.rootView
            val h = max(b.width() * root.height / max(root.width, 1).toFloat(), b.height().toFloat())
            out.set(b.left.toFloat(), b.exactCenterY() - h / 2, b.right.toFloat(), b.exactCenterY() + h / 2)
        }
    }
}
