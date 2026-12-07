package com.termux.view

import android.graphics.Typeface

/**
 * antty 加的（不是 Termux 的代码）：读 [TerminalRenderer] 的包内字段。
 * 自绘光标（dev.antty.ui.TerminalCursor）要和 Termux 画的字逐像素对齐，字宽、行高、字体都得和渲染器一致，
 * 而这些字段只在 com.termux.view 包里可见，所以这个文件放在同名包里。对应 terminal-view v0.118.1。
 */
object AnttyRendererAccess {
    fun fontWidth(r: TerminalRenderer): Float = r.mFontWidth
    fun lineSpacing(r: TerminalRenderer): Int = r.mFontLineSpacing
    /** 第一行文字上方的偏移（行距 + ascent），渲染器按它排每一行。 */
    fun lineSpacingAndAscent(r: TerminalRenderer): Int = r.mFontLineSpacingAndAscent
    fun textSize(r: TerminalRenderer): Int = r.mTextSize
    fun typeface(r: TerminalRenderer): Typeface = r.mTypeface
}
