package dev.antty.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Process
import dev.antty.MainActivity
import dev.antty.session.SessionManager

/**
 * 重启 antty（设置 › 权限与桥接，Root 来源「没有 root」时的「重启」）。
 *
 * KernelSU 类的 Root 管理器给 antty 授权后，已经在跑的进程里仍看不到 su，要换一个新进程才认得（2026-12-19 真机发现）。
 * 这个页面跑在单独的 `:restart` 进程里（见 AndroidManifest）：主进程先结束会话、打开它，它再结束主进程、重新打开主屏、
 * 最后结束自己。由新进程来打开主屏，不依赖主进程退出前来得及做什么，也不受「后台不能开界面」的限制（它自己在前台）。
 */
class RestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pid = intent.getIntExtra(EXTRA_PID, 0)
        // 只结束发起重启的那个主进程（同一个 uid 才能结束，pid 不是它就什么也不做）
        if (pid > 0 && pid != Process.myPid()) Process.killProcess(pid)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
        Process.killProcess(Process.myPid())
    }

    companion object {
        private const val EXTRA_PID = "pid"

        /** 结束所有会话并重启 App。从 App 主进程的界面上调用。 */
        fun restart(activity: Activity) {
            SessionManager.get(activity).closeAll()
            activity.startActivity(Intent(activity, RestartActivity::class.java)
                .putExtra(EXTRA_PID, Process.myPid())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
    }
}
