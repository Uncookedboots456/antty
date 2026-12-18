package dev.antty.ui.settings

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.R
import dev.antty.sandbox.Catalog
import dev.antty.sandbox.Compat
import dev.antty.sandbox.EnvManifest
import dev.antty.sandbox.EnvStore
import dev.antty.sandbox.Oci
import dev.antty.sandbox.RootfsInstaller
import dev.antty.session.EnvJobs
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp

/*
 * 环境与插件（architecture.md 1.4）：环境列表、新建（内置 / 导入文件 / OCI 镜像 / 签名的发行版目录）、每个环境的详情页
 * （改名、设为默认、重置、备份、克隆、删除），以及正在做的环境任务（EnvJobs）的进度和结果。
 */

// ---------- 列表 ----------

internal fun SettingsActivity.buildEnv(body: LinearLayout) {
    jobCard(body)
    val dirs = manager.dirs
    val envs = manager.envs.list()
    val defaultId = manager.defaultEnv().id
    section(body, getString(R.string.session_envs), top = 12,
        action = if (dirs.nativeReady()) getString(R.string.env_new) to { newEnv() } else null)
    group(body).let { g ->
        if (!dirs.nativeReady() || envs.isEmpty()) {
            val status = if (!dirs.nativeReady()) tag(getString(R.string.session_env_unsupported), Tone.DANGER)
            else tag(getString(R.string.session_env_not_installed))
            addRow(g, row(RootfsInstaller.DISTRO_NAME, "${RootfsInstaller.BUNDLED_VERSION} · proot",
                icon = Icon.Kind.LAYERS, iconTone = Tone.ACCENT, titleWeight = 600, trailing = status, minHeightDp = 72))
        }
        for (env in envs) {
            val update = manager.envs.bundledUpdate(env)
            val m = env.manifest
            val status: TextView? = when {
                update != null -> tag(getString(R.string.session_env_update), Tone.ACCENT)
                env.id == defaultId -> tag(getString(R.string.env_default))
                else -> null
            }
            addRow(g, row(env.name, m.os?.prettyName ?: m.os?.name, icon = Icon.Kind.LAYERS,
                iconTone = if (env.id == defaultId) Tone.ACCENT else Tone.NEUTRAL, titleWeight = 600,
                trailing = status, minHeightDp = 72, key = "row:env:${env.id}") { openEnv(env.id) })
        }
        addRow(g, row(getString(R.string.session_env_repair), icon = Icon.Kind.PULSE, trailing = repairStatusTag(), key = "row:env_repair") { push(Screen.REPAIR) })
        addRow(g, row("SSH", icon = Icon.Kind.KEY, todo = true))
    }

    section(body, getString(R.string.session_plugins))
    group(body).let { g ->
        addRow(g, row("Android Shell", icon = Icon.Kind.PROMPT, todo = true))
        addRow(g, row(getString(R.string.session_vm_avf), icon = Icon.Kind.CUBE, todo = true))
    }
}

private fun SettingsActivity.openEnv(id: String) {
    selectedEnv = id
    push(Screen.ENV_DETAIL)
}

/** 新建：内置 / 导入文件 / 镜像 / 目录。 */
private fun SettingsActivity.newEnv() {
    if (manager.jobs.busy) { toast(getString(R.string.env_busy)); return }
    val options = listOf(
        getString(R.string.env_new_builtin),
        getString(R.string.env_new_import),
        getString(R.string.env_new_oci),
        getString(R.string.env_new_catalog),
    )
    choose(getString(R.string.env_new), null, options, -1) { i ->
        when (i) {
            0 -> manager.jobs.createBundled()
            1 -> pickRootfs()
            2 -> askOci()
            else -> openCatalog()
        }
    }
}

/** 系统文件选择器选 tar 包（各家文件管理器给 .tar.xz 的类型不一样，不按类型筛）。 */
private fun SettingsActivity.pickRootfs() {
    val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-tar", "application/gzip", "application/x-gzip", "application/x-xz",
            "application/x-compressed-tar", "application/octet-stream", "*/*"))
    }
    runCatching { startActivityForResult(intent, pickRootfsRequest) }.onFailure { toast(getString(R.string.env_error_io)) }
}

/** 选好文件：后台复制、算 SHA-256，好了会停在等确认（[jobCard] 弹确认框）。 */
internal fun SettingsActivity.onRootfsPicked(uri: Uri) {
    val name = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
    if (!manager.jobs.inspectImport(uri, name)) toast(getString(R.string.env_busy))
}

private fun SettingsActivity.askOci() {
    textInput(getString(R.string.env_new_oci), getString(R.string.env_oci_msg), "", "ubuntu:24.04",
        getString(R.string.env_oci_action), mono = true,
        validate = { v -> if (runCatching { Oci.parseReference(v) }.isSuccess) null else getString(R.string.env_oci_error) },
    ) { v -> if (!manager.jobs.pullOci(v.trim())) toast(getString(R.string.env_busy)) }
}

/**
 * 发行版目录：后台取目录（网上那份 + 内置副本，签名验过），回主线程列出可装的发行版，点一个后确认再装。
 * 取不到（签名不对、没网又没有内置副本）就报错。
 */
private fun SettingsActivity.openCatalog() {
    if (manager.jobs.busy) { toast(getString(R.string.env_busy)); return }
    toast(getString(R.string.env_catalog_loading))
    manager.jobs.loadCatalog { result ->
        runOnUiThread {
            if (isFinishing) return@runOnUiThread
            result.onSuccess { showCatalog(it) }.onFailure {
                val code = EnvJobs.failureCode(it)
                toast(getString(R.string.env_failed) + " · " + errorText(code))
            }
        }
    }
}

private fun SettingsActivity.showCatalog(loaded: Catalog.Loaded) {
    val entries = loaded.doc.distros
    val options = entries.map { "${it.name} ${it.version} · ${formatBytes(it.size)}" }
    val note = if (loaded.from == Catalog.From.BUNDLED) getString(R.string.env_catalog_offline) else null
    choose(getString(R.string.env_catalog_title), note, options, -1) { i ->
        val e = entries[i]
        Sheet(this, bottom = false)
            .title(getString(R.string.env_catalog_install_title, "${e.name} ${e.version}"))
            .message(getString(R.string.env_catalog_install_msg) + "\n\nSHA-256\n" + e.sha256)
            .apply { content.addView(tag(getString(R.string.env_verified), Tone.ACCENT), lp(WRAP, WRAP, top = dp(12))) }
            .buttons(
                Triple(getString(R.string.common_cancel), BtnStyle.TONAL) { },
                Triple(getString(R.string.env_catalog_install_action), BtnStyle.PRIMARY) {
                    if (!manager.jobs.installCatalog(e)) toast(getString(R.string.env_busy))
                },
            )
            .show()
    }
}

// ---------- 详情 ----------

internal fun SettingsActivity.buildEnvDetail(body: LinearLayout) {
    jobCard(body)
    val env = selectedEnv?.let { manager.envs.get(it) }?.takeIf { manager.envs.isReady(it.dirs) }
    if (env == null) {
        // 刚删掉（或被别处删了）：回到列表，结果在列表顶上的提示条里
        note(body, getString(R.string.env_missing), top = 12)
        body.post { if (screen == Screen.ENV_DETAIL && !isFinishing) back() }
        return
    }
    val m = env.manifest
    val isDefault = manager.defaultEnv().id == env.id

    group(body, top = 4).let { g ->
        addRow(g, row(getString(R.string.env_name), value = env.name, key = "row:env_name") { rename(env) })
        if (isDefault) addRow(g, row(getString(R.string.env_is_default), key = "row:env_default"))
        else addRow(g, row(getString(R.string.env_set_default), key = "row:env_default") { manager.setDefaultEnv(env.id) })
    }

    section(body, getString(R.string.env_details))
    group(body).let { g ->
        val source = when (m.source.kind) {
            EnvManifest.SOURCE_BUNDLED -> getString(R.string.env_source_bundled)
            EnvManifest.SOURCE_IMPORTED -> getString(R.string.env_source_imported)
            EnvManifest.SOURCE_OCI -> getString(R.string.env_source_oci)
            EnvManifest.SOURCE_CATALOG -> getString(R.string.env_source_catalog)
            else -> m.source.kind
        }
        val unverified = m.source.kind == EnvManifest.SOURCE_IMPORTED || m.source.kind == EnvManifest.SOURCE_OCI
        val subtitle = when {
            unverified -> getString(R.string.env_unverified)
            m.source.kind == EnvManifest.SOURCE_CATALOG -> getString(R.string.env_verified)
            else -> null
        }
        addRow(g, row(getString(R.string.env_source), subtitle,
            value = source, key = "row:env_source"))
        m.source.fileName?.let { addRow(g, row(getString(R.string.env_file), value = it, key = "row:env_file")) }
        m.source.ref?.let { addRow(g, row(getString(R.string.env_image), value = it, valueMono = true, key = "row:env_image")) }
        m.source.sha256?.let { h -> addRow(g, copyRow("SHA-256", h)) }
        m.source.digest?.let { d -> addRow(g, copyRow(getString(R.string.env_digest), d)) }
        if (m.source.kind == EnvManifest.SOURCE_BUNDLED && m.source.version.isNotEmpty()) {
            addRow(g, row(getString(R.string.env_version), value = m.source.version, valueMono = true, key = "row:env_version"))
        }
        addRow(g, row(getString(R.string.env_system), value = m.os?.prettyName ?: m.os?.name ?: m.os?.id ?: "—", key = "row:env_system"))
        addRow(g, row(getString(R.string.env_package_manager), value = m.packageManager ?: getString(R.string.env_pm_generic), key = "row:env_pm"))
        addRow(g, row(getString(R.string.env_shell), value = m.shell, valueMono = true, key = "row:env_shell"))
    }

    if (m.appliedFixes.isNotEmpty()) {
        section(body, getString(R.string.env_fixes))
        group(body).let { g -> m.appliedFixes.forEach { addRow(g, row(it, titleMono = true, key = "fix:$it")) } }
    }

    section(body, getString(R.string.env_manage))
    group(body).let { g ->
        addRow(g, row(getString(R.string.env_compat), icon = Icon.Kind.INFO, key = "row:env_compat") { push(Screen.ENV_COMPAT) })
        if (m.source.kind == EnvManifest.SOURCE_BUNDLED) {
            val update = manager.envs.bundledUpdate(env)
            addRow(g, row(getString(R.string.session_env_reset), update?.let { getString(R.string.session_env_reset_to, it) },
                icon = Icon.Kind.ALERT, key = "row:env_reset:${env.id}") { confirmReset(env) })
        }
        addRow(g, row(getString(R.string.env_backup), icon = Icon.Kind.FOLDER, key = "row:env_backup") { backup(env) })
        addRow(g, row(getString(R.string.env_clone), icon = Icon.Kind.LAYERS, key = "row:env_clone") { confirmClone(env) })
        addRow(g, row(getString(R.string.env_delete), icon = Icon.Kind.TRASH, iconTone = Tone.DANGER, key = "row:env_delete") { confirmDelete(env) })
    }
}

/** 长的摘要：值在中间省略，点一下复制。 */
private fun SettingsActivity.copyRow(title: String, value: String): View =
    row(title, value = value, valueMono = true, key = "row:copy:$title") {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText(title, value))
        toast(getString(R.string.env_copied))
    }

private fun SettingsActivity.rename(env: EnvStore.Env) {
    textInput(getString(R.string.env_name), null, env.name, env.name, getString(R.string.common_save),
        validate = { v -> if (EnvStore.cleanName(v) == null) getString(R.string.env_rename_error) else null },
    ) { v -> manager.renameEnv(env.id, v) }
}

/** 重置环境：确认后回到主屏，由主屏关会话、重新解压（保留 /root）。 */
private fun SettingsActivity.confirmReset(env: EnvStore.Env) {
    confirm(
        getString(R.string.session_env_reset_title, env.name),
        getString(R.string.session_env_reset_msg),
        getString(R.string.session_env_reset_action),
        danger = true,
    ) {
        if (isFinishing) return@confirm
        // 主屏只认进程内先登记过的请求
        manager.requestReset(env.id)
        startActivity(
            Intent(this, dev.antty.MainActivity::class.java)
                .setAction(dev.antty.MainActivity.ACTION_RESET_ENV)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }
}

/** 备份：系统文件选择器里建一个 .tar.gz，选好后在后台写。 */
private fun SettingsActivity.backup(env: EnvStore.Env) {
    if (manager.jobs.busy) { toast(getString(R.string.env_busy)); return }
    pendingBackup = env.id
    val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.ROOT).format(java.util.Date())
    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "application/gzip"
        putExtra(Intent.EXTRA_TITLE, "antty-${env.id}-$stamp.tar.gz")
    }
    runCatching { startActivityForResult(intent, backupRequest) }.onFailure { toast(getString(R.string.env_error_io)) }
}

internal fun SettingsActivity.onBackupTarget(uri: Uri) {
    val id = pendingBackup ?: return
    pendingBackup = null
    if (!manager.jobs.backup(id, uri)) toast(getString(R.string.env_busy))
}

private fun SettingsActivity.confirmClone(env: EnvStore.Env) {
    if (manager.jobs.busy) { toast(getString(R.string.env_busy)); return }
    confirm(getString(R.string.env_clone_title, env.name), getString(R.string.env_clone_msg), getString(R.string.env_clone)) {
        manager.jobs.clone(env.id)
    }
}

private fun SettingsActivity.confirmDelete(env: EnvStore.Env) {
    val open = manager.sessions.count { it.envId == env.id }
    if (open > 0) { toast(resources.getQuantityString(R.plurals.env_delete_busy, open, open)); return }
    if (manager.jobs.busy) { toast(getString(R.string.env_busy)); return }
    confirm(getString(R.string.env_delete_title, env.name), getString(R.string.env_delete_msg, env.id), getString(R.string.env_delete), danger = true) {
        if (!manager.jobs.delete(env.id)) {
            val n = manager.sessions.count { it.envId == env.id }
            toast(if (n > 0) resources.getQuantityString(R.plurals.env_delete_busy, n, n) else getString(R.string.env_busy))
        }
    }
}

// ---------- 任务卡片 ----------

/**
 * 正在做 / 刚做完的环境任务：进度（可以取消）、结果（点「好」收起）。导入停在等确认时弹确认框（每个副本只弹一次）。
 */
private fun SettingsActivity.jobCard(body: LinearLayout) {
    when (val s = manager.jobs.state.value) {
        null -> Unit
        is EnvJobs.State.Running -> body.addView(callout(Tone.NEUTRAL, jobTitle(s.kind, s.label), stageText(s),
            action = getString(R.string.common_cancel) to { manager.jobs.cancel() }), lp(top = dp(12)))
        is EnvJobs.State.Confirm -> {
            body.addView(callout(Tone.NEUTRAL, jobTitle(s.kind, s.fileName), "SHA-256 ${s.info.sha256}",
                action = getString(R.string.env_import_action) to { confirmImport(s) }), lp(top = dp(12)))
            if (shownImportConfirm != s.copy.path) {
                shownImportConfirm = s.copy.path
                confirmImport(s)
            }
        }
        is EnvJobs.State.Done -> {
            val created = s.envId != null && s.kind in listOf(EnvJobs.Kind.BUNDLED, EnvJobs.Kind.IMPORT, EnvJobs.Kind.OCI, EnvJobs.Kind.CATALOG, EnvJobs.Kind.CLONE)
            val report = if (created) manager.preflight(s.envId!!) else null
            if (report == null) body.addView(callout(Tone.NEUTRAL, doneText(s), "",
                action = getString(R.string.common_ok) to { manager.jobs.dismiss() }), lp(top = dp(12)))
            else body.addView(callout(Tone.NEUTRAL, doneText(s), reportSummary(report),
                action = getString(R.string.env_report_action) to {
                    // 预检报告：和「适配说明」同一页，顶上就是这份报告
                    manager.jobs.dismiss()
                    selectedEnv = s.envId
                    push(Screen.ENV_COMPAT)
                }), lp(top = dp(12)))
        }
        is EnvJobs.State.Failed -> body.addView(callout(Tone.DANGER, getString(R.string.env_failed),
            errorText(s.code) + "\n" + s.detail,
            action = getString(R.string.common_ok) to { manager.jobs.dismiss() }), lp(top = dp(12)))
    }
}

private fun SettingsActivity.confirmImport(s: EnvJobs.State.Confirm) {
    val msg = listOfNotNull(
        s.fileName,
        formatBytes(s.info.size),
        "SHA-256\n" + s.info.sha256,
        "",
        getString(R.string.env_import_msg),
    ).joinToString("\n")
    Sheet(this, bottom = false)
        .title(getString(R.string.env_import_title))
        .message(msg)
        .apply { content.addView(tag(getString(R.string.env_unverified), Tone.DANGER), lp(WRAP, WRAP, top = dp(12))) }
        .buttons(
            Triple(getString(R.string.common_cancel), BtnStyle.TONAL) { manager.jobs.cancel() },
            Triple(getString(R.string.env_import_action), BtnStyle.PRIMARY) { manager.jobs.confirmImport() },
        )
        .show()
}

private fun SettingsActivity.jobTitle(kind: EnvJobs.Kind, label: String?): String {
    val l = label ?: ""
    return when (kind) {
        EnvJobs.Kind.BUNDLED -> getString(R.string.env_job_create)
        EnvJobs.Kind.IMPORT -> getString(R.string.env_job_import, l)
        EnvJobs.Kind.OCI -> getString(R.string.env_job_oci, l)
        EnvJobs.Kind.CATALOG -> getString(R.string.env_job_catalog, l)
        EnvJobs.Kind.CLONE -> getString(R.string.env_job_clone, l)
        EnvJobs.Kind.BACKUP -> getString(R.string.env_job_backup, l)
        EnvJobs.Kind.DELETE -> getString(R.string.env_job_delete, l)
    }
}

private fun SettingsActivity.stageText(s: EnvJobs.State.Running): String = when (s.stage) {
    "copy" -> if (s.kind == EnvJobs.Kind.CLONE) getString(R.string.env_stage_items, s.done.toInt())
        else if (s.total > 0) getString(R.string.env_stage_copy_of, formatBytes(s.done), formatBytes(s.total))
        else getString(R.string.env_stage_copy, formatBytes(s.done))
    "extract" -> if (s.total > 0) getString(R.string.env_stage_items_of, s.done.toInt(), s.total.toInt())
        else getString(R.string.env_stage_items, s.done.toInt())
    "backup" -> getString(R.string.env_stage_items, s.done.toInt())
    "fetch" -> getString(R.string.env_stage_fetch_of, formatBytes(s.done), formatBytes(s.total))
    Oci.STAGE_RESOLVE -> getString(R.string.env_stage_resolve)
    Oci.STAGE_DOWNLOAD -> getString(R.string.env_stage_download, s.layer, s.layers, formatBytes(s.done), formatBytes(s.total))
    Oci.STAGE_EXTRACT -> getString(R.string.env_stage_layer_extract, s.layer, s.layers)
    "install" -> getString(R.string.env_stage_install)
    else -> getString(R.string.env_stage_start)
}

/** 一行预检摘要：架构 · shell · 包管理器 · 几项已处理 · 几项已知限制。 */
private fun SettingsActivity.reportSummary(r: dev.antty.sandbox.PreflightReport): String = listOf(
    r.arch, r.shell, r.packageManager ?: getString(R.string.env_pm_generic),
    "${getString(R.string.env_compat_handled)} ${r.handled.size}", "${getString(R.string.env_compat_known)} ${r.limitations.size}",
).joinToString(" · ")

private fun SettingsActivity.doneText(s: EnvJobs.State.Done): String {
    val n = s.name ?: s.envId ?: ""
    return when (s.kind) {
        EnvJobs.Kind.CLONE -> getString(R.string.env_done_clone, n)
        EnvJobs.Kind.BACKUP -> getString(R.string.env_done_backup, n)
        EnvJobs.Kind.DELETE -> getString(R.string.env_done_delete, n)
        else -> getString(R.string.env_done_create, n)
    }
}

/** 机器码 → 文字（EnvJobs.failureCode 给的）。 */
private fun SettingsActivity.errorText(code: String): String = getString(when (code) {
    "catalog_" + Catalog.BAD_SIGNATURE -> R.string.env_error_catalog_bad_signature
    "catalog_" + Catalog.BAD_CATALOG -> R.string.env_error_catalog_bad_catalog
    "catalog_" + Catalog.UNAVAILABLE -> R.string.env_error_catalog_unavailable
    "catalog_" + Catalog.DIGEST_MISMATCH -> R.string.env_error_catalog_digest_mismatch
    "catalog_" + Catalog.BAD_SIZE -> R.string.env_error_catalog_bad_size
    "oci_" + Oci.BAD_REFERENCE -> R.string.env_error_oci_bad_reference
    "oci_" + Oci.NOT_FOUND -> R.string.env_error_oci_not_found
    "oci_" + Oci.UNAUTHORIZED -> R.string.env_error_oci_unauthorized
    "oci_" + Oci.RATE_LIMITED -> R.string.env_error_oci_rate_limited
    "oci_" + Oci.NO_ARM64 -> R.string.env_error_oci_no_arm64
    "oci_" + Oci.DIGEST_MISMATCH -> R.string.env_error_oci_digest_mismatch
    "oci_" + Oci.UNSUPPORTED -> R.string.env_error_oci_unsupported
    "oci_" + Oci.BAD_MANIFEST -> R.string.env_error_oci_bad_manifest
    "oci_" + Oci.HTTP -> R.string.env_error_oci_http
    "format_zstd" -> R.string.env_error_format_zstd
    "format_bzip2" -> R.string.env_error_format_bzip2
    "format_unknown" -> R.string.env_error_format_unknown
    "arch" -> R.string.env_error_arch
    "no_shell" -> R.string.env_error_no_shell
    "corrupt" -> R.string.env_error_corrupt
    "network" -> R.string.env_error_network
    "no_space" -> R.string.env_error_no_space
    else -> R.string.env_error_io
})

// ---------- 适配说明 ----------

/** compat 条目的界面文字：按 id 查资源 compat_<id>_<part>，没有就用知识库里的英文。 */
private fun SettingsActivity.compatText(e: Compat.Entry, part: String, fallback: String): String {
    val id = resources.getIdentifier("compat_${e.id.replace('-', '_')}_$part", "string", packageName)
    return if (id != 0) getString(id) else fallback
}

/**
 * 环境的适配说明（也是装完的预检报告）：顶上是架构、shell、包管理器，下面分「已处理」和「已知限制」，
 * 每条一个标题、一句原因、一个办法。
 */
internal fun SettingsActivity.buildEnvCompat(body: LinearLayout) {
    val data = selectedEnv?.let { manager.compatItems(it) }
    if (data == null) {
        note(body, getString(R.string.env_missing), top = 12)
        body.post { if (screen == Screen.ENV_COMPAT && !isFinishing) back() }
        return
    }
    val (m, items) = data
    section(body, getString(R.string.env_report), top = 4)
    group(body).let { g ->
        addRow(g, row(getString(R.string.env_report_arch), value = m.arch, valueMono = true, key = "row:report_arch"))
        addRow(g, row(getString(R.string.env_shell), value = m.shell, valueMono = true, key = "row:report_shell"))
        addRow(g, row(getString(R.string.env_package_manager), value = m.packageManager ?: getString(R.string.env_pm_generic), key = "row:report_pm"))
    }
    if (items.isEmpty()) { note(body, getString(R.string.env_compat_none), top = 12); return }
    for (handled in listOf(true, false)) {
        val part = items.filter { it.handled == handled }
        if (part.isEmpty()) continue
        section(body, getString(if (handled) R.string.env_compat_handled else R.string.env_compat_known))
        for (item in part) {
            val e = item.entry
            group(body, top = 8).let { g ->
                addRow(g, row(compatText(e, "title", e.symptom), titleWeight = 600, key = "compat:${e.id}",
                    trailing = if (handled) tag(getString(R.string.env_compat_handled), Tone.ACCENT) else null))
                addRow(g, row(getString(R.string.env_compat_cause), compatText(e, "cause", e.cause), key = "compat:${e.id}:cause"))
                addRow(g, row(getString(R.string.env_compat_fix), compatText(e, "fix", e.fix), key = "compat:${e.id}:fix"))
            }
        }
    }
}
