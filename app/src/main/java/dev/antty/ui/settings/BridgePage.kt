package dev.antty.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings as SystemSettings
import android.widget.LinearLayout
import dev.antty.settings.BridgeConfig
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * 权限与桥接（画布 06）。
 *
 * 这一页的审批项（超时、允许全局）存在 BridgeConfig：只在 App 私有目录，不在配置文件里，
 * 环境里的人和 Agent 都改不了（安全底线 2）。已记住的授权来自审批中心，撤销立刻生效。
 */

internal fun SettingsActivity.buildBridge(body: LinearLayout) {
    val bridge = store.bridge.value
    val remembered = manager.approvals.remembered.value

    section(body, "运行身份", top = 12)
    group(body).let { g ->
        addRow(g, row("环境里没有真 root", icon = Icon.Kind.USER, trailing = tag("强制")))
    }

    section(body, "桥接")
    group(body).let { g ->
        addRow(g, row("Root 桥接", icon = Icon.Kind.SHIELD, trailing = tag("每次批准")))
        addRow(g, row("ADB 桥接", icon = Icon.Kind.PHONE, todo = true))
    }

    section(body, "已记住的授权")
    group(body).let { g ->
        val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        var any = false
        remembered.global.sorted().forEach { key ->
            any = true
            val at = bridge.globalGrants[key]?.let { "记住于 " + time.format(Date(it)) } ?: "记住时间不明"
            addRow(g, grantRow(key, at, "global", global = true) { manager.approvals.revoke(null, key) })
        }
        // 会话按主屏标签上的名字叫（「Debian 2」），按主屏顺序排；已关闭的排最后
        val openSessions = manager.sessions
        fun indexOf(session: String) = openSessions.indexOfFirst { it.id == session }.let { if (it < 0) Int.MAX_VALUE else it }
        remembered.sessions.entries.sortedWith(compareBy({ indexOf(it.key) }, { it.key })).forEach { (session, keys) ->
            val i = indexOf(session)
            val name = if (i == Int.MAX_VALUE) "已关闭的会话" else openSessions[i].name
            keys.sorted().forEach { key ->
                any = true
                addRow(g, grantRow(key, "仅本会话 · $name", session, idNote = "会话编号 $session") {
                    manager.approvals.revoke(session, key)
                })
            }
        }
        if (!any) addRow(g, row("暂无"))
    }

    section(body, "等待批准")
    group(body).let { g ->
        addRow(g, row("超时时间", value = formatTimeout(bridge.timeoutSec)) { pickTimeout() })
    }

    section(body, "后台运行")
    group(body).let { g ->
        val ignoring = runCatching { getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        addRow(g, row(
            "电池优化",
            if (ignoring) null else "后台会话可能被系统结束",
            icon = Icon.Kind.BATTERY,
            value = if (ignoring) "不受限" else "受限",
        ) { openBatterySettings() })
        addRow(g, row("存储", icon = Icon.Kind.FOLDER, todo = true))
    }

    // 危险操作：标题用危险色、图标是危险色淡底，不画虚线框
    section(body, "危险操作", color = Palette.DANGER)
    group(body).let { g ->
        addRow(g, toggleRow("允许记住为「全局」", null, bridge.allowGlobal,
            icon = Icon.Kind.ALERT, iconTone = Tone.DANGER) { on ->
            if (on) enableGlobal() else disableGlobal()
        })
    }
    note(body, "这一页不在配置文件里，Agent 改不了。")
}

/**
 * 一条已记住的授权：等宽的命令，下面是范围（全局的带危险色标签）和记住时间，右边「撤销」。
 * [owner] 是「global」或会话 id，和命令一起做 tag（同一条命令可能全局、几个会话都记了）。
 * [idNote] 只给读屏（比如会话的原始编号，界面上显示的是标签名）。
 */
private fun SettingsActivity.grantRow(command: String, scope: String, owner: String, idNote: String? = null, global: Boolean = false, onRevoke: () -> Unit) =
    row(command, if (global) null else scope, titleMono = true, key = "grant:$owner:$command",
        trailing = button("撤销", BtnStyle.GHOST) { onRevoke() }.apply {
            tag = "revoke:$owner:$command"
            contentDescription = "撤销 $command（" + (if (global) "全局，" else "") + "$scope）"
        }).apply {
        setPadding(paddingLeft, paddingTop, dp(4), paddingBottom)
        if (global) (getChildAt(0) as LinearLayout).addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(tag("全局", Tone.DANGER), lp(WRAP, WRAP, end = dp(6)))
            addView(text(scope, 13f, Palette.TEXT_DIM))
        }, lp(top = dp(4)))
        contentDescription = "$command，" + (if (global) "全局，" else "") + scope + if (idNote != null) "，$idNote" else ""
    }

internal fun formatTimeout(sec: Int): String = when {
    sec < 60 -> "$sec 秒"
    sec % 60 == 0 -> "${sec / 60} 分钟"
    else -> "${sec / 60} 分 ${sec % 60} 秒"
}

private fun SettingsActivity.pickTimeout() {
    val cur = store.bridge.value.timeoutSec
    val choices = BridgeConfig.TIMEOUT_CHOICES
    choose("等待批准超时", "超时即拒绝",
        choices.map { formatTimeout(it) }, choices.indexOf(cur)) { i ->
        store.updateBridge { it.copy(timeoutSec = choices[i]) }
    }
}

private fun SettingsActivity.enableGlobal() {
    confirm(
        "允许记住为「全局」？",
        "记成「全局」的命令，之后任何会话（包括 Agent）执行都不再问你，重启后仍有效。高风险操作仍然每次都问。",
        "仍然打开",
        danger = true,
        onCancel = { requestRender() },
    ) { store.updateBridge { it.copy(allowGlobal = true) } }
}

private fun SettingsActivity.disableGlobal() {
    val n = manager.approvals.remembered.value.global.size
    if (n == 0) {
        store.updateBridge { it.copy(allowGlobal = false) }
        return
    }
    confirm(
        "关闭「全局」？",
        "会清除 $n 条全局授权，之后这些命令要重新批准。",
        "关闭并清除",
        danger = true,
        onCancel = { requestRender() },
    ) { store.updateBridge { it.copy(allowGlobal = false) } }
}

/** 打开系统的电池优化设置；打不开就退到本应用的详情页。 */
private fun SettingsActivity.openBatterySettings() {
    val ok = runCatching { startActivity(Intent(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }.isSuccess
    if (!ok) runCatching {
        startActivity(Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }.onFailure { toast("打不开系统设置") }
}
