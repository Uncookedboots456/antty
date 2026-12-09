package dev.antty.engine

/**
 * 新终端引擎（Rust + libghostty-vt）的 JNI 入口，库是 libantty_engine.so（native/crates/antty-android）。
 * 阶段 0 只有冒烟测试用的两个函数；经典引擎（Termux）仍是默认，界面还没有用到这里。
 */
object NativeEngine {
    init {
        System.loadLibrary("antty_engine")
    }

    /** 引擎和 libghostty-vt 的版本 */
    external fun version(): String

    /** 把 [input] 当作程序输出喂给 80x24 的终端，返回屏幕上的纯文本 */
    external fun smoke(input: String): String
}
