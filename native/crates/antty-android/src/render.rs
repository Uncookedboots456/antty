//! 渲染上下文：EGL（glutin）+ 渲染器，只在 Kotlin 的渲染线程（HandlerThread + Choreographer）上用。
//! Surface 的创建 / 尺寸变化 / 销毁由 Kotlin 投递到这个线程串行处理，别的线程不碰 EGL。

use std::mem::ManuallyDrop;
use std::num::NonZeroU32;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use antty_render::cursor::Rect;
use antty_render::{
    CursorEffect, CursorStyle, GlFlavor, GlassScene, NextFrame, RenderOptions, Renderer, View,
};
use antty_term::{RenderState, Rgb};
use glutin::config::{Api, ConfigTemplateBuilder};
use glutin::context::{
    ContextApi, ContextAttributesBuilder, NotCurrentGlContext, PossiblyCurrentContext,
    PossiblyCurrentGlContext, Version,
};
use glutin::display::{Display, DisplayApiPreference, GlDisplay};
use glutin::surface::{GlSurface, Surface, SurfaceAttributesBuilder, SwapInterval, WindowSurface};
use jni_sys::{JNIEnv, jobject};
use ndk::native_window::NativeWindow;
use raw_window_handle::{
    AndroidDisplayHandle, AndroidNdkWindowHandle, RawDisplayHandle, RawWindowHandle,
};

use crate::raster::JniRasterizer;
use crate::session::Shared;

/// EGL 和渲染器。析构顺序要紧：渲染器（删 GL 对象）要在上下文还 current 时先放，然后解除 current，
/// 最后才销毁 EGL 表面、上下文和窗口——销毁仍然 current 的表面 / 上下文，EGL 会推迟到解除 current 之后，
/// 窗口就一直被占着。
struct Gl {
    renderer: ManuallyDrop<Renderer>,
    surface: Surface<WindowSurface>,
    context: PossiblyCurrentContext,
    _display: Display,
    _window: NativeWindow,
}

impl Gl {
    /// 让自己的上下文在本线程 current。渲染线程全进程共用、每个视图一个上下文：
    /// 别的视图建表面或析构时会换掉 / 解除 current（装包后 Activity 重开时就是这样），
    /// 不切回来，之后的 GL 调用落到别人的上下文或空处，交换缓冲报 EGL_BAD_SURFACE。
    fn bind(&self) -> bool {
        if self.context.is_current() {
            return true;
        }
        match self.context.make_current(&self.surface) {
            Ok(()) => true,
            Err(e) => {
                log::warn!("make_current 失败：{e}");
                false
            }
        }
    }
}

impl Drop for Gl {
    fn drop(&mut self) {
        // 删 GL 对象前先切到自己的上下文，免得删到别的视图的对象上
        self.bind();
        // SAFETY: renderer 只在这里放一次，之后不再用
        unsafe { ManuallyDrop::drop(&mut self.renderer) };
        if let Err(e) = self.context.make_not_current_in_place() {
            log::warn!("解除 EGL current 失败：{e}");
        }
        // 其余字段按声明顺序析构：表面 → 上下文 → 显示 → 窗口
    }
}

/// 界面给定的网格（终端大小固定，或者正在放大画面）：行列数不按表面和字号算。
/// `cell_w` / `cell_h` 是告诉程序的格子像素（尺寸查询、图片排版），和屏幕上画多大是两回事，缩放时不变。
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Canvas {
    pub cols: u16,
    pub rows: u16,
    pub cell_w: u32,
    pub cell_h: u32,
    pub view: View,
}

impl Canvas {
    /// JNI 传来的 `[列, 行, 格宽, 格高, x, y, 缩放, 压暗]`，格式不对返回 None
    pub fn from_floats(v: &[f32]) -> Option<Self> {
        let &[cols, rows, cell_w, cell_h, x, y, scale, shade] = v else {
            return None;
        };
        if v.iter().any(|f| !f.is_finite()) || cols < 1.0 || rows < 1.0 || scale <= 0.0 {
            return None;
        }
        Some(Self {
            cols: cols.min(u16::MAX as f32) as u16,
            rows: rows.min(u16::MAX as f32) as u16,
            cell_w: cell_w.clamp(1.0, 4096.0) as u32,
            cell_h: cell_h.clamp(1.0, 4096.0) as u32,
            view: View {
                x,
                y,
                scale: scale.clamp(0.05, 20.0),
                shade: shade.clamp(0.0, 1.0),
            },
        })
    }
}

pub struct RenderCtx {
    gl: Option<Gl>,
    session: Option<Arc<Shared>>,
    rs: RenderState,
    focused: bool,
    last_frame: Option<Instant>,
    /// 上次告诉会话的（列, 行, 格宽, 格高）
    grid: (u16, u16, u32, u32),
    /// None：行列数按表面大小和字号算
    canvas: Option<Canvas>,
    options: RenderOptions,
    /// 界面交来的玻璃场景（界面主题 Liquid Glass），None 就是普通终端
    glass: Option<GlassScene>,
    /// 这台设备画不了玻璃（建着色器 / 离屏缓冲失败）
    glass_failed: bool,
    timer: Option<FrameTimer>,
}

/// 测每帧耗时：`adb shell setprop debug.antty.frametime 1`，切走再切回主屏（重建 Surface 时读一次），
/// 每 120 帧往日志里报一次。开着时每帧都等 GPU 干完再计时，比平时慢一些；平时没有这个属性，什么都不做
struct FrameTimer {
    batch: Instant,
    spent: Vec<f32>,
}

impl FrameTimer {
    fn from_property() -> Option<Self> {
        (read_property(c"debug.antty.frametime") == "1").then(|| Self {
            batch: Instant::now(),
            spent: Vec::new(),
        })
    }

    fn record(&mut self, ms: f32) {
        self.spent.push(ms);
        if self.spent.len() >= 120 {
            self.spent.sort_by(f32::total_cmp);
            log::warn!(
                "每帧 中位 {:.2} ms，95% {:.2} ms，最长 {:.2} ms，{:.0} 帧/秒",
                self.spent[60],
                self.spent[113],
                self.spent[119],
                120.0 / self.batch.elapsed().as_secs_f32()
            );
            self.spent.clear();
            self.batch = Instant::now();
        }
    }
}

fn read_property(name: &std::ffi::CStr) -> String {
    // PROP_VALUE_MAX 是 92，含结尾的 0
    let mut buf = [0u8; 92];
    // SAFETY: 名字以 0 结尾，缓冲够大
    let n = unsafe { __system_property_get(name.as_ptr(), buf.as_mut_ptr().cast()) };
    String::from_utf8_lossy(&buf[..n.clamp(0, 91) as usize]).into_owned()
}

unsafe extern "C" {
    fn __system_property_get(
        name: *const std::ffi::c_char,
        value: *mut std::ffi::c_char,
    ) -> std::ffi::c_int;
}

impl RenderCtx {
    pub fn new() -> Result<Self, String> {
        Ok(Self {
            gl: None,
            session: None,
            rs: RenderState::new().map_err(|e| e.to_string())?,
            focused: true,
            last_frame: None,
            grid: (0, 0, 0, 0),
            canvas: None,
            options: RenderOptions::default(),
            glass: None,
            glass_failed: false,
            timer: None,
        })
    }

    /// # Safety
    /// 在渲染线程（挂在 JVM 上）调用；surface 是 android.view.Surface，rasterizer 是 GlyphRasterizer
    pub unsafe fn surface_created(
        &mut self,
        env: *mut JNIEnv,
        surface: jobject,
        rasterizer: jobject,
    ) -> Result<(), String> {
        self.gl = None;
        // SAFETY: env / surface 由 JVM 传入；ndk 用的是 jni-sys 0.3 的类型，指针布局相同
        let window = unsafe { NativeWindow::from_surface(env.cast(), surface.cast()) }
            .ok_or("取不到 ANativeWindow")?;
        let raw_window = RawWindowHandle::AndroidNdk(AndroidNdkWindowHandle::new(
            window.ptr().cast::<std::ffi::c_void>(),
        ));
        let raw_display = RawDisplayHandle::Android(AndroidDisplayHandle::new());
        // SAFETY: Android 上 EGL 的默认显示
        let display = unsafe { Display::new(raw_display, DisplayApiPreference::Egl) }
            .map_err(|e| format!("EGL 显示：{e}"))?;
        // 只画 2D：不要深度和模板缓冲（默认模板会要 24 位深度 + 8 位模板）
        let template = ConfigTemplateBuilder::new()
            .compatible_with_native_window(raw_window)
            .with_api(Api::GLES3)
            .with_depth_size(0)
            .with_stencil_size(0)
            .build();
        // SAFETY: 模板里的窗口句柄有效
        let config = unsafe { display.find_configs(template) }
            .map_err(|e| format!("EGL 配置：{e}"))?
            .next()
            .ok_or("没有支持 GLES 3 的 EGL 配置")?;
        let attrs = ContextAttributesBuilder::new()
            .with_context_api(ContextApi::Gles(Some(Version::new(3, 0))))
            .build(Some(raw_window));
        // SAFETY: 配置来自同一个显示
        let ctx = unsafe { display.create_context(&config, &attrs) }
            .map_err(|e| format!("GLES 3 上下文：{e}"))?;
        let (w, h) = (window.width().max(1) as u32, window.height().max(1) as u32);
        let surf_attrs = SurfaceAttributesBuilder::<WindowSurface>::new().build(
            raw_window,
            NonZeroU32::new(w).unwrap(),
            NonZeroU32::new(h).unwrap(),
        );
        // SAFETY: 窗口在 Gl 里活得比 EGL 表面久
        let surface = unsafe { display.create_window_surface(&config, &surf_attrs) }
            .map_err(|e| format!("EGL 表面：{e}"))?;
        let context = ctx
            .make_current(&surface)
            .map_err(|e| format!("make_current：{e}"))?;
        // 节奏由 Choreographer 控制，交换时不额外等 vsync，免得一帧等两次
        let _ = surface.set_swap_interval(&context, SwapInterval::DontWait);
        // SAFETY: 上下文已 current
        let gl =
            unsafe { glow::Context::from_loader_function_cstr(|s| display.get_proc_address(s)) };
        // SAFETY: 当前线程是挂在 JVM 上的渲染线程
        let renderer = unsafe { JniRasterizer::new(rasterizer) }
            .ok_or_else(|| "GlyphRasterizer 不可用".to_string())
            .and_then(|raster| Renderer::new(gl, GlFlavor::Es300, Box::new(raster), self.options));
        let mut renderer = match renderer {
            Ok(r) => r,
            Err(e) => {
                // 出错也要先解除 current，表面和上下文才能真正销毁
                let _ = context.make_not_current_in_place();
                return Err(e);
            }
        };
        renderer.resize(w, h);
        renderer.set_focused(self.focused);
        renderer.set_glass(self.glass.clone());
        renderer.set_view(self.canvas.map(|c| c.view));
        let m = renderer.metrics();
        log::info!("新引擎 Surface {w}×{h}，格子 {}×{}", m.width, m.height);
        self.gl = Some(Gl {
            renderer: ManuallyDrop::new(renderer),
            surface,
            context,
            _display: display,
            _window: window,
        });
        self.last_frame = None;
        self.timer = FrameTimer::from_property();
        self.regrid();
        Ok(())
    }

    pub fn surface_changed(&mut self, w: u32, h: u32) {
        if let Some(gl) = &mut self.gl {
            gl.bind();
            if let (Some(nw), Some(nh)) = (NonZeroU32::new(w), NonZeroU32::new(h)) {
                gl.surface.resize(&gl.context, nw, nh);
            }
            gl.renderer.resize(w, h);
        }
        self.regrid();
    }

    pub fn surface_destroyed(&mut self) {
        // Gl 的析构顺序：渲染器（删 GL 对象）→ EGL 表面 → 上下文 → 显示 → 窗口
        self.gl = None;
    }

    pub fn attach(&mut self, session: Option<Arc<Shared>>) {
        self.session = session;
        self.grid = (0, 0, 0, 0);
        self.regrid();
    }

    /// 换界面给定的网格和画面（None 回到按表面算），同时可以换光栅器：两样一起变，中间不会按错的大小通知程序。
    ///
    /// # Safety
    /// 在渲染线程（挂在 JVM 上）调用；rasterizer 是 GlyphRasterizer 或 null（不换）
    pub unsafe fn set_canvas(&mut self, canvas: Option<Canvas>, rasterizer: jobject) -> bool {
        self.canvas = canvas;
        let Some(gl) = &mut self.gl else {
            return false;
        };
        if !rasterizer.is_null() {
            let Some(raster) = (unsafe { JniRasterizer::new(rasterizer) }) else {
                return false;
            };
            if !gl.bind() {
                return false;
            }
            gl.renderer.set_rasterizer(Box::new(raster));
        }
        gl.renderer.set_view(canvas.map(|c| c.view));
        self.regrid();
        true
    }

    /// 上一帧光标在视口的（列, 行, 看得见）
    pub fn cursor_cell(&self) -> Option<(u16, u16, bool)> {
        self.gl.as_ref()?.renderer.cursor_cell()
    }

    pub fn set_focused(&mut self, f: bool) {
        self.focused = f;
        if let Some(gl) = &mut self.gl {
            gl.bind();
            gl.renderer.set_focused(f);
        }
    }

    /// 换光栅器（字体或字号变化）：清空图集并重新算网格行列
    ///
    /// # Safety
    /// 在渲染线程（挂在 JVM 上）调用；rasterizer 是 GlyphRasterizer
    pub unsafe fn set_rasterizer(&mut self, rasterizer: jobject) -> bool {
        let Some(gl) = &mut self.gl else {
            return false;
        };
        let Some(raster) = (unsafe { JniRasterizer::new(rasterizer) }) else {
            return false;
        };
        if !gl.bind() {
            return false;
        }
        gl.renderer.set_rasterizer(Box::new(raster));
        self.regrid();
        true
    }

    /// 设光标（即使 Surface 还没建好也会记下，建好后生效）：形状、闪烁、移动动画、拖尾（0..1）、特效、光晕（0..1）
    pub fn set_cursor(
        &mut self,
        style: CursorStyle,
        blink: bool,
        blink_period: Duration,
        animate: bool,
        trail: f32,
        effect: CursorEffect,
        glow: f32,
    ) {
        self.options.cursor_style = style;
        self.options.blink = blink;
        self.options.blink_period = blink_period;
        self.options.cursor_animation = animate;
        self.options.trail = if trail.is_finite() {
            trail.clamp(0.0, 1.0)
        } else {
            0.0
        };
        self.options.effect = effect;
        self.options.glow = if glow.is_finite() {
            glow.clamp(0.0, 1.0)
        } else {
            0.0
        };
        if let Some(gl) = &mut self.gl {
            gl.bind();
            gl.renderer.set_options(self.options);
        }
    }

    /// 先不画光标 / 恢复（Surface 重建后仍然有效）
    pub fn set_cursor_hidden(&mut self, hidden: bool) {
        if self.options.cursor_hidden == hidden {
            return;
        }
        self.options.cursor_hidden = hidden;
        if let Some(gl) = &mut self.gl {
            gl.bind();
            gl.renderer.set_options(self.options);
        }
    }

    /// 上一帧的光标 `[x, y, 宽, 高, r, g, b, 不透明度]`（表面里的像素，颜色 0..255），没有就是 None
    pub fn cursor_look(&self) -> Option<[f32; 8]> {
        let c = self.gl.as_ref()?.renderer.cursor_look()?;
        let Rect { x, y, w, h } = c.rect;
        let k = c.color;
        Some([x, y, w, h, k.r as f32, k.g as f32, k.b as f32, c.alpha])
    }

    /// 网格只排在表面里的这一块（x、y、宽、高，像素），变了就重算行列
    pub fn set_content(&mut self, content: Option<[u32; 4]>) {
        if self.options.content == content {
            return;
        }
        self.options.content = content;
        if let Some(gl) = &mut self.gl {
            gl.renderer.set_content(content);
        }
        self.regrid();
    }

    pub fn glass_failed(&self) -> bool {
        self.glass_failed
    }

    /// 换玻璃场景（即使 Surface 还没建好也会记下）
    pub fn set_glass(&mut self, scene: Option<GlassScene>) {
        if let Some(gl) = &mut self.gl {
            // 关掉时要删 GL 对象
            gl.bind();
            gl.renderer.set_glass(scene.clone());
        }
        self.glass = scene;
    }

    /// 换背景图 / 改它的位置。像素不留在这边：Surface 重建后由界面再交一次
    pub fn set_wallpaper(&mut self, image: Option<(u32, u32, &[u8])>) -> bool {
        let Some(gl) = &mut self.gl else {
            return false;
        };
        gl.bind();
        match gl.renderer.set_wallpaper(image) {
            Ok(()) => true,
            Err(e) => {
                // 只是装饰：画不了就当没有图
                log::warn!("背景图用不了：{e}");
                false
            }
        }
    }

    pub fn place_wallpaper(&mut self, place: Rect, opacity: f32) {
        if let Some(gl) = &mut self.gl {
            gl.renderer.place_wallpaper(place, opacity);
        }
    }

    /// 有用户活动（按键、粘贴）：光标常亮、闪烁重新计时
    pub fn poke(&mut self) {
        if let Some(gl) = &mut self.gl {
            gl.renderer.poke();
        }
    }

    /// 设选区高亮颜色（随主题强调色变）
    pub fn set_selection_color(&mut self, color: Rgb) {
        self.options.selection_color = color;
        if let Some(gl) = &mut self.gl {
            gl.bind();
            gl.renderer.set_options(self.options);
        }
    }

    /// 当前格子尺寸（宽, 高），还没有 Surface 时为 None
    pub fn cell_size(&self) -> Option<(u32, u32)> {
        self.gl.as_ref().map(|g| {
            let m = g.renderer.metrics();
            (m.width, m.height)
        })
    }

    pub fn alt_screen(&self) -> bool {
        self.session.as_ref().is_some_and(|s| s.alt_screen())
    }

    /// 渲染几何参数 `[cellW, cellH, cols, rows, padding, left]`，还没有 Surface 时为 None
    pub fn metrics(&self) -> Option<[i32; 6]> {
        self.gl.as_ref().map(|g| {
            let m = g.renderer.metrics();
            let (cols, rows) = self
                .canvas
                .map_or_else(|| g.renderer.grid_size(), |c| (c.cols, c.rows));
            [
                m.width as i32,
                m.height as i32,
                cols as i32,
                rows as i32,
                self.options.padding as i32,
                g.renderer.left() as i32,
            ]
        })
    }

    /// 行列数或格子像素变了：告诉终端和 PTY（SIGWINCH）
    fn regrid(&mut self) {
        let (Some(gl), Some(s)) = (&self.gl, &self.session) else {
            return;
        };
        let grid = match self.canvas {
            Some(c) => (c.cols, c.rows, c.cell_w, c.cell_h),
            None => {
                let (cols, rows) = gl.renderer.grid_size();
                let m = gl.renderer.metrics();
                (cols, rows, m.width, m.height)
            }
        };
        if grid == self.grid {
            return;
        }
        self.grid = grid;
        let (cols, rows, cw, ch) = grid;
        let _ = s.term.lock().unwrap().resize(cols, rows, cw, ch);
        let px = |cells: u16, size: u32| (cells as u32 * size).min(u16::MAX as u32) as u16;
        s.resize_io(cols, rows, px(cols, cw), px(rows, ch));
        log::info!("终端 {cols}×{rows}");
    }

    /// 画一帧，返回什么时候再画：<0 不用再画（直到有新输出或设置变化），0 下一个 vsync，
    /// >0 过这么多毫秒（闪烁平台期、低帧率特效）。画的时候又来了新输出也返回 0。
    pub fn frame(&mut self) -> i64 {
        let (Some(gl), Some(s)) = (&mut self.gl, &self.session) else {
            return -1;
        };
        if !gl.bind() {
            return -1;
        }
        s.pending.store(false, Ordering::Release);
        let now = Instant::now();
        // 闲了很久之后的第一帧按一帧算，免得动画一步跳完
        let dt = self.last_frame.map_or(Duration::from_millis(16), |t| {
            (now - t).min(Duration::from_millis(33))
        });
        self.last_frame = Some(now);
        // 正在播的动画下次什么时候换帧；图都不在屏幕上就不用为它醒来
        let animation = {
            let mut t = s.term.lock().unwrap();
            let next = t.tick_images();
            if let Err(e) = self.rs.update(&t) {
                log::warn!("渲染快照失败：{e}");
                return -1;
            }
            gl.renderer.collect_images(&self.rs, &t);
            next.filter(|_| !self.rs.images().is_empty())
                .map_or(NextFrame::Idle, NextFrame::After)
        };
        let next = match gl.renderer.frame(&mut self.rs, dt) {
            Ok(info) => info.next.earliest(animation),
            Err(e) => {
                // 没画完的帧不交换：后缓冲里是未定义的内容
                log::warn!("画帧失败：{e}");
                return -1;
            }
        };
        if let Some(e) = gl.renderer.take_glass_error() {
            log::warn!("玻璃画不了，已关掉：{e}");
            self.glass = None;
            self.glass_failed = true;
        }
        if let Some(e) = gl.renderer.take_image_error() {
            log::warn!("图片画不了：{e}");
        }
        if let Some(t) = &mut self.timer {
            gl.renderer.wait_gpu();
            t.record(now.elapsed().as_secs_f32() * 1000.0);
        }
        if let Err(e) = gl.surface.swap_buffers(&gl.context) {
            // 不按 vsync 重试：表面坏了每帧都会失败，白白占满 GPU。等下一次输出或 Surface 事件
            log::warn!("交换缓冲失败：{e}");
            self.last_frame = None;
            return -1;
        }
        if next != NextFrame::Vsync {
            // 弹簧停了：下次动画从一帧的步长开始
            self.last_frame = None;
        }
        if s.pending.load(Ordering::Acquire) {
            return 0;
        }
        next_frame_millis(next)
    }
}

/// NextFrame → JNI 的毫秒数：-1 不用再画，0 下一个 vsync，>0 延迟（向上取整，至少 1 毫秒）
fn next_frame_millis(next: NextFrame) -> i64 {
    match next {
        NextFrame::Vsync => 0,
        NextFrame::After(d) => (d.as_nanos().div_ceil(1_000_000) as i64).max(1),
        NextFrame::Idle => -1,
    }
}
