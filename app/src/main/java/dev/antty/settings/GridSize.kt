package dev.antty.settings

/** 固定的终端大小（列 × 行）。没有它就是跟随屏幕。纯 Kotlin，有单元测试。 */
data class GridSize(val cols: Int, val rows: Int) {
    /** 写进配置文件的样子 */
    override fun toString(): String = "${cols}x$rows"

    /** 界面上的样子 */
    val label: String get() = "$cols×$rows"

    companion object {
        const val COLS_MIN = 20
        const val COLS_MAX = 500
        const val ROWS_MIN = 5
        const val ROWS_MAX = 200

        /** 80×24 是很多全屏程序要的最小尺寸 */
        val PRESETS = listOf(GridSize(80, 24), GridSize(100, 30), GridSize(120, 40))

        private val FORMAT = Regex("""\s*(\d{1,4})\s*[xX×*]\s*(\d{1,4})\s*""")

        /** 超出范围返回 null */
        fun of(cols: Int, rows: Int): GridSize? =
            if (cols in COLS_MIN..COLS_MAX && rows in ROWS_MIN..ROWS_MAX) GridSize(cols, rows) else null

        /** 固定「现在的大小」用：夹到范围里 */
        fun near(cols: Int, rows: Int) = GridSize(cols.coerceIn(COLS_MIN, COLS_MAX), rows.coerceIn(ROWS_MIN, ROWS_MAX))

        /** `80x24` → 大小；`auto`、写错的、超出范围的都是 null（跟随屏幕） */
        fun parse(s: String): GridSize? =
            FORMAT.matchEntire(s)?.let { of(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
    }
}
