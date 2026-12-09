package dev.antty.ui

/**
 * 主题（设计稿 04 外观 + 「配色 v0.4」便签）。纯 Kotlin，有单元测试。
 *
 * 每个主题同时覆盖界面和终端：终端 16 色、背景、前景、光标都由主题给出（用户还可以逐项覆盖）。
 * - Tokyo Night 四个变体（默认 night），终端色用各变体原版。
 * - 参考 Tern：它的材质系列 Titanium / Graphite / Obsidian / Onyx / Mahogany，以及浅色的 Light / Alabaster / Birch。
 *   色值取自 Tern 使用的 oh-my-pi 主题库（MIT，见 NOTICE）的 packages/tui/src/theme/data，界面色按同一规则推出来。
 * 主题选择器按深浅两组排（参考 Tern）。
 * 全应用只有一个强调色：默认自定义（出厂 Miku #39C5BB），也可以跟随主题（[accent]）。光标不跟强调色，用主题自己的 [cursor]。
 * 内置键盘（打磨稿 01b，参考 xime）的键帽颜色见 [KeyColors]，由 [Themes.keyColors] 从主题推出来。
 */
data class Theme(
    val id: String,
    val name: String,
    val dark: Boolean,
    /** 页面底色、顶栏 / 卡片、分隔线。 */
    val screen: Int,
    val bar: Int,
    val barBorder: Int,
    /** 设置页里分组之间的细线（设计稿里的 #292e42）。 */
    val divider: Int,
    val text: Int,
    val textDim: Int,
    /** 控件描边（输入框、次要按钮、键帽）。 */
    val outline: Int,
    val terminalBg: Int,
    val terminalFg: Int,
    val keySpecial: Int,
    val keyPressed: Int,
    /** 主题自己的强调色，强调色选「跟随主题」时用。 */
    val accent: Int,
    val danger: Int,
    val prompt: Int,
    /** 终端 16 色。 */
    val ansi: IntArray,
    /** 终端光标颜色（2026-12-06 用户定：光标不强制用 Miku，跟主题走）。 */
    val cursor: Int = terminalFg,
) {
    override fun equals(other: Any?) = other is Theme && other.id == id
    override fun hashCode() = id.hashCode()
}

/**
 * 内置键盘的颜色（打磨稿 01b）。键盘底就是终端底色（[Theme.terminalBg]）。
 * night 用设计稿给的值（[Themes.NIGHT_KEYS]），其他主题由 [Themes.keyColors] 推出。
 * 功能键（⇧ ⌫ ⇥ ↵）是强调色实底，它的阴影和上面的字跟着强调色走，在 Palette 里算。
 */
data class KeyColors(
    /** 字母、数字键的色块。 */
    val cap: Int,
    /** 符号行（比字母键稍暗）。 */
    val symbol: Int,
    /** 键帽下沿 2dp 的阴影。 */
    val shadow: Int,
    /** 键上的字。 */
    val text: Int,
    /** 提示字（「空格」）。 */
    val hint: Int,
    /** 工具行（ESC CTRL ALT HOME END 方向键）的字，工具行没有色块。 */
    val toolText: Int,
)

object Themes {
    /** Miku，默认强调色（设计稿 v0.4）。 */
    const val MIKU = 0xFF39C5BB.toInt()

    private fun c(rgb: Long) = (0xFF000000 or rgb).toInt()

    val NIGHT = Theme(
        id = "night", name = "Tokyo Night", dark = true,
        screen = c(0x1A1B26), bar = c(0x24283B), barBorder = c(0x3B4261), divider = c(0x292E42),
        text = c(0xC0CAF5), textDim = c(0x9AA5CE), outline = c(0x414868),
        terminalBg = c(0x16161E), terminalFg = c(0xC0CAF5),
        keySpecial = c(0x2F3549), keyPressed = c(0x414868),
        accent = c(0x7AA2F7), danger = c(0xF7768E), prompt = c(0x7AA2F7), cursor = c(0xC0CAF5),
        ansi = longArrayOf(
            0x15161E, 0xF7768E, 0x9ECE6A, 0xE0AF68, 0x7AA2F7, 0xBB9AF7, 0x7DCFFF, 0xA9B1D6,
            0x414868, 0xF7768E, 0x9ECE6A, 0xE0AF68, 0x7AA2F7, 0xBB9AF7, 0x7DCFFF, 0xC0CAF5,
        ).map(::c).toIntArray(),
    )

    val STORM = Theme(
        id = "storm", name = "Tokyo Night Storm", dark = true,
        screen = c(0x24283B), bar = c(0x2A2F45), barBorder = c(0x414868), divider = c(0x30354C),
        text = c(0xC0CAF5), textDim = c(0x9AA5CE), outline = c(0x545C7E),
        terminalBg = c(0x1F2335), terminalFg = c(0xC0CAF5),
        keySpecial = c(0x353B54), keyPressed = c(0x545C7E),
        accent = c(0x7AA2F7), danger = c(0xF7768E), prompt = c(0x7AA2F7), cursor = c(0xC0CAF5),
        ansi = longArrayOf(
            0x1D202F, 0xF7768E, 0x9ECE6A, 0xE0AF68, 0x7AA2F7, 0xBB9AF7, 0x7DCFFF, 0xA9B1D6,
            0x414868, 0xF7768E, 0x9ECE6A, 0xE0AF68, 0x7AA2F7, 0xBB9AF7, 0x7DCFFF, 0xC0CAF5,
        ).map(::c).toIntArray(),
    )

    val MOON = Theme(
        id = "moon", name = "Tokyo Night Moon", dark = true,
        screen = c(0x222436), bar = c(0x2F334D), barBorder = c(0x444A73), divider = c(0x2A2D43),
        text = c(0xC8D3F5), textDim = c(0x9AA3CC), outline = c(0x545C8C),
        terminalBg = c(0x1E2030), terminalFg = c(0xC8D3F5),
        keySpecial = c(0x363A58), keyPressed = c(0x545C8C),
        accent = c(0x82AAFF), danger = c(0xFF757F), prompt = c(0x82AAFF), cursor = c(0xC8D3F5),
        ansi = longArrayOf(
            0x1B1D2B, 0xFF757F, 0xC3E88D, 0xFFC777, 0x82AAFF, 0xC099FF, 0x86E1FC, 0x828BB8,
            0x444A73, 0xFF757F, 0xC3E88D, 0xFFC777, 0x82AAFF, 0xC099FF, 0x86E1FC, 0xC8D3F5,
        ).map(::c).toIntArray(),
    )

    val DAY = Theme(
        id = "day", name = "Tokyo Night Day", dark = false,
        // 浅色底上文字要够深：正文、次要文字、危险色在 screen 和 bar 上都 ≥ 4.5:1（ThemeTest 里有断言）
        screen = c(0xE1E2E7), bar = c(0xE9E9ED), barBorder = c(0xA8AECB), divider = c(0xD0D5E3),
        text = c(0x2E5AAE), textDim = c(0x404C80), outline = c(0x9AA1C4),
        terminalBg = c(0xE9E9ED), terminalFg = c(0x3760BF),
        keySpecial = c(0xD0D5E3), keyPressed = c(0xA8AECB),
        accent = c(0x2E7DE9), danger = c(0xB31D48), prompt = c(0x2E7DE9), cursor = c(0x3760BF),
        ansi = longArrayOf(
            0xE9E9ED, 0xF52A65, 0x587539, 0x8C6C3E, 0x2E7DE9, 0x9854F1, 0x007197, 0x6172B0,
            0xA1A6C5, 0xF52A65, 0x587539, 0x8C6C3E, 0x2E7DE9, 0x9854F1, 0x007197, 0x3760BF,
        ).map(::c).toIntArray(),
    )

    /**
     * 由 oh-my-pi 主题的终端色推出一整套界面色：页面用 chrome、面板用 widget、终端用 background；
     * 分隔线、描边、键帽按前景往面板上混；正文、次要文字、危险色不够 4.5:1 时自动加深 / 提亮。
     */
    private fun omp(
        id: String, name: String, dark: Boolean,
        bg: Long, fg: Long, chrome: Long, widget: Long,
        accent: Long, muted: Long, error: Long, ansi: LongArray,
    ): Theme {
        val screen = c(chrome); val bar = c(widget); val text0 = c(fg)
        val surfaces = listOf(screen, bar)
        fun fix(x: Int) = readable(x, surfaces, 4.5, dark)
        val ansiInts = ansi.map(::c).toIntArray()
        return Theme(
            id = id, name = name, dark = dark,
            screen = screen, bar = bar,
            barBorder = blend(bar, text0, 0.16f), divider = blend(bar, text0, 0.07f),
            text = fix(text0), textDim = fix(c(muted)), outline = blend(bar, text0, 0.24f),
            terminalBg = c(bg), terminalFg = text0,
            keySpecial = blend(bar, text0, 0.09f), keyPressed = blend(bar, text0, 0.24f),
            accent = c(accent), danger = fix(c(error)), prompt = ansiInts[4],
            ansi = ansiInts, cursor = c(accent),
        )
    }

    val TITANIUM = omp(
        "titanium", "Titanium", true, 0x151820, 0xE8ECF4, 0x0F1216, 0x1C2029, 0x00B4FF, 0x9CA3B0, 0xFF5963,
        longArrayOf(0x3B424D, 0xFF5963, 0x00FF88, 0xF0C040, 0x00B4FF, 0xD06FED, 0x13D1CD, 0xC3C9D3,
            0x8D94A3, 0xFF7B86, 0x6BFFB0, 0xFDDB72, 0x6EC9FF, 0xE69DFC, 0x75EFEA, 0xF7F9FC),
    )
    val GRAPHITE = omp(
        "graphite", "Graphite", true, 0x1C1E22, 0xE8EAED, 0x18191C, 0x22242A, 0xF0D050, 0xA9AFC0, 0xF0777A,
        longArrayOf(0x404550, 0xF0777A, 0x77C77E, 0xF0D050, 0x82ACF0, 0xC893DE, 0x5ECAD6, 0xC4C8D0,
            0x979DAE, 0xFFA5A4, 0x99E39E, 0xFCEA7F, 0x96C0FE, 0xDFAFF2, 0x7DE8F3, 0xF4F4F6),
    )
    val OBSIDIAN = omp(
        "obsidian", "Obsidian", true, 0x0C0B0A, 0xE8E8EC, 0x070706, 0x1A1816, 0x9D7AFF, 0xA5A099, 0xFF5570,
        longArrayOf(0x4A4642, 0xFF5570, 0x52E8A0, 0xFFC942, 0x68A5FF, 0x9D7AFF, 0x43DBEA, 0xB8B4AF,
            0x8F8A80, 0xFE8E98, 0x93F7C3, 0xFFE294, 0x95C0FF, 0xB599FF, 0x87F2FE, 0xF5F5F7),
    )
    val ONYX = omp(
        "onyx", "Onyx", true, 0x0F0F14, 0xF0EBE4, 0x0A0A0E, 0x1A1A22, 0xD4A853, 0xB8B3AA, 0xE66E6F,
        longArrayOf(0x4C4C55, 0xE66E6F, 0x6FB37F, 0xD4A853, 0x6DA9E7, 0xD381C2, 0x4FC5CB, 0xB8B3AA,
            0x918E86, 0xFF9A9A, 0x89DA9B, 0xF7CF73, 0x89C3FF, 0xEAA3DA, 0x68E4E8, 0xFAF7F2),
    )
    val MAHOGANY = omp(
        "mahogany", "Mahogany", true, 0x181210, 0xECE4D8, 0x120D0B, 0x1F1914, 0xD9AD4C, 0xB8B0A6, 0xEA617A,
        longArrayOf(0x3A302A, 0xEA617A, 0x7EBA71, 0xD9AD4C, 0x6DA9E7, 0xD283BB, 0x54C2BE, 0xB8B0A6,
            0x989289, 0xFF8795, 0xA0DA8D, 0xF8D376, 0x8CC3FC, 0xECA2D6, 0x77E3DE, 0xECE4D8),
    )
    val LIGHT = omp(
        "light", "Light", false, 0xF8F8F8, 0x3B3B3B, 0xF8F8F8, 0xFFFFFF, 0x436868, 0x676767, 0xA24E4E,
        longArrayOf(0x000000, 0xB8161F, 0x006C02, 0x5E6000, 0x0451A5, 0xBC05BC, 0x00647D, 0x555555,
            0x666666, 0xD12A32, 0x008002, 0x6F7200, 0x136EC7, 0xA844A9, 0x007891, 0xA5A5A5),
    )
    val ALABASTER = omp(
        "alabaster", "Alabaster", false, 0xFDFCFB, 0x1A1C20, 0xF0F0F4, 0xFFFFFF, 0x505860, 0x575D6D, 0x704040,
        longArrayOf(0x1A1C20, 0x8A3C3C, 0x405840, 0x735F17, 0x3A5878, 0x6A4A70, 0x2F6670, 0x909098,
            0x505860, 0xA85050, 0x587A58, 0x887121, 0x50709A, 0x86608C, 0x457B83, 0xC8C8CE),
    )
    val BIRCH = omp(
        "birch", "Birch", false, 0xF9F7F1, 0x3A3832, 0xF2EFE7, 0xFEFDFB, 0x47653F, 0x605B51, 0xAD5047,
        longArrayOf(0x282820, 0x9D4138, 0x47653F, 0x765A00, 0x3F6181, 0x7D5070, 0x296668, 0x9A958A,
            0x505048, 0xAF554C, 0x59784F, 0x886C19, 0x507395, 0x916183, 0x39797B, 0xC8C4B8),
    )

    /** 主题选择器的顺序：深色一组在前，浅色一组在后（设置页按 [Theme.dark] 分组）。 */
    val ALL: List<Theme> = listOf(
        NIGHT, STORM, MOON, TITANIUM, GRAPHITE, OBSIDIAN, ONYX, MAHOGANY,
        DAY, LIGHT, ALABASTER, BIRCH,
    )

    fun byId(id: String): Theme = ALL.firstOrNull { it.id == id } ?: NIGHT

    /** 打磨稿 01b 键盘便签的值（night）。 */
    val NIGHT_KEYS = KeyColors(
        cap = c(0x2A2E42), symbol = c(0x222536), shadow = c(0x0B0B10),
        text = c(0xE1E6FA), hint = c(0x8C95BE), toolText = c(0x9AA5CE),
    )

    /** 「+」长按展开的选单底色在 night 上的值（打磨稿 01f）。 */
    const val NIGHT_MENU_BG = 0xFF262B40.toInt()

    /**
     * 内置键盘的颜色。night 照设计稿；其他主题照同一个思路推：
     * - 深色：键帽是终端底往正文色里混一点（符号行混得更少），阴影是终端底压暗一半，
     *   键上的字比正文更亮，提示字是次要文字往键帽里收一点，工具行的字就是次要文字。
     * - 浅色：键帽比终端底更白（底本来就近白时靠阴影分开），符号行比底稍暗，阴影是底往正文里混。
     * 键上的字在键帽和符号键上都 ≥ 4.5:1，提示字和工具行的字 ≥ 3:1（ThemeTest 里有断言）。
     */
    fun keyColors(t: Theme): KeyColors {
        if (t == NIGHT) return NIGHT_KEYS
        val bg = t.terminalBg
        return if (t.dark) {
            val cap = blend(bg, t.text, 0.12f)
            val symbol = blend(bg, t.text, 0.07f)
            KeyColors(
                cap = cap, symbol = symbol,
                shadow = blend(bg, 0xFF000000.toInt(), 0.5f),
                text = readable(blend(t.text, 0xFFFFFFFF.toInt(), 0.5f), listOf(cap, symbol), 4.5, dark = true),
                hint = readable(blend(t.textDim, cap, 0.1f), listOf(cap, symbol), 3.0, dark = true),
                toolText = readable(t.textDim, listOf(bg), 3.0, dark = true),
            )
        } else {
            val cap = blend(bg, 0xFFFFFFFF.toInt(), 0.8f)
            val symbol = blend(bg, t.text, 0.07f)
            KeyColors(
                cap = cap, symbol = symbol,
                shadow = blend(bg, t.text, 0.25f),
                text = readable(t.text, listOf(cap, symbol), 4.5, dark = false),
                hint = readable(t.textDim, listOf(cap, symbol), 3.0, dark = false),
                toolText = readable(t.textDim, listOf(bg), 3.0, dark = false),
            )
        }
    }

    /** 「+」长按展开的选单底色：面板色往正文里混一点，浮在顶栏上能分出来。 */
    fun menuBg(t: Theme): Int = if (t == NIGHT) NIGHT_MENU_BG else blend(t.bar, t.text, if (t.dark) 0.03f else 0.05f)

    /** 两个颜色按 [t]（0..1，[b] 的比例）混合，结果不透明。 */
    fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int) = (((a shr shift) and 0xFF) * (1 - t) + ((b shr shift) and 0xFF) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** WCAG 对比度（1..21）。 */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a); val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** 把 [c] 往黑色（深底时往白色）一点点混，直到在所有 [backgrounds] 上的对比度都 ≥ [min]。 */
    fun readable(c: Int, backgrounds: List<Int>, min: Double, dark: Boolean): Int {
        val toward = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        var t = 0f
        var out = c
        while (t <= 1f && backgrounds.any { contrast(out, it) < min }) {
            t += 0.05f
            out = blend(c, toward, t.coerceAtMost(1f))
        }
        return out
    }

    /** 相对亮度（WCAG），用来决定主按钮上的字用深色还是浅色。 */
    fun luminance(c: Int): Double {
        fun lin(v: Int): Double { val s = v / 255.0; return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4) }
        return 0.2126 * lin((c shr 16) and 0xFF) + 0.7152 * lin((c shr 8) and 0xFF) + 0.0722 * lin(c and 0xFF)
    }
}
