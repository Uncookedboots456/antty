package dev.antty.ui.settings

import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.R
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
    EnvCheck.Idle -> tag(getString(R.string.repair_status_idle))
    EnvCheck.Running -> tag(getString(R.string.repair_status_running))
    is EnvCheck.Failed -> tag(getString(R.string.repair_status_failed), Tone.DANGER)
    is EnvCheck.Done -> when {
        c.report.ok -> tag(getString(R.string.repair_status_ok), Tone.ACCENT)
        c.report.busy -> tag(getString(R.string.repair_status_busy))
        // 只有残留文件不吓人：中性色
        !c.report.damagedEnv -> tag(getString(R.string.repair_status_cleanable))
        else -> {
            val n = fixesOf(c.report).size
            tag(resources.getQuantityString(R.plurals.repair_status_issues, n, n), Tone.DANGER)
        }
    }
}

/** 一句话说有哪些问题（首页提示条用）。 */
internal fun SettingsActivity.issueSummary(r: EnvDoctor.Report): String = buildList {
    fun plural(id: Int, n: Int) = resources.getQuantityString(id, n, n)
    if (r.dbFiles.isNotEmpty()) add(getString(R.string.repair_sum_db))
    if (r.damaged.isNotEmpty()) add(plural(R.plurals.repair_sum_damaged, r.damaged.size))
    if (r.unconfigured.isNotEmpty()) add(plural(R.plurals.repair_sum_unconfigured, r.unconfigured.size))
    // 搬过家的链接对程序来说也是断的，一起数
    val links = r.brokenLinks.size + r.relinkable.size
    if (links > 0) add(plural(R.plurals.repair_sum_links, links))
    if (r.journalPending) add(getString(R.string.repair_sum_journal))
    if (r.leftoverTmp.isNotEmpty() || r.orphans.isNotEmpty()) add(getString(R.string.repair_sum_leftovers))
}.joinToString(getString(R.string.repair_sep_clause))

/** 报告里能修的项（顺序就是页面上的顺序）。数据库没有可用副本时那一项不能修，不算在内。 */
private fun fixesOf(r: EnvDoctor.Report): List<Fix> = buildList {
    if (r.dbFiles.any { it.restoreFrom != null }) add(Fix.DB)
    if (r.damaged.isNotEmpty()) add(Fix.REINSTALL)
    if (r.unconfigured.isNotEmpty() || r.journalPending || Fix.DB in this) add(Fix.CONFIGURE)
    if (r.brokenLinks.isNotEmpty() || r.relinkable.isNotEmpty()) add(Fix.LINKS)
    if (r.leftoverTmp.isNotEmpty() || r.orphans.isNotEmpty()) add(Fix.TMP)
}

internal fun formatBytes(n: Long): String = when {
    n >= 1 shl 20 -> String.format(Locale.ROOT, "%.1f MB", n / 1048576.0)
    else -> "${n / 1024} KB"
}

/** 列几个例子：「a、b、c 等 12 个」。 */
private fun SettingsActivity.sample(items: Collection<String>, n: Int = 3): String {
    val head = items.take(n).joinToString(getString(R.string.repair_sep_item))
    return if (items.size > n) getString(R.string.repair_sample_more, head, items.size) else head
}

internal fun SettingsActivity.buildRepair(body: LinearLayout) {
    val check = manager.envCheck.value
    val report = (check as? EnvCheck.Done)?.report
    val bad = report != null && report.damagedEnv
    val minor = report != null && !report.ok && !bad

    // 状态：图标格的颜色说明情况（危险 = 真坏了，强调色 = 正常，中性 = 检查中 / 只有残留）
    val (title, detail) = when (check) {
        EnvCheck.Idle -> getString(R.string.repair_title_idle) to null
        EnvCheck.Running -> getString(R.string.repair_title_running) to null
        is EnvCheck.Failed -> getString(R.string.repair_status_failed) to check.message
        is EnvCheck.Done -> {
            val locale = resources.configuration.locales[0]
            val time = getString(R.string.repair_checked_at,
                SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "Hm"), locale).format(Date(check.at)))
            when {
                check.report.ok -> getString(R.string.repair_title_ok) to time
                bad -> {
                    val n = fixesOf(check.report).size
                    resources.getQuantityString(R.plurals.repair_title_found, n, n) to time
                }
                else -> getString(R.string.repair_title_leftover) to getString(R.string.repair_harmless)
            }
        }
    }
    val running = check == EnvCheck.Running || repairing
    group(body, top = 4).let { g ->
        addRow(g, row(title, detail, icon = Icon.Kind.PULSE, titleWeight = 600, minHeightDp = 76, key = "card:check_status",
            iconTone = when {
                bad || check is EnvCheck.Failed -> Tone.DANGER
                report != null && !minor -> Tone.ACCENT
                else -> Tone.NEUTRAL
            },
            trailing = button(getString(R.string.repair_recheck), BtnStyle.TONAL) { if (!running) manager.checkEnv() }.apply {
                isEnabled = !running
                alpha = if (running) 0.5f else 1f
            }).apply { setPadding(paddingLeft, paddingTop, dp(12), paddingBottom) })
    }

    if (report == null || report.ok) return
    if (report.busy) note(body, getString(R.string.repair_busy_note))

    val fixes = fixesOf(report)
    section(body, getString(R.string.repair_section_choose))
    group(body).let { g ->
        report.dbFiles.filter { it.restoreFrom == null }.forEach { f ->
            addRow(g, row(getString(R.string.repair_no_copy, f.path), getString(R.string.repair_no_copy_sub),
                trailing = tag(getString(R.string.repair_cannot_fix), Tone.DANGER)))
        }
        for (fix in fixes) {
            val (t, sub) = when (fix) {
                Fix.DB -> getString(R.string.repair_fix_db) to report.dbFiles.filter { it.restoreFrom != null }
                    .joinToString(getString(R.string.repair_sep_semi)) {
                        getString(R.string.repair_fix_db_sub, it.path, it.restoreFrom!!.substringAfterLast('/'))
                    }
                Fix.REINSTALL -> getString(R.string.repair_fix_reinstall) to
                    getString(R.string.repair_fix_reinstall_sub, sample(
                        (report.damaged.keys - report.removeWanted).ifEmpty { report.removeWanted }))
                Fix.CONFIGURE -> getString(R.string.repair_fix_configure) to when {
                    report.unconfigured.isNotEmpty() -> getString(R.string.repair_fix_configure_list, sample(report.unconfigured))
                    report.journalPending && report.dbFiles.none { it.restoreFrom != null } -> getString(R.string.repair_fix_configure_journal)
                    else -> getString(R.string.repair_fix_configure_after_db)
                }
                // 断掉的删掉，搬过家的改指到新位置；两样都有时标题说删除，说明里补一句改指
                Fix.LINKS -> if (report.brokenLinks.isNotEmpty())
                    resources.getQuantityString(R.plurals.repair_fix_links, report.brokenLinks.size, report.brokenLinks.size) to
                        report.relinkable.size.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.repair_fix_relink, it, it) }
                else resources.getQuantityString(R.plurals.repair_fix_relink, report.relinkable.size, report.relinkable.size) to null
                Fix.TMP -> (if (report.orphanBytes >= 1024) getString(R.string.repair_fix_tmp_size, formatBytes(report.orphanBytes))
                    else getString(R.string.repair_fix_tmp)) to buildList {
                    if (report.leftoverTmp.isNotEmpty()) add(resources.getQuantityString(R.plurals.repair_tmp_old, report.leftoverTmp.size, report.leftoverTmp.size))
                    if (report.orphans.isNotEmpty()) add(resources.getQuantityString(R.plurals.repair_tmp_orphans, report.orphans.size, report.orphans.size))
                }.joinToString(getString(R.string.repair_sep_clause))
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
        addView(button(if (repairing) getString(R.string.repair_button_working) else resources.getQuantityString(R.plurals.repair_button_fix, chosen.size, chosen.size), BtnStyle.PRIMARY) {
            if (enabled) confirmRepair(report, chosen.toSet())
        }.apply {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.5f
            minHeight = dp(48)
        }, lp())
        addView(text(getString(R.string.repair_footer), 12f, Palette.TEXT_3).apply {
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
                addView(tag(getString(R.string.repair_tag_terminal)), lp(WRAP, WRAP, start = dp(8)))
            }, 0, lp())
        }
        contentDescription = (if (inTerminal) context.getString(R.string.repair_cd_terminal, title) else title).let { base ->
            if (sub != null) context.getString(R.string.repair_cd_sub, base, sub) else base
        }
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
        if (Fix.DB in fixes) add(getString(R.string.repair_step_db))
        if (Fix.LINKS in fixes && report.relinkable.isNotEmpty()) add(getString(R.string.repair_step_relink))
        // 只有搬过家的链接时什么都不删；重装前删的是受损包里断掉的文件
        if ((Fix.LINKS in fixes && report.brokenLinks.isNotEmpty()) ||
            (Fix.REINSTALL in fixes && report.damaged.values.any { it.isNotEmpty() })) add(getString(R.string.repair_step_links))
        if (Fix.TMP in fixes) add(getString(R.string.repair_step_tmp))
    }
    val terminal = fixes.any { it == Fix.CONFIGURE || it == Fix.REINSTALL }
    val message = buildString {
        if (host.isNotEmpty()) append(getString(R.string.repair_confirm_host, host.joinToString(getString(R.string.repair_sep_item))))
        if (terminal) {
            if (isNotEmpty()) append("\n")
            append(getString(if (Fix.REINSTALL in fixes) R.string.repair_confirm_terminal_net else R.string.repair_confirm_terminal))
        }
        append("\n").append(getString(R.string.repair_confirm_no_apt))
    }
    confirm(resources.getQuantityString(R.plurals.repair_confirm_title, fixes.size, fixes.size), message, getString(R.string.repair_confirm_action)) {
        repairing = true
        requestRender()
        ui.launch {
            val result = runCatching { manager.repairEnv(report, fixes) }
            repairing = false
            repairUnchecked.clear()
            result.onFailure { e ->
                toast(if (e is EnvDoctor.BusyException) getString(R.string.repair_toast_busy) else getString(R.string.repair_toast_failed, e.message ?: e.javaClass.simpleName))
                requestRender()
                return@launch
            }
            val out = result.getOrThrow()
            val done = out.done.joinToString(getString(R.string.repair_sep_clause)) { doneText(it) }.ifEmpty { getString(R.string.repair_toast_nothing) }
            val command = out.command
            if (command != null) {
                toast(getString(R.string.repair_toast_then_terminal, done))
                runInTerminal(command)
            } else {
                toast(out.backup?.let { getString(R.string.repair_toast_backup, done, it) } ?: done)
                requestRender()
            }
        }
    }
}

/** 已完成的一件事，按种类查资源。 */
private fun SettingsActivity.doneText(d: EnvDoctor.Done): String = when (d) {
    is EnvDoctor.Done.RestoredDb -> getString(R.string.repair_done_restored, d.from, d.path)
    is EnvDoctor.Done.RemovedLinks -> resources.getQuantityString(R.plurals.repair_done_links, d.count, d.count)
    is EnvDoctor.Done.Repointed -> resources.getQuantityString(R.plurals.repair_done_relink, d.count, d.count)
    is EnvDoctor.Done.RemovedTmp -> resources.getQuantityString(R.plurals.repair_done_tmp, d.count, d.count)
    is EnvDoctor.Done.RemovedOrphans -> resources.getQuantityString(R.plurals.repair_done_orphans, d.count, d.count)
}
