package dev.antty.session

import dev.antty.bridge.ApprovalCenter
import dev.antty.sandbox.ProotCommand
import dev.antty.sandbox.RootPath
import dev.antty.sandbox.RootfsInstaller
import dev.antty.settings.SettingsStore
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * 生成环境里的 ~/AGENTS.md：告诉 Agent（和人）这是什么环境、有哪些桥接、被拦下时该怎么做（画布 10 屏）。
 * 它只是说明，真正的拦截永远在桥接上：Agent 读错或不读这份文件，安全性都不受影响。
 */
object EnvDoc {
    /** 换成 Debian 之前（Alpine）的主目录，RootfsInstaller 搬进来的。 */
    private val OLD_HOME = RootfsInstaller.oldHomeName("alpine")

    /**
     * 写 ~/AGENTS.md。主目录在环境里，环境里的进程能把它或 AGENTS.md 换成链接：
     * 路径按根文件系统解析，AGENTS.md 本身不跟随链接（见 [RootPath]）。
     */
    fun write(rootfs: File, approvals: ApprovalCenter) {
        val root = rootfs.toPath()
        val home = RootPath.mkdirs(root, ProotCommand.HOME)
        val oldHome = OLD_HOME.takeIf { Files.isDirectory(home.resolve(it), NOFOLLOW_LINKS) }?.let { "~/$it" }
        RootPath.writeText(root, "${ProotCommand.HOME}/AGENTS.md", render(approvals.timeoutSec, approvals.remembered.value, oldHome))
    }

    /** [oldHome]：换成 Debian 之前的主目录在环境里的位置（比如「~/alpine-home」），没有就是 null。 */
    fun render(timeoutSec: Int, remembered: ApprovalCenter.Remembered, oldHome: String? = null): String = """
        |# 运行环境（antty 自动生成，请勿手改）
        |
        |Debian 13 (trixie, glibc) on Android · 运行方式: proot · 你看到的 root 是假的，进程没有任何真权限
        |包管理: apt（先 `apt update`，再 `apt install -y python3 nodejs git`）。已经是（假）root，没有也不需要 sudo
        |环境是精简版（slim）：没有编辑器、curl、ca-certificates 等，用到时先装（例如 `apt install -y ca-certificates curl vim`）
        |${oldHomeLine(oldHome)}
        |# 桥接
        |
        |- su   通过宿主的 su 执行。高风险，每次都要用户批准，不能记住；宿主的 su 管理器还会再确认一次
        |- adb  尚未实现
        |
        |直接敲 `su -c '命令'` 或 `adb ...` 就会走桥接，也可以用 `antty su <命令>`。`/usr/bin/su` 等绝对路径也是同一个桥接。
        |`su -c` 后面只接受一个参数：整条命令用引号括起来。
        |
        |# 被拦下时
        |
        |命令会返回请求编号、风险和超时时间，并以退出码 75 结束。用 `antty wait <编号>` 等结果，或先做别的任务。
        |`antty wait` 被打断（Ctrl-C、工具超时）不会作废请求，可以再次 wait 同一个编号。
        |- 批准：输出命令结果，退出码是命令自己的
        |- 拒绝或等待超时（$timeoutSec 秒）：退出码 77
        |- 用法错误：退出码 64，不会发出审批请求
        |
        |被拒绝后不要换写法重试：所有调用都经过同一个桥接，换写法不会改变结果。
        |
        |# 设置
        |
        |外观、终端、键盘等普通设置在 `${SettingsStore.ENV_CONFIG_PATH}`（JSON），保存后 App 自动重新读。
        |审批相关的设置（超时、是否允许全局记住）不在这个文件里，只能由用户在 App 的设置界面里改。
        |
        |# 已记住的授权
        |
        |记住的是完整命令，只有一模一样的命令会直接放行。标「[会话 …]」的只对那个会话有效（你所在的会话编号见 `${'$'}ANTTY_SESSION`），标「[全局]」的对所有会话有效。
        |高风险操作（su、卸载、删除等）不能记住，每次都要批准。
        |
        |${grantLines(remembered)}
        |""".trimMargin()

    private fun oldHomeLine(oldHome: String?): String =
        if (oldHome == null) "" else "换成 Debian 之前（Alpine）的主目录保存在 `$oldHome`，里面的东西按需搬出来。\n"

    private fun grantLines(r: ApprovalCenter.Remembered): String {
        val lines = r.global.sorted().map { "- [全局] `$it`" } +
            r.sessions.toSortedMap().flatMap { (session, keys) -> keys.sorted().map { "- [会话 $session] `$it`" } }
        return if (lines.isEmpty()) "（暂无）" else lines.joinToString("\n")
    }
}
