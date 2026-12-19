package dev.antty.priv.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import dev.antty.priv.IPrivHelper
import dev.antty.priv.Identity
import dev.antty.priv.PrivilegeSource
import dev.antty.priv.SourceStatus
import dev.antty.priv.SourceUnavailable
import dev.antty.priv.HostRouter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Shizuku 来源（architecture.md 2.3、2.4）：Shizuku 的 UserService 跑 [ShizukuHelperService]（:priv 的 helper）。
 * adb / 无线调试启动的 Shizuku 是 shell（uid 2000），只给 SHELL；root 启动的两种都给（SHELL 由 helper 降权，和 root 来源一样）。
 *
 * - 桥接执行命令时（[connect] 的 interactive = false）不弹 Shizuku 授权：没授权就是 Unavailable，HostRouter 不会选它，
 *   命令得 69 和「去设置里连接」；设置页的「连接」（interactive = true）才发授权请求。
 * - Shizuku 停掉时让 helper 结束命令并退出：正在跑的命令在 HostExecutor 那边收到断开（69），之后的请求按当时的状态返回 69。
 * - 别的 Shizuku 兼容服务（Sui、Stellar 等）也会经同一个 provider 送 binder，对 antty 来说就是这个来源。
 *
 * 这个模块是唯一 import rikka.shizuku 的地方。
 */
class ShizukuSource(private val context: Context) : PrivilegeSource {
    override val id = "shizuku"

    private val _status = MutableStateFlow<SourceStatus>(SourceStatus.Unavailable("shizuku_not_running"))
    override val status: StateFlow<SourceStatus> = _status.asStateFlow()

    private val lock = Mutex()
    @Volatile private var helper: IPrivHelper? = null
    @Volatile private var helperUid = -1
    @Volatile private var connecting = false

    /**
     * 服务端已经回了 bindApplication（库里的 uid、授权状态这时才是真的，Shizuku 文档也要求收到回调之后才用 API）。
     * 之前去问 getUid / checkSelfPermission，服务端还没有这个进程的记录，答案不可靠，库还会把 uid 缓存下来。
     */
    @Volatile private var binderReady = false

    private val args by lazy {
        val app = context.applicationInfo
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt()
        }.getOrDefault(1)
        Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuHelperService::class.java.name))
            // 固定的 tag：类名混淆后会变；版本号变了 Shizuku 会换新进程
            .tag(USER_SERVICE_TAG)
            .version(version)
            // 不开 daemon：App 进程没了 helper 跟着结束
            .daemon(false)
            .processNameSuffix("priv")
            .debuggable(app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
    }

    init {
        // binder 由 ShizukuProvider 在 App 启动 / Shizuku 启动时收到；「收到」回调在服务端 bindApplication 之后才来（v11 之前是收到 binder 时），在主线程
        Shizuku.addBinderReceivedListenerSticky {
            binderReady = true
            everSeen = true
            probe()
        }
        Shizuku.addBinderDeadListener {
            binderReady = false
            // Shizuku 停掉了：UserService 进程不一定跟着退出（真机上 root 模式的 helper 一直留着），让它结束命令并退出。
            // 正在跑的命令在 HostExecutor 那边看到 helper 断开（69），之后的请求按「没在运行」返回 69
            helper?.let { destroy(it) }
            dropHelper()
            probe()
        }
        probe()
    }

    override fun label() = "Shizuku"

    /** 已连上时是 helper 的 uid；没连上但服务端在跑时就是服务端的 uid（helper 和它同一个身份）。 */
    override fun expectedUid(): Int? = if (helper != null) helperUid else serverUid().takeIf { it >= 0 }

    override fun identities(): Set<Identity> =
        ShizukuState.identities(if (helper != null) helperUid else serverUid())

    override fun probe() {
        if (connecting) return
        helper?.let { if (it.asBinder().isBinderAlive && !revoked(it)) { _status.value = SourceStatus.Ready(helperUid); return } }
        dropHelper()
        val f = facts()
        val next = ShizukuState.status(f, null)
        if (next != _status.value) Log.w(TAG, "status $next ($f)")
        _status.value = next
    }

    override fun unavailableMessage(code: String, identity: Identity): String =
        ShizukuState.message(code, identity) ?: HostRouter.unavailableMessage(code, identity)

    override suspend fun connect(interactive: Boolean): IPrivHelper = lock.withLock {
        helper?.let { if (it.asBinder().isBinderAlive && !revoked(it)) return it }
        dropHelper()
        val f = facts()
        val st = ShizukuState.status(f, null)
        _status.value = st
        if (!f.running || f.preV11) fail((st as SourceStatus.Unavailable).code)
        if (!f.granted) {
            // 桥接请求不弹授权；被拒绝过的 Shizuku 也不会再弹
            if (!interactive || f.denied) fail((st as SourceStatus.Unavailable).code)
            val granted = withTimeoutOrNull(PERMISSION_TIMEOUT_MS) { requestPermission() }
            if (granted == null) fail("shizuku_not_granted")
            if (!granted) fail(if (liveRationale(IShizukuService.Stub.asInterface(Shizuku.getBinder()))) "shizuku_denied" else "shizuku_not_granted")
        }
        connecting = true
        _status.value = SourceStatus.Connecting
        var code = "shizuku_bind_failed"
        var h: IPrivHelper? = null
        var uid: Int? = null
        try {
            h = try {
                withTimeoutOrNull(BIND_TIMEOUT_MS) { bind() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SecurityException) {
                // 授权在 Shizuku 里被撤销了（库里缓存的「已授权」还没更新）
                Log.w(TAG, "bindUserService: $e")
                code = "shizuku_not_granted"
                null
            } catch (e: Exception) {
                Log.w(TAG, "bindUserService: $e")
                null
            }
            uid = h?.let { runCatching { it.uid() }.onFailure { e -> Log.w(TAG, "helper uid: $e") }.getOrNull() }
        } finally {
            connecting = false
            // 被取消（调用方走了）时不要停在 Connecting
            if (uid == null && _status.value == SourceStatus.Connecting) _status.value = ShizukuState.status(facts(), null)
        }
        if (h == null || uid == null) fail(code)
        helper = h
        helperUid = uid
        runCatching {
            h.asBinder().linkToDeath({
                dropHelper()
                probe()
            }, 0)
        }
        _status.value = SourceStatus.Ready(uid)
        h
    }

    /**
     * 发 Shizuku 约定的 destroy 事务（helper 收到后结束命令、退出进程）。
     * 不能用 FLAG_ONEWAY：单向调用里 Binder.getCallingPid() 是 0，helper 的 CallerCheck 认不出 App 主进程，一律拒绝
     * （真机日志「rejected call from pid 0」，原来 App 发的 destroy 从没生效过）。helper 在事务里直接退出，这里会收到 DeadObjectException。
     */
    private fun destroy(h: IPrivHelper) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            h.asBinder().transact(ShizukuHelperService.DESTROY_TRANSACTION, data, reply, 0)
        } catch (e: android.os.DeadObjectException) {
            // 正常：helper 已经退出
        } catch (e: Exception) {
            Log.w(TAG, "destroy helper: $e")
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun dropHelper() {
        helper = null
        helperUid = -1
    }

    private fun serverUid(): Int = runCatching { if (binderReady && Shizuku.pingBinder()) Shizuku.getUid() else -1 }.getOrDefault(-1)

    /** 这个进程里收到过 Shizuku 的 binder：装着（或者是 Sui）。查包失败时用它兜底。 */
    @Volatile private var everSeen = false

    private fun installed(): Boolean = everSeen || runCatching {
        context.packageManager.getPackageInfo(MANAGER_PACKAGE, 0)
        true
    }.getOrElse {
        Log.w(TAG, "Shizuku manager not visible: $it")
        false
    }

    /** 读 Shizuku 的状态（不弹授权、不连）。binder 调用出错当作没在运行。 */
    private fun facts(): ShizukuState.Facts {
        // binder 到了但服务端还没 bindApplication：当作还没起来，「收到」回调来了会再 probe
        val alive = binderReady && runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) return ShizukuState.Facts(installed = installed(), running = false)
        return runCatching {
            if (Shizuku.isPreV11()) {
                ShizukuState.Facts(installed = true, running = true, preV11 = true)
            } else {
                val service = IShizukuService.Stub.asInterface(Shizuku.getBinder())
                val granted = liveGranted(service)
                ShizukuState.Facts(
                    installed = true, running = true, granted = granted,
                    denied = !granted && liveRationale(service),
                    uid = Shizuku.getUid(),
                )
            }
        }.getOrElse {
            Log.w(TAG, "reading Shizuku state: $it")
            ShizukuState.Facts(installed = installed(), running = false)
        }
    }

    /**
     * 直接问服务端。库里的 checkSelfPermission / shouldShowRequestPermissionRationale 一旦得到「已授权」就缓存住，
     * 在 Shizuku / Stellar 里撤销或改成拒绝后仍说已授权（真机：Stellar 里改成「拒绝」后设置页还是「未连接」、
     * 执行时才得 69 shizuku_not_granted，状态又被 probe 改回可连接）。服务端调用失败时才退回库的答案。
     */
    /**
     * 连上以后在 Shizuku / Stellar 里撤销了 antty：已经起来的 helper 还能用（Stellar 不会结束它，真机上撤销后 adb 照样执行），
     * 所以每次复用前问一次服务端；撤销了就让 helper 结束命令并退出。问不到服务端时不算撤销（服务端停掉另有处理）。
     */
    private fun revoked(h: IPrivHelper): Boolean {
        if (!binderReady) return false
        val service = Shizuku.getBinder()?.let { IShizukuService.Stub.asInterface(it) } ?: return false
        val granted = runCatching { service.checkSelfPermission() }.getOrDefault(true)
        if (granted) return false
        Log.w(TAG, "permission revoked, dropping the helper")
        destroy(h)
        return true
    }

    private fun liveGranted(service: IShizukuService?): Boolean =
        runCatching { service!!.checkSelfPermission() }
            .getOrElse { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }

    private fun liveRationale(service: IShizukuService?): Boolean =
        runCatching { service!!.shouldShowRequestPermissionRationale() }
            .getOrElse { Shizuku.shouldShowRequestPermissionRationale() }

    /** 弹 Shizuku 的授权对话框，等用户点。 */
    private suspend fun requestPermission(): Boolean = suspendCancellableCoroutine { cont ->
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                if (requestCode != REQUEST_CODE) return
                Shizuku.removeRequestPermissionResultListener(this)
                if (cont.isActive) cont.resume(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        Shizuku.addRequestPermissionResultListener(listener)
        cont.invokeOnCancellation { Shizuku.removeRequestPermissionResultListener(listener) }
        try {
            Shizuku.requestPermission(REQUEST_CODE)
        } catch (e: Exception) {
            Shizuku.removeRequestPermissionResultListener(listener)
            Log.w(TAG, "requestPermission: $e")
            if (cont.isActive) cont.resume(false)
        }
    }

    /** 起 UserService，等它的 binder。ServiceConnection 的回调在主线程。 */
    private suspend fun bind(): IPrivHelper = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder?) {
                    if (service == null || !service.pingBinder()) {
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("user service binder is dead"))
                        return
                    }
                    if (cont.isActive) cont.resume(IPrivHelper.Stub.asInterface(service))
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    dropHelper()
                    probe()
                }
            }
            Shizuku.bindUserService(args, conn)
            // 超时 / 取消：把起到一半的 UserService 也结束掉
            cont.invokeOnCancellation { runCatching { Shizuku.unbindUserService(args, conn, true) } }
        }
    }

    private fun fail(code: String): Nothing {
        _status.value = SourceStatus.Unavailable(code)
        throw SourceUnavailable(code, ShizukuState.message(code) ?: HostRouter.unavailableMessage(code, Identity.SHELL))
    }

    /** 排在 root 前面：adb 要 shell 身份时，真正的 shell（Shizuku adb 模式）比 root 降权更贴近 adb。 */
    class Factory : PrivilegeSource.Factory {
        override val order = 10
        override fun create(context: Context): PrivilegeSource = ShizukuSource(context)
    }

    companion object {
        private const val TAG = "antty-shizuku"
        const val USER_SERVICE_TAG = "antty-priv"
        const val MANAGER_PACKAGE = "moe.shizuku.privileged.api"
        private const val REQUEST_CODE = 0x616e
        private const val PERMISSION_TIMEOUT_MS = 120_000L
        private const val BIND_TIMEOUT_MS = 30_000L
    }
}
