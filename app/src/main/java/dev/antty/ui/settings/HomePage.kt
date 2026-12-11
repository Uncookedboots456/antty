package dev.antty.ui.settings

import android.widget.LinearLayout
import dev.antty.settings.Settings
import dev.antty.settings.SettingsStore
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

    section(body, "终端")
    group(body).let { g ->
        addRow(g, row("终端引擎", icon = Icon.Kind.TERMINAL, value = engineLabel(s.terminal.engine), minHeightDp = 46) { pickEngine() })
        addRow(g, row("提示符样式", icon = Icon.Kind.PROMPT, todo = true, minHeightDp = 46))
        addRow(g, row("布局", icon = Icon.Kind.LAYOUT, value = "标签 / 分屏", todo = true, minHeightDp = 46))
        addRow(g, row("回滚行数", icon = Icon.Kind.SCROLLBACK, value = "${s.terminal.scrollbackRows} 行", minHeightDp = 46) { pickScrollback() })
    }

    section(body, "外观与输入")
    group(body).let { g ->
        addRow(g, row("主题与配色", icon = Icon.Kind.PALETTE, value = Themes.byId(s.appearance.theme).name, minHeightDp = 46) { push(Screen.APPEARANCE) })
        addRow(g, row("字体", icon = Icon.Kind.FONT, value = fontLabel(s), minHeightDp = 46) { push(Screen.FONT) })
        addRow(g, row("键盘与输入", icon = Icon.Kind.KEYBOARD, value = "内置", minHeightDp = 46) { push(Screen.KEYBOARD) })
    }

    section(body, "会话")
    group(body).let { g ->
        addRow(g, row("会话守护", icon = Icon.Kind.DAEMON, value = if (s.session.keepRunning) "开启" else "关闭", minHeightDp = 46) { push(Screen.DAEMON) })
        addRow(g, row("环境与插件", icon = Icon.Kind.LAYERS, value = "Linux", minHeightDp = 46) { push(Screen.ENV) })
        addRow(g, row("SSH 主机与密钥", icon = Icon.Kind.KEY, todo = true, minHeightDp = 46))
        // 进会话守护页，直接滚到 CLI 那一节（run / split / capture / events 在那里各自标还没做）
        addRow(g, row("自动化与 CLI", icon = Icon.Kind.CODE, minHeightDp = 46) { push(Screen.DAEMON, CLI_ANCHOR) })
    }

    section(body, "系统")
    group(body).let { g ->
        addRow(g, row("权限与桥接", icon = Icon.Kind.SHIELD, value = "su", minHeightDp = 46) { push(Screen.BRIDGE) })
        addRow(g, row("打开配置文件", icon = Icon.Kind.FILE, value = SettingsStore.CONFIG_NAME, valueMono = true, minHeightDp = 46) { openConfig() })
    }
    note(body, "终端、外观、键盘和会话守护的设置都写在 ${SettingsStore.ENV_CONFIG_PATH}，在终端里改完保存也会立即生效；" +
        "权限与桥接只能在这里改。", top = 12)
}

/** 首页「字体」一行的值：「JetBrains Mono · 11」或导入的字体名。 */
internal fun SettingsActivity.fontLabel(s: Settings): String {
    val name = if (s.terminal.font == Settings.FONT_BUILTIN || store.fontFile(s.terminal.font) == null) "JetBrains Mono"
    else s.terminal.font.substringBeforeLast('.')
    return "$name · ${s.terminal.fontSize}"
}

internal fun SettingsActivity.pickScrollback() {
    val cur = store.settings.value.terminal.scrollbackRows
    val note = "新开的会话生效，已经开着的会话不变。" + if (cur !in SCROLLBACK_CHOICES) "现在是 $cur 行（配置文件里写的）。" else ""
    choose("回滚行数", note, SCROLLBACK_CHOICES.map { "$it 行" }, SCROLLBACK_CHOICES.indexOf(cur)) { i ->
        updateSettings { it.copy(terminal = it.terminal.copy(scrollbackRows = SCROLLBACK_CHOICES[i])) }
    }
}

private fun engineLabel(e: Settings.Engine): String = when (e) {
    Settings.Engine.CLASSIC -> "经典"
    Settings.Engine.NEW -> "新引擎"
}

internal fun SettingsActivity.pickEngine() {
    val choices = listOf(Settings.Engine.CLASSIC, Settings.Engine.NEW)
    val labels = listOf("经典（Termux）", "新引擎（libghostty）")
    val cur = store.settings.value.terminal.engine
    choose("终端引擎", "新开的会话生效，已经开着的会话不变。新引擎使用 libghostty-vt 内核与 GLES 3 渲染。", labels, choices.indexOf(cur)) { i ->
        updateSettings { it.copy(terminal = it.terminal.copy(engine = choices[i])) }
    }
}

/** 一条可搜索的设置项：[path] 是它在哪一页，点了执行 [action]。 */
private class Entry(
    val title: String,
    val path: String,
    val keywords: String = "",
    val todo: Boolean = false,
    val action: (SettingsActivity.() -> Unit)? = null,
)

/** 跳到 [screen]；[anchor] 不为空时滚到那一节（分组标题的 tag 是「section:标题」）。 */
private fun go(screen: Screen, anchor: String? = null): SettingsActivity.() -> Unit = { push(screen, anchor) }

/** 所有页面里的设置项（包括还没做的），文案和各页一致。 */
private val ENTRIES = listOf(
    Entry("终端引擎", "终端", "engine ghostty libghostty termux 渲染 经典 新") { pickEngine() },
    Entry("提示符样式", "终端", "prompt ps1", todo = true),
    Entry("布局", "终端", "标签 分屏 tab split", todo = true),
    Entry("回滚行数", "终端", "scrollback 历史 行数") { pickScrollback() },

    Entry("主题与配色", "外观与输入", "主题 配色 tokyo night storm moon day 深色 浅色 theme", action = go(Screen.APPEARANCE)),
    Entry("导入配色方案", "外观与输入 › 主题与配色", "导入 配色 iterm alacritty scheme", todo = true),
    Entry("强调色", "外观与输入 › 主题与配色", "miku accent 自定义 跟随主题 取色 调色 rgb hsv 色相 饱和度 亮度 十六进制 hex 最近使用 picker",
        action = go(Screen.APPEARANCE, "section:强调色")),
    Entry("终端 16 色", "外观与输入 › 主题与配色", "颜色 色板 ansi color 十六进制 hex 背景 文字 光标颜色 background foreground cursor", action = go(Screen.APPEARANCE)),
    Entry("24 位真彩色", "外观与输入 › 主题与配色 › 颜色深度", "颜色深度 真彩色 truecolor 24-bit 24bit rgb colorterm 256 色",
        action = go(Screen.APPEARANCE, "section:颜色深度")),
    Entry("背景", "外观与输入 › 主题与配色", "纯色 图片 透明 background wallpaper", action = go(Screen.APPEARANCE, "section:背景")),
    Entry("不透明度", "外观与输入 › 主题与配色 › 背景", "背景 透明 opacity", todo = true),
    Entry("光标样式", "外观与输入 › 主题与配色", "cursor 块 竖线 下划线 柔和", action = go(Screen.APPEARANCE, "section:光标")),
    Entry("光标闪烁", "外观与输入 › 主题与配色", "cursor blink 闪烁速度", action = go(Screen.APPEARANCE, "section:光标")),
    Entry("光标特效与光晕", "外观与输入 › 主题与配色", "cursor 拖尾 移动动画 特效 彩虹 脉冲 光晕 glow trail rainbow pulse", action = go(Screen.APPEARANCE, "section:光标特效")),
    Entry("字体", "外观与输入", "font jetbrains mono nerd", action = go(Screen.FONT)),
    Entry("字号", "外观与输入 › 字体", "font size 大小 缩放", action = go(Screen.FONT)),
    Entry("导入字体", "外观与输入 › 字体", "ttf otf nerd font", action = go(Screen.FONT)),
    Entry("键盘与输入", "外观与输入", "keyboard 键盘 输入", action = go(Screen.KEYBOARD)),
    Entry("功能键行", "外观与输入 › 键盘与输入", "esc ctrl alt extra keys", action = go(Screen.KEYBOARD)),
    Entry("键盘布局", "外观与输入 › 键盘与输入", "qwerty 紧凑 物理键盘", action = go(Screen.KEYBOARD)),
    Entry("屏蔽系统输入法", "外观与输入 › 键盘与输入", "ime 系统键盘 输入法", action = go(Screen.KEYBOARD)),
    Entry("按键预览", "外观与输入 › 键盘与输入", "key preview popup 气泡 弹出 放大", action = go(Screen.KEYBOARD)),
    Entry("键盘字体", "外观与输入 › 键盘与输入", "roboto bold 粗体 大写 keyboard font 键名", action = go(Screen.KEYBOARD)),
    Entry("按键振动", "外观与输入 › 键盘与输入", "haptics 震动 振动", action = go(Screen.KEYBOARD)),
    Entry("打开 App 时展开键盘", "外观与输入 › 键盘与输入", "keyboard 启动 展开", action = go(Screen.KEYBOARD)),
    Entry("输入方案（librime）", "外观与输入 › 键盘与输入", "中文 拼音 rime 词库", todo = true),
    Entry("候选词位置", "外观与输入 › 键盘与输入", "候选 中文", todo = true),
    Entry("剪贴板预览", "外观与输入 › 键盘与输入", "粘贴 预览 多行 clipboard paste 语音 voice", todo = true),

    Entry("会话守护", "会话", "daemon 后台 守护", action = go(Screen.DAEMON)),
    Entry("关闭界面后继续运行", "会话 › 会话守护", "后台 keep running", action = go(Screen.DAEMON)),
    Entry("重启后恢复会话", "会话 › 会话守护", "restore 恢复", todo = true),
    Entry("恢复 Agent 对话", "会话 › 会话守护", "agent 恢复", todo = true),
    Entry("从电脑浏览器接入", "会话 › 会话守护", "共享 浏览器 tailscale 局域网", todo = true),
    Entry("自动化与 CLI", "会话", "antty cli 命令 自动化 run split capture events") { push(Screen.DAEMON, CLI_ANCHOR) },
    Entry("环境与插件", "会话", "linux debian trixie apt glibc proot 发行版 rootfs 环境 插件", action = go(Screen.ENV)),
    Entry("SSH 主机与密钥", "会话", "ssh key 密钥 主机", todo = true),
    Entry("Android Shell", "会话 › 环境与插件", "插件 shell", todo = true),
    Entry("虚拟机", "会话 › 环境与插件", "avf vm 插件", todo = true),

    Entry("权限与桥接", "系统", "su adb root 桥接 审批 权限", action = go(Screen.BRIDGE)),
    Entry("Root 桥接", "系统 › 权限与桥接", "su root", action = go(Screen.BRIDGE)),
    Entry("ADB 桥接", "系统 › 权限与桥接", "adb 无线调试", todo = true),
    Entry("已记住的授权", "系统 › 权限与桥接", "撤销 记住 授权 grant", action = go(Screen.BRIDGE)),
    Entry("等待批准超时", "系统 › 权限与桥接", "超时 timeout 审批", action = go(Screen.BRIDGE)),
    Entry("允许记住为「全局」", "系统 › 权限与桥接", "全局 global 危险", action = go(Screen.BRIDGE)),
    Entry("后台运行策略 · 电池优化", "系统 › 权限与桥接", "电池 battery 后台", action = go(Screen.BRIDGE)),
    Entry("存储", "系统 › 权限与桥接", "storage 文件 sdcard 共享存储", todo = true),
    Entry("打开配置文件", "系统", "settings.json config 配置") { openConfig() },
)

private fun SettingsActivity.buildSearchResults(body: LinearLayout) {
    val q = query.lowercase()
    val hits = ENTRIES.filter { e -> listOf(e.title, e.path, e.keywords).any { q in it.lowercase() } }
    section(body, "搜索结果")
    if (hits.isEmpty()) {
        body.addView(text("没有找到「$query」相关的设置", 14f, Palette.TEXT_DIM), lp(top = dp(8), start = dp(4)))
        return
    }
    group(body).let { g ->
        hits.forEach { e ->
            addRow(g, row(e.title, subtitle = e.path, todo = e.todo) { e.action?.invoke(this) })
        }
    }
}
