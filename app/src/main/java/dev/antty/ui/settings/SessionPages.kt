package dev.antty.ui.settings

import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import dev.antty.sandbox.RootfsInstaller
import dev.antty.settings.Settings
import dev.antty.ui.Fonts
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp
import dev.antty.ui.rounded

/*
 * 键盘与输入、会话守护与自动化、环境与插件（界面 v1.0，画布「antty 界面重设计」05 / 09 / 环境与插件）。
 */

// ---------- 键盘与输入 ----------

internal fun SettingsActivity.buildKeyboard(body: LinearLayout) {
    val k = store.settings.value.keyboard

    // 功能键行：和主屏键盘的工具行一个样子（终端底色上一排键名），自定义还没做
    section(body, "功能键行", top = 12, trailing = soon("自定义还没做"))
    val keys = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(10), dp(6), dp(10))
        background = pressable(rounded(Palette.KEYBOARD_PANEL, 14f), 14f)
        contentDescription = "功能键行：ESC、CTRL、ALT、HOME、END、方向键。自定义还没做"
        tag = "card:功能键行"
        setOnClickListener { notYet("自定义功能键行") }
        for (label in listOf("ESC", "CTRL", "ALT", "HOME", "END")) {
            addView(text(label, 11f, Palette.KEY_TOOL_TEXT).apply {
                typeface = Fonts.keyboard(context)
                letterSpacing = 0.03f
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, lp(0, dp(40), 1f))
        }
        for (kind in listOf(Icon.Kind.CHEVRON_LEFT, Icon.Kind.CHEVRON_UP, Icon.Kind.CHEVRON_DOWN, Icon.Kind.CHEVRON_RIGHT)) {
            addView(ImageView(context).apply {
                setImageDrawable(Icon(kind, Palette.KEY_TOOL_TEXT, dp(18), strokeWidth = 2.2f))
                scaleType = ImageView.ScaleType.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, lp(0, dp(40), 1f))
        }
    }
    body.addView(keys, lp())

    section(body, "布局")
    val activeLayout = if (k.layout == Settings.KeyboardLayout.PHYSICAL) Settings.KeyboardLayout.PHYSICAL else Settings.KeyboardLayout.QWERTY
    fun kb(label: String, caption: String, kind: MiniPreview.Kb, v: Settings.KeyboardLayout, todo: Boolean) =
        OptCard(label, caption, !todo && activeLayout == v, { MiniPreview(it, MiniPreview.Look.Keyboard(kind)) }, todo) {
            updateSettings { it.copy(keyboard = it.keyboard.copy(layout = v)) }
        }
    optionCards(body, "键盘布局", listOf(
        kb("编程", "QWERTY", MiniPreview.Kb.QWERTY, Settings.KeyboardLayout.QWERTY, todo = false),
        kb("紧凑", "还没做", MiniPreview.Kb.COMPACT, Settings.KeyboardLayout.COMPACT, todo = true),
        kb("实体键盘", "功能键行", MiniPreview.Kb.PHYSICAL, Settings.KeyboardLayout.PHYSICAL, todo = false),
    ))

    section(body, "行为")
    group(body).let { g ->
        addRow(g, toggleRow("屏蔽系统输入法", null, k.blockSystemIme) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(blockSystemIme = on)) }
        })
        addRow(g, toggleRow("按键预览", null, k.keyPreview) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(keyPreview = on)) }
        })
        addRow(g, toggleRow("按键振动", null, k.haptics) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(haptics = on)) }
        })
        addRow(g, toggleRow("打开 App 时展开键盘", null, k.showOnStart) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(showOnStart = on)) }
        })
        // 只是说明，不能改：键名固定用自带的 Roboto Bold（Fonts.keyboard）
        addRow(g, row("键盘字体", value = "Roboto 粗体"))
    }

    section(body, "外置键盘")
    group(body).let { g ->
        addRow(g, toggleRow("自动切换实体键盘", null, k.autoPhysicalKeyboard) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(autoPhysicalKeyboard = on)) }
        })
        addRow(g, row("CapsLock 映射", value = capsLockLabel(k.capsLockAction)) { pickCapsLock(k.capsLockAction) })
        addRow(g, row("Meta / Win 键", value = metaKeyLabel(k.metaKeyMode)) { pickMetaKey(k.metaKeyMode) })
        addRow(g, toggleRow("右 Alt 作 AltGr", null, k.rightAltAsAltGr) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(rightAltAsAltGr = on)) }
        })
        addRow(g, toggleRow("返回键映射为 Esc", null, k.backAsEscape) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(backAsEscape = on)) }
        })
        addRow(g, toggleRow("平板快捷键", null, k.appShortcuts) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(appShortcuts = on)) }
        })
    }

    section(body, "文字层 · librime")
    group(body).let { g ->
        addRow(g, row("输入方案", todo = true))
        addRow(g, row("候选词位置", todo = true))
        addRow(g, row("剪贴板预览", todo = true))
    }
    note(body, "中文暂时用主屏的「插一句」。")
}

private fun capsLockLabel(a: Settings.CapsLockAction): String = when (a) {
    Settings.CapsLockAction.NONE -> "保持不变"
    Settings.CapsLockAction.CTRL -> "Ctrl"
    Settings.CapsLockAction.ESC -> "Esc"
}

private fun metaKeyLabel(m: Settings.MetaKeyMode): String = when (m) {
    Settings.MetaKeyMode.SUPER -> "透传 Super"
    Settings.MetaKeyMode.ALT -> "映射为 Alt"
    Settings.MetaKeyMode.IGNORE -> "忽略"
}

private fun SettingsActivity.pickCapsLock(current: Settings.CapsLockAction) {
    val choices = listOf(Settings.CapsLockAction.NONE, Settings.CapsLockAction.CTRL, Settings.CapsLockAction.ESC)
    choose("CapsLock 映射", null, choices.map(::capsLockLabel), choices.indexOf(current)) { i ->
        updateSettings { it.copy(keyboard = it.keyboard.copy(capsLockAction = choices[i])) }
    }
}

private fun SettingsActivity.pickMetaKey(current: Settings.MetaKeyMode) {
    val choices = listOf(Settings.MetaKeyMode.SUPER, Settings.MetaKeyMode.ALT, Settings.MetaKeyMode.IGNORE)
    choose("Meta / Win 键", null, choices.map(::metaKeyLabel), choices.indexOf(current)) { i ->
        updateSettings { it.copy(keyboard = it.keyboard.copy(metaKeyMode = choices[i])) }
    }
}

// ---------- 会话守护 ----------

/** 环境里现在真有的命令（照 antty.c 的用法说明），和设计稿里还没做的。 */
private class Cli(val command: String, val desc: String, val todo: Boolean = false)

/** 会话守护页里 CLI 那一节标题的 tag：首页「自动化与 CLI」进来时滚到这里。 */
internal const val CLI_ANCHOR = "section:cli"

private val CLI = listOf(
    Cli("antty info", "环境和桥接状态"),
    Cli("su -c 'id'", "以 root 执行，要批准"),
    Cli("antty wait 12", "取审批结果"),
    Cli("antty adb …", "", todo = true),
    Cli("run · split · capture · events", "", todo = true),
)

/** 退出码：代码和含义（固定，见 BridgeProtocol）。 */
private val EXIT_CODES = listOf(
    "75" to "待批准",
    "77" to "被拒绝或超时",
    "69" to "桥接不可用",
    "64" to "用法错误",
    "其他" to "命令自己的退出码",
)

internal fun SettingsActivity.buildDaemon(body: LinearLayout) {
    val keep = store.settings.value.session.keepRunning
    val n = manager.count.value

    // 状态：有会话在跑时图标是强调色（运行中）
    group(body, top = 4).let { g ->
        addRow(g, row(
            if (n > 0) "$n 个会话运行中" else "没有会话在运行",
            icon = Icon.Kind.DAEMON,
            iconTone = if (n > 0) Tone.ACCENT else Tone.NEUTRAL,
            titleWeight = 600,
            trailing = soon("管理还没做"),
            minHeightDp = 72,
            key = "card:会话管理",
        ) { notYet("会话管理") })
    }

    section(body, "保持与恢复")
    group(body).let { g ->
        addRow(g, toggleRow("关闭界面后继续运行", null, keep) { on ->
            updateSettings { it.copy(session = it.session.copy(keepRunning = on)) }
        })
        addRow(g, row("重启后恢复会话", todo = true))
        addRow(g, row("恢复 Agent 对话", todo = true))
    }

    section(body, "共享")
    group(body).let { g ->
        addRow(g, row("从电脑浏览器接入", todo = true))
    }

    section(body, "自动化与 CLI", anchor = CLI_ANCHOR)
    group(body).let { g ->
        CLI.forEach { c -> addRow(g, row(c.command, c.desc.ifEmpty { null }, titleMono = true, todo = c.todo, key = "cli:${c.command}")) }
    }

    section(body, "退出码")
    group(body).let { g ->
        EXIT_CODES.forEach { (code, meaning) ->
            addRow(g, row(meaning, minHeightDp = 48, key = "exit:$code").apply {
                addView(text(code, 14f, Palette.TEXT, mono = true, weight = 500), 0, lp(dp(52), WRAP))
                ((getChildAt(1) as LinearLayout).getChildAt(0) as android.widget.TextView).apply {
                    textSize = 14f
                    setTextColor(Palette.TEXT_DIM)
                }
                contentDescription = "退出码 $code：$meaning"
            })
        }
    }
}

// ---------- 环境与插件 ----------

internal fun SettingsActivity.buildEnv(body: LinearLayout) {
    section(body, "内置环境", top = 12)
    group(body).let { g ->
        val dirs = manager.dirs
        val status = when {
            !dirs.nativeReady() -> tag("不支持此设备", Tone.DANGER)
            RootfsInstaller(dirs).isInstalled() -> tag("已安装", Tone.ACCENT)
            else -> tag("未安装")
        }
        addRow(g, row("${RootfsInstaller.DISTRO_NAME} 13 · trixie", "${RootfsInstaller.BUNDLED_VERSION} · proot",
            icon = Icon.Kind.LAYERS, iconTone = Tone.ACCENT, titleWeight = 600, trailing = status, minHeightDp = 72))
        addRow(g, row("检查与修复", icon = Icon.Kind.PULSE, trailing = repairStatusTag(), key = "row:环境检查与修复") { push(Screen.REPAIR) })
        addRow(g, row("SSH", icon = Icon.Kind.KEY, todo = true))
    }

    section(body, "插件")
    group(body).let { g ->
        addRow(g, row("Android Shell", icon = Icon.Kind.PROMPT, todo = true))
        addRow(g, row("虚拟机（AVF）", icon = Icon.Kind.CUBE, todo = true))
    }
}
