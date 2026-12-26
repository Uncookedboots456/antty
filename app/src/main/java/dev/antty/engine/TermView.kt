package dev.antty.engine

import dev.antty.settings.GridSize

/** 一个会话的终端大小和画面，存在会话上：切标签、换主题重建界面后还在。只在界面线程上读写。 */
class TermView(size: GridSize? = null) {
    /** 固定的大小，null 跟随屏幕。设置里选了「所有会话」时由 SessionManager.syncSizes 按设置写进来 */
    var size: GridSize? = size
        set(v) {
            if (field == v) return
            field = v
            cellPx = null
        }

    /** 固定大小时告诉程序的格子像素（宽、高） */
    var cellPx: Pair<Int, Int>? = null
    /** 放大开着 */
    var zoomed = false
    /** 放大后一格多宽（像素），0 是原来大小 */
    var cellW = 0
    /** 打字后画面跟着光标走，手动移动画面后不跟，直到下次打字 */
    var following = true
    /** 画布左上角在内容区里的位置 */
    var x = 0f
    var y = 0f
}
