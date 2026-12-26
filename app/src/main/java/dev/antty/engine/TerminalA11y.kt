package dev.antty.engine

import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import dev.antty.R

/**
 * 新引擎终端的读屏（TalkBack）支持：SurfaceView 自己没有文字，这里给视口的每一行建一个虚拟节点。
 *
 * - 节点的文字是这一行（宽字符只算一次、去掉行尾空白），位置是这一行在屏幕上的格子范围，空行不建节点；
 * - 触摸浏览（手指在屏幕上移动）按手指所在的行聚焦，左右滑动按行走；
 * - 终端有新输出、滚动、换会话时标脏，最多每 [REFRESH_MS] 读一次文字，变了才通知读屏刷新（不自动念新输出，
 *   Agent 刷屏时会念个不停；要听最新内容就把焦点移到那一行）。
 *
 * 只在界面线程上用；[contentChanged] 可以从任何线程调。
 */
internal class TerminalA11y(private val host: EngineView, private val session: () -> Long) : AccessibilityNodeProvider() {
    private val am = host.context.getSystemService(AccessibilityManager::class.java)
    private var lines: List<String> = emptyList()
    @Volatile private var dirty = true
    private var scheduled = false
    private var focused = NONE
    private var hovered = NONE

    private val refresh = Runnable {
        scheduled = false
        if (load()) {
            sendHostEvent()
            if (focused != NONE) sendRowEvent(focused, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT)
        }
    }

    /** 读屏开着没有（任何线程） */
    val enabled: Boolean get() = am?.isEnabled == true

    /** 终端内容可能变了（任何线程）：读屏开着时排一次刷新 */
    fun contentChanged() {
        dirty = true
        if (!enabled) return
        host.post {
            if (!scheduled) {
                scheduled = true
                host.postDelayed(refresh, REFRESH_MS)
            }
        }
    }

    /** 重新读视口文字，变了返回 true */
    private fun load(): Boolean {
        if (!dirty) return false
        dirty = false
        val h = session()
        val next = if (h != 0L) NativeEngine.sessionViewportLines(h)?.split('\n') ?: emptyList() else emptyList()
        if (next == lines) return false
        lines = next
        if (focused !in lines.indices || lines[focused].isBlank()) focused = NONE
        if (hovered !in lines.indices) hovered = NONE
        return true
    }

    private fun rowVisible(i: Int) = i in lines.indices && lines[i].isNotBlank()

    @Suppress("DEPRECATION")
    override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
        if (virtualViewId == View.NO_ID) {
            load()
            val info = AccessibilityNodeInfo.obtain(host)
            host.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.view.View"
            info.contentDescription = host.context.getString(R.string.main_a11y_terminal)
            lines.indices.filter(::rowVisible).forEach { info.addChild(host, it) }
            return info
        }
        if (!rowVisible(virtualViewId)) return null
        val info = AccessibilityNodeInfo.obtain(host, virtualViewId)
        info.packageName = host.context.packageName
        info.className = "android.widget.TextView"
        info.setSource(host, virtualViewId)
        info.setParent(host)
        info.text = lines[virtualViewId]
        val r = rowRect(virtualViewId)
        info.setBoundsInParent(r)
        val loc = IntArray(2)
        host.getLocationOnScreen(loc)
        r.offset(loc[0], loc[1])
        info.setBoundsInScreen(r)
        info.isVisibleToUser = true
        info.isEnabled = true
        if (focused == virtualViewId) {
            info.isAccessibilityFocused = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS)
        } else {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
        }
        // 双击一行：和点终端一样（聚焦、弹键盘）
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        return info
    }

    override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
        if (virtualViewId == View.NO_ID) return host.performAccessibilityAction(action, arguments)
        if (!rowVisible(virtualViewId)) return false
        return when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                if (focused != virtualViewId) {
                    val old = focused
                    focused = virtualViewId
                    host.revealRow(virtualViewId)
                    if (old != NONE) sendRowEvent(old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                    sendRowEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                }
                true
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                if (focused == virtualViewId) {
                    focused = NONE
                    sendRowEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                }
                true
            }
            AccessibilityNodeInfo.ACTION_CLICK -> host.performClick()
            else -> false
        }
    }

    override fun findFocus(focus: Int): AccessibilityNodeInfo? =
        if (focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY && focused != NONE) createAccessibilityNodeInfo(focused) else null

    /** 触摸浏览：手指所在的行收到 hover 事件，读屏就聚焦它。不在任何一行上时交还给视图自己。 */
    fun onHover(e: MotionEvent): Boolean {
        if (am?.isTouchExplorationEnabled != true) return false
        if (dirty) load()
        val row = when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> rowAt(e.y)
            MotionEvent.ACTION_HOVER_EXIT -> NONE
            else -> return false
        }
        if (row != hovered) {
            val old = hovered
            hovered = row
            if (row != NONE) sendRowEvent(row, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
            if (old != NONE) sendRowEvent(old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
        }
        return row != NONE || e.actionMasked == MotionEvent.ACTION_HOVER_EXIT
    }

    private fun rowAt(y: Float): Int {
        val top = host.contentY + host.originY
        val i = ((y - top) / host.stepY.coerceAtLeast(1f)).toInt()
        return if (y >= top && rowVisible(i)) i else NONE
    }

    private fun rowRect(i: Int): Rect {
        val pad = host.paddingPx
        val h = host.contentH
        val step = host.stepY.toInt()
        // 画面移动后在屏幕外的行停在最近的边上，念到它时画面会移过去
        val top = (host.originY + i * host.stepY).toInt().coerceIn(0, (h - step).coerceAtLeast(0))
        return Rect(pad, top, (host.contentW - pad).coerceAtLeast(pad), (top + step).coerceAtMost(h))
            .apply { offset(host.contentX, host.contentY) }
    }

    @Suppress("DEPRECATION")
    private fun sendRowEvent(row: Int, type: Int, changeTypes: Int = 0) {
        if (!enabled) return
        val e = AccessibilityEvent.obtain(type)
        e.packageName = host.context.packageName
        e.className = "android.widget.TextView"
        e.setSource(host, row)
        lines.getOrNull(row)?.let { e.text.add(it) }
        if (changeTypes != 0) e.contentChangeTypes = changeTypes
        host.parent?.requestSendAccessibilityEvent(host, e)
    }

    @Suppress("DEPRECATION")
    private fun sendHostEvent() {
        if (!enabled) return
        val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        e.packageName = host.context.packageName
        e.setSource(host)
        e.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        host.parent?.requestSendAccessibilityEvent(host, e)
    }

    companion object {
        private const val NONE = Int.MIN_VALUE
        /** 刷新读屏内容的最短间隔 */
        private const val REFRESH_MS = 250L
    }
}
