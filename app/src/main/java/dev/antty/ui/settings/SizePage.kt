package dev.antty.ui.settings

import android.widget.LinearLayout
import dev.antty.R
import dev.antty.settings.Settings
import dev.antty.ui.SizePicker
import dev.antty.ui.dp

/** 「大小与缩放」：终端默认多大、管不管已打开的会话，双指捏合和单指拖动各做什么。 */
internal fun SettingsActivity.buildSize(body: LinearLayout) {
    val t = store.settings.value.terminal
    val shared = t.sizeScope == Settings.SizeScope.ALL
    fun edit(change: (Settings.Terminal) -> Settings.Terminal) = updateSettings { it.copy(terminal = change(it.terminal)) }

    section(body, getString(R.string.size_title))
    body.addView(SizePicker(this, t.gridSize, screen = null, columns = if (resources.configuration.screenWidthDp >= 600) 5 else 3,
        apply = getString(R.string.common_apply)) { size -> edit { it.copy(size = size?.toString() ?: Settings.SIZE_AUTO) } }, lp())
    group(body, top = 12).let { g ->
        addRow(g, toggleRow(getString(R.string.size_all), null, shared) { on ->
            edit { it.copy(sizeScope = if (on) Settings.SizeScope.ALL else Settings.SizeScope.SESSION) }
        })
    }
    if (!shared) note(body, getString(R.string.size_note_new))
    note(body, getString(R.string.size_note_fixed), top = if (shared) 8 else 4)
    if (t.engine == Settings.Engine.CLASSIC) note(body, getString(R.string.size_note_engine), top = 4)

    section(body, getString(R.string.size_section_fullscreen))
    // 滑到最左边是关
    val off = Settings.FULLSCREEN_COLS_MIN - 1
    group(body).let { g ->
        addRow(g, sliderRow(getString(R.string.size_min_cols), "fullscreenCols", off, Settings.FULLSCREEN_COLS_MAX, maxOf(t.fullscreenCols, off),
            { if (it == off) getString(R.string.size_min_cols_off) else "$it" }) { p -> edit { it.copy(fullscreenCols = if (p == off) 0 else p) } })
    }
    note(body, getString(R.string.size_note_min_cols))

    section(body, getString(R.string.size_section_gestures))
    group(body).let { g ->
        val pinches = listOf(
            Triple(Settings.Pinch.FONT, R.string.size_pinch_font, R.string.size_pinch_font),
            Triple(Settings.Pinch.ZOOM_FIXED, R.string.size_pinch_fixed, R.string.size_pinch_fixed_full),
            Triple(Settings.Pinch.ZOOM, R.string.size_pinch_zoom, R.string.size_pinch_zoom),
        )
        val at = pinches.indexOfFirst { it.first == t.pinch }
        addRow(g, row(getString(R.string.size_pinch), value = getString(pinches[at].second), key = "row:size_pinch") {
            choose(getString(R.string.size_pinch), null, pinches.map { getString(it.third) }, at) { i -> edit { it.copy(pinch = pinches[i].first) } }
        })
        val drags = listOf(
            Triple(Settings.ZoomDrag.PAN, R.string.size_drag_pan, R.string.size_drag_pan_full),
            Triple(Settings.ZoomDrag.SCROLL, R.string.size_drag_scroll, R.string.size_drag_scroll_full),
        )
        val now = drags.indexOfFirst { it.first == t.zoomDrag }
        addRow(g, row(getString(R.string.size_drag), value = getString(drags[now].second), key = "row:size_drag") {
            choose(getString(R.string.size_drag), null, drags.map { getString(it.third) }, now) { i -> edit { it.copy(zoomDrag = drags[i].first) } }
        })
    }
}
