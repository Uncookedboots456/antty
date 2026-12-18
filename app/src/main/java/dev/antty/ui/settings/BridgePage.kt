package dev.antty.ui.settings

import android.content.Intent
import android.net.Uri
import android.text.format.DateFormat
import android.os.PowerManager
import android.provider.Settings as SystemSettings
import android.widget.LinearLayout
import dev.antty.settings.BridgeConfig
import dev.antty.priv.PrivilegeSource
import dev.antty.priv.SourceStatus
import kotlinx.coroutines.launch
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.R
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

    section(body, getString(R.string.bridge_section_identity), top = 12)
    group(body).let { g ->
        addRow(g, row(getString(R.string.bridge_no_real_root), icon = Icon.Kind.USER, trailing = tag(getString(R.string.bridge_tag_enforced))))
    }

    section(body, getString(R.string.bridge_section_bridges))
    group(body).let { g ->
        addRow(g, row(getString(R.string.bridge_root), icon = Icon.Kind.SHIELD, trailing = tag(getString(R.string.bridge_tag_each_time))))
        addRow(g, row(getString(R.string.bridge_adb), icon = Icon.Kind.PHONE, trailing = tag(getString(R.string.bridge_tag_approval))))
    }

    // 特权来源（architecture.md 2.3 / 2.9）：由 HostRouter 里登记的来源生成，不写死。行只写名字和状态；
    // 能连的给一个「连接」按钮（Shizuku 在这里才弹授权，桥接请求不弹）。完整的来源设置（优先使用哪个）在 D6。
    section(body, getString(R.string.bridge_section_sources))
    group(body).let { g ->
        manager.router.sources.forEach { src -> addRow(g, sourceRow(src)) }
    }

    section(body, getString(R.string.bridge_section_grants))
    group(body).let { g ->
        val time = SimpleDateFormat(DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMddHHmm"), Locale.getDefault())
        var any = false
        remembered.global.sorted().forEach { key ->
            any = true
            val at = bridge.globalGrants[key]?.let { getString(R.string.bridge_remembered_at, time.format(Date(it))) } ?: getString(R.string.bridge_remembered_unknown)
            addRow(g, grantRow(key, at, "global", global = true) { manager.approvals.revoke(null, key) })
        }
        // 会话按主屏标签上的名字叫（「Debian 2」），按主屏顺序排；已关闭的排最后
        val openSessions = manager.sessions
        fun indexOf(session: String) = openSessions.indexOfFirst { it.id == session }.let { if (it < 0) Int.MAX_VALUE else it }
        remembered.sessions.entries.sortedWith(compareBy({ indexOf(it.key) }, { it.key })).forEach { (session, keys) ->
            val i = indexOf(session)
            val name = if (i == Int.MAX_VALUE) getString(R.string.bridge_closed_session) else openSessions[i].name
            keys.sorted().forEach { key ->
                any = true
                addRow(g, grantRow(key, getString(R.string.bridge_scope_session, name), session, idNote = getString(R.string.bridge_session_id, session)) {
                    manager.approvals.revoke(session, key)
                })
            }
        }
        if (!any) addRow(g, row(getString(R.string.bridge_none)))
    }

    section(body, getString(R.string.bridge_section_waiting))
    group(body).let { g ->
        addRow(g, row(getString(R.string.bridge_timeout), value = formatTimeout(bridge.timeoutSec)) { pickTimeout() })
    }

    section(body, getString(R.string.bridge_section_background))
    group(body).let { g ->
        val ignoring = runCatching { getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) }.getOrDefault(false)
        addRow(g, row(
            getString(R.string.bridge_battery),
            if (ignoring) null else getString(R.string.bridge_battery_warn),
            icon = Icon.Kind.BATTERY,
            value = getString(if (ignoring) R.string.bridge_battery_unrestricted else R.string.bridge_battery_restricted),
        ) { openBatterySettings() })
        addRow(g, row(getString(R.string.bridge_storage), icon = Icon.Kind.FOLDER, todo = true))
    }

    // 危险操作：标题用危险色、图标是危险色淡底，不画虚线框
    section(body, getString(R.string.bridge_section_danger), color = Palette.DANGER)
    group(body).let { g ->
        addRow(g, toggleRow(getString(R.string.bridge_allow_global), null, bridge.allowGlobal,
            icon = Icon.Kind.ALERT, iconTone = Tone.DANGER) { on ->
            if (on) enableGlobal() else disableGlobal()
        })
    }
    note(body, getString(R.string.bridge_note_private))
}

/**
 * 一条已记住的授权：等宽的命令，下面是范围（全局的带危险色标签）和记住时间，右边「撤销」。
 * [owner] 是「global」或会话 id，和命令一起做 tag（同一条命令可能全局、几个会话都记了）。
 * [idNote] 只给读屏（比如会话的原始编号，界面上显示的是标签名）。
 */
private fun SettingsActivity.grantRow(command: String, scope: String, owner: String, idNote: String? = null, global: Boolean = false, onRevoke: () -> Unit) =
    row(command, if (global) null else scope, titleMono = true, key = "grant:$owner:$command",
        trailing = button(getString(R.string.common_revoke), BtnStyle.GHOST) { onRevoke() }.apply {
            tag = "revoke:$owner:$command"
            contentDescription = getString(if (global) R.string.bridge_revoke_cd_global else R.string.bridge_revoke_cd, command, scope)
        }).apply {
        setPadding(paddingLeft, paddingTop, dp(4), paddingBottom)
        if (global) (getChildAt(0) as LinearLayout).addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(tag(getString(R.string.bridge_tag_global), Tone.DANGER), lp(WRAP, WRAP, end = dp(6)))
            addView(text(scope, 13f, Palette.TEXT_DIM))
        }, lp(top = dp(4)))
        contentDescription = getString(if (global) R.string.bridge_grant_cd_global else R.string.bridge_grant_cd, command, scope) +
            if (idNote != null) ", $idNote" else ""
    }

internal fun SettingsActivity.formatTimeout(sec: Int): String = when {
    sec < 60 -> getString(R.string.bridge_seconds, sec)
    sec % 60 == 0 -> getString(R.string.bridge_minutes, sec / 60)
    else -> getString(R.string.bridge_min_sec, sec / 60, sec % 60)
}

private fun SettingsActivity.pickTimeout() {
    val cur = store.bridge.value.timeoutSec
    val choices = BridgeConfig.TIMEOUT_CHOICES
    choose(getString(R.string.bridge_timeout_title), getString(R.string.bridge_timeout_note),
        choices.map { formatTimeout(it) }, choices.indexOf(cur)) { i ->
        store.updateBridge { it.copy(timeoutSec = choices[i]) }
    }
}

private fun SettingsActivity.enableGlobal() {
    confirm(
        getString(R.string.bridge_enable_title),
        getString(R.string.bridge_enable_msg),
        getString(R.string.bridge_enable_confirm),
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
        getString(R.string.bridge_disable_title),
        resources.getQuantityString(R.plurals.bridge_disable_msg, n, n),
        getString(R.string.bridge_disable_confirm),
        danger = true,
        onCancel = { requestRender() },
    ) { store.updateBridge { it.copy(allowGlobal = false) } }
}

/** 打开系统的电池优化设置；打不开就退到本应用的详情页。 */
private fun SettingsActivity.openBatterySettings() {
    val ok = runCatching { startActivity(Intent(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }.isSuccess
    if (!ok) runCatching {
        startActivity(Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }.onFailure { toast(getString(R.string.bridge_cannot_open_settings)) }
}

private fun SettingsActivity.sourceRow(src: PrivilegeSource): android.view.View {
    val name = when (src.id) {
        "shizuku" -> getString(R.string.bridge_source_shizuku)
        "root" -> getString(R.string.bridge_source_root)
        else -> src.id
    }
    val st = src.status.value
    val status = when (st) {
        is SourceStatus.Ready -> getString(R.string.bridge_source_ready, if (st.uid == 0) "root" else "shell")
        SourceStatus.Available -> getString(R.string.bridge_source_available)
        SourceStatus.Connecting -> getString(R.string.bridge_source_connecting)
        is SourceStatus.Unavailable -> sourceCodeText(st.code)
    }
    // 没授权 / 被拒绝 / 起不来时可以再试；没装、没运行、没 root 点了也没用
    val canConnect = when (st) {
        SourceStatus.Available -> true
        is SourceStatus.Unavailable -> st.code in CONNECTABLE
        else -> false
    }
    val trailing = if (canConnect) button(getString(R.string.bridge_source_connect), sizeSp = 14f) {
        manager.scope.launch {
            runCatching { src.connect(interactive = true) }
        }
    } else null
    return row(name, status, icon = if (src.id == "root") Icon.Kind.SHIELD else Icon.Kind.PHONE, trailing = trailing, key = "row:source:${src.id}")
}

private val CONNECTABLE = setOf("shizuku_not_granted", "shizuku_denied", "shizuku_bind_failed", "root_denied", "root_timeout", "root_failed")

private fun SettingsActivity.sourceCodeText(code: String): String = getString(
    when (code) {
        "shizuku_not_installed" -> R.string.bridge_source_shizuku_not_installed
        "shizuku_not_running" -> R.string.bridge_source_shizuku_not_running
        "shizuku_not_granted" -> R.string.bridge_source_shizuku_not_granted
        "shizuku_denied" -> R.string.bridge_source_shizuku_denied
        "shizuku_too_old" -> R.string.bridge_source_shizuku_too_old
        "shizuku_bind_failed" -> R.string.bridge_source_shizuku_bind_failed
        "no_root" -> R.string.bridge_source_no_root
        "root_denied" -> R.string.bridge_source_root_denied
        "root_timeout" -> R.string.bridge_source_root_timeout
        "root_failed" -> R.string.bridge_source_root_failed
        else -> R.string.bridge_source_unavailable
    },
)
