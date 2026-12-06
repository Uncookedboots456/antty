package dev.antty.session

import android.content.Context
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.BridgeServer
import dev.antty.bridge.HostExecutor
import dev.antty.sandbox.ProotCommand
import dev.antty.sandbox.RootfsInstaller
import dev.antty.sandbox.SandboxDirs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 进程内唯一的会话管理：审批中心、桥接、所有终端会话。
 * 会话由 [SessionService] 托着，界面关掉后继续运行（画布 09 屏的守护进程雏形）。
 */
class SessionManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    val dirs = SandboxDirs(appContext)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val approvals = ApprovalCenter(scope)
    val bridge = BridgeServer(approvals, HostExecutor())

    /** 主屏是否在前台（MainActivity 的 onStart / onStop 设置）。不在前台时审批请求改发通知。 */
    val visible = MutableStateFlow(false)

    init {
        ApprovalNotifier(appContext, approvals, visible, scope)
        // 记住的授权一变就重写 ~/AGENTS.md（画布 10 屏）。环境还没装好时跳过，开会话时会再写
        scope.launch {
            approvals.remembered.collect {
                if (RootfsInstaller(dirs).isInstalled()) runCatching { EnvDoc.write(dirs.rootfs, approvals) }
            }
        }
    }

    class Entry(val id: String, val session: TerminalSession)

    private val _sessions = mutableListOf<Entry>()
    val sessions: List<Entry> get() = synchronized(_sessions) { _sessions.toList() }

    /** [client] 是界面层的 TerminalSessionClient；会话结束时会收到 onSessionFinished。 */
    fun create(client: TerminalSessionClient): Entry {
        val id = UUID.randomUUID().toString().take(8)
        // proot 的临时目录在 cacheDir 里，系统可能清掉它
        dirs.ensure()
        val token = bridge.openSession(id)
        EnvDoc.write(dirs.rootfs, approvals)
        val session = TerminalSession(
            dirs.proot.path,
            // cwd 是宿主路径（termux 在子进程里 chdir），环境里的工作目录由 proot 的 -w 决定
            appContext.filesDir.path,
            ProotCommand.args(dirs),
            ProotCommand.env(dirs, bridge.name, token, id),
            TRANSCRIPT_ROWS,
            client,
        )
        val entry = Entry(id, session)
        synchronized(_sessions) { _sessions += entry }
        SessionService.refresh(appContext, sessions.size)
        return entry
    }

    fun finished(session: TerminalSession) {
        val entry = synchronized(_sessions) {
            _sessions.firstOrNull { it.session === session }?.also { _sessions.remove(it) }
        } ?: return
        bridge.closeSession(entry.id)
        SessionService.refresh(appContext, sessions.size)
    }

    companion object {
        const val TRANSCRIPT_ROWS = 5000

        @Volatile private var instance: SessionManager? = null

        fun get(context: Context): SessionManager =
            instance ?: synchronized(this) { instance ?: SessionManager(context).also { instance = it } }
    }
}
