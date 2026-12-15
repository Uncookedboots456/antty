package dev.antty.priv;

/** 命令退出时由 helper 调用（单向，不阻塞 helper）。 */
oneway interface IExitCallback {
    void exited(int code);
}
