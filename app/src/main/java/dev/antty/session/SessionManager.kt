package dev.antty.session

import android.content.Context
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.antty.bridge.ApprovalCenter
import dev.antty.bridge.BridgeServer
import dev.antty.bridge.HostExecutor
import dev.antty.engine.NativeEngine
import dev.antty.sandbox.EnvDoctor
import dev.antty.sandbox.AnttyOverlay
import dev.antty.sandbox.Compat
import dev.antty.sandbox.EnvManifest
import dev.antty.sandbox.Doctor
import dev.antty.sandbox.Distros
import dev.antty.sandbox.EnvDirs
import dev.antty.sandbox.EnvStore
import dev.antty.sandbox.ProotCommand
import dev.antty.sandbox.RootPath
import dev.antty.sandbox.SandboxDirs
import dev.antty.settings.SettingsStore
import dev.antty.ui.AppLocale
import dev.antty.ui.Palette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

/**
 * 进程内唯一的会话管理：设置、审批中心、桥接、所有终端会话（同时支持经典 Termux 与新引擎 libghostty-vt）。
 * 会话由 [SessionService] 托着，界面关掉后继续运行（画布 09 屏的守护进程雏形）。
 */
class SessionManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    val dirs = SandboxDirs(appContext)
    /** 环境列表（files/envs）。 */
    val envs = EnvStore(dirs)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settings = SettingsStore(appContext.filesDir)
    val approvals = ApprovalCenter(
        scope,
        timeoutSec = settings.bridge.value.timeoutSec,
        allowGlobal = settings.bridge.value.allowGlobal,
    )
    /** 特权来源（root、以后的 Shizuku……），由编进 APK 的来源模块经 ServiceLoader 登记。 */
    val router = dev.antty.priv.HostRouter(dev.antty.priv.PrivilegeSources.load(appContext))
    private val bridgeExecutor = HostExecutor(router)
    private val adbDevice = dev.antty.bridge.AdbFacade.Device(android.os.Build.PRODUCT, android.os.Build.MODEL, android.os.Build.DEVICE)
    val bridge = BridgeServer(
        approvals, bridgeExecutor,
        doctor = { runDoctor(it) },
        device = adbDevice,
        sources = { router.sources.forEach { it.probe() }; router.describe() },
        roots = { sid -> sessions.firstOrNull { it.id == sid }?.let { envs.get(it.envId) }?.dirs?.rootfs?.toPath() },
    )

    /** 重写 AGENTS.md 的锁（[rewriteEnvDoc]）。要在 init 之前建好：init 里起的协程马上就会用。 */
    private val docLock = Any()

    /** 主屏是否在前台（MainActivity 的 onStart / onStop 设置）。不在前台时审批请求改发通知。 */
    val visible = MutableStateFlow(false)

    private val _count = MutableStateFlow(0)
    /** 正在运行的会话数（设置页「会话守护」显示）。 */
    val count: StateFlow<Int> = _count.asStateFlow()

    init {
        // 配色要在任何界面建起来之前就位
        Palette.apply(settings.settings.value.appearance)
        settings.bridge.value.let { c ->
            router.preference = c.preferredSource
            approvals.restoreGlobal(
                c.globalGrants.keys,
                c.globalPrefixes.mapNotNull { (key, g) -> dev.antty.bridge.PrefixRule.parse(key, g.readOnly) },
            )
        }
        ApprovalNotifier(appContext, approvals, visible, scope) { settings.settings.value.appearance.language }

        scope.launch { settings.settings.map { it.appearance }.distinctUntilChanged().collect { Palette.apply(it) } }
        // 界面语言：API 33+ 交给系统 LocaleManager；AGENTS.md 开头的「User language」跟着改
        scope.launch {
            settings.settings.map { it.appearance.language }.distinctUntilChanged()
                .collect {
                    AppLocale.apply(appContext, it)
                    rewriteEnvDoc()
                }
        }
        // 审批设置只能从设置页改（BridgeConfig 不在环境里），改了立刻作用到审批中心
        scope.launch {
            settings.bridge.collect {
                approvals.timeoutSec = it.timeoutSec
                approvals.allowGlobal = it.allowGlobal
                router.preference = it.preferredSource
                rewriteEnvDoc()
            }
        }
        // 记住的授权一变：全局授权落盘（带记住的时间），重写 ~/AGENTS.md（画布 10 屏）
        scope.launch {
            approvals.remembered.collect { r ->
                settings.updateBridge { c ->
                    val now = System.currentTimeMillis()
                    c.copy(
                        globalGrants = r.global.associateWith { c.globalGrants[it] ?: now },
                        globalPrefixes = r.globalPrefixes.associate {
                            it.key to dev.antty.settings.BridgeConfig.PrefixGrant(c.globalPrefixes[it.key]?.at ?: now, it.readOnly)
                        },
                    )
                }
                rewriteEnvDoc()
            }
        }
        // 特权来源的状态变了（连上、断开、Shizuku 停了）：AGENTS.md 里「su / adb 现在由谁执行」跟着改
        router.sources.forEach { src ->
            scope.launch { src.status.collect { rewriteEnvDoc() } }
        }
        // antty mcp：MCP 在 App 里实现，执行和 CLI 用同一个 HostExecutor；环境路径在会话所在环境的根里解析
        bridge.mcp = dev.antty.bridge.mcp.McpServer(
            approvals,
            dev.antty.bridge.mcp.AndroidMcpHost(
                bridgeExecutor,
                roots = { sid -> sessions.firstOrNull { it.id == sid }?.let { envs.get(it.envId) }?.dirs?.rootfs?.toPath() },
                device = adbDevice,
                sourcesLine = { router.sources.forEach { it.probe() }; router.describe() },
                language = { userLang() },
            ),
            serverVersion = appVersion(),
        )
    }

    /**
     * 「开个新会话跑一条命令」的一次性许可（打开配置文件、环境修复）。MainActivity 是导出的，任何 App 都能给它发
     * ACTION_OPEN_CONFIG；只有设置页先在进程内调用 [requestCommand]，主屏收到 action 时 [consumeCommand] 才拿得到命令，
     * 而且只拿一次（连点两下也只开一个会话）。命令只从这里来，intent 里带的任何东西都不用。
     */
    private val pendingCommand = java.util.concurrent.atomic.AtomicReference<String?>(null)
    fun requestCommand(command: String) = pendingCommand.set(command)
    fun consumeCommand(): String? = pendingCommand.getAndSet(null)

    /** 设置页要求重置的环境（一次性许可，和 [requestCommand] 一样：主屏收到 ACTION_RESET_ENV 时只认这里登记的）。 */
    private val pendingReset = java.util.concurrent.atomic.AtomicReference<String?>(null)
    fun requestReset(envId: String) = pendingReset.set(envId)
    fun consumeReset(): String? = pendingReset.getAndSet(null)

    // ---------- 环境检查与修复 ----------

    /** 环境检查的状态（设置 › 环境检查与修复）。 */
    sealed interface EnvCheck {
        /** 这次启动还没查过。 */
        data object Idle : EnvCheck
        data object Running : EnvCheck
        data class Done(val report: EnvDoctor.Report, val at: Long) : EnvCheck
        data class Failed(val message: String) : EnvCheck
    }

    private val _envCheck = MutableStateFlow<EnvCheck>(EnvCheck.Idle)
    val envCheck: StateFlow<EnvCheck> = _envCheck.asStateFlow()
    /** 这次启动是不是已经提醒过有问题（主屏只提醒一次）。 */
    val envIssueNotified = java.util.concurrent.atomic.AtomicBoolean(false)
    private val doctorLock = kotlinx.coroutines.sync.Mutex()

    /**
     * 根文件系统 [rel]（相对 App 数据目录，比如 files/envs/debian/rootfs）在宿主上的各种写法：
     * /data/user/0 是指向 /data/data 的链接，PRoot 写进假硬链接的是规范路径，App 自己拿到的是另一种。
     */
    private fun hostPaths(rel: String): List<String> {
        val pkg = appContext.packageName
        val user = android.os.Process.myUid() / 100000
        val dataDir = appContext.filesDir.parentFile!!
        return listOf(
            File(dataDir, rel).path,
            runCatching { File(dataDir, rel).canonicalPath }.getOrDefault(File(dataDir, rel).path),
            "/data/data/$pkg/$rel",
            "/data/user/$user/$pkg/$rel",
        ).distinct()
    }

    /** 环境列表变一次加一（新建、改名、删除、设默认），设置页和主屏的「+」选单跟着刷新。 */
    private val _envsVersion = MutableStateFlow(0)
    val envsVersion: StateFlow<Int> = _envsVersion.asStateFlow()
    fun envsChanged() { _envsVersion.value++ }

    /** 环境管理里要跑一阵子的活（新建、导入、OCI、克隆、备份、删除）。 */
    val jobs = EnvJobs(
        appContext, envs, scope,
        adapters = { adapters },
        hostRoots = { id -> hostPaths("files/envs/$id/rootfs") },
        sessionsIn = { id -> sessions.count { it.envId == id } },
        changed = ::envsChanged,
    ).also { it.cleanup() }

    /** 改环境的显示名；名字不合法返回 false。 */
    fun renameEnv(id: String, name: String): Boolean {
        val ok = runCatching { envs.rename(id, name) }.isSuccess
        if (ok) { envsChanged(); rewriteEnvDoc() }
        return ok
    }

    /** 设为默认环境（「+」点按开的那个）。 */
    fun setDefaultEnv(id: String) {
        settings.update { it.copy(session = it.session.copy(defaultEnv = id)) }
        envsChanged()
    }

    /** 老版本的 files/sandbox 搬到 files/envs/debian（见 [EnvStore.migrateLegacy]）。要遍历整个根文件系统，在后台线程调。 */
    fun migrateLegacyEnv() = envs.migrateLegacy(hostPaths(LEGACY_ROOTFS))

    private fun doctor(env: EnvDirs): EnvDoctor {
        // PRoot 在假硬链接里写宿主上的绝对路径：现在的位置，加上迁移之前的 files/sandbox/rootfs（改写漏掉的也认得）
        val hostRoots = listOf(env.rootfs.path) + hostPaths("files/envs/${env.id}/rootfs") + hostPaths(LEGACY_ROOTFS)
        // 改写链接时用规范路径（PRoot 自己写的那种）；不是 dpkg 的环境只做通用检查
        val pm = envs.get(env.id)?.manifest?.packageManager
        return EnvDoctor(env.rootfs.toPath(), hostRoots, linkRoot = EnvStore.hostRoot(env.rootfs), dpkg = pm == null || pm == "apt")
    }

    /** 默认环境（「+」点按开的那个，设置里选的；不在了就退回内置的，见 [EnvStore.defaultEnv]）。 */
    fun defaultEnv(): EnvDirs = envs.defaultEnv(settings.settings.value.session.defaultEnv)

    /** 检查默认环境（后台线程，只读）。正在查或正在修时不重复起。环境没装好时什么也不做。 */
    fun checkEnv() {
        val env = defaultEnv()
        if (!envs.isReady(env)) return
        if (_envCheck.value == EnvCheck.Running) return
        _envCheck.value = EnvCheck.Running
        scope.launch(Dispatchers.IO) {
            _envCheck.value = doctorLock.withLock {
                runCatching { EnvCheck.Done(doctor(env).scan(), System.currentTimeMillis()) }
                    .getOrElse { EnvCheck.Failed(it.message ?: it.javaClass.simpleName) }
            }
        }
    }

    /** 每次启动自动查一次（主屏环境装好后、进设置页时调用）。 */
    fun checkEnvOnce() {
        if (_envCheck.value == EnvCheck.Idle) checkEnv()
    }

    /**
     * 按 [fixes] 修 [report] 里的问题，修完重新检查。dpkg 正在运行时抛 [EnvDoctor.BusyException]。
     * 要在环境里跑的命令由调用方交给终端。
     */
    suspend fun repairEnv(report: EnvDoctor.Report, fixes: Set<EnvDoctor.Fix>): EnvDoctor.Outcome =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).format(java.util.Date())
            try {
                doctorLock.withLock { doctor(defaultEnv()).repair(report, fixes, stamp) }
            } finally {
                // 修了一部分就出错也要重查，界面显示的是现在的样子
                _envCheck.value = EnvCheck.Idle
                checkEnv()
            }
        }

    // ---------- 适配知识库和 antty doctor ----------

    /** 适配问题知识库（assets/compat.json）。读不到时为空，不影响别的功能。 */
    private val compat: Compat.Base by lazy {
        runCatching { appContext.assets.open(COMPAT_ASSET).use { Compat.parse(it.reader().readText()) } }
            .onFailure { android.util.Log.w("antty", "compat.json", it) }
            .getOrDefault(Compat.Base())
    }

    /** 和环境 [env] 相关的已知问题（AGENTS.md 的 Known limitations、antty doctor）。 */
    fun compatFor(env: EnvDirs): List<Compat.Entry> =
        envs.get(env.id)?.let { Compat.forEnv(compat, it.manifest) }.orEmpty()

    /** 环境 [envId] 的适配说明（装完的预检报告、环境详情页「适配说明」）：条目分「已处理」和「已知限制」，加架构 / shell / 包管理器。 */
    fun compatItems(envId: String): Pair<EnvManifest, List<Compat.Item>>? {
        val m = envs.get(envId)?.manifest ?: return null
        val fixIds = adapters.packageManagers.flatMap { pm -> pm.fixes.map { it.id } }.toSet()
        return m to Compat.items(compat, m, fixIds)
    }

    /** 装完环境给的预检报告（架构、shell、包管理器、处理了几项、几项已知限制）。 */
    fun preflight(envId: String): dev.antty.sandbox.PreflightReport? =
        envs.get(envId)?.manifest?.let { dev.antty.sandbox.PreflightReport.of(it, compat, adapters) }

    /** 桥接的 `doctor` 请求：检查会话 [sessionId] 所在的环境（只读）。 */
    private suspend fun runDoctor(sessionId: String): dev.antty.bridge.Reply? {
        val entry = sessions.firstOrNull { it.id == sessionId } ?: return null
        val env = envs.get(entry.envId) ?: return null
        val facts = Doctor.Facts(
            sdk = android.os.Build.VERSION.SDK_INT,
            phantomMonitorDisabled = phantomMonitorDisabled(),
            batteryUnrestricted = runCatching {
                appContext.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(appContext.packageName)
            }.getOrNull(),
            resolves = ::resolves,
            dpkg = {
                if (env.manifest.packageManager != "apt") null
                else kotlinx.coroutines.runBlocking {
                    doctorLock.withLock { doctor(env.dirs).scan() }
                }
            },
        )
        val probe = env.manifest.os?.let { os ->
            runCatching { Distros.select(adapters, os, env.dirs.rootfs.toPath()).probeHost }.getOrNull()
        } ?: adapters.packageManager(env.manifest.packageManager)?.probeHost ?: Doctor.PROBE_HOST
        val d = Doctor(env.dirs, env.manifest, Compat.forEnv(compat, env.manifest), facts, probe)
        val results = kotlinx.coroutines.withContext(Dispatchers.IO) { d.run() }
        return dev.antty.bridge.Replies.doctor(d.render(results), results)
    }

    /**
     * 子进程限制有没有停用：FeatureFlag `settings_enable_monitor_phantom_procs` 是 false 就是停用了。
     * 和系统的 FeatureFlagUtils 一样先查 Settings.Global（Termux 文档教的 `settings put global …`），再查开发者选项写的
     * `persist.sys.fflag.override.…` 属性。都读不到返回 null（按「限制还在」提醒）。
     */
    private fun phantomMonitorDisabled(): Boolean? {
        fun parse(v: String?): Boolean? = when (v?.trim()) {
            "false" -> true
            "true" -> false
            else -> null
        }
        val global = runCatching {
            android.provider.Settings.Global.getString(appContext.contentResolver, PHANTOM_FLAG)
        }.getOrNull()
        parse(global)?.let { return it }
        return runCatching {
            val p = ProcessBuilder("/system/bin/getprop", "persist.sys.fflag.override.$PHANTOM_FLAG")
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)
            parse(out)
        }.getOrNull()
    }

    /** 在 App 这边解析 [host]，最多等 3 秒。 */
    private fun resolves(host: String): Boolean {
        var ok = false
        val t = Thread { ok = runCatching { java.net.InetAddress.getAllByName(host).isNotEmpty() }.getOrDefault(false) }
        t.isDaemon = true
        t.start()
        t.join(3000)
        return ok
    }

    private fun appVersion(): String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull() ?: "0"

    /** 用户界面语言的 BCP 47 标签（en / zh-Hans / zh-Hant），写进 AGENTS.md 和 ANTTY_USER_LANG。 */
    private fun userLang(): String = AppLocale.resolveTag(
        settings.settings.value.appearance.language,
        android.content.res.Resources.getSystem().configuration.locales.get(0) ?: java.util.Locale.getDefault(),
    )

    /** 重写每个环境的 AGENTS.md。环境还没装好时跳过，开会话时会再写。 */
    private fun rewriteEnvDoc() = synchronized(docLock) {
        // 几个协程（设置、授权、来源状态）可能同时触发，串起来写：同一个临时文件名不能两个人一起用
        for (env in envs.list()) runCatching { overlay(env.dirs).writeAgentsMd(envDoc(env.dirs)) }
    }

    private fun envDoc(env: EnvDirs): String {
        val m = envs.get(env.id)?.manifest
        return EnvDoc.text(
            env, approvals, userLang(), compatFor(env), m, adapters.packageManager(m?.packageManager),
            routes = EnvDoc.Routes(
                su = router.describeRoute(dev.antty.priv.Identity.ROOT),
                adb = router.describeRoute(dev.antty.priv.Identity.SHELL),
            ),
        )
    }

    /** 发行版适配数据（assets/distros.json）。读不到时为空：所有环境都按「通用」处理。 */
    val adapters: dev.antty.sandbox.Distros.Base by lazy {
        runCatching { appContext.assets.open(DISTROS_ASSET).use { dev.antty.sandbox.Distros.parse(it.reader().readText()) } }
            .onFailure { android.util.Log.w("antty", "distros.json", it) }
            .getOrDefault(dev.antty.sandbox.Distros.Base())
    }

    /** 绑到环境 /.antty 的目录。 */
    private fun overlay(env: EnvDirs) = AnttyOverlay(env.overlay)

    /**
     * 当前网络的 DNS（resolv.conf 用）。有的网络屏蔽公共 DNS，写死 1.1.1.1 会解析失败；拿不到时由 [AnttyOverlay] 退回公共 DNS。
     */
    private fun systemDns(): List<String> = runCatching {
        val cm = appContext.getSystemService(android.net.ConnectivityManager::class.java)
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return emptyList()
        lp.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }
    }.getOrDefault(emptyList())

    /**
     * 一个终端会话：经典引擎持有 [session]，新引擎持有受锁保护的 native 引用计数句柄。
     * [name] 是标签上显示的名字（打磨稿 01）：环境名，第一个是「Debian」，之后「Debian 2」「Debian 3」…。
     * [envId] 是会话所在的环境。
     */
    class Entry private constructor(
        val id: String,
        val name: String,
        /** 会话所在的环境；SSH 会话是空串（不属于任何环境） */
        val envId: String,
        val session: TerminalSession?,
        engineHandle: Long,
        /** SSH 会话连的主机（[dev.antty.ssh.SshHost.id]）；本地会话是 null */
        val sshHostId: String? = null,
    ) {
        /** SSH 会话失败的原因（`failed:<机器码>:<细节>`），会话结束后读 */
        @Volatile var exitReason: String? = null

        /** 用户自己关的（[closeEngine]）：结束时不报失败 */
        @Volatile internal var closedByUser = false

        /** 用户在链接确认框里选了「本会话不再询问」：看得见地址的 http(s) 链接点了直接打开（只在界面线程读写） */
        var openLinksDirectly = false

        /** 终端大小和放大状态（新引擎） */
        val view = dev.antty.engine.TermView()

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
            fun classic(id: String, session: TerminalSession, name: String, envId: String) = Entry(id, name, envId, session, 0L)
            fun engine(id: String, name: String, envId: String) = Entry(id, name, envId, null, 0L)
            fun ssh(id: String, name: String, hostId: String) = Entry(id, name, "", null, 0L, hostId)
        }
    }

    private val _sessions = mutableListOf<Entry>()
    val sessions: List<Entry> get() = synchronized(_sessions) { _sessions.toList() }

    /** 设置里选了「所有会话用同一个大小」时，把它写到每个会话上（界面线程）。改回各管各的之后，会话留着当时的大小 */
    fun syncSizes() {
        val t = settings.settings.value.terminal
        if (t.sizeScope == dev.antty.settings.Settings.SizeScope.ALL) sessions.forEach { it.view.size = t.gridSize }
    }

    /** 新建经典引擎会话，开在环境 [env]（默认环境）里。[client] 是界面层的 TerminalSessionClient；会话结束时会收到 onSessionFinished。 */
    fun create(client: TerminalSessionClient, env: EnvDirs = defaultEnv()): Entry {
        val id = UUID.randomUUID().toString().take(8)
        val token = prepare(id, env)
        dev.antty.bridge.HostProcess.lockDown()
        val session = TerminalSession(
            dirs.proot.path,
            // cwd 是宿主路径（termux 在子进程里 chdir），环境里的工作目录由 proot 的 -w 决定
            appContext.filesDir.path,
            ProotCommand.args(dirs, env),
            ProotCommand.env(dirs, env, bridge.name, token, id, trueColor = settings.settings.value.terminal.trueColor, userLang = userLang()),
            settings.settings.value.terminal.scrollbackRows,
            client,
        )
        val entry = synchronized(_sessions) {
            val name = SessionNames.next(envName(env), _sessions.map { it.name })
            Entry.classic(id, session, name, env.id).also { _sessions += it }
        }
        changed()
        return entry
    }

    /**
     * 新建新引擎会话（libghostty-vt + PTY），生命周期归 [SessionManager] 所有并由 [SessionService] 守护。
     * 启动失败返回 null（原因见 Logcat 的 antty-engine）。
     */
    fun createEngine(env: EnvDirs = defaultEnv()): Entry? {
        val id = UUID.randomUUID().toString().take(8)
        val token = prepare(id, env)
        val t = settings.settings.value.terminal
        val entry = synchronized(_sessions) {
            val name = SessionNames.next(envName(env), _sessions.map { it.name })
            Entry.engine(id, name, env.id)
        }
        val size = t.gridSize
        entry.view.size = size
        dev.antty.bridge.HostProcess.lockDown()
        val h = NativeEngine.sessionStart(
            dirs.proot.path,
            ProotCommand.args(dirs, env),
            ProotCommand.env(dirs, env, bridge.name, token, id, trueColor = t.trueColor, userLang = userLang()),
            appContext.filesDir.path,
            size?.cols ?: 80,
            size?.rows ?: 24,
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

    // ---------- SSH ----------

    /** SSH 主机、密钥、已知主机（App 私有目录，不进环境） */
    val ssh: dev.antty.ssh.SshStore by lazy {
        dev.antty.ssh.SshStore(java.io.File(appContext.filesDir, "private/ssh"), dev.antty.ssh.KeystoreCipher())
    }

    /** 服务器的主机公钥是新的或变了，要人确认。[respond] 只有第一次算数（任何线程） */
    class HostKeyRequest(
        /** 哪个会话在等（[Entry.id]） */
        val entryId: String,
        val host: dev.antty.ssh.SshHost,
        val status: dev.antty.ssh.HostKeyStatus,
        val algorithm: String,
        val fingerprint: String,
        private val onAnswer: (Boolean) -> Unit,
    ) {
        private val done = java.util.concurrent.atomic.AtomicBoolean(false)

        /** 已经答过（含超时、会话关闭时按拒绝答掉） */
        val answered: Boolean get() = done.get()

        fun respond(ok: Boolean) {
            if (done.compareAndSet(false, true)) onAnswer(ok)
        }
    }

    /**
     * 等人确认的主机公钥。请求放在这里而不是直接交给某个界面：界面重建（换主题、换语言、被系统回收）后新界面接着显示，
     * 不会因为对话框跟着旧界面没了就白等到超时。答了、超时、会话被关掉时移出。
     */
    private val _hostKeyRequests = MutableStateFlow<List<HostKeyRequest>>(emptyList())
    val hostKeyRequests: StateFlow<List<HostKeyRequest>> = _hostKeyRequests.asStateFlow()

    /**
     * 失败了、用户还没看过的 SSH 会话。用户关掉失败框（[ackSshFailure]）才移出：界面不在时断线、
     * 或者框弹出来之后界面重建了，新界面接着报。最多留几条，最新的在后。
     */
    private val sshFailures = mutableListOf<Entry>()

    /** 最新一条用户还没看过的失败 */
    fun pendingSshFailure(): Entry? = synchronized(sshFailures) { sshFailures.lastOrNull() }

    /** 用户看过了 */
    fun ackSshFailure(entry: Entry): Unit = synchronized(sshFailures) { sshFailures.remove(entry) }

    /**
     * 开一个 SSH 会话（新引擎）。[password] 给密码登录用；主机配了密钥时用密钥（Keystore 解开，只在内存里交给 native）。
     * 主机公钥：已知且一致直接连；新的或变了放进 [hostKeyRequests] 由主屏显示，等人决定（最多 [HOST_KEY_WAIT_S] 秒），信任了才记住。
     * [cols] / [rows] 是界面上终端跟随屏幕时的大小，设置里固定了大小就不用它（远端第一屏的欢迎词按它排版，免得接上界面后再折行）。
     * 返回 null 表示没开起来（私钥解不开、native 失败）。
     */
    fun openSsh(host: dev.antty.ssh.SshHost, password: String?, cols: Int = 80, rows: Int = 24): Entry? {
        val keyPem = host.keyId?.let { ssh.privateKey(it) ?: return null }
        val id = UUID.randomUUID().toString().take(8)
        val t = settings.settings.value.terminal
        val entry = synchronized(_sessions) {
            Entry.ssh(id, SessionNames.next(host.name, _sessions.map { it.name }), host.id)
        }
        val size = t.gridSize
        entry.view.size = size
        val h = NativeEngine.sshStart(
            host.host, host.port, host.user, if (keyPem == null) password.orEmpty() else null, keyPem,
            size?.cols ?: cols, size?.rows ?: rows, t.scrollbackRows, Palette.TERMINAL_FG, Palette.TERMINAL_BG, Palette.CURSOR, Palette.ANSI,
            object : NativeEngine.SshListener {
                override fun onOutput() {
                    entry.onEngineOutput?.invoke()
                }

                override fun onExit(code: Int) {
                    finishEngine(entry, code)
                }

                override fun onHostKey(algorithm: String, fingerprint: String, openssh: String): Boolean {
                    val status = ssh.check(host.host, host.port, openssh)
                    if (status == dev.antty.ssh.HostKeyStatus.KNOWN) return true
                    if (entry.closedByUser) return false
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val answer = java.util.concurrent.atomic.AtomicBoolean(false)
                    val req = HostKeyRequest(entry.id, host, status, algorithm, fingerprint) { ok ->
                        answer.set(ok)
                        latch.countDown()
                    }
                    _hostKeyRequests.update { it + req }
                    // 登记之后再看一次：和 closeEngine 撞上时不白等
                    if (entry.closedByUser) req.respond(false)
                    val answered = try {
                        latch.await(HOST_KEY_WAIT_S, java.util.concurrent.TimeUnit.SECONDS)
                    } finally {
                        req.respond(false)
                        _hostKeyRequests.update { it - req }
                    }
                    if (!answered || !answer.get() || entry.closedByUser) return false
                    ssh.trust(host.host, host.port, algorithm, fingerprint, openssh)
                    return true
                }
            },
        )
        if (h == 0L || !entry.setInitialEngineHandle(h)) return null
        synchronized(_sessions) { _sessions += entry }
        changed()
        return entry
    }

    /** 新会话用的环境（默认环境）里有没有 [command]；会读文件，后台线程上调 */
    fun hasCommand(command: String): Boolean {
        val rootfs = defaultEnv().rootfs.toPath()
        return listOf("/usr/bin", "/bin", "/usr/local/bin").any { dir ->
            runCatching { java.nio.file.Files.isRegularFile(RootPath.resolve(rootfs, "$dir/$command")) }.getOrDefault(false)
        }
    }

    fun openConfigCommand(editor: String): String =
        openConfigCommand(editor, adapters.packageManager(envs.get(defaultEnv().id)?.manifest?.packageManager))

    /** 环境的显示名（清单里的 name），读不到时用发行版名。 */
    fun envName(env: EnvDirs): String = envs.get(env.id)?.name ?: dev.antty.sandbox.RootfsInstaller.DISTRO_NAME

    /** 新建会话前的共同准备：目录、挂载点、桥接令牌（每个会话一个）、AGENTS.md。返回令牌。 */
    private fun prepare(id: String, env: EnvDirs): String {
        // proot 的临时目录在 cacheDir 里，系统可能清掉它
        dirs.ensure()
        val rootfs = env.rootfs.toPath()
        // 设置目录绑到 ~/.config/antty，挂载点先建好（在根文件系统里解析，不跟着环境里的链接建到宿主别处）
        runCatching { RootPath.mkdirs(rootfs, ProotCommand.CONFIG_DIR) }
        // profile.d、apt.conf.d 里的绑定目标要在列目录时看得见：放空的挂载点（见 AnttyOverlay.ensureMountPoints）
        runCatching { AnttyOverlay.ensureMountPoints(rootfs, apt = ProotCommand.isDir(env, "/etc/apt")) }
        // 绑到 /dev/shm 的目录（在根文件系统旁边，见 EnvDirs.shm）
        ProotCommand.shmDir(env).mkdirs()
        val token = bridge.openSession(id)
        // /.antty：小脚本、profile、resolv.conf（当前网络的 DNS）、AGENTS.md，每次开会话都重写
        val pm = adapters.packageManager(envs.get(env.id)?.manifest?.packageManager)
        overlay(env).write(AnttyOverlay.Content(envDoc(env), dns = systemDns(), packageManager = pm,
            holiday = settings.settings.value.appearance.holidaySnow && dev.antty.ui.SnowView.inSeason(java.time.LocalDate.now())))
        return token
    }

    /**
     * 主动关闭一个新引擎会话：发 SIGHUP → 1 秒后 SIGKILL，随后在 onExit 清理并通知界面。
     * SSH 会话：断开连接；还在等人确认主机公钥的话按拒绝答掉（连接线程要等确认回调返回才能收尾）。
     */
    fun closeEngine(entry: Entry) {
        entry.closedByUser = true
        val sent = entry.withEngineHandle { NativeEngine.sessionClose(it); true } ?: false
        // 先发关闭再答掉确认：连接线程先看到关闭，报的是「关了」而不是「不信任主机」
        cancelHostKeys(entry)
        if (!sent) finishEngine(entry, -1)
    }

    private fun cancelHostKeys(entry: Entry) {
        _hostKeyRequests.value.filter { it.entryId == entry.id }.forEach { it.respond(false) }
    }

    private fun finishEngine(entry: Entry, code: Int) {
        if (entry.sshHostId != null) {
            entry.exitReason = entry.withEngineHandle { NativeEngine.sessionExitReason(it) }
            cancelHostKeys(entry)
            // 界面可能不在（被系统回收、没在前台）：失败先记下，由主屏的 showNextSshFailure 报
            if (entry.exitReason != null && !entry.closedByUser) synchronized(sshFailures) {
                sshFailures += entry
                while (sshFailures.size > MAX_SSH_FAILURES) sshFailures.removeAt(0)
            }
        }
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
    fun closeAll() = close { true }

    /** 结束环境 [envId] 的所有会话（重置环境前）。 */
    fun closeEnv(envId: String) = close { it.envId == envId }

    private fun close(which: (Entry) -> Boolean) {
        val all = synchronized(_sessions) { _sessions.filter(which).also { _sessions.removeAll(it) } }
        all.forEach {
            val classic = it.session
            if (classic != null) {
                runCatching { classic.finishIfRunning() }
            } else {
                it.closedByUser = true
                it.withEngineHandle { h -> NativeEngine.sessionClose(h) }
                cancelHostKeys(it)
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
        private val initializing = ThreadLocal<Boolean>()

        /** 等人确认 SSH 主机公钥的最长时间（秒），超时算不信任 */
        private const val HOST_KEY_WAIT_S = 120L

        /** 最多留几条没报过的 SSH 失败 */
        private const val MAX_SSH_FAILURES = 4

        private const val COMPAT_ASSET = "compat.json"
        private const val DISTROS_ASSET = "distros.json"
        private const val PHANTOM_FLAG = "settings_enable_monitor_phantom_procs"

        /** 老版本唯一的环境的根文件系统（相对 App 数据目录）。 */
        private const val LEGACY_ROOTFS = "files/sandbox/rootfs"

        /** 「打开配置文件」可选的终端编辑器 */
        val EDITORS = listOf("vim", "nano")

        /** 在环境里用 [editor] 打开配置文件；没装就先用 [pm] 装上（命令打在终端里，看得见、能 Ctrl+C）。 */
        fun openConfigCommand(editor: String, pm: dev.antty.sandbox.Distros.PackageManager?): String {
            val open = "$editor ${SettingsStore.ENV_CONFIG_PATH}"
            if (pm == null) return open
            return "command -v $editor >/dev/null || { ${pm.install} ${pm.packages[editor] ?: editor}; }; $open"
        }

        fun get(context: Context): SessionManager =
            instance ?: synchronized(this) {
                instance?.let { return@synchronized it }
                check(initializing.get() != true) { "SessionManager re-entrant initialization" }
                initializing.set(true)
                try {
                    SessionManager(context).also { instance = it }
                } finally {
                    initializing.remove()
                }
            }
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
