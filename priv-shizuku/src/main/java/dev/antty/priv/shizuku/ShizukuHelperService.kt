package dev.antty.priv.shizuku

import android.content.Context
import android.os.Binder
import android.os.Parcel
import android.os.Process
import android.util.Log
import dev.antty.priv.PrivHelper
import kotlin.concurrent.thread

/**
 * Shizuku 的 UserService：Shizuku 服务端用 app_process 以它自己的身份（adb 启动是 shell，root 启动是 root）起一个进程
 * （进程名 `dev.antty:priv`），按类名实例化它（带 Context 的构造函数），把 binder 交给 App。执行、降权、核对调用方都在 [PrivHelper]。
 *
 * UserService 拿不到 App 传的参数，所以不知道 App 主进程的 pid：交给 [PrivHelper.CallerCheck] 按 uid + 进程名认。
 */
class ShizukuHelperService(context: Context) : PrivHelper(
    callerPid = -1,
    callerUid = context.applicationInfo.uid,
    nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
    callerProcess = context.packageName,
) {
    private val appProcess = context.packageName

    init {
        // 进程正常退出（System.exit）时，开了新会话的命令不会跟着走：退出前把它们结束掉
        Runtime.getRuntime().addShutdownHook(Thread { killAll() })
        // 非 daemon 模式靠 Shizuku 服务端在 App 死掉时结束我们；服务端先没了（被停掉）就没人管了，
        // 真机上见过 App 被覆盖安装后这个进程（root）一直留着。自己看着：认下的 App 主进程没了就退出
        thread(name = "antty-priv-watchdog", isDaemon = true) {
            while (true) {
                Thread.sleep(WATCH_MS)
                val pid = caller.pinned
                if (pid >= 0 && CallerCheck.readProcessName(pid) != appProcess) {
                    Log.w(TAG, "app process $pid is gone, exiting")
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
    }
}
