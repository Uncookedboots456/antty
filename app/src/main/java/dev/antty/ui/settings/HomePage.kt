package dev.antty.ui.settings

import android.widget.LinearLayout
import dev.antty.R
import dev.antty.settings.Settings
import dev.antty.sandbox.RootfsInstaller
import dev.antty.ui.AppLocale
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.Themes
import dev.antty.ui.dp

/*
 * 设置首页（画布 08）：搜索框 + 四组入口（终端、外观与输入、会话、系统）。
 * 搜索框有字时，下面改列所有页面里匹配的设置项，点了跳到对应页面或直接执行。
 */

/** 回滚行数能选的值（新开的会话生效）。 */
internal val SCROLLBACK_CHOICES = listOf(1000, 2000, 5000, 10000, 20000, 50000)

internal fun SettingsActivity.buildHome(body: LinearLayout) {
    if (query.isNotEmpty()) {
        buildSearchResults(body)
        return
    }
    val s = store.settings.value

    // 控件 ID（tag）用资源名（row:home_row_xxx），不随语言变
    fun r(id: Int, icon: Icon.Kind, value: CharSequence? = null, todo: Boolean = false,
          trailing: android.view.View? = null, onClick: (() -> Unit)? = null) =
        row(getString(id), icon = icon, value = value, todo = todo, trailing = trailing, key = "row:" + resources.getResourceEntryName(id), onClick = onClick)

    // 界面 v1.0：每组「还没做」的排在最后
    section(body, getString(R.string.home_sec_terminal))
    group(body).let { g ->
        addRow(g, r(R.string.home_row_engine, Icon.Kind.CHIP, engineLabel(s.terminal.engine)) { pickEngine() })
        addRow(g, r(R.string.home_row_scrollback, Icon.Kind.SCROLLBACK,
            resources.getQuantityString(R.plurals.home_rows, s.terminal.scrollbackRows, s.terminal.scrollbackRows)) { pickScrollback() })
        addRow(g, r(R.string.home_row_prompt, Icon.Kind.PROMPT, todo = true))
        addRow(g, r(R.string.home_row_layout, Icon.Kind.LAYOUT, todo = true))
    }

    section(body, getString(R.string.home_sec_appearance))
    group(body).let { g ->
        addRow(g, r(R.string.home_row_theme, Icon.Kind.PALETTE, Themes.byId(s.appearance.theme).name) { push(Screen.APPEARANCE) })
        addRow(g, r(R.string.home_row_cursor, Icon.Kind.CURSOR, cursorLabel(s)) { push(Screen.CURSOR) })
        addRow(g, r(R.string.home_row_font, Icon.Kind.FONT, fontLabel(s)) { push(Screen.FONT) })
        addRow(g, r(R.string.home_row_keyboard, Icon.Kind.KEYBOARD, keyboardLabel(s)) { push(Screen.KEYBOARD) })
        addRow(g, r(R.string.home_row_language, Icon.Kind.GLOBE, languageLabel(s.appearance.language)) { pickLanguage() })
    }

    section(body, getString(R.string.home_sec_session))
    group(body).let { g ->
        addRow(g, r(R.string.home_row_daemon, Icon.Kind.DAEMON,
            getString(if (s.session.keepRunning) R.string.common_on else R.string.common_off)) { push(Screen.DAEMON) })
        addRow(g, r(R.string.home_row_env, Icon.Kind.LAYERS, manager.envs.get(manager.defaultEnv().id)?.name ?: "${RootfsInstaller.DISTRO_NAME} 13") { push(Screen.ENV) })
        // 进会话守护页，直接滚到 CLI 那一节（run / split / capture / events 在那里各自标还没做）
        addRow(g, r(R.string.home_row_cli, Icon.Kind.CODE) { push(Screen.DAEMON, CLI_ANCHOR) })
        addRow(g, r(R.string.home_row_ssh, Icon.Kind.KEY, value = manager.ssh.hosts().size.takeIf { it > 0 }?.toString()) { push(Screen.SSH) })
    }

    section(body, getString(R.string.home_sec_system))
    group(body).let { g ->
        addRow(g, r(R.string.home_row_bridge, Icon.Kind.SHIELD, "su · adb") { push(Screen.BRIDGE) })
        addRow(g, r(R.string.home_row_repair, Icon.Kind.PULSE, trailing = repairStatusTag()) { push(Screen.REPAIR) })
        addRow(g, r(R.string.home_row_config, Icon.Kind.FILE) { openConfig() })
        addRow(g, r(R.string.home_row_diag, Icon.Kind.INFO) { showDiagnosticReport() })
        addRow(g, r(R.string.home_row_about, Icon.Kind.TERMINAL) { push(Screen.ABOUT) })
    }
}

/** 语言名：跟随系统用通用文案，其余各用自己的原名。 */
internal fun SettingsActivity.languageLabel(tag: String): String = getString(
    when (tag) {
        "en" -> R.string.common_lang_en
        "zh-Hans" -> R.string.common_lang_zh_hans
        "zh-Hant" -> R.string.common_lang_zh_hant
        else -> R.string.common_follow_system
    }
)

internal fun SettingsActivity.pickLanguage() {
    val tags = listOf(Settings.LANGUAGE_SYSTEM, "en", "zh-Hans", "zh-Hant")
    val cur = store.settings.value.appearance.language
    choose(getString(R.string.home_row_language), null, tags.map { languageLabel(it) }, tags.indexOf(cur)) { i ->
        updateSettings { it.copy(appearance = it.appearance.copy(language = tags[i])) }
    }
}

/** 首页「光标」一行的值：「块 · 闪烁」。 */
internal fun SettingsActivity.cursorLabel(s: Settings): String {
    val shape = getString(
        when (s.terminal.cursorStyle) {
            Settings.CursorStyle.AUTO -> R.string.home_cursor_auto
            Settings.CursorStyle.BLOCK -> R.string.home_cursor_block
            Settings.CursorStyle.SOFT -> R.string.home_cursor_soft
            Settings.CursorStyle.BAR -> R.string.home_cursor_bar
            Settings.CursorStyle.UNDERLINE -> R.string.home_cursor_underline
        }
    )
    return if (s.terminal.cursorBlink) getString(R.string.home_cursor_blink_fmt, shape) else shape
}

/** 首页「字体」一行的值：「JetBrains Mono · 11」或导入的字体名。 */
internal fun SettingsActivity.fontLabel(s: Settings): String {
    val name = if (s.terminal.font == Settings.FONT_BUILTIN || store.fontFile(s.terminal.font) == null) "JetBrains Mono"
    else s.terminal.font.substringBeforeLast('.')
    return "$name · ${s.terminal.fontSize}"
}

/** 首页「键盘与输入」一行的值：「实体键盘」或「编程 · 自动实体」。 */
internal fun SettingsActivity.keyboardLabel(s: Settings): String = getString(
    when {
        s.keyboard.layout == Settings.KeyboardLayout.PHYSICAL -> R.string.home_kb_physical
        s.keyboard.autoPhysicalKeyboard -> R.string.home_kb_coding_auto
        else -> R.string.home_kb_coding
    }
)

internal fun SettingsActivity.pickScrollback() {
    val cur = store.settings.value.terminal.scrollbackRows
    val note = if (cur !in SCROLLBACK_CHOICES) getString(R.string.home_note_scrollback_custom, cur) else getString(R.string.home_note_new_sessions)
    choose(getString(R.string.home_row_scrollback), note,
        SCROLLBACK_CHOICES.map { resources.getQuantityString(R.plurals.home_rows, it, it) }, SCROLLBACK_CHOICES.indexOf(cur)) { i ->
        updateSettings { it.copy(terminal = it.terminal.copy(scrollbackRows = SCROLLBACK_CHOICES[i])) }
    }
}

private fun SettingsActivity.engineLabel(e: Settings.Engine): String = getString(
    when (e) {
        Settings.Engine.CLASSIC -> R.string.home_engine_classic
        Settings.Engine.NEW -> R.string.home_engine_new
    }
)

internal fun SettingsActivity.pickEngine() {
    val choices = listOf(Settings.Engine.CLASSIC, Settings.Engine.NEW)
    val labels = listOf(getString(R.string.home_engine_classic_full), getString(R.string.home_engine_new_full))
    val cur = store.settings.value.terminal.engine
    choose(getString(R.string.home_row_engine), getString(R.string.home_note_new_sessions), labels, choices.indexOf(cur)) { i ->
        updateSettings { it.copy(terminal = it.terminal.copy(engine = choices[i])) }
    }
}

/** 一条可搜索的设置项：[path] 是它在哪一页，点了执行 [action]。 */
private class Entry(
    val title: Int,
    val path: IntArray,
    val keywords: String = "",
    val todo: Boolean = false,
    val action: (SettingsActivity.() -> Unit)? = null,
)

/** 跳到 [screen]；[anchorRes] 不为空时滚到那一节（tag 是「section:」加该节标题，随语言取）。 */
private fun go(screen: Screen, anchorRes: Int? = null): SettingsActivity.() -> Unit =
    { push(screen, anchorRes?.let { "section:" + getString(it) }) }

/** 所有页面里的设置项（包括还没做的），文案和各页一致。 */
private val ENTRIES = listOf(
    Entry(R.string.home_row_engine, intArrayOf(R.string.home_sec_terminal), "engine ghostty libghostty termux 渲染 经典 新") { pickEngine() },
    Entry(R.string.home_row_prompt, intArrayOf(R.string.home_sec_terminal), "prompt ps1", todo = true),
    Entry(R.string.home_row_layout, intArrayOf(R.string.home_sec_terminal), "标签 分屏 tab split", todo = true),
    Entry(R.string.home_row_scrollback, intArrayOf(R.string.home_sec_terminal), "scrollback 历史 行数") { pickScrollback() },

    Entry(R.string.home_row_theme, intArrayOf(R.string.home_sec_appearance), "主题 主題 配色 tokyo night storm moon day 深色 浅色 theme", action = go(Screen.APPEARANCE)),
    Entry(R.string.home_e_import_scheme, intArrayOf(R.string.home_sec_appearance, R.string.home_row_theme), "导入 配色 iterm alacritty scheme", todo = true),
    Entry(R.string.home_e_accent, intArrayOf(R.string.home_sec_appearance, R.string.home_row_theme), "miku accent 自定义 跟随主题 取色 调色 rgb hsv 色相 饱和度 亮度 十六进制 hex 最近使用 picker",
        action = go(Screen.APPEARANCE, R.string.appearance_section_accent)),
    Entry(R.string.home_e_ansi16, intArrayOf(R.string.home_sec_appearance, R.string.home_row_theme), "颜色 色板 ansi color 十六进制 hex 背景 文字 光标颜色 background foreground cursor", action = go(Screen.APPEARANCE)),
    Entry(R.string.home_e_truecolor, intArrayOf(R.string.home_sec_appearance, R.string.home_row_theme, R.string.home_p_depth), "颜色深度 真彩色 truecolor 24-bit 24bit rgb colorterm 256 色",
        action = go(Screen.APPEARANCE, R.string.appearance_section_color_depth)),
    Entry(R.string.home_e_background, intArrayOf(R.string.home_sec_appearance, R.string.home_row_theme), "纯色 图片 透明 background wallpaper", action = go(Screen.APPEARANCE, R.string.appearance_section_background)),
    Entry(R.string.home_e_opacity, intArrayOf(R.string.home_sec_appearance, R.string.home_row_theme, R.string.home_e_background), "背景 透明 opacity", todo = true),
    Entry(R.string.home_row_cursor, intArrayOf(R.string.home_sec_appearance), "cursor 光标 游標", action = go(Screen.CURSOR)),
    Entry(R.string.home_e_cursor_shape, intArrayOf(R.string.home_sec_appearance, R.string.home_row_cursor), "cursor 游標 块 塊 竖线 豎線 下划线 下劃線 下划线 柔和 自动 decscusr", action = go(Screen.CURSOR)),
    Entry(R.string.home_e_cursor_blink, intArrayOf(R.string.home_sec_appearance, R.string.home_row_cursor), "cursor blink 闪烁 閃爍 周期 速度", action = go(Screen.CURSOR, R.string.appearance_section_blink)),
    Entry(R.string.home_e_cursor_anim, intArrayOf(R.string.home_sec_appearance, R.string.home_row_cursor), "cursor 拖尾 移动动画 trail animation", action = go(Screen.CURSOR, R.string.appearance_section_move)),
    Entry(R.string.home_e_cursor_fx, intArrayOf(R.string.home_sec_appearance, R.string.home_row_cursor), "cursor 特效 彩虹 脉冲 光晕 glow rainbow pulse", action = go(Screen.CURSOR, R.string.appearance_section_effect)),
    Entry(R.string.home_e_cursor_color, intArrayOf(R.string.home_sec_appearance, R.string.home_row_cursor), "cursor color 光标颜色", action = go(Screen.CURSOR, R.string.appearance_section_color)),
    Entry(R.string.home_row_font, intArrayOf(R.string.home_sec_appearance), "font jetbrains mono nerd", action = go(Screen.FONT)),
    Entry(R.string.home_e_font_size, intArrayOf(R.string.home_sec_appearance, R.string.home_row_font), "font size 大小 缩放", action = go(Screen.FONT)),
    Entry(R.string.home_e_import_font, intArrayOf(R.string.home_sec_appearance, R.string.home_row_font), "ttf otf nerd font", action = go(Screen.FONT)),
    Entry(R.string.home_row_keyboard, intArrayOf(R.string.home_sec_appearance), "keyboard 键盘 鍵盤 输入 輸入", action = go(Screen.KEYBOARD)),
    Entry(R.string.home_e_fkeys, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "esc ctrl alt extra keys", action = go(Screen.KEYBOARD)),
    Entry(R.string.home_e_kb_layout, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "qwerty 紧凑 实体键盘 物理键盘", action = go(Screen.KEYBOARD, R.string.session_layout)),
    Entry(R.string.home_e_physical_kb, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "physical external 外接 蓝牙 usb pogo 功能键行", action = go(Screen.KEYBOARD, R.string.session_layout)),
    Entry(R.string.home_e_external_kb, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "实体键盘 蓝牙 usb 自动切换 autoPhysicalKeyboard", action = go(Screen.KEYBOARD, R.string.session_external)),
    Entry(R.string.home_e_capslock, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard, R.string.home_e_external_kb), "capslock 大写锁定 ctrl esc 映射", action = go(Screen.KEYBOARD, R.string.session_external)),
    Entry(R.string.home_e_meta, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard, R.string.home_e_external_kb), "meta super win cmd alt 映射", action = go(Screen.KEYBOARD, R.string.session_external)),
    Entry(R.string.home_e_altgr, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard, R.string.home_e_external_kb), "altgr right alt 组合键 特殊字符", action = go(Screen.KEYBOARD, R.string.session_external)),
    Entry(R.string.home_e_back_esc, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard, R.string.home_e_external_kb), "back escape esc 返回键", action = go(Screen.KEYBOARD, R.string.session_external)),
    Entry(R.string.home_e_tablet_keys, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard, R.string.home_e_external_kb), "shortcuts 快捷键 复制 粘贴 缩放 标签", action = go(Screen.KEYBOARD, R.string.session_external)),
    Entry(R.string.home_e_block_ime, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "ime 系统键盘 输入法", action = go(Screen.KEYBOARD)),
    Entry(R.string.home_e_key_preview, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "key preview popup 气泡 弹出 放大", action = go(Screen.KEYBOARD)),
    Entry(R.string.home_e_kb_font, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "roboto bold 粗体 大写 keyboard font 键名", action = go(Screen.KEYBOARD)),
    Entry(R.string.home_e_haptics, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "haptics 震动 振动", action = go(Screen.KEYBOARD)),
    Entry(R.string.home_e_open_kb, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "keyboard 启动 展开", action = go(Screen.KEYBOARD)),
    Entry(R.string.home_e_rime, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "中文 拼音 rime 词库", todo = true),
    Entry(R.string.home_e_candidates, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "候选 中文", todo = true),
    Entry(R.string.home_e_clip_preview, intArrayOf(R.string.home_sec_appearance, R.string.home_row_keyboard), "粘贴 预览 多行 clipboard paste 语音 voice", todo = true),

    Entry(R.string.home_row_daemon, intArrayOf(R.string.home_sec_session), "daemon 后台 背景 守护 守護", action = go(Screen.DAEMON)),
    Entry(R.string.home_e_keep_running, intArrayOf(R.string.home_sec_session, R.string.home_row_daemon), "后台 keep running", action = go(Screen.DAEMON)),
    Entry(R.string.home_e_restore, intArrayOf(R.string.home_sec_session, R.string.home_row_daemon), "restore 恢复", todo = true),
    Entry(R.string.home_e_resume_agent, intArrayOf(R.string.home_sec_session, R.string.home_row_daemon), "agent 恢复", todo = true),
    Entry(R.string.home_e_browser, intArrayOf(R.string.home_sec_session, R.string.home_row_daemon), "共享 浏览器 tailscale 局域网", todo = true),
    Entry(R.string.home_row_cli, intArrayOf(R.string.home_sec_session), "antty cli 命令 自动化 run split capture events") { push(Screen.DAEMON, CLI_ANCHOR) },
    Entry(R.string.home_row_env, intArrayOf(R.string.home_sec_session), "linux debian trixie apt glibc proot 发行版 rootfs 环境 插件 ubuntu alpine arch oci docker import backup clone 导入 镜像 备份 克隆 匯入 映像 備份 複製", action = go(Screen.ENV)),
    Entry(R.string.home_row_ssh, intArrayOf(R.string.home_sec_session), "ssh key known_hosts 密钥 主机 金鑰 主機", action = go(Screen.SSH)),
    Entry(R.string.home_e_android_shell, intArrayOf(R.string.home_sec_session, R.string.home_row_env), "插件 shell", todo = true),
    Entry(R.string.home_e_vm, intArrayOf(R.string.home_sec_session, R.string.home_row_env), "avf vm 插件", todo = true),

    Entry(R.string.home_row_bridge, intArrayOf(R.string.home_sec_system), "su adb root 桥接 橋接 审批 批准 权限 權限", action = go(Screen.BRIDGE)),
    Entry(R.string.home_e_root_bridge, intArrayOf(R.string.home_sec_system, R.string.home_row_bridge), "su root", action = go(Screen.BRIDGE)),
    Entry(R.string.home_e_adb_bridge, intArrayOf(R.string.home_sec_system, R.string.home_row_bridge), "adb shizuku 特权来源 特權來源 privilege source 前缀 前綴 prefix", action = go(Screen.BRIDGE)),
    Entry(R.string.home_e_grants, intArrayOf(R.string.home_sec_system, R.string.home_row_bridge), "撤销 撤銷 记住 記住 授权 授權 grant", action = go(Screen.BRIDGE)),
    Entry(R.string.home_e_timeout, intArrayOf(R.string.home_sec_system, R.string.home_row_bridge), "超时 逾時 timeout 审批", action = go(Screen.BRIDGE)),
    Entry(R.string.home_e_allow_global, intArrayOf(R.string.home_sec_system, R.string.home_row_bridge), "全局 全域 global 危险", action = go(Screen.BRIDGE)),
    Entry(R.string.home_e_battery, intArrayOf(R.string.home_sec_system, R.string.home_row_bridge), "电池 電池 battery 后台 背景", action = go(Screen.BRIDGE)),
    Entry(R.string.home_e_storage, intArrayOf(R.string.home_sec_system, R.string.home_row_bridge), "storage 文件 sdcard 共享存储", todo = true),
    Entry(R.string.home_row_config, intArrayOf(R.string.home_sec_system), "settings.json config 配置 設定檔") { openConfig() },
    Entry(R.string.home_row_repair, intArrayOf(R.string.home_sec_system), "dpkg apt 损坏 損壞 修复 修復 检查 檢查 体检 status status-old dpkg-tmp 重装 reinstall configure doctor repair",
        action = go(Screen.REPAIR)),
    Entry(R.string.home_row_diag, intArrayOf(R.string.home_sec_system), "crash 崩溃 崩潰 log 日志 日誌 report 诊断 診斷 export 导出 匯出") { showDiagnosticReport() },
)

/** 当前语言在前，再加另外两种界面语言的 Context（只用来取字符串）。 */
private fun SettingsActivity.searchContexts(): List<android.content.Context> {
    val tags = listOf(AppLocale.EN, AppLocale.ZH_HANS, AppLocale.ZH_HANT)
    return listOf<android.content.Context>(this) + tags.map { tag ->
        val conf = android.content.res.Configuration(resources.configuration)
        conf.setLocale(java.util.Locale.forLanguageTag(tag))
        createConfigurationContext(conf)
    }
}

private fun SettingsActivity.buildSearchResults(body: LinearLayout) {
    val q = query.lowercase()
    // 标题和路径按三种界面语言都匹配：英文界面里搜「光标」、繁中界面里搜 cursor 都能找到；关键词本身不分语言
    val langs = searchContexts()
    val hits = ENTRIES.filter { e ->
        e.keywords.lowercase().contains(q) || langs.any { c ->
            c.getString(e.title).lowercase().contains(q) || e.path.any { c.getString(it).lowercase().contains(q) }
        }
    }
    section(body, getString(R.string.home_search_results))
    if (hits.isEmpty()) {
        body.addView(text(getString(R.string.home_search_empty, query), 14f, Palette.TEXT_DIM), lp(top = dp(8), start = dp(4)))
        return
    }
    group(body).let { g ->
        hits.forEach { e ->
            addRow(g, row(getString(e.title), subtitle = e.path.joinToString(" › ") { getString(it) }, todo = e.todo) { e.action?.invoke(this) })
        }
    }
}
