package dev.antty.priv.root

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import dev.antty.priv.IPrivHelper
import dev.antty.priv.Identity
import dev.antty.priv.PrivilegeSource
import dev.antty.priv.SourceStatus
import dev.antty.priv.SourceUnavailable
import dev.antty.priv.HostRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import kotlin.coroutines.resume

/**
 * root 来源（Magisk / KernelSU / APatch）：libsu 的 RootService 在 su 下起一个 app_process，跑 [RootHelperService]。
 * su 管理器只在第一次起 helper 时问一次；之后每条命令都由 antty 自己的审批把关（architecture.md 2.4、D3）。
 * 能给 ROOT，也能把命令降到 SHELL（adb 门面用，卡片上写「经 root 降权」）。
 *
 * 这个模块是唯一 import com.topjohnwu.superuser 的地方。
 */
class RootSource(private val context: Context) : PrivilegeSource {
    override val id = "root"

    private val _status = MutableStateFlow<SourceStatus>(SourceStatus.Available)
    override val status: StateFlow<SourceStatus> = _status.asStateFlow()

    private val lock = Mutex()
    @Volatile private var helper: IPrivHelper? = null

    init {
        probe()
    }

    override fun identities() = setOf(Identity.ROOT, Identity.SHELL)

    /** root helper 总是 uid 0，SHELL 一定是降权得到的。 */
    override fun expectedUid(): Int = 0

    private val prefs by lazy { context.getSharedPreferences("priv_root", Context.MODE_PRIVATE) }

    /** su 管理器是哪家（第一次拿到 root shell 时认出来，记在 App 私有的 prefs 里；还没认过返回 null）。 */
    override fun label(): String? = prefs.getString(KEY_MANAGER, null)

    override fun probe() {
        if (helper != null) return
        _status.value = if (findSu() != null) SourceStatus.Available else SourceStatus.Unavailable("no_root")
    }

    /** [interactive] 不影响 root：su 管理器的提示就是这个来源的授权，第一次起 helper 时问一次（D3 定的）。 */
    override suspend fun connect(interactive: Boolean): IPrivHelper = lock.withLock {
        helper?.let { if (it.asBinder().isBinderAlive) return it }
        helper = null
        if (findSu() == null) fail("no_root")
        _status.value = SourceStatus.Connecting
        // 拿 root shell：su 管理器在这一步问用户（libsu 的超时内没点就算没拿到）。上一次被拒绝的非 root shell 先关掉，才会重新问
        val root = withContext(Dispatchers.IO) {
            Shell.getCachedShell()?.let { if (!it.isRoot) it.close() }
            runCatching { Shell.getShell().isRoot }.getOrDefault(false)
        }
        if (!root) fail("root_denied")
        withContext(Dispatchers.IO) { detectManager()?.let { prefs.edit().putString(KEY_MANAGER, it).apply() } }
        val h = withTimeoutOrNull(BIND_TIMEOUT_MS) { bind() } ?: fail("root_timeout")
        // RootService 起来以后不再需要 libsu 的常驻 root shell，关掉，App 里不留一个随时能写命令的 root 进程
        withContext(Dispatchers.IO) { runCatching { Shell.getCachedShell()?.close() } }
        helper = h
        _status.value = SourceStatus.Ready(runCatching { h.uid() }.getOrDefault(0))
        h.asBinder().linkToDeath({
            helper = null
            probe()
        }, 0)
        h
    }

    /** RootService.bind 只能在主线程调；连上回调给 helper 的 binder。 */
    private suspend fun bind(): IPrivHelper = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    if (cont.isActive) cont.resume(IPrivHelper.Stub.asInterface(service))
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    helper = null
                    probe()
                }
            }
            val intent = Intent(context, RootHelperService::class.java)
                .putExtra(EXTRA_CALLER_PID, Process.myPid())
            RootService.bind(intent, conn)
            cont.invokeOnCancellation { runCatching { RootService.unbind(conn) } }
        }
    }

    /** 趁 root shell 还开着，看 /data/adb 下是哪家的守护程序（只读，不改任何东西）。 */
    private fun detectManager(): String? = runCatching {
        Shell.cmd(
            "if [ -e /data/adb/ksud ]; then echo KernelSU; elif [ -e /data/adb/apd ]; then echo APatch; " +
                "elif [ -d /data/adb/magisk ]; then echo Magisk; fi",
        ).exec().out.firstOrNull()?.trim()?.takeIf { it in MANAGERS }
    }.getOrNull()

    private fun fail(code: String): Nothing {
        _status.value = SourceStatus.Unavailable(code)
        throw SourceUnavailable(code, HostRouter.unavailableMessage(code, Identity.ROOT))
    }

    class Factory : PrivilegeSource.Factory {
        override val order = 20
        override fun create(context: Context): PrivilegeSource = RootSource(context)
    }

    companion object {
        const val EXTRA_CALLER_PID = "dev.antty.priv.CALLER_PID"
        private const val KEY_MANAGER = "manager"
        private val MANAGERS = setOf("KernelSU", "APatch", "Magisk")
        private const val BIND_TIMEOUT_MS = 30_000L

        init {
            // su 管理器的授权弹窗要等用户点，给足时间
            Shell.setDefaultBuilder(Shell.Builder.create().setTimeout(60))
        }

        /** 按 PATH 和常见位置找宿主的 su（只看在不在，不执行，不会弹授权）。 */
        fun findSu(): String? {
            val dirs = (System.getenv("PATH") ?: "").split(':').filter { it.isNotEmpty() } +
                listOf("/system/bin", "/system/xbin", "/sbin", "/debug_ramdisk")
            return dirs.asSequence().map { File(it, "su") }.firstOrNull { it.canExecute() }?.path
        }
    }
}
