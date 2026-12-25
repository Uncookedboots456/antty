package dev.antty.sandbox

/**
 * 圣诞期间开会话时打印的红鼻子驯鹿头（[dev.antty.ui.SnowView.inSeason] 那些天）。
 * 每个字符格用上下两个半格方块画两个像素、24 位颜色，旁边一行彩色 emoji：顺便看得出终端的真彩色、方块字符、emoji 画得对不对。
 */
object Reindeer {
    /** 一个字符一个像素，`.` 是透明（露出终端背景） */
    private val PIXELS = listOf(
        "..A.........A..",
        "A.A.A.....A.A.A",
        "A.A.A.....A.A.A",
        ".AAA.......AAA.",
        "..AAA.....AAA..",
        "....AA...AA....",
        ".BB..BBBBB..BB.",
        "BIIBBBBBBBBBIIB",
        ".BBBBBBBBBBBBB.",
        "...BWEBBBWEB...",
        "...BEEBBBEEB...",
        "...BBLLLLLBB...",
        "...BLLRRRLLB...",
        "....LRHRRRL....",
        "....LLRRRLL....",
        ".....LLLLL.....",
    )
    private val COLORS = mapOf(
        'A' to "198;146;96", 'B' to "146;96;62", 'I' to "226;160;140", 'L' to "224;188;150",
        'W' to "255;255;255", 'E' to "30;22;20", 'R' to "240;50;60", 'H' to "255;170;170",
    )
    private const val GREETING = "Happy holidays 🦌🎄🎁"
    /** 问候写在第几行右边 */
    private const val GREETING_ROW = 5

    /** 每行一个字符串，ESC 写成 `\033`（给 printf 的格式串用，里面没有 `%` 和单引号）。 */
    fun lines(): List<String> = PIXELS.chunked(2).mapIndexed { row, (top, bottom) ->
        val sb = StringBuilder(" ")
        for (x in top.indices) {
            val t = COLORS[top[x]]
            val b = COLORS[bottom[x]]
            sb.append(when {
                t != null && b != null -> "\\033[38;2;$t;48;2;${b}m▀\\033[0m"
                t != null -> "\\033[38;2;${t}m▀\\033[0m"
                b != null -> "\\033[38;2;${b}m▄\\033[0m"
                else -> " "
            })
        }
        if (row == GREETING_ROW) sb.append("  ").append(GREETING)
        sb.toString()
    }
}
