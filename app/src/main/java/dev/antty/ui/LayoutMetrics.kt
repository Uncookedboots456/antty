package dev.antty.ui

import android.app.Activity
import android.os.Build
import android.view.WindowInsets
import kotlin.math.roundToInt

/**
 * 窗口自适应布局的尺寸计算（纯数值逻辑，不依赖视图树，便于 JVM 单测）。
 *
 * 按当前窗口的实时宽高（dp）划分档位，支持旋转、折叠屏展开与分屏拖拽，
 * 避免宽屏过度拉伸（设置页无限宽、网格卡片拉扁、批准卡片横跨全屏）与窄屏/矮屏挤压（5 格卡片挤扁、手机横屏键盘遮没终端）。
 */
data class LayoutMetrics(
    val widthDp: Int,
    val heightDp: Int,
) {
    /** 窗口宽度档位（对齐 Android WindowSizeClass，并细分 360dp 以下极窄分屏）。 */
    enum class WidthClass { NARROW, COMPACT, MEDIUM, EXPANDED }

    val widthClass: WidthClass = when {
        widthDp < 360 -> WidthClass.NARROW
        widthDp < 600 -> WidthClass.COMPACT
        widthDp < 840 -> WidthClass.MEDIUM
        else -> WidthClass.EXPANDED
    }

    /** 矮窗口（手机横屏、上下分屏等）：需要约束键盘与取色器的纵向占用。 */
    val isShort: Boolean get() = heightDp < SHORT_HEIGHT_DP

    // ---------- 设置页（宽屏居中限宽单栏） ----------

    /** 设置页单栏外容器总宽（含左右外边距）：窄屏/手机铺满，平板限宽居中。 */
    val settingsColumnWidthDp: Int get() = widthDp.coerceAtMost(SETTINGS_MAX_WIDTH_DP)

    /** 设置页左右外边距：极窄分屏略收紧，给内容多留 8dp 空间。 */
    val settingsHorizontalPaddingDp: Int get() = if (widthClass == WidthClass.NARROW) 12 else 16

    /** 设置页有效内容宽（扣掉左右外边距）。 */
    val settingsContentWidthDp: Int get() = (settingsColumnWidthDp - settingsHorizontalPaddingDp * 2).coerceAtLeast(200)

    /** 设置行右侧数值的最大宽：跟内容列宽走，不在宽屏上无限拉长，也不在窄屏挤占标题。 */
    val rowValueMaxWidthDp: Int get() = (settingsContentWidthDp * 0.42f).roundToInt().coerceIn(96, 260)

    // ---------- 设置页网格与选项卡比例 ----------

    /** 主题缩略图列数：极窄屏 2 列，手机 3 列，中/宽屏 4 列。 */
    val themeColumns: Int get() = when {
        settingsContentWidthDp < 310 -> 2
        settingsContentWidthDp < 520 -> 3
        else -> 4
    }

    /** 主题缩略图高度：按每格宽度维持约 1.8:1 的比例（夹在 60..84dp），避免平板拉成细长条。 */
    val themeShotHeightDp: Int get() {
        val cols = themeColumns
        val cellW = (settingsContentWidthDp - (cols - 1) * THEME_GRID_GAP_DP) / cols
        return (cellW / 1.8f).roundToInt().coerceIn(60, 84)
    }

    /** 16 色色板水平内边距与格间距。 */
    val ansiPaddingDp: Int get() = if (widthClass == WidthClass.NARROW) 12 else 16
    val ansiGapDp: Int get() = if (settingsContentWidthDp < 320) 4 else 6

    /** 16 色每格高度：贴近正方形（夹在 34..46dp）。 */
    val ansiCellHeightDp: Int get() {
        val innerW = settingsContentWidthDp - ansiPaddingDp * 2
        val cellW = (innerW - 7 * ansiGapDp) / 8
        return cellW.coerceIn(34, 46)
    }

    /** 选项卡片每行列数：5 张光标卡在极窄屏（< 360dp）折成 3+2，其余单排显示。 */
    fun optionCardColumns(count: Int): Int =
        if (count >= 5 && widthClass == WidthClass.NARROW) 3 else count.coerceAtLeast(1)

    /** 选项卡片内预览区高度：按卡宽维持合理比例（夹在 52..72dp），宽屏 3 卡不再过度压扁。 */
    fun optionPreviewHeightDp(count: Int): Int {
        val cols = optionCardColumns(count)
        val cardW = (settingsContentWidthDp - (cols - 1) * OPTION_CARD_GAP_DP) / cols
        val previewW = (cardW - OPTION_CARD_INSET_DP * 2).coerceAtLeast(40)
        return (previewW / 2.2f).roundToInt().coerceIn(52, 72)
    }

    // ---------- 弹窗与取色面板 ----------

    /** 弹窗 / 底部面板最大宽度。 */
    fun sheetWidthDp(docked: Boolean): Int =
        widthDp.coerceAtMost(if (docked) SHEET_BOTTOM_MAX_WIDTH_DP else SHEET_CENTER_MAX_WIDTH_DP)

    /** 取色面板 SV 方块高度：常规屏幕随面板宽度保持协调比例，矮屏（手机横屏）压缩避免顶出屏幕。 */
    val colorPickerSvHeightDp: Int get() {
        if (isShort) return (heightDp * 0.28f).roundToInt().coerceIn(104, 140)
        val innerW = (sheetWidthDp(docked = true) - 32).coerceAtLeast(240)
        return (innerW * 0.44f).roundToInt().coerceIn(168, 224)
    }

    // ---------- 主屏浮层与键盘 ----------

    /** 批准卡片实际宽度（不含左右 12dp 安全边）：宽屏居中限宽 460dp，与对话框体量一致。 */
    val approvalCardWidthDp: Int get() = (widthDp - 24).coerceAtLeast(240).coerceAtMost(APPROVAL_CARD_MAX_WIDTH_DP)

    /** 批准卡片命令区最大高度：矮屏下限制高度防止把操作按钮挤出屏幕。 */
    val approvalCommandMaxHeightDp: Int get() = if (isShort) 76 else 220

    /**
     * 内置键盘的纵向排版参数（宽度始终保持全宽，仅在矮屏/手机横屏按比例压缩行高和间距）。
     * 常规竖屏（高度 >= 600dp）返回原尺寸（scale = 1f），与现有设计完全一致。
     */
    data class KeyboardSpec(
        val scale: Float,
        val rowGapDp: Int,
        val topPadDp: Int,
        val bottomPadDp: Int,
        val textScale: Float,
        val iconScale: Float,
    ) {
        fun rowHeightDp(baseHeightDp: Int): Int =
            if (scale >= 0.999f) baseHeightDp else (baseHeightDp * scale).roundToInt().coerceAtLeast(24)
    }

    /**
     * 又矮又宽（手机横屏）：内置键盘换成横向排满的电脑键盘排法（[AnttyKeyboard.WIDE_ROWS]，5 行），默认只留最下面一行。
     * 上下分屏那种又矮又窄的窗口放不下 14 个键一行，仍用竖屏排法压缩。
     */
    val wideKeyboard: Boolean get() = isShort && widthDp >= 600

    fun keyboardSpec(): KeyboardSpec {
        if (wideKeyboard) {
            // 键高 38dp 起步，只有特别矮的横屏才再收一点（不低于 32dp）
            val target = ((heightDp - MAIN_TOP_BAR_DP) * 0.59f).roundToInt()
            val scale = ((target - WIDE_KEYBOARD_CHROME_DP) / KEYBOARD_WIDE_ROWS_DP.toFloat()).coerceIn(0.84f, 1f)
            return KeyboardSpec(scale = scale, rowGapDp = 3, topPadDp = 4, bottomPadDp = 6, textScale = scale, iconScale = 0.9f * scale)
        }
        if (heightDp >= KEYBOARD_COMPRESS_BELOW_HEIGHT_DP) {
            return KeyboardSpec(scale = 1f, rowGapDp = 6, topPadDp = 4, bottomPadDp = 10, textScale = 1f, iconScale = 1f)
        }
        // 给顶栏（52dp）和终端区留出接近一半的高度，剩余空间分配给 8 行键盘
        val usable = (heightDp - MAIN_TOP_BAR_DP).coerceAtLeast(260)
        val targetH = (usable * 0.54f).roundToInt().coerceAtLeast(212)
        val rowGap = if (targetH < 250) 3 else if (targetH < 310) 4 else 6
        val topPad = if (targetH < 250) 2 else 4
        val bottomPad = if (targetH < 250) 4 else if (targetH < 310) 6 else 10
        val chrome = topPad + bottomPad + rowGap * 7
        val scale = ((targetH - chrome) / KEYBOARD_BASE_ROWS_DP.toFloat()).coerceIn(0.58f, 1f)
        return KeyboardSpec(
            scale = scale,
            rowGapDp = rowGap,
            topPadDp = topPad,
            bottomPadDp = bottomPad,
            textScale = scale.coerceAtLeast(0.82f),
            iconScale = scale.coerceAtLeast(0.76f),
        )
    }

    companion object {
        const val SETTINGS_MAX_WIDTH_DP = 680
        const val SHEET_BOTTOM_MAX_WIDTH_DP = 560
        const val SHEET_CENTER_MAX_WIDTH_DP = 440
        const val APPROVAL_CARD_MAX_WIDTH_DP = 460
        const val SHORT_HEIGHT_DP = 500
        const val KEYBOARD_COMPRESS_BELOW_HEIGHT_DP = 600
        const val MAIN_TOP_BAR_DP = 52
        /** 完整 8 行键盘的基准键高之和（38+38+40+44+44+44+44+38）。 */
        const val KEYBOARD_BASE_ROWS_DP = 330
        /** 横屏排法 5 行的基准键高之和（38 × 5），以及行距和上下边距（3 × 4 + 4 + 6）。 */
        const val KEYBOARD_WIDE_ROWS_DP = 190
        const val WIDE_KEYBOARD_CHROME_DP = 22
        const val THEME_GRID_GAP_DP = 10
        const val OPTION_CARD_GAP_DP = 8
        /** 选项卡片内缩边距（与外圆角 14dp、内预览圆角 8dp 同心：14 - 6 = 8）。 */
        const val OPTION_CARD_INSET_DP = 6

        /** 从 Activity 读取当前窗口的实时可用宽高（dp），扣除系统栏与挖孔，优先使用 WindowMetrics 以正确处理分屏和自由窗口。 */
        fun from(activity: Activity, viewWidthPx: Int = 0, viewHeightPx: Int = 0): LayoutMetrics {
            val dm = activity.resources.displayMetrics
            val density = dm.density.coerceAtLeast(1f)
            val (wPx, hPx) = if (viewWidthPx > 0 && viewHeightPx > 0) {
                viewWidthPx to viewHeightPx
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val wm = activity.windowManager.currentWindowMetrics
                val b = wm.bounds
                val ins = wm.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                (b.width() - ins.left - ins.right) to (b.height() - ins.top - ins.bottom)
            } else {
                dm.widthPixels to dm.heightPixels
            }
            return LayoutMetrics(
                widthDp = (wPx / density).roundToInt().coerceAtLeast(1),
                heightDp = (hPx / density).roundToInt().coerceAtLeast(1),
            )
        }
    }
}
