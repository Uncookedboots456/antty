package dev.antty.ui.settings

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.sandbox.EnvDoctor
import dev.antty.sandbox.EnvDoctor.Fix
import dev.antty.session.SessionManager.EnvCheck
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp
import dev.antty.ui.rounded
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * 环境检查与修复（设置 › 系统）。
 *
 * 旧版 PRoot 的 link2symlink 在 dpkg 删 status-old、*.dpkg-tmp 时把共用的内容删掉了（补丁 0006 修好），
 * 用旧版本跑过 apt 的环境里留下断掉的数据库、丢了文件的包。每次启动自动查一次（只读），这里列出问题，
 * 由人勾选要修哪些：宿主上能做的（恢复数据库、删断链、清残留）先备份再做，要在环境里跑的（dpkg、apt）开新会话执行。
 */

/** 首页那一行右边的状态。 */
internal fun SettingsActivity.repairStatusTag(): TextView = when (val c = manager.envCheck.value) {
    // 环境装好之前不查
    EnvCheck.Idle -> tag("未检查")
    EnvCheck.Running -> tag("检查中…")
    is EnvCheck.Failed -> tag("检查失败", Tone.DANGER)
    is EnvCheck.Done -> when {
        c.report.ok -> tag("正常", Tone.ACCENT)
        c.report.busy -> tag("apt 运行中")
        // 只有残留文件不吓人：中性色
        !c.report.damagedEnv -> tag("可清理")
        else -> tag("${fixesOf(c.report).size} 项问题", Tone.DANGER)
    }
}

/** 一句话说有哪些问题（首页提示条用）。 */
internal fun issueSummary(r: EnvDoctor.Report): String = buildList {
    if (r.dbFiles.isNotEmpty()) add("软件包数据库断了")
    if (r.damaged.isNotEmpty()) add("${r.damaged.size} 个包丢了文件")
    if (r.unconfigured.isNotEmpty()) add("${r.unconfigured.size} 个包没装完")
    if (r.brokenLinks.isNotEmpty()) add("${r.brokenLinks.size} 个断掉的链接")
    if (r.leftoverTmp.isNotEmpty() || r.orphans.isNotEmpty()) add("有残留文件")
}.joinToString("，")

/** 报告里能修的项（顺序就是页面上的顺序）。数据库没有可用副本时那一项不能修，不算在内。 */
private fun fixesOf(r: EnvDoctor.Report): List<Fix> = buildList {
    if (r.dbFiles.any { it.restoreFrom != null }) add(Fix.DB)
    if (r.damaged.isNotEmpty()) add(Fix.REINSTALL)
    if (r.unconfigured.isNotEmpty() || Fix.DB in this) add(Fix.CONFIGURE)
    if (r.brokenLinks.isNotEmpty()) add(Fix.LINKS)
    if (r.leftoverTmp.isNotEmpty() || r.orphans.isNotEmpty()) add(Fix.TMP)
}

internal fun formatBytes(n: Long): String = when {
    n >= 1 shl 20 -> String.format(Locale.ROOT, "%.1f MB", n / 1048576.0)
    else -> "${n / 1024} KB"
}

/** 列几个例子：「a、b、c 等 12 个」。 */
private fun sample(items: Collection<String>, n: Int = 3): String =
    items.take(n).joinToString("、") + if (items.size > n) " 等 ${items.size} 个" else ""

internal fun SettingsActivity.buildRepair(body: LinearLayout) {
    val check = manager.envCheck.value
    val report = (check as? EnvCheck.Done)?.report
    val bad = report != null && report.damagedEnv
    val minor = report != null && !report.ok && !bad

    // 状态：图标格的颜色说明情况（危险 = 真坏了，强调色 = 正常，中性 = 检查中 / 只有残留）
    val (title, detail) = when (check) {
        EnvCheck.Idle -> "还没检查" to null
        EnvCheck.Running -> "正在检查…" to null
        is EnvCheck.Failed -> "检查失败" to check.message
        is EnvCheck.Done -> {
            val time = "检查于 " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(check.at))
            when {
                check.report.ok -> "没有发现问题" to time
                bad -> "发现 ${fixesOf(check.report).size} 项问题" to time
                else -> "有可以清理的残留文件" to "不影响使用"
            }
        }
    }
    val running = check == EnvCheck.Running || repairing
    group(body, top = 4).let { g ->
        addRow(g, row(title, detail, icon = Icon.Kind.PULSE, titleWeight = 600, minHeightDp = 76, key = "card:检查状态",
            iconTone = when {
                bad || check is EnvCheck.Failed -> Tone.DANGER
                report != null && !minor -> Tone.ACCENT
                else -> Tone.NEUTRAL
            },
            trailing = button("重新检查", BtnStyle.TONAL) { if (!running) manager.checkEnv() }.apply {
                isEnabled = !running
                alpha = if (running) 0.5f else 1f
            }).apply { setPadding(paddingLeft, paddingTop, dp(12), paddingBottom) })
    }

    if (report == null || report.ok) return
    if (report.busy) note(body, "apt 正在运行，结束后再检查和修复。")

    val fixes = fixesOf(report)
    section(body, "选择要修的项")
    group(body).let { g ->
        report.dbFiles.filter { it.restoreFrom == null }.forEach { f ->
            addRow(g, row("${f.path} 没有可用的副本", "要手动重建或重装环境",
                trailing = tag("修不了", Tone.DANGER)))
        }
        for (fix in fixes) {
            val (t, sub) = when (fix) {
                Fix.DB -> "恢复软件包数据库" to report.dbFiles.filter { it.restoreFrom != null }
                    .joinToString("；") { "${it.path} 断了，用 ${it.restoreFrom!!.substringAfterLast('/')} 恢复" }
                Fix.REINSTALL -> "重装丢了文件的包" to "${sample(report.damaged.keys)} · 要联网"
                Fix.CONFIGURE -> "继续配置没装完的包" to
                    "dpkg --configure -a" + if (report.unconfigured.isEmpty()) "（恢复数据库后要跑一次）" else "：${sample(report.unconfigured)}"
                Fix.LINKS -> "删除 ${report.brokenLinks.size} 个断掉的链接" to null
                Fix.TMP -> "清理残留文件" + (if (report.orphanBytes >= 1024) " · ${formatBytes(report.orphanBytes)}" else "") to buildList {
                    if (report.leftoverTmp.isNotEmpty()) add("${report.leftoverTmp.size} 个升级留下的旧版本")
                    if (report.orphans.isNotEmpty()) add("${report.orphans.size} 个没人用的 .l2s 文件")
                }.joinToString("，")
            }
            addRow(g, fixRow(fix, t, sub, fix !in repairUnchecked, inTerminal = fix == Fix.CONFIGURE || fix == Fix.REINSTALL))
        }
    }

    // 「修复所选」固定在底部，下面一行说明备份和终端
    val chosen = fixes.filter { it !in repairUnchecked }
    val enabled = chosen.isNotEmpty() && !repairing && !report.busy
    pinFooter(column().apply {
        // 顶上一条 1dp 细线，和滚动的内容分开
        addView(View(context).apply { setBackgroundColor(Palette.FILL) }, lp(height = dp(1)))
        addView(column().apply {
        setPadding(dp(16), dp(12), dp(16), dp(16))
        addView(button(if (repairing) "正在修复…" else "修复所选的 ${chosen.size} 项", BtnStyle.PRIMARY) {
            if (enabled) confirmRepair(report, chosen.toSet())
        }.apply {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.5f
            minHeight = dp(48)
        }, lp())
        addView(text("修复前自动备份；标「终端」的项在新会话里执行", 12f, Palette.TEXT_3).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
        }, lp(top = dp(8)))
        }, lp())
    })
}

/** 一项修复：左边复选框，标题（要在终端里跑的带「终端」标签）和说明；点整行勾选或取消。 */
private fun SettingsActivity.fixRow(fix: Fix, title: String, sub: String?, checked: Boolean, inTerminal: Boolean): View =
    row(title, sub, key = "fix:${fix.name}") {
        if (checked) repairUnchecked += fix else repairUnchecked -= fix
        requestRender()
    }.apply {
        gravity = Gravity.TOP
        setPadding(paddingLeft, dp(14), paddingRight, dp(14))
        removeViewAt(childCount - 1) // 勾选行不要箭头
        addView(checkbox(checked), 0, lp(dp(22), dp(22), top = dp(1), end = dp(14)))
        if (inTerminal) {
            val texts = getChildAt(1) as LinearLayout
            val titleView = texts.getChildAt(0)
            texts.removeViewAt(0)
            texts.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(titleView, lp(WRAP, WRAP))
                addView(tag("终端"), lp(WRAP, WRAP, start = dp(8)))
            }, 0, lp())
        }
        contentDescription = title + (if (inTerminal) "，在终端里执行" else "") + (sub?.let { "，$it" } ?: "")
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.CheckBox::class.java.name
                info.isCheckable = true
                info.isChecked = checked
            }
        }
    }

private fun SettingsActivity.confirmRepair(report: EnvDoctor.Report, fixes: Set<Fix>) {
    // 宿主上要做的，按勾选的项说（重装前也要删掉那些包里断掉的文件）
    val host = buildList {
        if (Fix.DB in fixes) add("恢复数据库")
        if (Fix.LINKS in fixes || Fix.REINSTALL in fixes) add("删除断掉的链接")
        if (Fix.TMP in fixes) add("清理残留文件")
    }
    val terminal = fixes.any { it == Fix.CONFIGURE || it == Fix.REINSTALL }
    val message = buildString {
        if (host.isNotEmpty()) append("先在 App 里" + host.joinToString("、") + "（改动前先备份）。")
        if (terminal) append(if (isEmpty()) "" else "\n").append("然后回到主屏，开一个新会话运行 dpkg / apt" +
            (if (Fix.REINSTALL in fixes) "，重装要联网" else "") + "。")
        append("\n修复期间别用 apt。")
    }
    confirm("修复所选的 ${fixes.size} 项？", message, "修复") {
        repairing = true
        requestRender()
        ui.launch {
            val result = runCatching { manager.repairEnv(report, fixes) }
            repairing = false
            repairUnchecked.clear()
            result.onFailure { e ->
                toast(if (e is EnvDoctor.BusyException) "dpkg 或 apt 正在运行，等它结束后再修" else "修复失败：${e.message ?: e.javaClass.simpleName}")
                requestRender()
                return@launch
            }
            val out = result.getOrThrow()
            val done = out.done.joinToString("，").ifEmpty { "没有要在 App 里改的" }
            val command = out.command
            if (command != null) {
                toast("$done。接着在终端里运行 dpkg / apt")
                runInTerminal(command)
            } else {
                toast(done + (out.backup?.let { "，备份在 $it" } ?: ""))
                requestRender()
            }
        }
    }
}
