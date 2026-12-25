package dev.antty.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.antty.ui.BtnStyle
import dev.antty.R
import dev.antty.engine.NativeEngine
import dev.antty.ssh.SshHost
import dev.antty.ssh.SshStore
import dev.antty.ui.Fonts
import dev.antty.ui.Icon
import dev.antty.ui.Palette
import dev.antty.ui.dp
import dev.antty.ui.rounded
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SSH 主机与密钥（2026-12-21）：主机（添加 / 编辑 / 删除）、密钥（生成 Ed25519 / 从文件或剪贴板导入 / 复制公钥 / 改名 / 删除）、
 * 已知主机（忘记）。连接在主屏的「+」里。密码不保存；私钥经 [SshStore] 用 Keystore 加密，不进任何环境。
 */
internal fun SettingsActivity.buildSsh(body: LinearLayout) {
    val store = manager.ssh
    val keys = store.keys()

    section(body, getString(R.string.ssh_sec_hosts), top = 8, action = getString(R.string.ssh_add) to { editHost(null) })
    group(body).let { g ->
        val hosts = store.hosts()
        if (hosts.isEmpty()) addRow(g, row(getString(R.string.ssh_no_hosts), key = "row:ssh_no_hosts"))
        hosts.forEach { h ->
            val keyName = h.keyId?.let { id -> keys.firstOrNull { it.id == id }?.name }
            addRow(g, row(h.name, subtitle = keyName, icon = Icon.Kind.TERMINAL, value = h.address, valueMono = true,
                key = "row:ssh_host:${h.id}") { editHost(h) })
        }
    }

    section(body, getString(R.string.ssh_sec_keys), action = getString(R.string.ssh_generate) to { generateKey() })
    group(body).let { g ->
        if (keys.isEmpty()) addRow(g, row(getString(R.string.ssh_no_keys), key = "row:ssh_no_keys"))
        keys.forEach { k ->
            addRow(g, row(k.name, icon = Icon.Kind.KEY, value = SshStore.shortAlgorithm(k.algorithm),
                key = "row:ssh_key:${k.id}") { keyActions(k.id) })
        }
        addRow(g, row(getString(R.string.common_import), icon = Icon.Kind.FILE, key = "row:ssh_import") { importKey() })
    }
    body.addView(text(getString(R.string.ssh_keys_note), 12f, Palette.TEXT_3), lp(top = dp(8), start = dp(4), end = dp(4)))

    section(body, getString(R.string.ssh_sec_known))
    group(body).let { g ->
        val known = store.knownHosts()
        if (known.isEmpty()) addRow(g, row(getString(R.string.ssh_no_known), key = "row:ssh_no_known"))
        known.forEach { k ->
            addRow(g, row(k.hostPort, subtitle = k.fingerprint, titleMono = true, key = "row:ssh_known:${k.hostPort}") {
                confirm(getString(R.string.ssh_forget_title, k.hostPort), getString(R.string.ssh_forget_msg),
                    getString(R.string.ssh_forget), danger = true) { store.forget(k.hostPort) }
            })
        }
    }
}

/** 主机表单：名称、主机、端口、用户名、登录方式（密码 / 某把密钥）。[h] 为 null 是新建。 */
private fun SettingsActivity.editHost(h: SshHost?) {
    val store = manager.ssh
    val keys = store.keys()
    val sheet = Sheet(this, bottom = false).title(getString(if (h == null) R.string.ssh_host_new else R.string.ssh_host_edit))
    fun field(label: Int, initial: String, mono: Boolean, type: Int): EditText {
        sheet.content.addView(text(getString(label), 13f, Palette.TEXT_DIM, weight = 500), lp(top = dp(14)))
        return EditText(this).apply {
            setText(initial)
            if (mono) typeface = Fonts.mono(context)
            textSize = 15f
            setTextColor(Palette.TEXT)
            highlightColor = Palette.accentTint(Palette.OVERLAY)
            textCursorDrawable = rounded(Palette.ACCENT_FG, 0f).apply { setSize(dp(2), 0) }
            background = rounded(Palette.FILL, 12f)
            setPadding(dp(12), 0, dp(12), 0)
            isSingleLine = true
            // setSingleLine 会把最小高度改回一行，所以放在它后面
            minHeight = dp(44)
            inputType = type
            imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            contentDescription = getString(label)
            tag = "input:${resources.getResourceEntryName(label)}"
        }.also { sheet.content.addView(it, lp(top = dp(6))) }
    }
    val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    val name = field(R.string.ssh_field_name, h?.name.orEmpty(), false, plain)
    val host = field(R.string.ssh_field_host, h?.host.orEmpty(), true, plain or InputType.TYPE_TEXT_VARIATION_URI)
    val port = field(R.string.ssh_field_port, (h?.port ?: 22).toString(), true, InputType.TYPE_CLASS_NUMBER)
    val user = field(R.string.ssh_field_user, h?.user.orEmpty(), true, plain or InputType.TYPE_TEXT_VARIATION_URI)

    // 登录方式：密码 + 每把密钥，单选
    sheet.content.addView(text(getString(R.string.ssh_field_auth), 13f, Palette.TEXT_DIM, weight = 500), lp(top = dp(14)))
    var keyId = h?.keyId?.takeIf { id -> keys.any { it.id == id } }
    // 同名的密钥加上指纹尾巴，才分得清
    val options = listOf(null to getString(R.string.ssh_auth_password)) + keys.map { k ->
        val same = keys.count { it.name == k.name } > 1
        k.id to if (same) "${k.name} · …${k.fingerprint.takeLast(6)}" else k.name
    }
    val optionViews = mutableListOf<TextView>()
    fun paint() = optionViews.forEachIndexed { i, v ->
        val on = options[i].first == keyId
        v.background = rounded(if (on) Palette.accentTint(Palette.OVERLAY) else Palette.FILL, 12f)
        v.setTextColor(if (on) Palette.ACCENT_FG else Palette.TEXT)
        v.isSelected = on
    }
    options.forEach { (id, label) ->
        val v = text(label, 14f, Palette.TEXT).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(44)
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true
            isFocusable = true
            tag = "auth:${id ?: "password"}"
            setOnClickListener { keyId = id; paint() }
        }
        optionViews += v
        sheet.content.addView(v, lp(top = dp(6)))
    }
    paint()

    val error = text(null, 12f, Palette.DANGER).apply { visibility = View.GONE }
    sheet.content.addView(error, lp(top = dp(10)))
    val save = {
        val hv = host.text.toString().trim()
        val uv = user.text.toString().trim()
        val pv = port.text.toString().trim().toIntOrNull()
        val problem = when {
            !SshStore.validHost(hv) -> getString(R.string.ssh_err_host)
            pv == null || pv !in 1..65535 -> getString(R.string.ssh_err_port)
            !SshStore.validUser(uv) -> getString(R.string.ssh_err_user)
            else -> null
        }
        if (problem != null) {
            error.text = problem
            error.visibility = View.VISIBLE
        } else {
            val nv = name.text.toString().trim().ifEmpty { hv }
            store.saveHost(SshHost(h?.id ?: store.newId(), nv, hv, pv!!, uv, keyId))
            sheet.dismiss()
        }
    }
    val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    if (h != null) buttons.addView(button(getString(R.string.common_delete), BtnStyle.DANGER_SOFT) {
        sheet.dismiss()
        confirm(getString(R.string.ssh_delete_host_title, h.name), h.address, getString(R.string.common_delete), danger = true) {
            store.deleteHost(h.id)
        }
    }, lp(0, WRAP, 1f, end = dp(8)))
    buttons.addView(button(getString(R.string.common_cancel), BtnStyle.TONAL) { sheet.dismiss() }, lp(0, WRAP, 1f))
    buttons.addView(button(getString(R.string.common_save), BtnStyle.PRIMARY) { save() }, lp(0, WRAP, 1f, start = dp(8)))
    sheet.content.addView(buttons, lp(top = dp(16)))
    sheet.dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    sheet.show()
    if (h == null) host.requestFocus()
}

private fun SettingsActivity.keyActions(id: String) {
    val store = manager.ssh
    val k = store.keys().firstOrNull { it.id == id } ?: return
    val labels = listOf(getString(R.string.ssh_key_copy), getString(R.string.ssh_key_rename), getString(R.string.common_delete))
    choose(k.name, k.fingerprint, labels, -1) { i ->
        when (i) {
            0 -> copyPublicKey(k.publicKey, R.string.ssh_key_copied)
            1 -> textInput(getString(R.string.ssh_key_rename), null, k.name, getString(R.string.ssh_key_name), getString(R.string.common_save),
                validate = { if (it.isBlank()) getString(R.string.ssh_key_name) else null }) { store.renameKey(k.id, it.trim()) }
            2 -> confirm(getString(R.string.ssh_key_delete_title, k.name), getString(R.string.ssh_key_delete_msg),
                getString(R.string.common_delete), danger = true) { store.deleteKey(k.id) }
        }
    }
}

private fun SettingsActivity.copyPublicKey(publicKey: String, toastRes: Int) {
    val cm = getSystemService(ClipboardManager::class.java)
    cm.setPrimaryClip(ClipData.newPlainText("ssh public key", publicKey))
    // Android 13+ 自己会提示「已复制」
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || toastRes != R.string.ssh_key_copied) toast(getString(toastRes))
}

private fun defaultKeyName() = "antty@" + Build.MODEL.lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifEmpty { "android" }

private fun SettingsActivity.generateKey() {
    textInput(getString(R.string.ssh_generate), null, defaultKeyName(), getString(R.string.ssh_key_name), getString(R.string.ssh_generate),
        mono = true, validate = { if (it.isBlank()) getString(R.string.ssh_key_name) else null }) { name ->
        ui.launch {
            val r = withContext(Dispatchers.IO) { NativeEngine.sshGenerateKey(name.trim()) }
            if (r == null || r[0] != "ok") {
                android.util.Log.w("antty-ssh", "生成密钥失败：${r?.joinToString()}")
                toast(getString(R.string.common_error) + (r?.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""))
                return@launch
            }
            withContext(Dispatchers.IO) { manager.ssh.addKey(name.trim(), r[1]!!, r[2]!!, r[3]!!, r[4]!!) }
            copyPublicKey(r[2]!!, R.string.ssh_key_generated)
        }
    }
}

private fun SettingsActivity.importKey() {
    choose(getString(R.string.common_import), null,
        listOf(getString(R.string.ssh_import_file), getString(R.string.ssh_import_clipboard)), -1) { i ->
        if (i == 0) {
            val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            runCatching { startActivityForResult(pick, pickSshKeyRequest) }
        } else {
            val cm = getSystemService(ClipboardManager::class.java)
            val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (t.isBlank()) toast(getString(R.string.ssh_import_empty)) else importKeyText(t, null, fromClipboard = true)
        }
    }
}

/** 剪贴板里还是这段私钥就清掉（用户已经复制了别的就不动） */
private fun SettingsActivity.clearClipboardIf(text: String) {
    val cm = getSystemService(ClipboardManager::class.java) ?: return
    val now = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
    if (now == text) runCatching { cm.clearPrimaryClip() }
}

/** 文件选择器选好了私钥文件（最多读 64 KiB） */
internal fun SettingsActivity.onSshKeyPicked(uri: Uri) {
    ui.launch {
        val (t, fileName) = withContext(Dispatchers.IO) {
            val text = runCatching {
                contentResolver.openInputStream(uri)?.use { s ->
                    val buf = s.readNBytesCompat(64 * 1024)
                    String(buf)
                }
            }.getOrNull()
            val name = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            text to name
        }
        if (t.isNullOrBlank()) toast(getString(R.string.ssh_import_invalid)) else importKeyText(t, null, fileName = fileName)
    }
}

private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < max) {
        val n = read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/** 解析私钥；要口令就问，口令错了再问。成功后问名字再存；从剪贴板来的，存好后清掉剪贴板（输入法会把它当候选给出）。 */
private fun SettingsActivity.importKeyText(
    text: String,
    passphrase: String?,
    fromClipboard: Boolean = false,
    fileName: String? = null,
) {
    // 选成了公钥（常见：id_ed25519.pub）：直接说清楚，不报笼统的「读不出」
    if (SshStore.looksLikePublicKey(text)) {
        toast(getString(R.string.ssh_import_public))
        return
    }
    ui.launch {
        val r = withContext(Dispatchers.IO) { NativeEngine.sshImportKey(text, passphrase) }
        when {
            r == null -> toast(getString(R.string.ssh_import_invalid))
            r[0] == "ok" -> {
                // 同一把钥（指纹相同）不再存第二份
                val same = withContext(Dispatchers.IO) { manager.ssh.keys() }.firstOrNull { it.fingerprint == r[4] }
                if (same != null) {
                    if (fromClipboard) clearClipboardIf(text)
                    toast(getString(R.string.ssh_import_duplicate, same.name))
                    return@launch
                }
                val comment = r[2]!!.trim().split(Regex("\\s+")).drop(2).joinToString(" ")
                // 默认名字：私钥里的注释；没有注释（PEM、PKCS#8）用文件名，再没有用本机型号
                val fallback = fileName?.substringBeforeLast('.')?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith(".") }
                    ?: fileName?.trim()?.takeIf { it.isNotEmpty() }
                textInput(getString(R.string.common_import), r[4], comment.ifEmpty { fallback ?: defaultKeyName() }, getString(R.string.ssh_key_name),
                    getString(R.string.common_save), mono = true,
                    validate = { if (it.isBlank()) getString(R.string.ssh_key_name) else null }) { name ->
                    ui.launch { withContext(Dispatchers.IO) { manager.ssh.addKey(name.trim(), r[1]!!, r[2]!!, r[3]!!, r[4]!!) } }
                    if (fromClipboard) clearClipboardIf(text)
                }
            }
            r[1] == "need_passphrase" || r[1] == "bad_passphrase" -> {
                val msg = getString(if (r[1] == "bad_passphrase") R.string.ssh_import_bad_pass else R.string.ssh_import_need_pass)
                textInput(getString(R.string.ssh_import_passphrase), msg, "", getString(R.string.ssh_import_passphrase),
                    getString(R.string.common_import), password = true, validate = { null }) { importKeyText(text, it, fromClipboard, fileName) }
            }
            else -> toast(getString(R.string.ssh_import_invalid))
        }
    }
}
