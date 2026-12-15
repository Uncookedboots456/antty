// 特权 helper 的约定（architecture.md 2.4）：特权来源（root、Shizuku……）在目标身份下起一个进程，
// 进程里跑 dev.antty.priv.PrivHelper，App 经这个接口让它执行命令。新来源只要能起这个进程就行，审批、门面、协议都不动。
package dev.antty.priv;

import dev.antty.priv.IExitCallback;
import dev.antty.priv.IPrivProcess;

interface IPrivHelper {
    /** helper 进程的 uid：0（root）或 2000（shell）。 */
    int uid();

    /**
     * 起一个命令：argv[0] 是绝对路径，直接 exec，不经 shell（要 shell 的由调用方包成 ["/system/bin/sh", "-c", 命令]）。
     * 0 / 1 / 2 就是传进来的三个 fd（环境里的调用方经 SCM_RIGHTS 交给 App 的那三个）。
     * asShell 为 true 时降到 shell 身份（uid / gid 2000 + adb shell 的附加组）再 exec；helper 本来就是 shell 时不变。
     * 命令退出时 onExit 收到退出码（被信号杀死是 128 + 信号）；onExit 的 binder 死掉（App 没了）时 helper 结束整个进程组。
     * 起不来返回 null，errno[0] 是原因（ENOENT：没有这个程序；EPERM：降权失败）。只接受 App 主进程的调用。
     */
    IPrivProcess exec(in String[] argv, boolean asShell,
                      in ParcelFileDescriptor stdin, in ParcelFileDescriptor stdout, in ParcelFileDescriptor stderr,
                      IExitCallback onExit, out int[] errno);
}
