package dev.antty.priv.shizuku

import android.app.ActivityManager
import android.content.Context
import android.os.Binder
import android.os.Parcel
import android.os.Process
import android.util.Log
import dev.antty.priv.PrivHelper
import java.io.File
import kotlin.concurrent.thread

/**
 * Shizuku 的 UserService：Shizuku 服务端用 app_process 以它自己的身份（adb 启动是 shell，root 启动是 root）起一个进程
 * （进程名 `dev.antty:priv`），按类名实例化它（带 Context 的构造函数），把 binder 交给 App。执行、降权、核对调用方都在 [PrivHelper]。
 *
 * UserService 拿不到 App 传的参数，所以不知道 App 主进程的 pid：交给 [PrivHelper.CallerCheck] 按 uid + 进程名认。
 */
class ShizukuHelperService private constructor(context: Context, private val names: (Int) -> String?) : PrivHelper(
    callerPid = -1,
    callerUid = context.applicationInfo.uid,
    nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
    callerProcess = context.packageName,
    processName = names,
) {
    /** Shizuku 按类名找带 Context 的构造函数。 */
    constructor(context: Context) : this(context, appProcessNames(context))

    private val appProcess = context.packageName
    private val libDir = context.applicationInfo.nativeLibraryDir

    init {
        // 进程正常退出（System.exit）时，开了新会话的命令不会跟着走：退出前把它们结束掉
        Runtime.getRuntime().addShutdownHook(Thread { killAll() })
        // 非 daemon 模式靠 Shizuku 服务端在 App 死掉时结束我们；服务端先没了（被停掉）就没人管了，
        // 真机上见过 App 被覆盖安装后这个进程（root）一直留着。自己看着：认下的 App 主进程没了就退出
        thread(name = "antty-priv-watchdog", isDaemon = true) {
            while (true) {
                Thread.sleep(WATCH_MS)
                val pid = caller.pinned
                // 覆盖安装 / 卸载后旧的安装目录会被删掉：这个进程跑的是旧代码，也不该再留着。
                // 真机见过：还没认下主进程（pinned = -1）的 helper 在覆盖安装后一直留着，下次绑定又被 Shizuku 复用
                val replaced = !File(libDir).exists()
                if (replaced || (pid >= 0 && names(pid) != appProcess)) {
                    Log.w(TAG, if (replaced) "app was replaced, exiting" else "app process $pid is gone, exiting")
                    killAll()
                    System.exit(0)
                }
            }
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == DESTROY_TRANSACTION) {
            // unbindUserService(remove = true)：Shizuku 服务端（和我们同一个 uid）或 App 发来。结束命令后退出进程
            if (Binder.getCallingUid() != Process.myUid()) checkCaller()
            killAll()
            System.exit(0)
        }
        return super.onTransact(code, data, reply, flags)
    }

    companion object {
        /** Shizuku 约定的 destroy 事务码（AIDL 里写 16777114，加上 FIRST_CALL_TRANSACTION）。 */
        const val DESTROY_TRANSACTION = 16777115
        private const val TAG = "antty-priv"
        private const val WATCH_MS = 2000L

        /**
         * 先读 /proc/<pid>/cmdline；读不到时问 ActivityManager。
         * 一加上 Stellar 开「降权激活」时 helper 是没有附加组的 shell（没有 readproc），/proc 是 hidepid=invisible，
         * 看不到 App 的进程，原来一律拒绝、绑定报 shizuku_bind_failed（真机发现）。shell 有 REAL_GET_TASKS，
         * ActivityManager 能列出所有 App 进程；环境里的进程（App fork 出来的 proot）不在这个列表里，仍然认不成主进程。
         */
        private fun appProcessNames(context: Context): (Int) -> String? {
            val am = context.getSystemService(ActivityManager::class.java)
            return { pid ->
                CallerCheck.readProcessName(pid) ?: runCatching {
                    am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
                }.onFailure { Log.w(TAG, "runningAppProcesses: $it") }.getOrNull()
            }
        }
    }
}
