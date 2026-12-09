package dev.antty.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings as SystemSettings
import android.widget.LinearLayout
import dev.antty.settings.BridgeConfig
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

    section(body, "运行身份")
    group(body).let { g ->
        addRow(g, row("环境里没有真 root", "proot 显示的 root 是假的，仍是 App 身份；以后的 chroot 模式进入后立即降权",
            trailing = tag("强制")))
    }

    section(body, "桥接（所有 adb / su 调用都经过这里审批）")
    group(body).let { g ->
        addRow(g, row("ADB 桥接", "内置 adb 客户端 + 无线调试配对，还没实现", todo = true))
        addRow(g, row("Root 桥接", "su 请求转发到宿主，由 su 管理器授权", trailing = tag("每次批准")))
    }
    note(body, "su 一律算高风险，每次都要批准，不能记住。", top = 6)

    section(body, "已记住的授权（按完整命令；高风险操作不能记住）")
    group(body).let { g ->
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        var any = false
        remembered.global.sorted().forEach { key ->
            any = true
            val at = bridge.globalGrants[key]?.let { "全局 · 记住于 " + time.format(Date(it)) } ?: "全局"
            addRow(g, grantRow(key, at, "global") { manager.approvals.revoke(null, key) })
        }
        // 会话按主屏标签上的名字叫（「会话 Debian 2」），按主屏顺序排；已关闭的排最后
        val openSessions = manager.sessions
        fun indexOf(session: String) = openSessions.indexOfFirst { it.id == session }.let { if (it < 0) Int.MAX_VALUE else it }
        remembered.sessions.entries.sortedWith(compareBy({ indexOf(it.key) }, { it.key })).forEach { (session, keys) ->
            val i = indexOf(session)
            val name = if (i == Int.MAX_VALUE) "已关闭的会话" else "会话 ${openSessions[i].name}"
            keys.sorted().forEach { key ->
                any = true
                addRow(g, grantRow(key, "仅本会话 · $name", session, idNote = "会话编号 $session") {
                    manager.approvals.revoke(session, key)
                })
            }
        }
        if (!any) addRow(g, row("暂无", "批准卡片上点「允许并记住」后会出现在这里"))
    }

    section(body, "等待批准超时")
    group(body).let { g ->
        addRow(g, row("超时时间", value = formatTimeout(bridge.timeoutSec)) { pickTimeout() })
        addRow(g, row("超时后", "拒绝，并把原因告诉 Agent", trailing = tag("固定")))
    }

    section(body, "危险", Palette.DANGER)
    group(body, stroke = Palette.DANGER, dashed = true, strokeDp = 2f).let { g ->
        addRow(g, toggleRow("允许记住为「全局」", "开启后批准卡片才出现「全局」选项", bridge.allowGlobal) { on ->
            if (on) enableGlobal() else disableGlobal()
        })
    }

    group(body).let { g ->
        (g.layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        val ignoring = runCatching { getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        addRow(g, row(
            "后台运行策略 · 电池优化",
            if (ignoring) "不受电池优化限制，后台会话不容易被系统结束" else "受电池优化限制：关掉界面后，系统可能结束后台会话",
            value = if (ignoring) "不受限" else "受限",
        ) { openBatterySettings() })
        // 设计稿这一行是「后台运行策略 · 电池优化 · 存储」；存储还没做，单列一行
        addRow(g, row("存储", "让环境访问手机的共享存储", todo = true))
    }

    note(body, "这些设置只能在这里改，不在配置文件里，环境里的 Agent 改不了。", top = 12)
}

/**
 * 一条已记住的授权。[owner] 是「global」或会话 id，和命令一起做 tag（同一条命令可能全局、几个会话都记了）。
 * [idNote] 只给读屏（比如会话的原始编号，界面上显示的是标签名「会话 Debian」）。
 */
private fun SettingsActivity.grantRow(command: String, scope: String, owner: String, idNote: String? = null, onRevoke: () -> Unit) =
    row(command, scope, titleMono = true, key = "grant:$owner:$command",
        trailing = button("撤销", BtnStyle.OUTLINE, 12f) { onRevoke() }.apply {
            tag = "revoke:$owner:$command"
            contentDescription = "撤销 $command（$scope）"
        }).apply {
        contentDescription = "$command，$scope" + if (idNote != null) "，$idNote" else ""
    }

internal fun formatTimeout(sec: Int): String = when {
    sec < 60 -> "$sec 秒"
    sec % 60 == 0 -> "${sec / 60} 分钟"
    else -> "${sec / 60} 分 ${sec % 60} 秒"
}

private fun SettingsActivity.pickTimeout() {
    val cur = store.bridge.value.timeoutSec
    val choices = BridgeConfig.TIMEOUT_CHOICES
    choose("等待批准超时", "超时一律拒绝，并把原因告诉调用方。只影响之后发出的请求。",
        choices.map { formatTimeout(it) }, choices.indexOf(cur)) { i ->
        store.updateBridge { it.copy(timeoutSec = choices[i]) }
    }
}

private fun SettingsActivity.enableGlobal() {
    confirm(
        "允许记住为「全局」？",
        "打开后，批准卡片上可以把一条命令记成「全局」：之后任何会话（包括 Agent）再执行这条完整命令都不再问你，重启后也有效。\n\n" +
            "高风险操作（su、卸载、删除等）仍然每次都问。关掉这个开关会清除所有全局授权。",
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
