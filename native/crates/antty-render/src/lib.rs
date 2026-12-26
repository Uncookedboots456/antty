//! antty 新终端引擎的渲染器：每帧从 [`antty_term::RenderState`] 读快照，用三次实例化绘制画出来：
//! 背景色块（含下划线、删除线）→ 光标（四顶点弹簧，SDF 抗锯齿；特效的光晕先画）→ 字形（图集采样，块光标盖住的部分反色）。
//! 程序画的图（Kitty 图片协议）按层插在背景色块前、后和字形之后，见 [`images`]。
//! 光标的闪烁节奏、拖尾参数、特效颜色在 [`cursor_fx`]（纯函数）。
//!
//! 平台无关：调用方给一个已经 current 的 glow 上下文和一个 [`Rasterizer`]。Android 和桌面沙盒共用这份代码。

pub mod atlas;
pub mod cursor;
pub mod cursor_fx;
pub mod glass;
mod images;
pub mod raster;
pub mod sprite;
mod shaders;
mod wallpaper;

use std::time::{Duration, Instant};

use antty_term::{CursorShape, ImageLayer, PLACEHOLDER, RenderState, Rgb, Terminal, Wide};
use glow::HasContext;

use atlas::{Atlas, GlyphKey};
use cursor::{CursorSpring, Rect, SpringParams};
use glass::GlassLayer;
use images::Images;
use wallpaper::Wallpaper;
pub use cursor_fx::{CursorEffect, NextFrame};
pub use raster::{CellMetrics, FontStyle, GlyphPixels, RasterGlyph, Rasterizer};
pub use glass::{Backdrop, GlassPane, GlassScene, GlassStyle};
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
    /// 网格只排在表面里的这一块（x、y、宽、高，像素），None 是整个表面。玻璃模式下表面铺满窗口，文字仍在原来的地方。
    /// 用绝对的矩形：转屏时表面和它不是同一刻变的，用边距会算出一瞬间的一列宽
    pub content: Option<[u32; 4]>,
    pub cursor_style: CursorStyle,
    /// 先不画光标（开屏动画里标志正飞过来，落下后才换成真的），位置照算
    pub cursor_hidden: bool,
    /// 光标动画；关掉时光标直接跳到位
    pub cursor_animation: bool,
    /// 弹簧的基础参数；拖尾角的角频率由 `trail` 派生（见 [`cursor_fx::spring_for_trail`]）
    pub spring: SpringParams,
    /// 拖尾长度 0..1：0 没有拖尾（四个角一起平移），越大拖尾角越慢、光标被拉得越长
    pub trail: f32,
    /// 光标闪烁（只在有焦点时闪；失焦的空心框不闪）
    pub blink: bool,
    /// 一个完整闪烁周期
    pub blink_period: Duration,
    pub effect: CursorEffect,
    /// 光晕强度 0..1（0 = 不画，默认关），和特效无关
    pub glow: f32,
    /// 选区高亮色（默认 Miku 强调色，半透明叠在背景之上、文字之下）
    pub selection_color: Rgb,
    pub selection_alpha: f32,
}

impl Default for RenderOptions {
    fn default() -> Self {
        Self {
            padding: 8,
            content: None,
            cursor_style: CursorStyle::Auto,
            cursor_hidden: false,
            cursor_animation: true,
            spring: SpringParams::default(),
            trail: 0.6,
            blink: true,
            blink_period: Duration::from_millis(1200),
            effect: CursorEffect::None,
            glow: 0.0,
            selection_color: Rgb::hex(0x39C5BB),
            selection_alpha: 0.35,
        }
    }
}

impl RenderOptions {
    /// 实际给弹簧用的参数：基础参数 + 拖尾
    pub fn spring_params(&self) -> SpringParams {
        cursor_fx::spring_for_trail(self.spring, self.trail)
    }
}

/// 画面怎么摆：网格画在哪、放多大。只影响画，不改行列数。
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct View {
    /// 网格左上角离内容区左上角多远（像素，移出去就是负的）
    pub x: f32,
    pub y: f32,
    /// 在当前光栅器的格子上再放大几倍。手势途中用它，不必每帧重新画字；停手后换成正好的字号，回到 1
    pub scale: f32,
    /// 网格以外的地方压暗多少（0..1），看得出终端的边在哪
    pub shade: f32,
}

impl View {
    /// 排版坐标 → 表面坐标：`px * (1 + z) + (x, y)`，着色器里的 u_xf。放大以网格左上角 `origin` 为中心
    fn xf(&self, origin: (f32, f32)) -> [f32; 3] {
        let k = self.scale - 1.0;
        [-origin.0 * k, -origin.1 * k, k]
    }
}

/// 光标最终停在哪、长什么样（不算弹簧途中的形变和闪烁），开屏动画照它落地
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct CursorLook {
    pub rect: Rect,
    pub color: Rgb,
    pub alpha: f32,
}

/// 一帧画完的结果
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FrameInfo {
    /// 什么时候再画：弹簧在动 → 下一 vsync；否则取闪烁、特效里最早的那个
    pub next: NextFrame,
}

impl FrameInfo {
    /// 还有动画在走，调用方应该在下一个 vsync 接着画
    pub fn animating(&self) -> bool {
        self.next == NextFrame::Vsync
    }
}

/// 柔和光标的不透明度（没有描边，比原来带边时的 0.30 稍实一点）
const SOFT_ALPHA: f32 = 0.35;
const RECT_FLOATS: usize = 8;
const GLYPH_FLOATS: usize = 13;

struct Programs {
    rect: glow::Program,
    glyph: glow::Program,
    cursor: glow::Program,
}

pub struct Renderer {
    gl: glow::Context,
    flavor: GlFlavor,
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
    /// 最近一次活动（按键、光标目标变化、获得焦点、改设置）：闪烁和特效的计时从这里算
    last_activity: Instant,
    /// 上一帧的光标目标，变了算一次活动
    last_target: Option<Rect>,
    /// 上一帧的光标；程序藏起光标时是 None
    cursor_look: Option<CursorLook>,
    /// 特效时钟：只在彩虹运行时前进，停下后色相不变，恢复时接着转
    fx_clock: Duration,
    fx_tick: Option<Instant>,
    rects: Vec<f32>,
    selections: Vec<f32>,
    lines: Vec<f32>,
    glyphs: Vec<f32>,
    /// 液态玻璃（小样）：None 或没有玻璃片时直接画到屏幕，不建离屏缓冲
    glass: Option<GlassScene>,
    glass_layer: Option<GlassLayer>,
    glass_error: Option<String>,
    /// 建失败过：不再试，免得每来一个场景都失败一次
    glass_broken: bool,
    /// 终端背景图；有它就不画玻璃的彩色底图
    wallpaper: Option<Wallpaper>,
    /// 程序画的图。第一次有图时才建
    images: Option<Images>,
    /// 着色器建不出来：以后都不画图，终端照常
    images_error: Option<String>,
    images_error_told: bool,
    /// None：网格排在内容区左上角、原大
    view: Option<View>,
    /// 光标在视口的哪一格（列、行、程序有没有藏起它），上一帧的
    cursor_cell: Option<(u16, u16, bool)>,
}

fn premul(c: Rgb, a: f32) -> [f32; 4] {
    [
        c.r as f32 / 255.0 * a,
        c.g as f32 / 255.0 * a,
        c.b as f32 / 255.0 * a,
        a,
    ]
}

fn rgbf(c: Rgb) -> [f32; 3] {
    [c.r as f32 / 255.0, c.g as f32 / 255.0, c.b as f32 / 255.0]
}

fn premul_f(c: [f32; 3], a: f32) -> [f32; 4] {
    [c[0] * a, c[1] * a, c[2] * a, a]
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
            flavor,
            raster,
            metrics,
            progs,
            vao,
            rect_vbo,
            glyph_vbo,
            atlas,
            spring: CursorSpring::new(options.spring_params()),
            options,
            width: 1,
            height: 1,
            focused: true,
            last_activity: Instant::now(),
            last_target: None,
            cursor_look: None,
            fx_clock: Duration::ZERO,
            fx_tick: None,
            rects: Vec::new(),
            selections: Vec::new(),
            lines: Vec::new(),
            glyphs: Vec::new(),
            glass: None,
            glass_layer: None,
            glass_error: None,
            glass_broken: false,
            wallpaper: None,
            images: None,
            images_error: None,
            images_error_told: false,
            view: None,
            cursor_cell: None,
        })
    }

    pub fn metrics(&self) -> CellMetrics {
        self.metrics
    }

    /// 光标在表面里的样子（算上画面缩放）
    pub fn cursor_look(&self) -> Option<CursorLook> {
        let [dx, dy, k] = self.xf();
        self.cursor_look.map(|mut c| {
            let r = c.rect;
            c.rect = Rect {
                x: r.x * (1.0 + k) + dx,
                y: r.y * (1.0 + k) + dy,
                w: r.w * (1.0 + k),
                h: r.h * (1.0 + k),
            };
            c
        })
    }

    /// 上一帧光标在视口的（列, 行, 看得见），翻到历史里看不到光标时是 None
    pub fn cursor_cell(&self) -> Option<(u16, u16, bool)> {
        self.cursor_cell
    }

    pub fn options(&self) -> RenderOptions {
        self.options
    }

    pub fn set_options(&mut self, mut options: RenderOptions) {
        options.blink_period = cursor_fx::clamp_period(options.blink_period);
        self.options = options;
        self.spring.params = options.spring_params();
        self.poke();
    }

    /// 设玻璃场景；None 或没有玻璃片就关掉，离屏缓冲和着色器一起放掉。下一帧生效
    pub fn set_glass(&mut self, scene: Option<GlassScene>) {
        self.glass = scene.filter(|s| !s.panes.is_empty() && !self.glass_broken);
        if self.glass.is_none()
            && let Some(mut layer) = self.glass_layer.take()
        {
            layer.destroy(&self.gl);
        }
    }

    /// 换终端背景图：`(宽, 高, 预乘 alpha 的 RGBA)`，None 是不要图。换完要再调 [`Self::place_wallpaper`]
    pub fn set_wallpaper(&mut self, image: Option<(u32, u32, &[u8])>) -> Result<(), String> {
        if let Some(old) = self.wallpaper.take() {
            old.destroy(&self.gl);
        }
        if let Some((w, h, rgba)) = image {
            self.wallpaper = Some(Wallpaper::new(&self.gl, self.flavor, w, h, rgba)?);
        }
        Ok(())
    }

    /// 背景图放在哪（表面里的像素，可以超出去）、多不透明（0..1）
    pub fn place_wallpaper(&mut self, place: Rect, opacity: f32) {
        if let Some(p) = &mut self.wallpaper {
            p.place = place;
            p.opacity = opacity.clamp(0.0, 1.0);
        }
    }

    /// 取完渲染快照、还拿着终端的锁时调：把屏幕上新出现的图的像素拷出来，下一次 [`Self::frame`] 画。
    /// 不调也能画，只是没有图
    pub fn collect_images(&mut self, rs: &RenderState, term: &Terminal) {
        if rs.images().is_empty() || self.images_error.is_some() {
            return;
        }
        if self.images.is_none() {
            match Images::new(&self.gl, self.flavor) {
                Ok(i) => self.images = Some(i),
                Err(e) => self.images_error = Some(e),
            }
        }
        if let Some(i) = &mut self.images {
            i.collect(rs, term);
        }
    }

    /// 图片画不了的原因，取一次就清空
    pub fn take_image_error(&mut self) -> Option<String> {
        // 着色器建不出来的原因留着当「别再试」的标记，只报一次
        let broken = self
            .images_error
            .as_ref()
            .filter(|_| !std::mem::replace(&mut self.images_error_told, true))
            .cloned();
        broken.or_else(|| self.images.as_mut().and_then(Images::take_error))
    }

    /// 玻璃画不了、已经自动关掉时的原因，取一次就清空
    pub fn take_glass_error(&mut self) -> Option<String> {
        self.glass_error.take()
    }

    /// 等 GPU 把已经提交的活干完，只在测耗时时用
    pub fn wait_gpu(&self) {
        // SAFETY: GL 上下文在当前线程上
        unsafe { self.gl.finish() }
    }

    /// 有用户活动（按键、粘贴等）：光标常亮、闪烁重新计时、闲置计时清零
    pub fn poke(&mut self) {
        self.last_activity = Instant::now();
    }

    /// 换了光栅器（字体、字号）：清空图集，格子尺寸可能变了，调用方要重新算行列
    pub fn set_rasterizer(&mut self, raster: Box<dyn Rasterizer>) {
        self.raster = raster;
        self.metrics = self.raster.metrics();
        self.atlas.clear(&self.gl);
        self.spring = CursorSpring::new(self.options.spring_params());
        self.last_target = None;
    }

    /// 绘图表面的大小（物理像素）
    pub fn resize(&mut self, width: u32, height: u32) {
        self.width = width.max(1);
        self.height = height.max(1);
    }

    pub fn set_focused(&mut self, focused: bool) {
        if focused && !self.focused {
            self.poke();
        }
        self.focused = focused;
    }

    /// 只改网格的位置（见 [`RenderOptions::content`]），不算用户活动
    pub fn set_content(&mut self, content: Option<[u32; 4]>) {
        self.options.content = content;
    }

    /// 换画面的摆法，见 [`View`]
    pub fn set_view(&mut self, view: Option<View>) {
        let old = self.origin();
        self.view = view;
        let new = self.origin();
        // 画面平移不是光标移动：弹簧跟着挪，不然每次拖动光标都在后面追
        let d = glam::Vec2::new(new.0 - old.0, new.1 - old.1);
        if d != glam::Vec2::ZERO {
            self.spring.translate(d);
            if let Some(t) = &mut self.last_target {
                t.x += d.x;
                t.y += d.y;
            }
        }
    }

    fn xf(&self) -> [f32; 3] {
        self.view.map_or([0.0; 3], |v| v.xf(self.origin()))
    }

    /// 内容区（表面里的像素）
    fn content(&self) -> [u32; 4] {
        self.options
            .content
            .unwrap_or([0, 0, self.width, self.height])
    }

    /// 网格左上角（像素）
    fn origin(&self) -> (f32, f32) {
        let pad = self.options.padding as f32;
        let [x, y, _, _] = self.content();
        let (x, y) = (x as f32, y as f32);
        match self.view {
            None => (x + self.left() as f32, y + pad),
            // 停下来时对齐到整像素，字才清楚
            Some(v) if v.scale == 1.0 => (x + v.x.round(), y + v.y.round()),
            Some(v) => (x + v.x, y + v.y),
        }
    }

    /// 跟随屏幕时第 0 列离内容区左边多远：不够一列的零头分到两边，大字号时右边才不会空一条
    pub fn left(&self) -> u32 {
        let pad = self.options.padding;
        let [_, _, w, _] = self.content();
        let used = self.grid_size().0 as u32 * self.metrics.width;
        pad + w.saturating_sub(pad * 2).saturating_sub(used) / 2
    }

    /// 当前表面能放下的（列, 行）
    pub fn grid_size(&self) -> (u16, u16) {
        let pad = self.options.padding * 2;
        let [_, _, w, h] = self.content();
        let cols = w.saturating_sub(pad) / self.metrics.width.max(1);
        let rows = h.saturating_sub(pad) / self.metrics.height.max(1);
        (
            cols.clamp(1, u16::MAX as u32) as u16,
            rows.clamp(1, u16::MAX as u32) as u16,
        )
    }

    /// 画一帧。`dt` 是离上一帧的时间（推进动画用）。
    pub fn frame(&mut self, rs: &mut RenderState, dt: Duration) -> Result<FrameInfo, String> {
        let err = |e: antty_term::Error| e.to_string();
        let now = Instant::now();
        let (bg, fg, cursor_color, _) = rs.colors().map_err(err)?;
        let cursor = rs.cursor().map_err(err)?;
        self.cursor_cell = cursor.pos.map(|(c, r)| (c, r, cursor.visible));
        let xf = self.xf();
        let k = 1.0 + xf[2];
        self.atlas.set_linear(&self.gl, k != 1.0);
        // 网格在表面里占的地方
        let grid = {
            let (cols, rows) = rs.size().map_err(err)?;
            let (ox, oy) = self.origin();
            Rect {
                x: ox,
                y: oy,
                w: cols as f32 * self.metrics.width as f32 * k,
                h: rows as f32 * self.metrics.height as f32 * k,
            }
        };
        // 网格以外的地方（终端大小固定、比屏幕小时）
        let mut shades = Vec::new();
        if let Some(v) = self.view.filter(|v| v.shade > 0.0) {
            shades = outside(self.content().map(|v| v as f32), grid)
                .flat_map(|r| [r.x, r.y, r.w, r.h, 0.0, 0.0, 0.0, v.shade])
                .collect();
        }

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
        let (ox, oy) = self.origin();
        let (cw, ch) = (m.width as f32, m.height as f32);
        let soft = self.options.cursor_style == CursorStyle::Soft;
        let shape = if !self.focused {
            // 失焦一律是整格的空心框（和经典引擎一样），不管设置和程序要的是什么形状
            CursorShape::Block
        } else {
            match self.options.cursor_style {
                CursorStyle::Auto => cursor.shape,
                CursorStyle::Block | CursorStyle::Soft => CursorShape::Block,
                CursorStyle::Bar => CursorShape::Bar,
                CursorStyle::Underline => CursorShape::Underline,
            }
        };
        let has_cursor = cursor.visible && cursor.pos.is_some();
        let show_cursor = has_cursor && !self.options.cursor_hidden;
        if let Some((cx, cy)) = cursor.pos {
            let cells = if cursor_wide { 2.0 } else { 1.0 };
            let x = ox + cx as f32 * cw;
            let y = oy + cy as f32 * ch;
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
            if self.last_target != Some(rect) {
                // 光标移动或换形状算一次活动：闪烁重新计时
                self.last_target = Some(rect);
                self.last_activity = now;
            }
            if !self.options.cursor_animation {
                self.spring.snap();
            }
        }
        self.cursor_look = self
            .last_target
            .filter(|_| has_cursor)
            .map(|rect| CursorLook {
                rect,
                color: cursor_color.unwrap_or(fg),
                alpha: if soft && self.focused {
                    SOFT_ALPHA
                } else {
                    1.0
                },
            });
        let moving = self.spring.step(dt.as_secs_f32().min(0.1));
        let corners = self.spring.corners();
        // 圆角：着色器拿往里收过的四边形和半径（竖线、下划线的半径受短边限制，自动变成两头圆）
        let (inset, radius) = cursor::rounded_inset(corners, cw * cursor::CORNER_RATIO);
        let filled_block =
            show_cursor && self.focused && !soft && matches!(shape, CursorShape::Block);
        let hollow = !self.focused || matches!(shape, CursorShape::BlockHollow);

        // ---- 闪烁与特效 ----
        let since = now.saturating_duration_since(self.last_activity);
        let period = self.options.blink_period;
        // 失焦的空心框不闪、不发光、不出特效帧
        let blinking = self.options.blink && self.focused && show_cursor;
        let alpha = if blinking {
            cursor_fx::blink_alpha(since, period)
        } else {
            1.0
        };
        let effect = if self.focused && show_cursor {
            self.options.effect
        } else {
            CursorEffect::None
        };
        if effect == CursorEffect::Rainbow && since < cursor_fx::idle_stop(period) {
            if let Some(t) = self.fx_tick {
                self.fx_clock += now
                    .saturating_duration_since(t)
                    .min(Duration::from_millis(100));
                // 4 秒一圈：时钟绕回 4 秒的整数倍，免得 f32 精度越跑越差
                if self.fx_clock >= Duration::from_secs(400) {
                    self.fx_clock -= Duration::from_secs(400);
                }
            }
            self.fx_tick = Some(now);
        } else {
            self.fx_tick = None;
        }
        let motion = self.spring.speed() / (ch * 25.0).max(1.0);
        let look = cursor_fx::effect_look(
            effect,
            rgbf(cursor_color.unwrap_or(fg)),
            if self.focused && show_cursor {
                self.options.glow
            } else {
                0.0
            },
            since,
            period,
            self.fx_clock,
            motion,
        );
        let cursor_rgb = look.color;
        let glow_radius = 0.6 * ch;
        let next = if moving {
            NextFrame::Vsync
        } else {
            let blink_next = if blinking {
                cursor_fx::blink_next(since, period)
            } else {
                NextFrame::Idle
            };
            blink_next.earliest(cursor_fx::effect_next(effect, since, period))
        };

        // ---- 图片 ----
        if let Some(i) = &mut self.images {
            let geo = images::Geometry {
                origin: (ox, oy),
                cell: (cw, ch),
                told: rs.cell_px(),
            };
            i.prepare(&self.gl, rs.images(), geo);
        }

        // ---- 画 ----
        let gl = &self.gl;
        // 有玻璃片：先画进离屏纹理，最后再贴到屏幕
        if let Some(scene) = &self.glass {
            let blur = scene.style.blur;
            let (w, h) = (self.width, self.height);
            let mut prepare = || {
                let layer = match &mut self.glass_layer {
                    Some(layer) => layer,
                    slot => slot.insert(GlassLayer::new(gl, self.flavor)?),
                };
                if let Some(b) = &scene.backdrop
                    && self.wallpaper.is_none()
                {
                    // SAFETY: GL 上下文在当前线程上
                    unsafe { gl.bind_vertex_array(Some(self.vao)) };
                    layer.bake_backdrop(gl, rgbf(bg), b, w, h)?;
                }
                layer.begin(gl, w, h, blur)
            };
            let begun = prepare();
            if let Err(e) = begun {
                // 玻璃只是装饰：建不出来就关掉，终端照常画
                if let Some(mut layer) = self.glass_layer.take() {
                    layer.destroy(gl);
                }
                self.glass = None;
                self.glass_error = Some(e);
                self.glass_broken = true;
            }
        }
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
            if let Some(p) = &self.wallpaper {
                p.draw(gl, w, h);
            } else if let (Some(layer), Some(s)) = (&self.glass_layer, &self.glass)
                && s.backdrop.is_some()
            {
                layer.draw_backdrop(gl, w, h);
            }

            // 放大后网格比内容区大：不能画到外面去
            if self.view.is_some() {
                let [cx, cy, cw, ch] = self.content().map(|v| v as i32);
                gl.enable(glow::SCISSOR_TEST);
                gl.scissor(cx, self.height as i32 - cy - ch, cw, ch);
                draw_rects(gl, self.progs.rect, self.rect_vbo, &shades, w, h, [0.0; 3]);
            }

            // 图可以伸出网格，只画网格里的；画完换回原来的裁剪
            let surface_h = self.height as i32;
            let clip = scissor(self.content(), grid);
            let restore = self.view.map(|_| self.content().map(|v| v as i32));
            let draw_images = |layer: ImageLayer| {
                let Some(i) = self.images.as_ref().filter(|i| !i.is_empty()) else {
                    return;
                };
                gl.enable(glow::SCISSOR_TEST);
                gl.scissor(clip[0], surface_h - clip[1] - clip[3], clip[2], clip[3]);
                i.draw(gl, layer, w, h, xf);
                match restore {
                    Some([x, y, w, h]) => gl.scissor(x, surface_h - y - h, w, h),
                    None => gl.disable(glow::SCISSOR_TEST),
                }
            };
            draw_images(ImageLayer::BelowBackground);

            // 1. 背景色块与选区高亮
            draw_rects(gl, self.progs.rect, self.rect_vbo, &self.rects, w, h, xf);
            draw_images(ImageLayer::BelowText);
            draw_rects(
                gl,
                self.progs.rect,
                self.rect_vbo,
                &self.selections,
                w,
                h,
                xf,
            );

            // 2. 光标（字之前画，块光标下的字在字形着色器里反色）
            let corner_data: Vec<f32> = inset.iter().flat_map(|c| [c.x, c.y]).collect();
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
                gl.uniform_1_f32(gl.get_uniform_location(p, "u_radius").as_ref(), radius);
                set_xf(gl, p, xf);
                let set_bounds = |margin: f32| {
                    gl.uniform_4_f32(
                        gl.get_uniform_location(p, "u_bounds").as_ref(),
                        minx - margin,
                        miny - margin,
                        maxx - minx + margin * 2.0,
                        maxy - miny + margin * 2.0,
                    );
                };
                let set_color = |c: [f32; 4]| {
                    gl.uniform_4_f32(
                        gl.get_uniform_location(p, "u_color").as_ref(),
                        c[0],
                        c[1],
                        c[2],
                        c[3],
                    );
                };
                let u_glow = gl.get_uniform_location(p, "u_glow");
                let u_hollow = gl.get_uniform_location(p, "u_hollow");

                // 2a. 特效的光晕（光标本体之前画，盖在背景上、本体之下）
                if look.glow > 0.0 && alpha > 0.0 {
                    set_bounds(glow_radius * 3.0);
                    set_color(premul_f(cursor_rgb, (look.glow * alpha).min(1.0)));
                    gl.uniform_1_f32(u_glow.as_ref(), glow_radius * k);
                    gl.uniform_1_f32(u_hollow.as_ref(), 0.0);
                    gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
                }
                gl.uniform_1_f32(u_glow.as_ref(), 0.0);
                set_bounds(2.0);

                // 2b. 光标本体（闪烁的不透明度预乘进颜色）
                if soft && self.focused {
                    // 柔和块：只有半透明的圆角底，不描边（边框只在失焦时画），块里的字不反色
                    set_color(premul_f(cursor_rgb, SOFT_ALPHA * alpha));
                    gl.uniform_1_f32(u_hollow.as_ref(), 0.0);
                    gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
                } else {
                    set_color(premul_f(cursor_rgb, alpha));
                    let hollow_w = if hollow {
                        m.stroke.max(1) as f32 * k
                    } else {
                        0.0
                    };
                    gl.uniform_1_f32(u_hollow.as_ref(), hollow_w);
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
                gl.uniform_1_f32(gl.get_uniform_location(p, "u_radius").as_ref(), radius);
                set_xf(gl, p, xf);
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
                    // 光标淡出时盖住的字跟着恢复原色
                    if filled_block { alpha } else { 0.0 },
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
            draw_rects(gl, self.progs.rect, self.rect_vbo, &self.lines, w, h, xf);
            draw_images(ImageLayer::AboveText);
            gl.disable(glow::SCISSOR_TEST);

            // 5. 玻璃
            if let (Some(layer), Some(s)) = (&self.glass_layer, &self.glass) {
                layer.finish(gl, s);
            }

            gl.bind_vertex_array(None);
        }
        rs.clean().map_err(err)?;
        Ok(FrameInfo { next })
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
        let (ox, oy) = self.origin();
        let (cw, ch) = (m.width as f32, m.height as f32);
        let atlas_size = self.atlas.size as f32;
        let mut cursor_wide = false;
        // 同一行相邻、同色的背景合成一个色块：(行, 起始列, 结束列, 颜色)
        let mut run: Option<(u16, u16, u16, Rgb)> = None;
        let mut sel_run: Option<(u16, u16, u16)> = None;
        let sel_color = premul(self.options.selection_color, self.options.selection_alpha);
        // 放大后只有一部分格子看得见，看不见的不画：大字号的字形很占图集
        let clip = self
            .view
            .map(|_| visible(self.content().map(|v| v as f32), self.xf()));
        let rects = &mut self.rects;
        let selections = &mut self.selections;
        let flush = |rects: &mut Vec<f32>, run: Option<(u16, u16, u16, Rgb)>| {
            if let Some((row, c0, c1, color)) = run {
                let c = premul(color, 1.0);
                rects.extend_from_slice(&[
                    ox + c0 as f32 * cw,
                    oy + row as f32 * ch,
                    (c1 - c0) as f32 * cw,
                    ch,
                ]);
                rects.extend_from_slice(&c);
            }
        };
        let flush_sel = |selections: &mut Vec<f32>, sr: Option<(u16, u16, u16)>| {
            if let Some((row, c0, c1)) = sr {
                selections.extend_from_slice(&[
                    ox + c0 as f32 * cw,
                    oy + row as f32 * ch,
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
            if cell.codepoints.first() == Some(&PLACEHOLDER) {
                // 图片的占位格子：图由 images 画，前景色、下划线色是图片的编号，不是样子
                return;
            }
            let x0 = ox + cell.col as f32 * cw;
            let y0 = oy + row as f32 * ch;
            if let Some(c) = clip {
                // 斜体、回退字体的字会伸出格子，四周多留一格
                let right = x0 + (cells + 1) as f32 * cw;
                if right < c.x || x0 - cw > c.x + c.w || y0 + ch * 2.0 < c.y || y0 - ch > c.y + c.h {
                    return;
                }
            }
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
        if let Some(mut layer) = self.glass_layer.take() {
            layer.destroy(&self.gl);
        }
        if let Some(p) = self.wallpaper.take() {
            p.destroy(&self.gl);
        }
        if let Some(i) = self.images.take() {
            i.destroy(&self.gl);
        }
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

/// 内容区换算到排版坐标：在这里面的格子才看得见
fn visible(content: [f32; 4], xf: [f32; 3]) -> Rect {
    let k = (1.0 + xf[2]).max(1e-3);
    Rect {
        x: (content[0] - xf[0]) / k,
        y: (content[1] - xf[1]) / k,
        w: content[2] / k,
        h: content[3] / k,
    }
}

/// `content` 和 `grid` 重叠的部分，取整到整像素（x、y、宽、高）
fn scissor(content: [u32; 4], grid: Rect) -> [i32; 4] {
    let [x, y, w, h] = content.map(|v| v as f32);
    let axis = |a: f32, len: f32, g: f32, glen: f32| {
        let start = g.floor().clamp(a, a + len);
        let end = (g + glen).ceil().clamp(start, a + len);
        (start as i32, (end - start) as i32)
    };
    let (sx, sw) = axis(x, w, grid.x, grid.w);
    let (sy, sh) = axis(y, h, grid.y, grid.h);
    [sx, sy, sw, sh]
}

/// `content` 里 `grid` 以外的部分：上、下、左、右四条（没有的不给）
fn outside(content: [f32; 4], grid: Rect) -> impl Iterator<Item = Rect> {
    let [x, y, w, h] = content;
    let (r, b) = (x + w, y + h);
    let left = grid.x.clamp(x, r);
    let right = (grid.x + grid.w).clamp(left, r);
    let top = grid.y.clamp(y, b);
    let bottom = (grid.y + grid.h).clamp(top, b);
    let rect = |x0: f32, y0: f32, x1: f32, y1: f32| Rect {
        x: x0,
        y: y0,
        w: x1 - x0,
        h: y1 - y0,
    };
    [
        rect(x, y, r, top),
        rect(x, bottom, r, b),
        rect(x, top, left, bottom),
        rect(right, top, r, bottom),
    ]
    .into_iter()
    .filter(|r| r.w > 0.0 && r.h > 0.0)
}

/// 设画面缩放（顶点和片段着色器各一份，见 [`shaders`]）
unsafe fn set_xf(gl: &glow::Context, p: glow::Program, xf: [f32; 3]) {
    for n in ["u_xf", "u_xf_fs"] {
        // SAFETY: 调用方保证上下文 current、程序在用
        unsafe {
            gl.uniform_3_f32(gl.get_uniform_location(p, n).as_ref(), xf[0], xf[1], xf[2]);
        }
    }
}

/// 画一组矩形实例（x, y, w, h, 预乘颜色）
unsafe fn draw_rects(
    gl: &glow::Context,
    prog: glow::Program,
    vbo: glow::Buffer,
    data: &[f32],
    w: f32,
    h: f32,
    xf: [f32; 3],
) {
    if data.is_empty() {
        return;
    }
    // SAFETY: 调用方保证上下文 current、VAO 已绑定
    unsafe {
        gl.use_program(Some(prog));
        gl.uniform_2_f32(gl.get_uniform_location(prog, "u_viewport").as_ref(), w, h);
        set_xf(gl, prog, xf);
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

#[cfg(test)]
mod tests {
    use super::*;

    const CONTENT: [f32; 4] = [100.0, 50.0, 400.0, 300.0];

    #[test]
    fn view_scales_around_the_grid_corner() {
        let v = View {
            x: 0.0,
            y: 0.0,
            scale: 2.0,
            shade: 0.0,
        };
        let [dx, dy, z] = v.xf((30.0, 40.0));
        let at = |x: f32, y: f32| (x * (1.0 + z) + dx, y * (1.0 + z) + dy);
        // 左上角不动，离它 10 像素的点放大后离 20 像素
        assert_eq!(at(30.0, 40.0), (30.0, 40.0));
        assert_eq!(at(40.0, 50.0), (50.0, 60.0));
    }

    #[test]
    fn visible_is_the_inverse_of_the_view() {
        let v = View {
            x: 0.0,
            y: 0.0,
            scale: 2.0,
            shade: 0.0,
        };
        // 网格从内容区左上角开始、放大两倍：看得见的是排版坐标里的一半
        let r = visible(CONTENT, v.xf((100.0, 50.0)));
        assert_eq!((r.x, r.y, r.w, r.h), (100.0, 50.0, 200.0, 150.0));
        let r = visible(CONTENT, [0.0; 3]);
        assert_eq!((r.x, r.y, r.w, r.h), (100.0, 50.0, 400.0, 300.0));
    }

    #[test]
    fn scissor_is_the_grid_inside_the_content() {
        let grid = |x, y, w, h| Rect { x, y, w, h };
        let c = CONTENT.map(|v| v as u32);
        assert_eq!(
            scissor(c, grid(110.0, 60.0, 100.0, 100.0)),
            [110, 60, 100, 100]
        );
        // 放大后网格比内容区大
        assert_eq!(
            scissor(c, grid(-50.5, 60.5, 1000.0, 100.2)),
            [100, 60, 400, 101]
        );
        assert_eq!(scissor(c, grid(900.0, 0.0, 10.0, 10.0))[2..], [0, 0]);
    }

    #[test]
    fn outside_covers_what_the_grid_does_not() {
        let area = |g: Rect| -> f32 { outside(CONTENT, g).map(|r| r.w * r.h).sum() };
        let total = 400.0 * 300.0;
        // 比内容区大：没有露出来的
        let big = Rect {
            x: 0.0,
            y: 0.0,
            w: 1000.0,
            h: 1000.0,
        };
        assert_eq!(area(big), 0.0);
        // 四周都露出来，不重叠
        let small = Rect {
            x: 150.0,
            y: 100.0,
            w: 200.0,
            h: 100.0,
        };
        assert_eq!(area(small), total - 200.0 * 100.0);
        assert_eq!(outside(CONTENT, small).count(), 4);
        // 整个移到外面：全露出来
        let gone = Rect {
            x: 900.0,
            y: 900.0,
            w: 10.0,
            h: 10.0,
        };
        assert_eq!(area(gone), total);
    }
}
