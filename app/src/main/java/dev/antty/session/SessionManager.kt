package dev.antty.session

import android.content.Context
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.BridgeServer
import dev.antty.bridge.HostExecutor
import dev.antty.engine.NativeEngine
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
 * 进程内唯一的会话管理：设置、审批中心、桥接、所有终端会话（同时支持经典 Termux 与新引擎 libghostty-vt）。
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
     * 一个终端会话：经典引擎持有 [session]，新引擎持有受锁保护的 native 引用计数句柄。
     * [name] 是标签上显示的名字（打磨稿 01）：发行版名，第一个是「Debian」，之后「Debian 2」「Debian 3」…。
     */
    class Entry private constructor(
        val id: String,
        val name: String,
        val session: TerminalSession?,
        engineHandle: Long,
    ) {
        val isNewEngine: Boolean get() = session == null

        private val handleLock = Any()
        private var _engineHandle: Long = engineHandle
        private var _engineExited: Boolean = false

        /** 新引擎回调（都在 native 读线程触发；由当前前台 MainActivity 绑定，销毁时清空以防泄漏 Activity）。 */
        @Volatile var onEngineOutput: (() -> Unit)? = null
        @Volatile var onEngineExit: ((Int) -> Unit)? = null

        /** 多拿一份新引擎引用（会话已释放时返回 0）；调用方用完须 [NativeEngine.sessionRelease]。 */
        fun retainEngineHandle(): Long = synchronized(handleLock) {
            if (_engineHandle == 0L || _engineExited) 0L else NativeEngine.sessionRetain(_engineHandle)
        }

        /** 在安全持有一份引用的前提下访问新引擎句柄。 */
        inline fun <R> withEngineHandle(block: (Long) -> R): R? {
            val h = retainEngineHandle()
            if (h == 0L) return null
            return try {
                block(h)
            } finally {
                NativeEngine.sessionRelease(h)
            }
        }

        /** 往终端写入一段纯文本（经典 / 新引擎统一入口）。 */
        fun writeText(text: String) {
            val classic = session
            if (classic != null) {
                classic.write(text)
            } else {
                withEngineHandle { NativeEngine.sessionWrite(it, text.toByteArray()) }
            }
        }

        /** 登记初始句柄；若子进程在登记前就已经退出，立即释放并返回 false。 */
        internal fun setInitialEngineHandle(h: Long): Boolean {
            val alreadyExited = synchronized(handleLock) {
                if (_engineExited) true
                else {
                    _engineHandle = h
                    false
                }
            }
            if (alreadyExited) NativeEngine.sessionRelease(h)
            return !alreadyExited
        }

        /** 标记退出并释放 SessionManager 自己持有的那份引用（幂等）。 */
        internal fun releaseOwnerHandle() {
            val h = synchronized(handleLock) {
                _engineExited = true
                val cur = _engineHandle
                _engineHandle = 0L
                cur
            }
            if (h != 0L) NativeEngine.sessionRelease(h)
        }

        companion object {
            fun classic(id: String, session: TerminalSession, name: String) = Entry(id, name, session, 0L)
            fun engine(id: String, name: String) = Entry(id, name, null, 0L)
        }
    }

    private val _sessions = mutableListOf<Entry>()
    val sessions: List<Entry> get() = synchronized(_sessions) { _sessions.toList() }

    /** 新建经典引擎会话。[client] 是界面层的 TerminalSessionClient；会话结束时会收到 onSessionFinished。 */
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
            Entry.classic(id, session, name).also { _sessions += it }
        }
        changed()
        return entry
    }

    /**
     * 新建新引擎会话（libghostty-vt + PTY），生命周期归 [SessionManager] 所有并由 [SessionService] 守护。
     * 启动失败返回 null（原因见 Logcat 的 antty-engine）。
     */
    fun createEngine(): Entry? {
        val id = UUID.randomUUID().toString().take(8)
        val token = prepare(id)
        val t = settings.settings.value.terminal
        val entry = synchronized(_sessions) {
            val name = SessionNames.next(RootfsInstaller.DISTRO_NAME, _sessions.map { it.name })
            Entry.engine(id, name)
        }
        val h = NativeEngine.sessionStart(
            dirs.proot.path,
            ProotCommand.args(dirs),
            ProotCommand.env(dirs, bridge.name, token, id, trueColor = t.trueColor),
            appContext.filesDir.path,
            80,
            24,
            t.scrollbackRows,
            Palette.TERMINAL_FG,
            Palette.TERMINAL_BG,
            Palette.CURSOR,
            Palette.ANSI,
            object : NativeEngine.SessionListener {
                override fun onOutput() {
                    entry.onEngineOutput?.invoke()
                }

                override fun onExit(code: Int) {
                    finishEngine(entry, code)
                }
            },
        )
        if (h == 0L) {
            bridge.closeSession(id)
            return null
        }
        if (!entry.setInitialEngineHandle(h)) {
            bridge.closeSession(id)
            return null
        }
        synchronized(_sessions) { _sessions += entry }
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

    /** 主动关闭一个新引擎会话：发 SIGHUP → 1 秒后 SIGKILL，随后在 onExit 清理并通知界面。 */
    fun closeEngine(entry: Entry) {
        val sent = entry.withEngineHandle { NativeEngine.sessionClose(it); true } ?: false
        if (!sent) finishEngine(entry, -1)
    }

    private fun finishEngine(entry: Entry, code: Int) {
        val removed = synchronized(_sessions) { _sessions.remove(entry) }
        bridge.closeSession(entry.id)
        entry.releaseOwnerHandle()
        if (removed) changed()
        entry.onEngineExit?.invoke(code)
    }

    /** 换主题时把最新调色板同步到所有运行中的新引擎会话。 */
    fun applyThemeToEngineSessions() {
        sessions.forEach { entry ->
            if (entry.isNewEngine) {
                entry.withEngineHandle { h ->
                    NativeEngine.sessionSetTheme(h, Palette.TERMINAL_FG, Palette.TERMINAL_BG, Palette.CURSOR, Palette.ANSI)
                }
            }
        }
    }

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
            val classic = it.session
            if (classic != null) {
                runCatching { classic.finishIfRunning() }
            } else {
                it.withEngineHandle { h -> NativeEngine.sessionClose(h) }
                it.releaseOwnerHandle()
            }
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
