package dev.antty.session

import android.content.Context
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.BridgeServer
import dev.antty.bridge.HostExecutor
import dev.antty.sandbox.ProotCommand
import dev.antty.sandbox.RootPath
import dev.antty.sandbox.RootfsInstaller
import dev.antty.sandbox.SandboxDirs
import dev.antty.settings.SettingsStore
import dev.antty.ui.Palette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 进程内唯一的会话管理：设置、审批中心、桥接、所有终端会话。
 * 会话由 [SessionService] 托着，界面关掉后继续运行（画布 09 屏的守护进程雏形）。
 */
class SessionManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    val dirs = SandboxDirs(appContext)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = SettingsStore(appContext.filesDir)
    val approvals = ApprovalCenter(
        scope,
        timeoutSec = settings.bridge.value.timeoutSec,
        allowGlobal = settings.bridge.value.allowGlobal,
    )
    val bridge = BridgeServer(approvals, HostExecutor())

    /** 主屏是否在前台（MainActivity 的 onStart / onStop 设置）。不在前台时审批请求改发通知。 */
    val visible = MutableStateFlow(false)

    private val _count = MutableStateFlow(0)
    /** 正在运行的会话数（设置页「会话守护」显示）。 */
    val count: StateFlow<Int> = _count.asStateFlow()

    init {
        // 配色要在任何界面建起来之前就位
        Palette.apply(settings.settings.value.appearance)
        approvals.restoreGlobal(settings.bridge.value.globalGrants.keys)
        ApprovalNotifier(appContext, approvals, visible, scope)

        scope.launch { settings.settings.map { it.appearance }.distinctUntilChanged().collect { Palette.apply(it) } }
        // 审批设置只能从设置页改（BridgeConfig 不在环境里），改了立刻作用到审批中心
        scope.launch {
            settings.bridge.collect {
                approvals.timeoutSec = it.timeoutSec
                approvals.allowGlobal = it.allowGlobal
                rewriteEnvDoc()
            }
        }
        // 记住的授权一变：全局授权落盘（带记住的时间），重写 ~/AGENTS.md（画布 10 屏）
        scope.launch {
            approvals.remembered.collect { r ->
                settings.updateBridge { c ->
                    val now = System.currentTimeMillis()
                    c.copy(globalGrants = r.global.associateWith { c.globalGrants[it] ?: now })
                }
                rewriteEnvDoc()
            }
        }
    }

    /**
     * 「打开配置文件」的一次性许可。MainActivity 是导出的，任何 App 都能给它发 ACTION_OPEN_CONFIG；
     * 只有设置页先在进程内调用 [requestOpenConfig]，主屏收到 action 时 [consumeOpenConfig] 才返回 true，
     * 而且只返回一次（连点两下也只开一个会话）。
     */
    private val openConfigRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    fun requestOpenConfig() = openConfigRequested.set(true)
    fun consumeOpenConfig(): Boolean = openConfigRequested.getAndSet(false)

    /** 环境还没装好时跳过，开会话时会再写。 */
    private fun rewriteEnvDoc() {
        if (RootfsInstaller(dirs).isInstalled()) runCatching { EnvDoc.write(dirs.rootfs, approvals) }
    }

    /**
     * 一个会话。[name] 是标签上显示的名字（打磨稿 01）：发行版名，第一个是「Debian」，
     * 之后是「Debian 2」「Debian 3」…，见 [SessionNames.next]。
     */
    class Entry(val id: String, val session: TerminalSession, val name: String)

    private val _sessions = mutableListOf<Entry>()
    val sessions: List<Entry> get() = synchronized(_sessions) { _sessions.toList() }

    /** [client] 是界面层的 TerminalSessionClient；会话结束时会收到 onSessionFinished。 */
    fun create(client: TerminalSessionClient): Entry {
        val id = UUID.randomUUID().toString().take(8)
        val token = prepare(id)
        val session = TerminalSession(
            dirs.proot.path,
            // cwd 是宿主路径（termux 在子进程里 chdir），环境里的工作目录由 proot 的 -w 决定
            appContext.filesDir.path,
            ProotCommand.args(dirs),
            ProotCommand.env(dirs, bridge.name, token, id, trueColor = settings.settings.value.terminal.trueColor),
            settings.settings.value.terminal.scrollbackRows,
            client,
        )
        val entry = synchronized(_sessions) {
            val name = SessionNames.next(RootfsInstaller.DISTRO_NAME, _sessions.map { it.name })
            Entry(id, session, name).also { _sessions += it }
        }
        changed()
        return entry
    }

    /** 新建会话前的共同准备：目录、挂载点、桥接令牌（每个会话一个）、AGENTS.md。返回令牌。 */
    private fun prepare(id: String): String {
        // proot 的临时目录在 cacheDir 里，系统可能清掉它
        dirs.ensure()
        // 设置目录绑到 ~/.config/antty，挂载点先建好（在根文件系统里解析，不跟着环境里的链接建到宿主别处）
        runCatching { RootPath.mkdirs(dirs.rootfs.toPath(), ProotCommand.CONFIG_DIR) }
        // 绑到 /dev/shm 的目录（在根文件系统旁边，见 ProotCommand.shmDir）
        ProotCommand.shmDir(dirs).mkdirs()
        val token = bridge.openSession(id)
        EnvDoc.write(dirs.rootfs, approvals)
        return token
    }

    /** 新引擎（测试页）开会话：桥接令牌照样一会话一个，su / adb 仍然走 BridgeServer -> ApprovalCenter。 */
    fun openEngineSession(): EngineLaunch {
        val id = UUID.randomUUID().toString().take(8)
        val token = prepare(id)
        return EngineLaunch(
            id, dirs.proot.path, ProotCommand.args(dirs),
            ProotCommand.env(dirs, bridge.name, token, id, trueColor = settings.settings.value.terminal.trueColor),
            appContext.filesDir.path,
        )
    }

    fun closeEngineSession(id: String) = bridge.closeSession(id)

    fun finished(session: TerminalSession) {
        val entry = synchronized(_sessions) {
            _sessions.firstOrNull { it.session === session }?.also { _sessions.remove(it) }
        } ?: return
        bridge.closeSession(entry.id)
        changed()
    }

    /** 结束所有会话（「关闭界面后继续运行」关掉时，退出主屏调用）。 */
    fun closeAll() {
        val all = synchronized(_sessions) { _sessions.toList().also { _sessions.clear() } }
        all.forEach {
            runCatching { it.session.finishIfRunning() }
            bridge.closeSession(it.id)
        }
        changed()
    }

    private fun changed() {
        val n = sessions.size
        _count.value = n
        SessionService.refresh(appContext, n)
    }

    companion object {
        @Volatile private var instance: SessionManager? = null

        fun get(context: Context): SessionManager =
            instance ?: synchronized(this) { instance ?: SessionManager(context).also { instance = it } }
    }
}

/** 会话标签的名字。纯 Kotlin，有单元测试。 */
object SessionNames {
    /**
     * 新会话的名字：[base]、「[base] 2」、「[base] 3」…，取开着的会话里没用到的最小编号。
     * 关掉「Debian 2」后再新建，得到的还是「Debian 2」。
     */
    fun next(base: String, taken: Collection<String>): String {
        val used = taken.toSet()
        var n = 1
        while (nameOf(base, n) in used) n++
        return nameOf(base, n)
    }

    private fun nameOf(base: String, n: Int) = if (n == 1) base else "$base $n"
}

/** 新引擎起会话要的启动参数（新引擎自己 fork proot，不经 Termux）。 */
class EngineLaunch(val id: String, val program: String, val args: Array<String>, val env: Array<String>, val cwd: String)
