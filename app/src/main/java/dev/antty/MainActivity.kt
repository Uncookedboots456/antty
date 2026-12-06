package dev.antty

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.antty.bridge.ApprovalCenter
import dev.antty.sandbox.RootfsInstaller
import dev.antty.session.SessionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 第一版的界面：一个终端 + 一行功能键 + 批准对话框。
 * 画布里的 Agent 主屏、编程键盘、librime 输入都是之后的事；这一版只验证地基：proot、终端、桥接、审批。
 */
class MainActivity : Activity() {

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var manager: SessionManager
    private lateinit var terminal: TerminalView
    private lateinit var status: TextView
    private var ctrlDown = false
    /** 正在显示的批准对话框；请求超时或被别处处理掉后自动关掉。 */
    private val shownApprovals = mutableMapOf<Int, AlertDialog>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manager = SessionManager.get(this)

        status = TextView(this).apply {
            setTextColor(Color.LTGRAY)
            setPadding(24, 12, 24, 12)
            text = getString(R.string.installing)
        }
        terminal = TerminalView(this, null).apply {
            setBackgroundColor(Color.BLACK)
            setTextSize(32)
            isFocusable = true
            isFocusableInTouchMode = true
            setTerminalViewClient(ViewClient())
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(terminal, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(keyRow(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(root)

        ui.launch { prepareAndAttach() }
        ui.launch {
            manager.approvals.pending.collect { list ->
                val live = list.mapTo(mutableSetOf()) { it.id }
                shownApprovals.keys.filter { it !in live }.forEach { id -> shownApprovals.remove(id)?.dismiss() }
                list.filter { it.id !in shownApprovals }.forEach(::askApproval)
            }
        }
    }

    private suspend fun prepareAndAttach() {
        val dirs = manager.dirs
        if (!dirs.nativeReady()) {
            status.text = getString(R.string.unsupported_abi)
            return
        }
        val installer = RootfsInstaller(dirs)
        if (!installer.isInstalled()) {
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    installer.install({ assets.open(RootfsInstaller.ASSET_PATH) }) { n ->
                        ui.launch { status.text = getString(R.string.installing) + " $n" }
                    }
                }.exceptionOrNull()
            }
            if (error != null) {
                Log.e(TAG, "rootfs install failed", error)
                status.text = getString(R.string.install_failed, error.message ?: error.javaClass.simpleName)
                return
            }
        }
        status.visibility = View.GONE
        val client = SessionClient()
        // 界面被系统销毁又重建时，会话还在服务里跑：把回调换成新界面的
        val entry = manager.sessions.firstOrNull()?.also { it.session.updateTerminalSessionClient(client) }
            ?: manager.create(client)
        terminal.attachSession(entry.session)
        terminal.requestFocus()
    }

    /**
     * 批准卡片的最小版本：允许一次 / 允许并记住（仅本会话）/ 拒绝。超时由 ApprovalCenter 自动拒绝。
     * 高风险操作不能记住，不给「允许并记住」按钮。
     */
    private fun askApproval(p: ApprovalCenter.Pending) {
        val risk = when (p.risk) {
            ApprovalCenter.Risk.HIGH -> "高风险" + (p.assessment.reason?.let { "（$it）" } ?: "") + " · 每次都要批准\n"
            ApprovalCenter.Risk.NORMAL -> ""
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(getString(R.string.approval_title) + " · #${p.id}")
            .setMessage("${risk}会话 ${p.sessionId}\n\n${p.display}\n\n${p.timeoutSec} 秒内不处理将自动拒绝")
            .setPositiveButton(R.string.approve_once) { _, _ -> manager.approvals.decide(p.id, ApprovalCenter.Decision.ALLOW_ONCE) }
            .setNegativeButton(R.string.deny) { _, _ -> manager.approvals.decide(p.id, ApprovalCenter.Decision.DENY) }
            .setOnDismissListener { shownApprovals.remove(p.id) }
            .setCancelable(false)
        if (p.assessment.rememberable) {
            builder.setNeutralButton(R.string.approve_session) { _, _ -> manager.approvals.decide(p.id, ApprovalCenter.Decision.ALLOW_SESSION) }
        }
        shownApprovals[p.id] = builder.show()
    }

    /** 临时的一行功能键；画布 01b 的编程键盘（键盘层）做好后替换掉。 */
    private fun keyRow(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        val keys = listOf("ESC" to "\u001b", "TAB" to "\t", "CTRL" to null, "←" to "\u001b[D", "↓" to "\u001b[B", "↑" to "\u001b[A", "→" to "\u001b[C")
        for ((label, seq) in keys) {
            addView(Button(context).apply {
                text = label
                isAllCaps = false
                setOnClickListener {
                    if (seq == null) {
                        ctrlDown = !ctrlDown
                        alpha = if (ctrlDown) 0.5f else 1f
                    } else {
                        terminal.currentSession?.write(seq)
                    }
                    terminal.requestFocus()
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    override fun onDestroy() {
        ui.cancel()
        super.onDestroy()
    }

    private inner class SessionClient : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) = terminal.onScreenUpdated()
        override fun onTitleChanged(changedSession: TerminalSession) = Unit
        override fun onSessionFinished(finishedSession: TerminalSession) {
            manager.finished(finishedSession)
            finish()
        }
        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("antty", text))
        }
        override fun onPasteTextFromClipboard(session: TerminalSession) {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return
            val text = clip.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: return
            session.emulator?.paste(text)
        }
        override fun onBell(session: TerminalSession) = Unit
        override fun onColorsChanged(session: TerminalSession) = Unit
        override fun onTerminalCursorStateChange(state: Boolean) = Unit
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "error", e) }
    }

    private inner class ViewClient : TerminalViewClient {
        override fun onScale(scale: Float): Float = scale
        override fun onSingleTapUp(e: MotionEvent) {
            terminal.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(terminal, 0)
        }
        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) = Unit
        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
        override fun onLongPress(event: MotionEvent): Boolean = false
        override fun readControlKey(): Boolean = ctrlDown.also { if (it) ctrlDown = false }
        override fun readAltKey(): Boolean = false
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
        override fun onEmulatorSet() = Unit
        override fun logError(tag: String, message: String) { Log.e(tag, message) }
        override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
        override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
        override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
        override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) { Log.e(tag, message, e) }
        override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "error", e) }
    }

    companion object {
        private const val TAG = "antty"
    }
}
