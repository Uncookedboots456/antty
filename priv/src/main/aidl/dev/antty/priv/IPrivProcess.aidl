package dev.antty.priv;

/** helper 起的一个命令。 */
interface IPrivProcess {
    int pid();

    /** 给命令的进程组和命令本身发信号，返回 0 或 errno（ESRCH：已经退出）。 */
    int signal(int sig);
}
