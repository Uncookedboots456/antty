package dev.antty.ui.settings

import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.sandbox.RootfsInstaller
import dev.antty.ui.Fonts
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp
import dev.antty.ui.rounded

/*
 * 键盘与输入（画布 05，2026-12-08 打磨稿）、会话守护与自动化（画布 09）、环境与插件。
 */

// ---------- 键盘与输入 ----------

/** 内置键盘的功能键行，和 AnttyKeyboard.FUNCTION_ROW 一致（自定义还没做，这里只读展示）。 */
private val FUNCTION_KEYS = listOf(listOf("ESC", "CTRL", "ALT", "HOME", "END"), listOf("←", "↑", "↓", "→"))

internal fun SettingsActivity.buildKeyboard(body: LinearLayout) {
    val k = store.settings.value.keyboard

    section(body, "键盘层 · 功能键行（自定义还没做）")
    val keys = column().apply {
        background = rounded(Palette.BAR, 10f, Palette.OUTLINE, dashed = true)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        contentDescription = "功能键行：" + FUNCTION_KEYS.flatten().joinToString("、") + "。自定义还没做"
        setOnClickListener { notYet("自定义功能键行") }
    }
    FUNCTION_KEYS.forEachIndexed { r, line ->
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        line.forEachIndexed { i, label ->
            row.addView(keyCap(label), lp(0, dp(40 + KEY_SHADOW_DP), 1f, start = if (i > 0) dp(6) else 0))
        }
        // 第二行键少，用空位补齐，键宽和第一行一样
        repeat(FUNCTION_KEYS[0].size - line.size) { row.addView(View(this), lp(0, dp(40 + KEY_SHADOW_DP), 1f, start = dp(6))) }
        // 键帽下面 2dp 的阴影算在键里，行距相应减掉，看上去还是 6
        keys.addView(row, lp(top = if (r > 0) dp(6 - KEY_SHADOW_DP) else 0))
    }
    body.addView(keys, lp())
    note(body, "拖动排序、长按设置副功能以后再做。")

    section(body, "键盘层 · 布局")
    fun kb(label: String, caption: String, kind: MiniPreview.Kb, todo: Boolean) =
        OptCard(label, caption, !todo, { MiniPreview(it, MiniPreview.Look.Keyboard(kind)) }, todo)
    optionCards(body, "键盘布局", listOf(
        kb("编程", "QWERTY", MiniPreview.Kb.QWERTY, todo = false),
        kb("紧凑", "还没做", MiniPreview.Kb.COMPACT, todo = true),
        kb("实体键盘", "映射 · 还没做", MiniPreview.Kb.PHYSICAL, todo = true),
    ), top = 0, showLabel = false)

    section(body, "键盘层 · 行为")
    group(body).let { g ->
        addRow(g, toggleRow("屏蔽系统输入法", "聚焦终端时不弹系统键盘；关掉后点终端会弹出系统输入法", k.blockSystemIme) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(blockSystemIme = on)) }
        })
        addRow(g, toggleRow("按键预览", "按下时在键上方弹出强调色气泡", k.keyPreview) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(keyPreview = on)) }
        })
        // 只是说明，不能改：键名固定用自带的 Roboto Bold（Fonts.keyboard）
        addRow(g, row("键盘字体", "固定无衬线粗体大写，不跟随终端字体和字号", value = "Roboto Bold"))
        addRow(g, toggleRow("按键振动", "内置键盘按下时轻微振动", k.haptics) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(haptics = on)) }
        })
        addRow(g, toggleRow("打开 App 时展开键盘", "默认收起，输出区占满", k.showOnStart) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(showOnStart = on)) }
        })
    }

    section(body, "文字层（librime）")
    group(body).let { g ->
        addRow(g, row("输入方案", "词库 · 模糊音 · 导入方案文件", todo = true))
        addRow(g, row("候选词位置", "浮在光标旁，不写入终端", value = "光标旁", todo = true))
        addRow(g, row("剪贴板预览", "粘贴前预览多行内容（语音交给外置输入法）", todo = true))
    }
    note(body, "中文输入现在可以先用主屏的「插一句」（借用系统输入法）。")
}

/** 键帽下沿的阴影高度（设计稿 box-shadow: 0 2px 0）。 */
private const val KEY_SHADOW_DP = 2

/**
 * 只读展示用的键帽，和主屏内置键盘一个样子（打磨稿 01b，参考 xime）：
 * KEY_CAP 色块、圆角 8、下沿 2dp 的 KEY_SHADOW，键名用 Roboto Bold 大写、KEY_TEXT。
 */
private fun SettingsActivity.keyCap(label: String): TextView = TextView(this).apply {
    text = label
    textSize = 12f
    setTextColor(Palette.KEY_TEXT)
    typeface = Fonts.keyboard(context)
    isAllCaps = true
    gravity = Gravity.CENTER
    maxLines = 1
    background = LayerDrawable(arrayOf(rounded(Palette.KEY_SHADOW, 8f), rounded(Palette.KEY_CAP, 8f))).apply {
        setLayerInset(0, 0, dp(KEY_SHADOW_DP), 0, 0)
        setLayerInset(1, 0, 0, 0, dp(KEY_SHADOW_DP))
    }
    // 字放在键帽正中，不算阴影
    setPadding(0, 0, 0, dp(KEY_SHADOW_DP))
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

// ---------- 会话守护 ----------

/** 环境里现在真有的命令（照 antty.c 的用法说明），和设计稿里还没做的。 */
private class Cli(val command: String, val desc: String, val todo: Boolean = false)

/** 会话守护页里 CLI 那一节标题的 tag：首页「自动化与 CLI」进来时滚到这里。 */
internal const val CLI_ANCHOR = "section:cli"

private val CLI = listOf(
    Cli("antty info", "查看环境和桥接状态"),
    Cli("su -c 'id'", "以 root 执行（转给 antty su），要你批准"),
    Cli("antty wait 12", "等审批结果（12 是被拦下时给的编号）"),
    Cli("antty adb devices", "通过 adb 桥接执行（adb 桥接还没实现）"),
    Cli("antty run \"npm test\"", "开新会话跑命令", todo = true),
    Cli("antty split --env ssh <主机>", "分屏开一个 SSH 会话", todo = true),
    Cli("antty capture 2 > out.txt", "读会话 2 的输出", todo = true),
    Cli("antty events --filter exit", "监听会话事件", todo = true),
)

internal fun SettingsActivity.buildDaemon(body: LinearLayout) {
    val keep = store.settings.value.session.keepRunning
    val n = manager.count.value

    // 状态卡（强调色描边）
    val card = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = if (keep) rounded(Palette.ACCENT_SOFT, 12f, Palette.ACCENT_FG) else rounded(Palette.BAR, 12f, Palette.OUTLINE)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        minimumHeight = dp(56)
        addView(View(context).apply {
            background = rounded(if (n > 0) Palette.ACCENT_FG else Palette.TEXT_DIM, 5f)
        }, lp(dp(10), dp(10), end = dp(12)))
        val texts = column()
        texts.addView(text(if (n > 0) "守护进程运行中" else "没有会话在运行", 14f, Palette.TEXT, bold = true))
        texts.addView(text("$n 个会话 · " + if (keep) "关掉界面也不会停" else "关闭界面时会结束所有会话", 13f, Palette.TEXT_DIM), lp(top = dp(2)))
        addView(texts, lp(0, WRAP, 1f))
        addView(text("管理", 13f, Palette.TEXT_DIM), lp(WRAP, WRAP, end = dp(6)))
        addView(todoTag())
        background = pressable(background, 12f)
        tag = "card:会话管理"
        setOnClickListener { notYet("会话管理") }
    }
    body.addView(card, lp(top = dp(12)))

    section(body, "保持与恢复")
    group(body).let { g ->
        addRow(g, toggleRow("关闭界面后继续运行", "shell 和 Agent 都留在后台", keep) { on ->
            updateSettings { it.copy(session = it.session.copy(keepRunning = on)) }
        })
        addRow(g, row("重启后恢复会话", "回到原目录，保留回滚内容", todo = true))
        addRow(g, row("恢复 Agent 对话", "Agent 从中断处继续", todo = true))
    }

    section(body, "共享会话")
    group(body).let { g ->
        addRow(g, row("从电脑浏览器接入", "局域网 / Tailscale · 令牌验证", todo = true))
    }

    section(body, "自动化与 CLI（Linux 环境内可用）", anchor = CLI_ANCHOR)
    val code = column().apply {
        background = rounded(Palette.CODE_BG, 12f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }
    CLI.forEachIndexed { i, c ->
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text("$ ${c.command}", 12f, if (c.todo) Palette.TEXT_DIM else Palette.PROMPT, mono = true), lp(0, WRAP, 1f))
            if (c.todo) {
                addView(todoTag(), lp(WRAP, WRAP, start = dp(6)))
                // 可点的行要够 44dp 高
                minimumHeight = dp(44)
                tag = "cli:${c.command}"
                contentDescription = "${c.command}，还没做"
                background = pressable(null, 6f)
                setOnClickListener { notYet(c.command.split(' ').take(2).joinToString(" ")) }
            }
        }
        code.addView(line, lp(top = if (i > 0) dp(8) else 0))
        code.addView(text(c.desc, 11f, Palette.TEXT_DIM), lp(top = dp(1)))
    }
    body.addView(code, lp())
    note(body, "退出码固定：75 待批准，77 被拒绝或超时，69 不可用，64 用法错误。人在终端里敲时会等你批准；" +
        "Agent 和脚本调用时立即返回「待批准」，之后用 antty wait 取结果。环境说明见 ~/AGENTS.md。")
    note(body, "以后加上 run / split / capture / events，Agent 就能开新会话、读输出、监听事件，界面会同步更新。", top = 4)
}

// ---------- 环境与插件 ----------

internal fun SettingsActivity.buildEnv(body: LinearLayout) {
    note(body, "内置只有两种环境：Linux 和 SSH。Android Shell、虚拟机等以后做成插件。", top = 12)

    section(body, "内置环境")
    group(body).let { g ->
        val dirs = manager.dirs
        val status = when {
            !dirs.nativeReady() -> tag("不支持此设备", Palette.DANGER, Palette.DANGER)
            RootfsInstaller(dirs).isInstalled() -> tag("已安装", Palette.ACCENT_FG, Palette.ACCENT_FG)
            else -> tag("未安装", Palette.TEXT_DIM)
        }
        addRow(g, row("Linux · ${RootfsInstaller.DISTRO_NAME} 13", "${RootfsInstaller.BUNDLED_VERSION} · proot · 随 App 离线安装", icon = Icon.Kind.LAYERS, trailing = status))
        addRow(g, row("SSH", "连接远程主机", icon = Icon.Kind.KEY, todo = true))
    }
    note(body, "Debian 13（trixie）：glibc 和标准路径，用 apt 装包，Agent 自带的预编译工具能直接用。" +
        "环境里的 root 是 proot 的假 root，进程仍是 App 的身份。")

    section(body, "插件")
    group(body).let { g ->
        addRow(g, row("Android Shell", "以 shell 身份执行（要先有 adb 桥接）", icon = Icon.Kind.PROMPT, todo = true))
        addRow(g, row("虚拟机（AVF）", "只做插件，不做地基", icon = Icon.Kind.DAEMON, todo = true))
    }
}
