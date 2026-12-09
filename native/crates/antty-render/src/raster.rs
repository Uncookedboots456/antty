//! 字形光栅化的接口。渲染器只管图集和画，字体选择、回退、光栅化交给平台：
//! Android 上用 Paint（系统字体回退链、COLRv1 彩色 emoji、用户导入的字体），桌面沙盒用 swash（只供预览）。

/// 格子尺寸（物理像素）。所有字形按这个格子排。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CellMetrics {
    pub width: u32,
    pub height: u32,
    /// 基线离格子顶部的距离
    pub baseline: u32,
    /// 下划线顶边离格子顶部的距离
    pub underline_top: u32,
    /// 线宽（下划线、删除线、竖线光标）
    pub stroke: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub struct FontStyle {
    pub bold: bool,
    pub italic: bool,
}

pub enum GlyphPixels {
    /// 灰度覆盖率，一个像素一字节
    Alpha(Vec<u8>),
    /// 彩色（emoji），RGBA，已预乘 alpha
    Rgba(Vec<u8>),
}

pub struct RasterGlyph {
    pub width: u32,
    pub height: u32,
    /// 位图左边离格子左边的距离（可以为负）
    pub left: i32,
    /// 位图顶边在基线上方的距离（基线往上为正）
    pub top: i32,
    pub pixels: GlyphPixels,
}

pub trait Rasterizer {
    fn metrics(&self) -> CellMetrics;

    /// 光栅化一格里的字素（可能是多个码点，如带变体选择符的 emoji）。
    /// `cells` 是它占的格数（宽字符为 2），字形应在这么宽的范围里排好（居中、必要时缩小）。
    /// 空白字形返回 None。
    fn rasterize(&mut self, text: &str, style: FontStyle, cells: u8) -> Option<RasterGlyph>;
}
