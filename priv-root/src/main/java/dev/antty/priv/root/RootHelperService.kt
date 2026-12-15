package dev.antty.priv.root

import android.content.Intent
import android.os.IBinder
import com.topjohnwu.superuser.ipc.RootService
import dev.antty.priv.PrivHelper

/**
 * root 进程里的服务：libsu 用 su 起 app_process 跑它，App 绑定后拿到 [PrivHelper] 的 binder。
 * 不开 daemon 模式：App 没了（或解绑）libsu 就调 [onDestroy] 再退出进程，我们先把还在跑的命令结束掉。
 */
class RootHelperService : RootService() {
    private var helper: PrivHelper? = null

    override fun onBind(intent: Intent): IBinder {
        helper?.let { return it }
        val app = applicationInfo
        return PrivHelper(
            callerPid = intent.getIntExtra(RootSource.EXTRA_CALLER_PID, -1),
            callerUid = app.uid,
            nativeLibraryDir = app.nativeLibraryDir,
        ).also { helper = it }
    }

    override fun onDestroy() {
        helper?.killAll()
    }
}
