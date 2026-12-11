//! antty 新终端引擎的渲染器：每帧从 [`antty_term::RenderState`] 读快照，用三次实例化绘制画出来：
//! 背景色块（含下划线、删除线）→ 光标（四顶点弹簧，SDF 抗锯齿）→ 字形（图集采样，块光标盖住的部分反色）。
//!
//! 平台无关：调用方给一个已经 current 的 glow 上下文和一个 [`Rasterizer`]。Android 和桌面沙盒共用这份代码。

pub mod atlas;
pub mod cursor;
pub mod raster;
mod shaders;

use std::time::Duration;

use antty_term::{CursorShape, RenderState, Rgb, Wide};
use glow::HasContext;

use atlas::{Atlas, GlyphKey};
use cursor::{CursorSpring, Rect, SpringParams};
pub use raster::{CellMetrics, FontStyle, GlyphPixels, RasterGlyph, Rasterizer};
pub use shaders::GlFlavor;

/// 用户的光标设置（「自动」跟程序的 DECSCUSR 走）
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CursorStyle {
    Auto,
    Block,
    Soft,
    Bar,
    Underline,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RenderOptions {
    /// 网格四周留的边距（物理像素）
    pub padding: u32,
    pub cursor_style: CursorStyle,
    /// 光标动画；关掉时光标直接跳到位
    pub cursor_animation: bool,
    pub spring: SpringParams,
    /// 选区高亮色（默认 Miku 强调色，半透明叠在背景之上、文字之下）
    pub selection_color: Rgb,
    pub selection_alpha: f32,
}

impl Default for RenderOptions {
    fn default() -> Self {
        Self {
            padding: 8,
            cursor_style: CursorStyle::Auto,
            cursor_animation: true,
            spring: SpringParams::default(),
            selection_color: Rgb::hex(0x39C5BB),
            selection_alpha: 0.35,
        }
    }
}

/// 一帧画完的结果
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameInfo {
    /// 还有动画在走，调用方应该接着请求下一帧
    pub animating: bool,
}

const RECT_FLOATS: usize = 8;
const GLYPH_FLOATS: usize = 13;

struct Programs {
    rect: glow::Program,
    glyph: glow::Program,
    cursor: glow::Program,
}

pub struct Renderer {
    gl: glow::Context,
    raster: Box<dyn Rasterizer>,
    metrics: CellMetrics,
    progs: Programs,
    vao: glow::VertexArray,
    rect_vbo: glow::Buffer,
    glyph_vbo: glow::Buffer,
    atlas: Atlas,
    spring: CursorSpring,
    options: RenderOptions,
    width: u32,
    height: u32,
    focused: bool,
    rects: Vec<f32>,
    selections: Vec<f32>,
    lines: Vec<f32>,
    glyphs: Vec<f32>,
}

fn premul(c: Rgb, a: f32) -> [f32; 4] {
    [
        c.r as f32 / 255.0 * a,
        c.g as f32 / 255.0 * a,
        c.b as f32 / 255.0 * a,
        a,
    ]
}

impl Renderer {
    /// `gl` 必须在当前线程上 current，之后每次调用也一样
    pub fn new(
        gl: glow::Context,
        flavor: GlFlavor,
        raster: Box<dyn Rasterizer>,
        options: RenderOptions,
    ) -> Result<Self, String> {
        let progs = Programs {
            rect: shaders::program(&gl, flavor, shaders::RECT_VS, shaders::RECT_FS, false)?,
            glyph: shaders::program(&gl, flavor, shaders::GLYPH_VS, shaders::GLYPH_FS, true)?,
            cursor: shaders::program(&gl, flavor, shaders::CURSOR_VS, shaders::CURSOR_FS, true)?,
        };
        // SAFETY: GL 上下文在当前线程上
        let (vao, rect_vbo, glyph_vbo) = unsafe {
            (
                gl.create_vertex_array()?,
                gl.create_buffer()?,
                gl.create_buffer()?,
            )
        };
        let atlas = Atlas::new(&gl)?;
        let metrics = raster.metrics();
        Ok(Self {
            gl,
            raster,
            metrics,
            progs,
            vao,
            rect_vbo,
            glyph_vbo,
            atlas,
            spring: CursorSpring::new(options.spring),
            options,
            width: 1,
            height: 1,
            focused: true,
            rects: Vec::new(),
            selections: Vec::new(),
            lines: Vec::new(),
            glyphs: Vec::new(),
        })
    }

    pub fn metrics(&self) -> CellMetrics {
        self.metrics
    }

    pub fn options(&self) -> RenderOptions {
        self.options
    }

    pub fn set_options(&mut self, options: RenderOptions) {
        self.options = options;
        self.spring.params = options.spring;
    }

    /// 换了光栅器（字体、字号）：清空图集，格子尺寸可能变了，调用方要重新算行列
    pub fn set_rasterizer(&mut self, raster: Box<dyn Rasterizer>) {
        self.raster = raster;
        self.metrics = self.raster.metrics();
        self.atlas.clear(&self.gl);
        self.spring = CursorSpring::new(self.options.spring);
    }

    /// 绘图表面的大小（物理像素）
    pub fn resize(&mut self, width: u32, height: u32) {
        self.width = width.max(1);
        self.height = height.max(1);
    }

    pub fn set_focused(&mut self, focused: bool) {
        self.focused = focused;
    }

    /// 当前表面能放下的（列, 行）
    pub fn grid_size(&self) -> (u16, u16) {
        let pad = self.options.padding * 2;
        let cols = self.width.saturating_sub(pad) / self.metrics.width.max(1);
        let rows = self.height.saturating_sub(pad) / self.metrics.height.max(1);
        (
            cols.clamp(1, u16::MAX as u32) as u16,
            rows.clamp(1, u16::MAX as u32) as u16,
        )
    }

    /// 画一帧。`dt` 是离上一帧的时间（推进动画用）。
    pub fn frame(&mut self, rs: &mut RenderState, dt: Duration) -> Result<FrameInfo, String> {
        let err = |e: antty_term::Error| e.to_string();
        let (bg, fg, cursor_color, _) = rs.colors().map_err(err)?;
        let cursor = rs.cursor().map_err(err)?;

        // 图集满了会清空重来，这时整帧重建一次
        let mut cursor_wide = false;
        for _ in 0..2 {
            self.atlas.reset = false;
            cursor_wide = self.build(rs, bg, fg, cursor.pos)?;
            if !self.atlas.reset {
                break;
            }
        }

        // ---- 光标目标 ----
        let m = self.metrics;
        let pad = self.options.padding as f32;
        let (cw, ch) = (m.width as f32, m.height as f32);
        let soft = self.options.cursor_style == CursorStyle::Soft;
        let shape = match self.options.cursor_style {
            CursorStyle::Auto => cursor.shape,
            CursorStyle::Block | CursorStyle::Soft => CursorShape::Block,
            CursorStyle::Bar => CursorShape::Bar,
            CursorStyle::Underline => CursorShape::Underline,
        };
        let show_cursor = cursor.visible && cursor.pos.is_some();
        if let Some((cx, cy)) = cursor.pos {
            let cells = if cursor_wide { 2.0 } else { 1.0 };
            let x = pad + cx as f32 * cw;
            let y = pad + cy as f32 * ch;
            let stroke = m.stroke.max(1) as f32;
            let rect = match shape {
                CursorShape::Bar => Rect {
                    x,
                    y,
                    w: (stroke * 2.0).max((cw * 0.12).round()),
                    h: ch,
                },
                CursorShape::Underline => {
                    let h = (stroke * 2.0).max((ch * 0.08).round());
                    Rect {
                        x,
                        y: y + ch - h,
                        w: cw * cells,
                        h,
                    }
                }
                _ => Rect {
                    x,
                    y,
                    w: cw * cells,
                    h: ch,
                },
            };
            self.spring.set_target(rect, ch);
            if !self.options.cursor_animation {
                self.spring.snap();
            }
        }
        let animating = self.spring.step(dt.as_secs_f32().min(0.1));
        let corners = self.spring.corners();
        let filled_block = show_cursor && self.focused && !soft && matches!(shape, CursorShape::Block);
        let hollow = !self.focused || matches!(shape, CursorShape::BlockHollow);
        let cursor_rgb = cursor_color.unwrap_or(fg);

        // ---- 画 ----
        let gl = &self.gl;
        let (w, h) = (self.width as f32, self.height as f32);
        // SAFETY: GL 上下文在当前线程上；缓冲和程序都是我们建的
        unsafe {
            gl.viewport(0, 0, self.width as i32, self.height as i32);
            gl.disable(glow::DEPTH_TEST);
            gl.disable(glow::SCISSOR_TEST);
            gl.enable(glow::BLEND);
            gl.blend_func(glow::ONE, glow::ONE_MINUS_SRC_ALPHA);
            gl.clear_color(
                bg.r as f32 / 255.0,
                bg.g as f32 / 255.0,
                bg.b as f32 / 255.0,
                1.0,
            );
            gl.clear(glow::COLOR_BUFFER_BIT);
            gl.bind_vertex_array(Some(self.vao));

            // 1. 背景色块与选区高亮
            draw_rects(gl, self.progs.rect, self.rect_vbo, &self.rects, w, h);
            draw_rects(gl, self.progs.rect, self.rect_vbo, &self.selections, w, h);

            // 2. 光标（字之前画，块光标下的字在字形着色器里反色）
            let corner_data: Vec<f32> = corners.iter().flat_map(|c| [c.x, c.y]).collect();
            if show_cursor {
                let (minx, maxx) = corners
                    .iter()
                    .fold((f32::MAX, f32::MIN), |(a, b), c| (a.min(c.x), b.max(c.x)));
                let (miny, maxy) = corners
                    .iter()
                    .fold((f32::MAX, f32::MIN), |(a, b), c| (a.min(c.y), b.max(c.y)));
                let p = self.progs.cursor;
                gl.use_program(Some(p));
                gl.uniform_2_f32(gl.get_uniform_location(p, "u_viewport").as_ref(), w, h);
                gl.uniform_2_f32(gl.get_uniform_location(p, "u_viewport_fs").as_ref(), w, h);
                gl.uniform_2_f32_slice(
                    gl.get_uniform_location(p, "u_corners").as_ref(),
                    &corner_data,
                );
                gl.uniform_4_f32(
                    gl.get_uniform_location(p, "u_bounds").as_ref(),
                    minx - 2.0,
                    miny - 2.0,
                    maxx - minx + 4.0,
                    maxy - miny + 4.0,
                );
                if soft && self.focused {
                    // 柔和块：半透明底 + 细描边，块里的字不反色
                    let fill = premul(cursor_rgb, 0.30);
                    gl.uniform_4_f32(
                        gl.get_uniform_location(p, "u_color").as_ref(),
                        fill[0],
                        fill[1],
                        fill[2],
                        fill[3],
                    );
                    gl.uniform_1_f32(gl.get_uniform_location(p, "u_hollow").as_ref(), 0.0);
                    gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);

                    let edge = premul(cursor_rgb, 0.85);
                    gl.uniform_4_f32(
                        gl.get_uniform_location(p, "u_color").as_ref(),
                        edge[0],
                        edge[1],
                        edge[2],
                        edge[3],
                    );
                    gl.uniform_1_f32(
                        gl.get_uniform_location(p, "u_hollow").as_ref(),
                        m.stroke.max(1) as f32,
                    );
                    gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
                } else {
                    let c = premul(cursor_rgb, 1.0);
                    gl.uniform_4_f32(
                        gl.get_uniform_location(p, "u_color").as_ref(),
                        c[0],
                        c[1],
                        c[2],
                        c[3],
                    );
                    let hollow_w = if hollow { m.stroke.max(1) as f32 } else { 0.0 };
                    gl.uniform_1_f32(gl.get_uniform_location(p, "u_hollow").as_ref(), hollow_w);
                    gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
                }
            }

            // 3. 字形
            if !self.glyphs.is_empty() {
                let p = self.progs.glyph;
                gl.use_program(Some(p));
                gl.uniform_2_f32(gl.get_uniform_location(p, "u_viewport").as_ref(), w, h);
                gl.uniform_2_f32(gl.get_uniform_location(p, "u_viewport_fs").as_ref(), w, h);
                gl.uniform_2_f32_slice(
                    gl.get_uniform_location(p, "u_corners").as_ref(),
                    &corner_data,
                );
                let t = premul(bg, 1.0);
                gl.uniform_4_f32(
                    gl.get_uniform_location(p, "u_cursor_text").as_ref(),
                    t[0],
                    t[1],
                    t[2],
                    t[3],
                );
                gl.uniform_1_f32(
                    gl.get_uniform_location(p, "u_invert").as_ref(),
                    if filled_block { 1.0 } else { 0.0 },
                );
                gl.active_texture(glow::TEXTURE0);
                gl.bind_texture(glow::TEXTURE_2D, Some(self.atlas.texture));
                gl.uniform_1_i32(gl.get_uniform_location(p, "u_atlas").as_ref(), 0);
                gl.bind_buffer(glow::ARRAY_BUFFER, Some(self.glyph_vbo));
                gl.buffer_data_u8_slice(
                    glow::ARRAY_BUFFER,
                    as_bytes(&self.glyphs),
                    glow::STREAM_DRAW,
                );
                let stride = (GLYPH_FLOATS * 4) as i32;
                for (loc, size, off) in [(0u32, 4, 0), (1, 4, 4), (2, 4, 8), (3, 1, 12)] {
                    gl.enable_vertex_attrib_array(loc);
                    gl.vertex_attrib_pointer_f32(loc, size, glow::FLOAT, false, stride, off * 4);
                    gl.vertex_attrib_divisor(loc, 1);
                }
                gl.draw_arrays_instanced(
                    glow::TRIANGLE_STRIP,
                    0,
                    4,
                    (self.glyphs.len() / GLYPH_FLOATS) as i32,
                );
                for loc in 0..4 {
                    gl.disable_vertex_attrib_array(loc);
                }
            }

            // 4. 下划线、删除线（字之上）
            draw_rects(gl, self.progs.rect, self.rect_vbo, &self.lines, w, h);

            gl.bind_vertex_array(None);
        }
        rs.clean().map_err(err)?;
        Ok(FrameInfo { animating })
    }

    /// 从快照构建背景色块、装饰线、字形三组实例。返回光标所在格是不是宽字符。
    fn build(
        &mut self,
        rs: &mut RenderState,
        bg: Rgb,
        fg: Rgb,
        cursor_pos: Option<(u16, u16)>,
    ) -> Result<bool, String> {
        self.rects.clear();
        self.selections.clear();
        self.lines.clear();
        self.glyphs.clear();
        let m = self.metrics;
        let pad = self.options.padding as f32;
        let (cw, ch) = (m.width as f32, m.height as f32);
        let atlas_size = self.atlas.size as f32;
        let mut cursor_wide = false;
        // 同一行相邻、同色的背景合成一个色块：(行, 起始列, 结束列, 颜色)
        let mut run: Option<(u16, u16, u16, Rgb)> = None;
        let mut sel_run: Option<(u16, u16, u16)> = None;
        let sel_color = premul(self.options.selection_color, self.options.selection_alpha);
        let rects = &mut self.rects;
        let selections = &mut self.selections;
        let flush = |rects: &mut Vec<f32>, run: Option<(u16, u16, u16, Rgb)>| {
            if let Some((row, c0, c1, color)) = run {
                let c = premul(color, 1.0);
                rects.extend_from_slice(&[
                    pad + c0 as f32 * cw,
                    pad + row as f32 * ch,
                    (c1 - c0) as f32 * cw,
                    ch,
                ]);
                rects.extend_from_slice(&c);
            }
        };
        let flush_sel = |selections: &mut Vec<f32>, sr: Option<(u16, u16, u16)>| {
            if let Some((row, c0, c1)) = sr {
                selections.extend_from_slice(&[
                    pad + c0 as f32 * cw,
                    pad + row as f32 * ch,
                    (c1 - c0) as f32 * cw,
                    ch,
                ]);
                selections.extend_from_slice(&sel_color);
            }
        };
        let gl = &self.gl;
        let atlas = &mut self.atlas;
        let raster = self.raster.as_mut();
        let lines = &mut self.lines;
        let glyphs = &mut self.glyphs;

        rs.for_each_cell(|row, cell| {
            if cursor_pos == Some((cell.col, row)) {
                cursor_wide = cell.wide == Wide::Wide;
            }
            let (mut cfg, mut cbg) = (cell.fg.unwrap_or(fg), cell.bg);
            if cell.inverse() {
                let new_bg = cfg;
                cfg = cbg.unwrap_or(bg);
                cbg = Some(new_bg);
            }
            if cell.invisible() {
                cfg = cbg.unwrap_or(bg);
            }
            let alpha = if cell.faint() { 0.55 } else { 1.0 };
            let cells: u16 = if cell.wide == Wide::Wide { 2 } else { 1 };

            // 背景
            match (cbg, &mut run) {
                (Some(c), Some((r, _, end, rc))) if *r == row && *end == cell.col && *rc == c => {
                    *end = cell.col + 1
                }
                (Some(c), _) => {
                    flush(rects, run.take());
                    run = Some((row, cell.col, cell.col + 1, c));
                }
                (None, _) => flush(rects, run.take()),
            }

            // 选区高亮（每行相邻选中的格合为一个色块）
            if cell.selected {
                match &mut sel_run {
                    Some((r, _, end)) if *r == row && *end == cell.col => *end = cell.col + 1,
                    _ => {
                        flush_sel(selections, sel_run.take());
                        sel_run = Some((row, cell.col, cell.col + 1));
                    }
                }
            } else {
                flush_sel(selections, sel_run.take());
            }

            if matches!(cell.wide, Wide::SpacerTail | Wide::SpacerHead) {
                return;
            }
            let x0 = pad + cell.col as f32 * cw;
            let y0 = pad + row as f32 * ch;
            let color = premul(cfg, alpha);

            // 装饰线
            let stroke = m.stroke.max(1) as f32;
            if cell.underline() != 0 {
                lines.extend_from_slice(&[
                    x0,
                    y0 + m.underline_top as f32,
                    cw * cells as f32,
                    stroke,
                ]);
                lines.extend_from_slice(&color);
            }
            if cell.strikethrough() {
                lines.extend_from_slice(&[x0, y0 + (ch * 0.5).round(), cw * cells as f32, stroke]);
                lines.extend_from_slice(&color);
            }

            // 字形
            if cell.codepoints.is_empty() || cell.codepoints == [' ' as u32] {
                return;
            }
            let key = GlyphKey {
                text: cell.text(),
                style: FontStyle {
                    bold: cell.bold(),
                    italic: cell.italic(),
                },
                cells: cells as u8,
            };
            if let Some(g) = atlas.get(gl, raster, &key) {
                let gx = x0 + g.left as f32;
                let gy = y0 + m.baseline as f32 - g.top as f32;
                glyphs.extend_from_slice(&[gx, gy, g.width as f32, g.height as f32]);
                glyphs.extend_from_slice(&[
                    g.x as f32 / atlas_size,
                    g.y as f32 / atlas_size,
                    (g.x + g.width) as f32 / atlas_size,
                    (g.y + g.height) as f32 / atlas_size,
                ]);
                glyphs.extend_from_slice(&color);
                glyphs.push(if g.color { 1.0 } else { 0.0 });
            }
        })
        .map_err(|e| e.to_string())?;
        flush(rects, run.take());
        flush_sel(selections, sel_run.take());
        Ok(cursor_wide)
    }
}

impl Drop for Renderer {
    fn drop(&mut self) {
        // SAFETY: 都是我们建的对象，调用方保证此时上下文仍然 current
        unsafe {
            self.gl.delete_program(self.progs.rect);
            self.gl.delete_program(self.progs.glyph);
            self.gl.delete_program(self.progs.cursor);
            self.gl.delete_vertex_array(self.vao);
            self.gl.delete_buffer(self.rect_vbo);
            self.gl.delete_buffer(self.glyph_vbo);
        }
        self.atlas.destroy(&self.gl);
    }
}

fn as_bytes(v: &[f32]) -> &[u8] {
    // SAFETY: f32 没有填充字节，任意位模式都能当字节读
    unsafe { core::slice::from_raw_parts(v.as_ptr().cast(), core::mem::size_of_val(v)) }
}

/// 画一组矩形实例（x, y, w, h, 预乘颜色）
unsafe fn draw_rects(
    gl: &glow::Context,
    prog: glow::Program,
    vbo: glow::Buffer,
    data: &[f32],
    w: f32,
    h: f32,
) {
    if data.is_empty() {
        return;
    }
    // SAFETY: 调用方保证上下文 current、VAO 已绑定
    unsafe {
        gl.use_program(Some(prog));
        gl.uniform_2_f32(gl.get_uniform_location(prog, "u_viewport").as_ref(), w, h);
        gl.bind_buffer(glow::ARRAY_BUFFER, Some(vbo));
        gl.buffer_data_u8_slice(glow::ARRAY_BUFFER, as_bytes(data), glow::STREAM_DRAW);
        let stride = (RECT_FLOATS * 4) as i32;
        for (loc, off) in [(0u32, 0), (1, 4)] {
            gl.enable_vertex_attrib_array(loc);
            gl.vertex_attrib_pointer_f32(loc, 4, glow::FLOAT, false, stride, off * 4);
            gl.vertex_attrib_divisor(loc, 1);
        }
        gl.draw_arrays_instanced(
            glow::TRIANGLE_STRIP,
            0,
            4,
            (data.len() / RECT_FLOATS) as i32,
        );
        gl.disable_vertex_attrib_array(0);
        gl.disable_vertex_attrib_array(1);
    }
}
