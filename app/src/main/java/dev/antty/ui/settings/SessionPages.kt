package dev.antty.ui.settings

import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import dev.antty.R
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
    section(body, getString(R.string.session_fnrow), top = 12, trailing = soon(getString(R.string.session_customize_soon)))
    val keys = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6), dp(10), dp(6), dp(10))
        background = pressable(rounded(Palette.KEYBOARD_PANEL, 14f), 14f)
        contentDescription = getString(R.string.session_fnrow_desc)
        tag = "card:fn_row"
        setOnClickListener { notYet(getString(R.string.session_customize_fnrow)) }
        for (label in listOf("ESC", "CTRL", "ALT", "HOME", "END")) {
            addView(text(label, 11f, Palette.KEY_TOOL_TEXT).apply {
                typeface = Fonts.keyboard(context)
                letterSpacing = 0.03f
                gravity = Gravity.CENTER
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(8, 11, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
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

    section(body, getString(R.string.session_layout))
    val activeLayout = if (k.layout == Settings.KeyboardLayout.PHYSICAL) Settings.KeyboardLayout.PHYSICAL else Settings.KeyboardLayout.QWERTY
    fun kb(label: String, caption: String, kind: MiniPreview.Kb, v: Settings.KeyboardLayout, todo: Boolean) =
        OptCard(label, caption, !todo && activeLayout == v, { MiniPreview(it, MiniPreview.Look.Keyboard(kind)) }, todo) {
            updateSettings { it.copy(keyboard = it.keyboard.copy(layout = v)) }
        }
    optionCards(body, getString(R.string.session_layout_title), listOf(
        kb(getString(R.string.session_layout_coding), "QWERTY", MiniPreview.Kb.QWERTY, Settings.KeyboardLayout.QWERTY, todo = false),
        kb(getString(R.string.session_layout_compact), getString(R.string.common_not_yet), MiniPreview.Kb.COMPACT, Settings.KeyboardLayout.COMPACT, todo = true),
        kb(getString(R.string.session_layout_physical), getString(R.string.session_fnrow), MiniPreview.Kb.PHYSICAL, Settings.KeyboardLayout.PHYSICAL, todo = false),
    ))

    // 「输入法」按钮：内置键盘展开时浮在终端右下角，点它换系统输入法（2026-12-21 用户要求可调）
    section(body, getString(R.string.session_ime_button))
    val ib = k.imeButton
    fun setIme(f: (Settings.ImeButton) -> Settings.ImeButton) =
        updateSettings { it.copy(keyboard = it.keyboard.copy(imeButton = f(it.keyboard.imeButton))) }
    val big = ImeButtonPreview(this, ib, fit = false)
    body.addView(big, lp(MATCH, dp(Settings.ImeButton.SIZE_MAX + 16)))
    fun card(label: Int, id: String, v: Settings.ImeButton, selected: Boolean) =
        OptCard(getString(label), "", selected, { ImeButtonPreview(it, v, fit = true) }, id = id) { setIme { v.copy(sizeDp = it.sizeDp, radius = it.radius) } }
    optionCards(body, getString(R.string.session_ime_icon), listOf(
        card(R.string.session_ime_icon_globe, "ime_globe", ib.copy(icon = Settings.ImeIcon.GLOBE), ib.icon == Settings.ImeIcon.GLOBE),
        card(R.string.session_ime_icon_keyboard, "ime_keyboard", ib.copy(icon = Settings.ImeIcon.KEYBOARD), ib.icon == Settings.ImeIcon.KEYBOARD),
    ), top = 8, showLabel = true, tagKey = "ime_icon")
    optionCards(body, getString(R.string.session_ime_color), listOf(
        card(R.string.session_ime_color_accent, "ime_accent", ib.copy(color = Settings.ImeColor.ACCENT), ib.color == Settings.ImeColor.ACCENT),
        card(R.string.session_ime_color_neutral, "ime_neutral", ib.copy(color = Settings.ImeColor.NEUTRAL), ib.color == Settings.ImeColor.NEUTRAL),
    ), top = 8, showLabel = true, tagKey = "ime_color")
    optionCards(body, getString(R.string.session_ime_corner), listOf(
        card(R.string.session_ime_corner_circular, "ime_circular", ib.copy(corner = Settings.CornerCurve.CIRCULAR), ib.corner == Settings.CornerCurve.CIRCULAR),
        card(R.string.session_ime_corner_smooth, "ime_smooth", ib.copy(corner = Settings.CornerCurve.SMOOTH), ib.corner == Settings.CornerCurve.SMOOTH),
    ), top = 8, showLabel = true, tagKey = "ime_corner")
    group(body, top = 8).let { g ->
        addRow(g, sliderRow(getString(R.string.session_ime_size), "ime_size", Settings.ImeButton.SIZE_MIN, Settings.ImeButton.SIZE_MAX,
            ib.sizeDpClamped, { "$it dp" }, live = { v -> big.cfg = big.cfg.copy(sizeDp = v) },
        ) { v -> setIme { it.copy(sizeDp = v) } })
        addRow(g, sliderRow(getString(R.string.session_ime_radius), "ime_radius", 0, 50, ib.radiusClamped,
            { "${it * 2}%" }, scale = getString(R.string.session_ime_square) to getString(R.string.session_ime_round),
            live = { v -> big.cfg = big.cfg.copy(radius = v) },
        ) { v -> setIme { it.copy(radius = v) } })
    }

    section(body, getString(R.string.session_behavior))
    group(body).let { g ->
        addRow(g, toggleRow(getString(R.string.session_block_ime), null, k.blockSystemIme) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(blockSystemIme = on)) }
        })
        addRow(g, toggleRow(getString(R.string.session_key_preview), null, k.keyPreview) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(keyPreview = on)) }
        })
        addRow(g, toggleRow(getString(R.string.session_key_haptics), null, k.haptics) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(haptics = on)) }
        })
        addRow(g, toggleRow(getString(R.string.session_show_on_start), null, k.showOnStart) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(showOnStart = on)) }
        })
        // 只是说明，不能改：键名固定用自带的 Roboto Bold（Fonts.keyboard）
        addRow(g, row(getString(R.string.session_kb_font), value = getString(R.string.session_kb_font_value)))
    }

    section(body, getString(R.string.session_external))
    group(body).let { g ->
        addRow(g, toggleRow(getString(R.string.session_auto_physical), null, k.autoPhysicalKeyboard) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(autoPhysicalKeyboard = on)) }
        })
        addRow(g, row(getString(R.string.session_capslock), value = capsLockLabel(k.capsLockAction)) { pickCapsLock(k.capsLockAction) })
        addRow(g, row(getString(R.string.session_meta), value = metaKeyLabel(k.metaKeyMode)) { pickMetaKey(k.metaKeyMode) })
        addRow(g, toggleRow(getString(R.string.session_right_alt), null, k.rightAltAsAltGr) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(rightAltAsAltGr = on)) }
        })
        addRow(g, toggleRow(getString(R.string.session_back_esc), null, k.backAsEscape) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(backAsEscape = on)) }
        })
        addRow(g, toggleRow(getString(R.string.session_tablet_shortcuts), null, k.appShortcuts) { on ->
            updateSettings { it.copy(keyboard = it.keyboard.copy(appShortcuts = on)) }
        })
    }

    section(body, getString(R.string.session_rime))
    group(body).let { g ->
        addRow(g, row(getString(R.string.session_rime_scheme), todo = true))
        addRow(g, row(getString(R.string.session_rime_candidates), todo = true))
        addRow(g, row(getString(R.string.session_rime_clipboard), todo = true))
    }
    note(body, getString(R.string.session_rime_note))
}

private fun SettingsActivity.capsLockLabel(a: Settings.CapsLockAction): String = when (a) {
    Settings.CapsLockAction.NONE -> getString(R.string.session_caps_none)
    Settings.CapsLockAction.CTRL -> "Ctrl"
    Settings.CapsLockAction.ESC -> "Esc"
}

private fun SettingsActivity.metaKeyLabel(m: Settings.MetaKeyMode): String = when (m) {
    Settings.MetaKeyMode.SUPER -> getString(R.string.session_meta_super)
    Settings.MetaKeyMode.ALT -> getString(R.string.session_meta_alt)
    Settings.MetaKeyMode.IGNORE -> getString(R.string.session_meta_ignore)
}

private fun SettingsActivity.pickCapsLock(current: Settings.CapsLockAction) {
    val choices = listOf(Settings.CapsLockAction.NONE, Settings.CapsLockAction.CTRL, Settings.CapsLockAction.ESC)
    choose(getString(R.string.session_capslock), null, choices.map { capsLockLabel(it) }, choices.indexOf(current)) { i ->
        updateSettings { it.copy(keyboard = it.keyboard.copy(capsLockAction = choices[i])) }
    }
}

private fun SettingsActivity.pickMetaKey(current: Settings.MetaKeyMode) {
    val choices = listOf(Settings.MetaKeyMode.SUPER, Settings.MetaKeyMode.ALT, Settings.MetaKeyMode.IGNORE)
    choose(getString(R.string.session_meta), null, choices.map { metaKeyLabel(it) }, choices.indexOf(current)) { i ->
        updateSettings { it.copy(keyboard = it.keyboard.copy(metaKeyMode = choices[i])) }
    }
}

// ---------- 会话守护 ----------

/** 环境里现在真有的命令（照 antty.c 的用法说明），和设计稿里还没做的。 */
private class Cli(val command: String, val desc: Int, val todo: Boolean = false)

/** 会话守护页里 CLI 那一节标题的 tag：首页「自动化与 CLI」进来时滚到这里。 */
internal const val CLI_ANCHOR = "section:cli"

private val CLI = listOf(
    Cli("antty info", R.string.session_cli_info),
    Cli("su -c 'id'", R.string.session_cli_su),
    Cli("antty wait 12", R.string.session_cli_wait),
    Cli("antty adb …", 0, todo = true),
    Cli("run · split · capture · events", 0, todo = true),
)

/** 退出码：代码和含义（固定，见 BridgeProtocol）。 */
private class ExitCode(val key: String, val code: Int, val meaning: Int)

private val EXIT_CODES = listOf(
    ExitCode("75", 0, R.string.session_exit_75),
    ExitCode("77", 0, R.string.session_exit_77),
    ExitCode("69", 0, R.string.session_exit_69),
    ExitCode("64", 0, R.string.session_exit_64),
    ExitCode("other", R.string.session_exit_other_code, R.string.session_exit_other),
)

internal fun SettingsActivity.buildDaemon(body: LinearLayout) {
    val keep = store.settings.value.session.keepRunning
    val n = manager.count.value

    // 状态：有会话在跑时图标是强调色（运行中）
    group(body, top = 4).let { g ->
        addRow(g, row(
            if (n > 0) resources.getQuantityString(R.plurals.session_daemon_running, n, n) else getString(R.string.session_daemon_none),
            icon = Icon.Kind.DAEMON,
            iconTone = if (n > 0) Tone.ACCENT else Tone.NEUTRAL,
            titleWeight = 600,
            trailing = soon(getString(R.string.session_daemon_manage_soon)),
            minHeightDp = 72,
            key = "card:session_manage",
        ) { notYet(getString(R.string.session_daemon_manage)) })
    }

    section(body, getString(R.string.session_keep_restore))
    group(body).let { g ->
        addRow(g, toggleRow(getString(R.string.session_keep_running), null, keep) { on ->
            updateSettings { it.copy(session = it.session.copy(keepRunning = on)) }
        })
        addRow(g, row(getString(R.string.session_restore_sessions), todo = true))
        addRow(g, row(getString(R.string.session_restore_agent), todo = true))
    }

    // 后台冻结会让环境里的 Agent 停住（OPlus 上真机遇到过），和「权限与桥接」那一组同一份
    section(body, getString(R.string.bridge_section_background))
    group(body).let { g -> addBackgroundRows(g) }

    section(body, getString(R.string.session_sharing))
    group(body).let { g ->
        addRow(g, row(getString(R.string.session_browser_access), todo = true))
    }

    section(body, getString(R.string.session_automation), anchor = CLI_ANCHOR)
    group(body).let { g ->
        CLI.forEach { c -> addRow(g, row(c.command, if (c.desc != 0) getString(c.desc) else null, titleMono = true, todo = c.todo, key = "cli:${c.command}")) }
    }

    section(body, getString(R.string.session_exit_codes))
    group(body).let { g ->
        EXIT_CODES.forEach { ec ->
            val code = if (ec.code != 0) getString(ec.code) else ec.key
            val meaning = getString(ec.meaning)
            addRow(g, row(meaning, minHeightDp = 48, key = "exit:${ec.key}").apply {
                addView(text(code, 14f, Palette.TEXT, mono = true, weight = 500), 0, lp(dp(52), WRAP))
                ((getChildAt(1) as LinearLayout).getChildAt(0) as android.widget.TextView).apply {
                    textSize = 14f
                    setTextColor(Palette.TEXT_DIM)
                }
                contentDescription = getString(R.string.session_exit_desc, code, meaning)
            })
        }
    }
}
