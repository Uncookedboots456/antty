package dev.antty.bridge

import dev.antty.sandbox.RootPath
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * `adb pull` 没人来领的临时文件（`.<名>.antty-pull-<pid>`）。
 *
 * antty 在发请求前建好临时文件，把 fd 交给 App。Agent 拿到 75 就走了、之后一直没 `antty wait`，
 * 请求被拒绝或超时后就没人删它（批准之前 App 什么也没写，是个空文件）。App 丢掉替它留着的 fd 时
 * （过期、会话关掉）顺手删掉。只删看得准的：环境根里解析（不顺着环境里的链接出去）、名字对得上、
 * 是普通文件、还是空的、和 App 手里的 fd 是同一个文件（[sameFile]）。
 */
object PullTemp {
    private val NAME = Regex("""^\..+\.antty-pull-\d+$""")

    /**
     * 删环境 [root] 里的临时文件 [temp]（环境里的绝对路径）。[sameFile] 核对宿主路径和 App 手里的 fd 是不是同一个文件
     * （Android 上比 inode；不知道时返回 true）。删了返回 true。
     */
    fun remove(root: Path, temp: String, sameFile: (Path) -> Boolean): Boolean = runCatching {
        if (!temp.startsWith("/")) return false
        val host = RootPath.resolve(root, temp, followLast = false)
        if (!NAME.matches(host.fileName?.toString() ?: return false)) return false
        val a = Files.readAttributes(host, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!a.isRegularFile || a.size() != 0L || !sameFile(host)) return false
        Files.delete(host)
        true
    }.getOrDefault(false)
}
