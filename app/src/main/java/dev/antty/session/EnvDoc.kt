package dev.antty.session

import dev.antty.bridge.ApprovalCenter
import java.io.File

/**
 * 生成环境里的 ~/AGENTS.md：告诉 Agent（和人）这是什么环境、有哪些桥接、被拦下时该怎么做（画布 10 屏）。
 * 它只是说明，真正的拦截永远在桥接上：Agent 读错或不读这份文件，安全性都不受影响。
 */
object EnvDoc {
    fun write(rootfs: File, approvals: ApprovalCenter) {
        val home = File(rootfs, "root").apply { mkdirs() }
        File(home, "AGENTS.md").writeText(render(approvals))
    }

    fun render(approvals: ApprovalCenter): String = """
        |# 运行环境（antty 自动生成，请勿手改）
        |
        |Alpine Linux (musl) on Android · 运行方式: proot · 你看到的 root 是假的，进程没有任何真权限
        |包管理: apk（例如 `apk add python3 nodejs git`）
        |
        |# 桥接
        |
        |- su   通过宿主的 su 执行，每次需要用户批准；宿主的 su 管理器还会再确认一次
        |- adb  尚未实现
        |
        |直接敲 `su -c '命令'` 或 `adb ...` 就会走桥接，也可以用 `antty su <命令>`。
        |
        |# 被拦下时
        |
        |命令会返回请求编号并以退出码 75 结束。用 `antty wait <编号>` 等结果，或先做别的任务。
        |- 批准：输出命令结果，退出码是命令自己的
        |- 拒绝或等待超时（${approvals.timeoutSec} 秒）：退出码 77
        |
        |被拒绝后不要换写法重试：所有调用都经过同一个桥接，换写法不会改变结果。
        |""".trimMargin()
}
