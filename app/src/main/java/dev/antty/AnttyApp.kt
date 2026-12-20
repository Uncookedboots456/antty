package dev.antty

import android.app.Application
import dev.antty.bridge.HostProcess
import dev.antty.diag.Diagnostics

/**
 * 进程一起来就安装本地崩溃记录并把 App 设成不可 dump（见 [HostProcess.lockDown]）。环境里的进程和 App 同一个 uid，
 * 不关的话它们能打开 `/proc/<App>/fd/N`，直接拿走 App 手里的 binder（debug 包；release 包本来就关着）。
 */
class AnttyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Diagnostics.installCrashHandler(this)
        HostProcess.lockDown()
    }
}
