package dev.antty.engine

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 终端画面的几何（纯计算，有单元测试）：cols×rows 格的画布摆进 [width]×[height] 像素的窗口，放多大、移到哪。
 * 只管画面，不管程序看到的行列数。坐标以窗口左上角为原点，单位像素。
 */
class Viewport(private val pad: Int = 8) {
    var width = 0
    var height = 0
    var cols = 80
    var rows = 24
    /** 一格在屏幕上的大小，手势途中是小数 */
    var cellW = 1f
    var cellH = 1f
    /** 画布左上角，移出窗口就是负的 */
    var x = pad.toFloat()
    var y = pad.toFloat()

    private val gridW get() = cols * cellW
    private val gridH get() = rows * cellH

    /** 有一部分在窗口外面 */
    val overflowX: Boolean get() = gridW > width - 2 * pad + SLACK
    val overflowY: Boolean get() = gridH > height - 2 * pad + SLACK

    fun colAt(px: Float): Int = floor((px - x) / cellW).toInt().coerceIn(0, max(cols - 1, 0))
    fun rowAt(py: Float): Int = floor((py - y) / cellH).toInt().coerceIn(0, max(rows - 1, 0))
    fun inGrid(px: Float, py: Float): Boolean = px >= x && px < x + gridW && py >= y && py < y + gridH

    /** 不放大时一格多宽：照字号来，整宽放不下就缩到放得下 */
    fun restCell(base: Int): Int = if (width <= 0) base else min(base, fitCell).coerceAtLeast(1)

    /** 整宽放得下时一格最多多宽 */
    private val fitCell: Int get() = (width - 2 * pad) / cols

    /**
     * 字号从 [now] 改成 [next]（现在一格宽 [base]）在不放大时看得出来吗：已经缩小着显示时改大改小都一样；
     * 正好铺满时再大一号也放不下，改了只会悄悄存下一个看不见的字号，等不固定了字才突然变大。
     */
    fun fontStepShows(base: Int, now: Int, next: Int): Boolean =
        width <= 0 || base <= fitCell && (next <= now || Math.round(base.toFloat() * next / now) <= fitCell)

    /** 最小：整张画布都看得见（横屏时行数放不下，要比 [restCell] 还小） */
    fun minCell(base: Int): Int {
        val rest = restCell(base)
        if (height <= 0) return rest
        val byHeight = floor((height - 2 * pad) / rows * (cellW / cellH)).toInt()
        return min(rest, byHeight).coerceAtLeast(1)
    }

    /** 最大：字号的 [MAX_ZOOM] 倍，但一屏至少看得见 [MIN_COLS] 列 */
    fun maxCell(base: Int): Int {
        val rest = restCell(base)
        val most = if (width <= 0) base * MAX_ZOOM else min(base * MAX_ZOOM, width / MIN_COLS)
        return max(most, rest * 2)
    }

    /** 摆回允许的范围：放得下就靠上、左右居中（和跟随屏幕时渲染器排的一样）；放不下时两边都不露空 */
    fun clamp() {
        x = axis(x, gridW, width, center = true)
        y = axis(y, gridH, height, center = false)
    }

    private fun axis(pos: Float, size: Float, room: Int, center: Boolean): Float {
        val free = room - 2 * pad - size
        return when {
            free < -SLACK -> pos.coerceIn(room - pad - size, pad.toFloat())
            center -> pad + floor(max(free, 0f) / 2)
            else -> pad.toFloat()
        }
    }

    /** 往这个方向还能不能移（[dx] / [dy] 是画面要挪的方向，正数往右、往下） */
    fun canPan(dx: Float, dy: Float): Boolean {
        val x0 = x
        val y0 = y
        pan(dx, dy)
        val moved = kotlin.math.abs(x - x0) > SLACK || kotlin.math.abs(y - y0) > SLACK
        x = x0
        y = y0
        return moved
    }

    fun pan(dx: Float, dy: Float) {
        x += dx
        y += dy
        clamp()
    }

    /** 换格子大小，([fx], [fy]) 底下的那个字不动 */
    fun zoom(fx: Float, fy: Float, newW: Float, newH: Float) {
        val gx = (fx - x) / cellW
        val gy = (fy - y) / cellH
        cellW = newW
        cellH = newH
        x = fx - gx * newW
        y = fy - gy * newH
        clamp()
    }

    /**
     * 要让第 [col] 列第 [row] 行看得见、四周留一点，画布该摆在哪。能靠左就靠左（换行后看得见行首），
     * 否则只挪刚好够的距离。
     */
    fun reveal(col: Int, row: Int): Pair<Float, Float> {
        val x0 = x
        val y0 = y
        val side = min(cellW * 4, width / 4f)
        x = if (pad + (col + 1) * cellW <= width - side) pad.toFloat() else toward(x, col * cellW, cellW, width, side)
        y = toward(y, row * cellH, cellH, height, min(cellH, height / 4f))
        clamp()
        val target = x to y
        x = x0
        y = y0
        return target
    }

    private fun toward(pos: Float, at: Float, size: Float, room: Int, margin: Float): Float {
        val near = pos + at
        return when {
            near < margin -> margin - at
            near + size > room - margin -> room - margin - size - at
            else -> pos
        }
    }

    /** 以 ([fx], [fy]) 为中心换成 [newW]×[newH] 后画布摆在哪；给了光标就再保证它看得见。只算，不动画面 */
    fun zoomTarget(fx: Float, fy: Float, newW: Float, newH: Float, cursor: Pair<Int, Int>?): Pair<Float, Float> {
        val x0 = x
        val y0 = y
        val w0 = cellW
        val h0 = cellH
        zoom(fx, fy, newW, newH)
        val target = if (cursor != null) reveal(cursor.first, cursor.second) else x to y
        x = x0
        y = y0
        cellW = w0
        cellH = h0
        return target
    }

    companion object {
        /**
         * 全屏程序里一格最多多宽（像素）：再宽就放不下 [minCols] 列或 [minRows] 行了，程序会排不下。
         * [roomW]×[roomH] 是网格能用的地方，[aspect] 是格子的高比宽；[least] 是看得清的下限，窗口太窄时宁可少几列。
         */
        fun fullscreenCell(roomW: Int, roomH: Int, minCols: Int, minRows: Int, aspect: Float, least: Int): Int =
            min(roomW / minCols, floor(roomH / minRows / aspect).toInt()).coerceAtLeast(least)

        private const val SLACK = 0.5f
        private const val MAX_ZOOM = 4
        private const val MIN_COLS = 8
    }
}
