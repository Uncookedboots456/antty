//! 新终端引擎的桌面沙盒：在 WSLg / Linux 桌面开一个窗口，跑你的 shell，用和 Android 同一套
//! antty-term（libghostty-vt + PTY）和 antty-render（GL 渲染、弹簧光标）。用来调渲染和光标动画，不发布。
//!
//! 运行：tools/terminal/build-libghostty.sh host && (cd native && cargo run -p antty-desktop --release)
//!
//! 快捷键（都带 Ctrl+Shift，免得和终端程序抢键）：
//!   Ctrl+Shift+= / - / 0   放大 / 缩小 / 还原字号
//!   Ctrl+Shift+C           光标样式：自动 → 块 → 竖线 → 下划线
//!   Ctrl+Shift+A           光标动画开 / 关
//!   Ctrl+Shift+B           光标闪烁开 / 关
//!   Ctrl+Shift+E           光标特效：无 → 彩虹 → 脉冲（光晕另由 ANTTY_CURSOR_GLOW=0..1 调）
//!   Ctrl+Shift+G           液态玻璃小样开 / 关（开着时按住鼠标拖动批准卡片）
//!   Shift+PageUp/PageDown  翻回滚；滚轮也行
//! 环境变量：
//!   ANTTY_SPRING="前导ω,拖尾ω,阻尼比,瞬移行数"   例如 "42,22,0.7,3.5"（没给 ANTTY_CURSOR_TRAIL 时拖尾ω 折算成拖尾长度）
//!   ANTTY_CURSOR_TRAIL=0..1  拖尾长度（0 没有拖尾，0.6 是默认）
//!   ANTTY_CURSOR_EFFECT=none|rainbow|pulse
//!   ANTTY_CURSOR_BLINK=0|1   光标闪烁（默认 1）
//!   ANTTY_BLINK_MS=1200      一个闪烁周期（毫秒，App 里 慢 1800 / 中 1200 / 快 700）
//!   ANTTY_GLASS=1            一开始就打开液态玻璃小样；ANTTY_GLASS_CARD="x,y" 卡片的偏移（截图用）；
//!                            ANTTY_GLASS_DENSITY 每 dp 多少像素（默认窗口缩放，模拟手机时给 2～3.5）
//!   ANTTY_WINDOW=900x560     窗口大小
//!   ANTTY_FONT_PT=13         字号（点，乘以窗口缩放）
//!   ANTTY_FALLBACK_FONTS     回退字体路径，冒号分隔
//!   ANTTY_WAYLAND=1          不强制 X11（有 EGL 时可用）
//!   ANTTY_INPUT="..."        shell 起来半秒后当作键盘输入写进去（\n 换成回车），自动演示和截图用

mod keymap;
mod raster;

use std::num::NonZeroU32;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use antty_render::cursor::SpringParams;
use antty_render::glass::demo_scene;
use antty_render::{CursorEffect, CursorStyle, GlFlavor, NextFrame, RenderOptions, Renderer};
use antty_term::{
    KeyAction, KeyEncoder, Mods, Pty, RenderState, Rgb, SpawnSpec, Terminal, Theme, xterm_palette,
};
use glutin::config::ConfigTemplateBuilder;
use glutin::context::{
    ContextApi, ContextAttributesBuilder, GlProfile, NotCurrentGlContext, PossiblyCurrentContext,
    Version,
};
use glutin::display::{GetGlDisplay, GlDisplay};
use glutin::surface::{GlSurface, Surface, SwapInterval, WindowSurface};
use glutin_winit::{DisplayBuilder, GlWindow};
use raw_window_handle::HasWindowHandle;
use winit::application::ApplicationHandler;
use winit::event::{ElementState, Ime, KeyEvent, MouseScrollDelta, StartCause, WindowEvent};
use winit::event_loop::{ActiveEventLoop, ControlFlow, EventLoop, EventLoopProxy};
use winit::keyboard::{Key as WKey, KeyCode, ModifiersState, NamedKey, PhysicalKey};
use winit::platform::modifier_supplement::KeyEventExtModifierSupplement;
use winit::window::{Window, WindowId};

use raster::SwashRasterizer;

#[derive(Debug, Clone, Copy)]
enum UserEvent {
    Output,
    Exited,
}

/// 终端和 PTY，读线程和主线程共用
struct Shared {
    term: Mutex<Terminal>,
    pty: Pty,
    /// 已经发过「有输出」事件、主线程还没处理：大量输出时不重复发
    pending: AtomicBool,
}

/// 字段按声明顺序析构：渲染器要在上下文还在时先析构
struct Gfx {
    renderer: Renderer,
    surface: Surface<WindowSurface>,
    context: PossiblyCurrentContext,
    window: Window,
}

struct App {
    proxy: EventLoopProxy<UserEvent>,
    gfx: Option<Gfx>,
    shared: Option<Arc<Shared>>,
    rs: RenderState,
    enc: KeyEncoder,
    mods: ModifiersState,
    last_frame: Instant,
    /// 闪烁平台期 / 低帧率特效：到点再画
    wake_at: Option<Instant>,
    font_pt: f32,
    grid: (u16, u16),
    error: Option<String>,
    glass: bool,
    /// 玻璃卡片的偏移、鼠标位置、是不是按着
    card: (f32, f32),
    mouse: (f32, f32),
    dragging: bool,
}

/// Tokyo Night（night）终端配色，和 App 的 ui/Theme.kt 一致
fn tokyo_night() -> Theme {
    let ansi = [
        0x15161E, 0xF7768E, 0x9ECE6A, 0xE0AF68, 0x7AA2F7, 0xBB9AF7, 0x7DCFFF, 0xA9B1D6, 0x414868,
        0xF7768E, 0x9ECE6A, 0xE0AF68, 0x7AA2F7, 0xBB9AF7, 0x7DCFFF, 0xC0CAF5,
    ]
    .map(Rgb::hex);
    Theme {
        foreground: Rgb::hex(0xC0CAF5),
        background: Rgb::hex(0x16161E),
        cursor: Some(Rgb::hex(0xC0CAF5)),
        palette: xterm_palette(&ansi),
    }
}

/// 从环境变量读光标设置（见文件头）
fn options_from_env() -> RenderOptions {
    let mut o = RenderOptions::default();
    let env = |k: &str| std::env::var(k).ok();
    if let Some(v) = env("ANTTY_SPRING") {
        let f: Vec<f32> = v.split(',').filter_map(|s| s.trim().parse().ok()).collect();
        if let [a, b, c, d] = f[..] {
            o.spring = SpringParams {
                leading_omega: a,
                trailing_omega: b,
                damping: c,
                teleport_cells: d,
            };
            // 拖尾角的角频率由拖尾长度派生：trailing = leading × (1 − 0.8 × trail)
            if a > 0.0 {
                o.trail = ((1.0 - b / a) / 0.8).clamp(0.0, 1.0);
            }
        } else {
            eprintln!("ANTTY_SPRING 格式：前导ω,拖尾ω,阻尼比,瞬移行数");
        }
    }
    if let Some(v) = env("ANTTY_CURSOR_TRAIL") {
        match v.trim().parse::<f32>() {
            Ok(t) if t.is_finite() => o.trail = t.clamp(0.0, 1.0),
            _ => eprintln!("ANTTY_CURSOR_TRAIL 要 0..1 的小数"),
        }
    }
    if let Some(v) = env("ANTTY_CURSOR_EFFECT") {
        o.effect = match v.trim() {
            "none" | "" => CursorEffect::None,
            "rainbow" => CursorEffect::Rainbow,
            "pulse" => CursorEffect::Pulse,
            other => {
                eprintln!("ANTTY_CURSOR_EFFECT 不认识 {other:?}：none|rainbow|pulse");
                CursorEffect::None
            }
        };
    }
    if let Some(v) = env("ANTTY_CURSOR_GLOW") {
        match v.trim().parse::<f32>() {
            Ok(t) if t.is_finite() => o.glow = t.clamp(0.0, 1.0),
            _ => eprintln!("ANTTY_CURSOR_GLOW 要 0..1 的小数"),
        }
    }
    if let Some(v) = env("ANTTY_CURSOR_BLINK") {
        o.blink = v.trim() != "0";
    }
    if let Some(v) = env("ANTTY_BLINK_MS") {
        match v.trim().parse::<u64>() {
            Ok(ms) => o.blink_period = Duration::from_millis(ms.clamp(200, 5000)),
            _ => eprintln!("ANTTY_BLINK_MS 要整数毫秒"),
        }
    }
    o
}

/// 「数<sep>数」形式的环境变量
fn env_pair(name: &str, sep: char) -> Option<(f32, f32)> {
    let v = std::env::var(name).ok()?;
    let (a, b) = v.split_once(sep)?;
    Some((a.trim().parse().ok()?, b.trim().parse().ok()?))
}

fn shell_spec() -> SpawnSpec {
    let shell = std::env::var("SHELL").unwrap_or_else(|_| "/bin/bash".into());
    let mut env: Vec<String> = std::env::vars()
        .filter(|(k, _)| !matches!(k.as_str(), "TERM" | "COLORTERM" | "TERM_PROGRAM"))
        .map(|(k, v)| format!("{k}={v}"))
        .collect();
    env.push("TERM=xterm-256color".into());
    env.push("COLORTERM=truecolor".into());
    env.push("TERM_PROGRAM=antty".into());
    let name = shell.rsplit('/').next().unwrap_or("sh").to_string();
    SpawnSpec {
        program: shell,
        args: vec![name],
        env,
        cwd: std::env::var("HOME").ok(),
    }
}

impl App {
    fn new(proxy: EventLoopProxy<UserEvent>) -> Result<Self, String> {
        let font_pt = std::env::var("ANTTY_FONT_PT")
            .ok()
            .and_then(|v| v.parse().ok())
            .unwrap_or(13.0);
        Ok(Self {
            proxy,
            gfx: None,
            shared: None,
            rs: RenderState::new().map_err(|e| e.to_string())?,
            enc: KeyEncoder::new().map_err(|e| e.to_string())?,
            mods: ModifiersState::empty(),
            last_frame: Instant::now(),
            wake_at: None,
            font_pt,
            grid: (80, 24),
            error: None,
            glass: std::env::var("ANTTY_GLASS").is_ok_and(|v| v.trim() == "1"),
            card: env_pair("ANTTY_GLASS_CARD", ',').unwrap_or((0.0, 0.0)),
            mouse: (0.0, 0.0),
            dragging: false,
        })
    }

    fn font_px(&self) -> f32 {
        let scale = self.gfx.as_ref().map_or(1.0, |g| g.window.scale_factor()) as f32;
        (self.font_pt * scale * 96.0 / 72.0).round()
    }

    fn create_gfx(&mut self, el: &ActiveEventLoop) -> Result<Gfx, String> {
        let (win_w, win_h) = env_pair("ANTTY_WINDOW", 'x').unwrap_or((900.0, 560.0));
        let attrs = Window::default_attributes()
            .with_title("antty 桌面沙盒")
            .with_inner_size(winit::dpi::LogicalSize::new(win_w, win_h));
        let (window, config) = DisplayBuilder::new()
            .with_window_attributes(Some(attrs))
            .build(el, ConfigTemplateBuilder::new(), |mut configs| {
                configs.next().expect("没有可用的 GL 配置")
            })
            .map_err(|e| format!("建窗口失败：{e}"))?;
        let window = window.ok_or("没有窗口")?;
        let handle = window.window_handle().map_err(|e| e.to_string())?.as_raw();
        let display = config.display();

        // 先试桌面 GL 3.3 core（WSLg 只有 GLX），不行再试 GLES 3.0（和 Android 一样）
        let tries = [
            (
                ContextApi::OpenGl(Some(Version::new(3, 3))),
                Some(GlProfile::Core),
                GlFlavor::Core330,
            ),
            (
                ContextApi::Gles(Some(Version::new(3, 0))),
                None,
                GlFlavor::Es300,
            ),
        ];
        let mut made = None;
        for (api, profile, flavor) in tries {
            let mut b = ContextAttributesBuilder::new().with_context_api(api);
            if let Some(p) = profile {
                b = b.with_profile(p);
            }
            // SAFETY: 窗口句柄有效
            if let Ok(ctx) = unsafe { display.create_context(&config, &b.build(Some(handle))) } {
                made = Some((ctx, flavor));
                break;
            }
        }
        let (ctx, flavor) = made.ok_or("建不出 GL 3.3 core 或 GLES 3.0 上下文")?;
        let surf_attrs = window
            .build_surface_attributes(Default::default())
            .map_err(|e| e.to_string())?;
        // SAFETY: 配置和窗口匹配
        let surface = unsafe { display.create_window_surface(&config, &surf_attrs) }
            .map_err(|e| e.to_string())?;
        let context = ctx.make_current(&surface).map_err(|e| e.to_string())?;
        let _ = surface.set_swap_interval(&context, SwapInterval::Wait(NonZeroU32::MIN));
        // SAFETY: 上下文已 current
        let gl =
            unsafe { glow::Context::from_loader_function_cstr(|s| display.get_proc_address(s)) };

        let px = (self.font_pt * window.scale_factor() as f32 * 96.0 / 72.0).round();
        let raster = SwashRasterizer::new(px)?;
        let options = options_from_env();
        let mut renderer = Renderer::new(gl, flavor, Box::new(raster), options)?;
        let size = window.inner_size();
        renderer.resize(size.width, size.height);
        eprintln!(
            "GL：{flavor:?}，字号 {px}px，格子 {}×{}，弹簧 {:?}，拖尾 {}，闪烁 {}（{:?}），特效 {:?}",
            renderer.metrics().width,
            renderer.metrics().height,
            options.spring_params(),
            options.trail,
            options.blink,
            options.blink_period,
            options.effect
        );
        window.set_ime_allowed(true);
        Ok(Gfx {
            renderer,
            surface,
            context,
            window,
        })
    }

    fn start_shell(&mut self) -> Result<(), String> {
        let (cols, rows) = self.grid;
        let mut term = Terminal::new(cols, rows).map_err(|e| e.to_string())?;
        term.set_theme(&tokyo_night()).map_err(|e| e.to_string())?;
        if let Some(g) = &self.gfx {
            // 图片按格子像素排版：行列没变时 regrid 不会再告诉它
            let m = g.renderer.metrics();
            term.resize(cols, rows, m.width, m.height)
                .map_err(|e| e.to_string())?;
        }
        let pty =
            Pty::spawn(&shell_spec(), cols, rows).map_err(|e| format!("起 shell 失败：{e}"))?;
        let shared = Arc::new(Shared {
            term: Mutex::new(term),
            pty,
            pending: AtomicBool::new(false),
        });
        let reader = shared.clone();
        let proxy = self.proxy.clone();
        std::thread::Builder::new()
            .name("pty-reader".into())
            .spawn(move || {
                let mut buf = vec![0u8; 64 * 1024];
                loop {
                    let n = match reader.pty.read(&mut buf) {
                        Ok(0) | Err(_) => break,
                        Ok(n) => n,
                    };
                    let responses = {
                        let mut t = reader.term.lock().unwrap();
                        t.write(&buf[..n]);
                        t.take_responses()
                    };
                    if !responses.is_empty() {
                        let _ = reader.pty.write_all(&responses);
                    }
                    if !reader.pending.swap(true, Ordering::AcqRel) {
                        let _ = proxy.send_event(UserEvent::Output);
                    }
                }
                let _ = proxy.send_event(UserEvent::Exited);
            })
            .map_err(|e| e.to_string())?;
        if let Ok(input) = std::env::var("ANTTY_INPUT") {
            let writer = shared.clone();
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_millis(500));
                let _ = writer
                    .pty
                    .write_all(input.replace("\\n", "\r").replace('\n', "\r").as_bytes());
            });
        }
        self.shared = Some(shared);
        Ok(())
    }

    /// 表面大小或格子大小变了：重算行列，告诉终端和 PTY
    fn regrid(&mut self) {
        let Some(g) = &self.gfx else { return };
        let grid = g.renderer.grid_size();
        if grid == self.grid {
            return;
        }
        self.grid = grid;
        if let Some(s) = &self.shared {
            let m = g.renderer.metrics();
            let _ = s
                .term
                .lock()
                .unwrap()
                .resize(grid.0, grid.1, m.width, m.height);
            let size = g.window.inner_size();
            let _ = s
                .pty
                .resize(grid.0, grid.1, size.width as u16, size.height as u16);
        }
    }

    fn set_font_pt(&mut self, pt: f32) {
        self.font_pt = pt.clamp(6.0, 48.0);
        let px = self.font_px();
        let Some(g) = &mut self.gfx else { return };
        match SwashRasterizer::new(px) {
            Ok(r) => {
                g.renderer.set_rasterizer(Box::new(r));
                eprintln!("字号 {} 点（{px}px）", self.font_pt);
            }
            Err(e) => eprintln!("{e}"),
        }
        self.regrid();
        self.request_redraw();
    }

    fn request_redraw(&self) {
        if let Some(g) = &self.gfx {
            g.window.request_redraw();
        }
    }

    fn draw(&mut self) {
        let (Some(g), Some(s)) = (&mut self.gfx, &self.shared) else {
            return;
        };
        s.pending.store(false, Ordering::Release);
        let now = Instant::now();
        // 闲了很久之后的第一帧按一帧算，免得动画一步跳完
        let dt = (now - self.last_frame).min(Duration::from_millis(33));
        self.last_frame = now;
        let animation = {
            let mut t = s.term.lock().unwrap();
            let next = t.tick_images();
            if let Err(e) = self.rs.update(&t) {
                eprintln!("更新渲染快照失败：{e}");
                return;
            }
            g.renderer.collect_images(&self.rs, &t);
            next.filter(|_| !self.rs.images().is_empty())
        };
        self.wake_at = None;
        if self.glass {
            let size = g.window.inner_size();
            let density = std::env::var("ANTTY_GLASS_DENSITY")
                .ok()
                .and_then(|v| v.parse().ok())
                .unwrap_or(g.window.scale_factor() as f32);
            g.renderer.set_glass(Some(demo_scene(
                size.width as f32,
                size.height as f32,
                density,
                self.card,
            )));
        }
        match g.renderer.frame(&mut self.rs, dt) {
            Ok(info) => {
                if let Some(e) = g.renderer.take_glass_error() {
                    eprintln!("玻璃画不了：{e}");
                    self.glass = false;
                }
                if let Err(e) = g.surface.swap_buffers(&g.context) {
                    eprintln!("交换缓冲失败：{e}");
                }
                if let Some(e) = g.renderer.take_image_error() {
                    eprintln!("图片画不了：{e}");
                }
                let animation = animation.map_or(NextFrame::Idle, NextFrame::After);
                match info.next.earliest(animation) {
                    NextFrame::Vsync => g.window.request_redraw(),
                    NextFrame::After(d) => self.wake_at = Some(now + d),
                    NextFrame::Idle => {}
                }
            }
            Err(e) => eprintln!("画帧失败：{e}"),
        }
    }

    fn send(&mut self, bytes: &[u8]) {
        if bytes.is_empty() {
            return;
        }
        if let Some(g) = &mut self.gfx {
            // 有按键：光标常亮、闪烁重新计时
            g.renderer.poke();
        }
        if let Some(s) = &self.shared {
            // 打字时视口回到底部
            let _ = s.term.lock().unwrap().scroll_viewport_delta(isize::MAX / 2);
            let _ = s.pty.write_all(bytes);
        }
    }

    fn scroll(&mut self, rows: isize) {
        if let Some(s) = &self.shared {
            let _ = s.term.lock().unwrap().scroll_viewport_delta(rows);
        }
        self.request_redraw();
    }

    /// 沙盒自己的快捷键，处理了返回 true
    fn shortcut(&mut self, code: KeyCode) -> bool {
        let m = self.mods;
        if m.shift_key() && !m.control_key() {
            match code {
                KeyCode::PageUp => self.scroll(-(self.grid.1 as isize - 1)),
                KeyCode::PageDown => self.scroll(self.grid.1 as isize - 1),
                _ => return false,
            }
            return true;
        }
        if !(m.control_key() && m.shift_key()) {
            return false;
        }
        match code {
            KeyCode::Equal => self.set_font_pt(self.font_pt + 1.0),
            KeyCode::Minus => self.set_font_pt(self.font_pt - 1.0),
            KeyCode::Digit0 => self.set_font_pt(13.0),
            KeyCode::KeyG => {
                self.glass = !self.glass;
                if let Some(g) = &mut self.gfx {
                    g.renderer.set_glass(None);
                }
                self.request_redraw();
            }
            KeyCode::KeyC | KeyCode::KeyA | KeyCode::KeyB | KeyCode::KeyE => {
                let Some(g) = &mut self.gfx else { return true };
                let mut o = g.renderer.options();
                if code == KeyCode::KeyC {
                    o.cursor_style = match o.cursor_style {
                        CursorStyle::Auto => CursorStyle::Block,
                        CursorStyle::Block => CursorStyle::Soft,
                        CursorStyle::Soft => CursorStyle::Bar,
                        CursorStyle::Bar => CursorStyle::Underline,
                        CursorStyle::Underline => CursorStyle::Auto,
                    };
                    eprintln!("光标样式：{:?}", o.cursor_style);
                } else if code == KeyCode::KeyA {
                    o.cursor_animation = !o.cursor_animation;
                    eprintln!("光标动画：{}", if o.cursor_animation { "开" } else { "关" });
                } else if code == KeyCode::KeyB {
                    o.blink = !o.blink;
                    eprintln!("光标闪烁：{}", if o.blink { "开" } else { "关" });
                } else {
                    o.effect = match o.effect {
                        CursorEffect::None => CursorEffect::Rainbow,
                        CursorEffect::Rainbow => CursorEffect::Pulse,
                        CursorEffect::Pulse => CursorEffect::None,
                    };
                    eprintln!("光标特效：{:?}", o.effect);
                }
                g.renderer.set_options(o);
                self.request_redraw();
            }
            _ => return false,
        }
        true
    }

    fn key(&mut self, ev: &KeyEvent) {
        let PhysicalKey::Code(code) = ev.physical_key else {
            return;
        };
        if ev.state == ElementState::Pressed && self.shortcut(code) {
            return;
        }
        let text = match &ev.logical_key {
            WKey::Character(s) => s.to_string(),
            WKey::Named(NamedKey::Space) => " ".into(),
            _ => String::new(),
        };
        let unshifted = match ev.key_without_modifiers() {
            WKey::Character(s) => s.chars().next(),
            WKey::Named(NamedKey::Space) => Some(' '),
            _ => None,
        };
        let m = self.mods;
        let mods = Mods {
            shift: m.shift_key(),
            ctrl: m.control_key(),
            alt: m.alt_key(),
            meta: m.super_key(),
        };
        // 打出的字和不按 shift 时不同，说明 shift 被用掉了
        let consumed = Mods {
            shift: mods.shift && !text.is_empty() && text.chars().next() != unshifted,
            ..Mods::default()
        };
        let action = match (ev.state, ev.repeat) {
            (ElementState::Released, _) => KeyAction::Release,
            (_, true) => KeyAction::Repeat,
            _ => KeyAction::Press,
        };
        let Some(s) = &self.shared else { return };
        let bytes = {
            let t = s.term.lock().unwrap();
            self.enc.encode(
                &t,
                action,
                keymap::ghostty_key(code),
                mods,
                consumed,
                &text,
                unshifted,
            )
        };
        match bytes {
            Ok(b) => self.send(&b),
            Err(e) => eprintln!("按键编码失败：{e}"),
        }
    }
}

impl ApplicationHandler<UserEvent> for App {
    fn new_events(&mut self, _el: &ActiveEventLoop, cause: StartCause) {
        if let StartCause::ResumeTimeReached { .. } = cause {
            self.wake_at = None;
            self.request_redraw();
        }
    }

    fn about_to_wait(&mut self, el: &ActiveEventLoop) {
        // 有挂着的唤醒就睡到点，否则一直等事件
        el.set_control_flow(match self.wake_at {
            Some(t) => ControlFlow::WaitUntil(t),
            None => ControlFlow::Wait,
        });
    }

    fn resumed(&mut self, el: &ActiveEventLoop) {
        if self.gfx.is_some() {
            return;
        }
        match self.create_gfx(el) {
            Ok(g) => {
                self.grid = g.renderer.grid_size();
                self.gfx = Some(g);
                if let Err(e) = self.start_shell() {
                    self.error = Some(e);
                    el.exit();
                }
                self.request_redraw();
            }
            Err(e) => {
                self.error = Some(e);
                el.exit();
            }
        }
    }

    fn user_event(&mut self, el: &ActiveEventLoop, ev: UserEvent) {
        match ev {
            UserEvent::Output => self.request_redraw(),
            UserEvent::Exited => el.exit(),
        }
    }

    fn window_event(&mut self, el: &ActiveEventLoop, _id: WindowId, ev: WindowEvent) {
        match ev {
            WindowEvent::CloseRequested => el.exit(),
            WindowEvent::Resized(size) => {
                if let Some(g) = &mut self.gfx {
                    if let (Some(w), Some(h)) =
                        (NonZeroU32::new(size.width), NonZeroU32::new(size.height))
                    {
                        g.surface.resize(&g.context, w, h);
                    }
                    g.renderer.resize(size.width, size.height);
                }
                self.regrid();
                self.request_redraw();
            }
            WindowEvent::ScaleFactorChanged { .. } => self.set_font_pt(self.font_pt),
            WindowEvent::Focused(f) => {
                if let Some(g) = &mut self.gfx {
                    g.renderer.set_focused(f);
                }
                self.request_redraw();
            }
            WindowEvent::ModifiersChanged(m) => self.mods = m.state(),
            WindowEvent::KeyboardInput { event, .. } => self.key(&event),
            WindowEvent::Ime(Ime::Commit(text)) => self.send(text.as_bytes()),
            WindowEvent::MouseInput {
                state,
                button: winit::event::MouseButton::Left,
                ..
            } => self.dragging = self.glass && state == ElementState::Pressed,
            WindowEvent::CursorMoved { position, .. } => {
                let to = (position.x as f32, position.y as f32);
                if self.dragging {
                    self.card.0 += to.0 - self.mouse.0;
                    self.card.1 += to.1 - self.mouse.1;
                    self.request_redraw();
                }
                self.mouse = to;
            }
            WindowEvent::MouseWheel { delta, .. } => {
                let rows = match delta {
                    MouseScrollDelta::LineDelta(_, y) => (-y * 3.0) as isize,
                    MouseScrollDelta::PixelDelta(p) => {
                        let ch = self
                            .gfx
                            .as_ref()
                            .map_or(20, |g| g.renderer.metrics().height)
                            as f64;
                        (-p.y / ch) as isize
                    }
                };
                if rows != 0 {
                    self.scroll(rows);
                }
            }
            WindowEvent::RedrawRequested => self.draw(),
            _ => {}
        }
    }

    fn exiting(&mut self, _el: &ActiveEventLoop) {
        // 先放渲染器（要求上下文还在），再放 PTY（shell 收到 SIGHUP）
        self.gfx = None;
        self.shared = None;
    }
}

fn main() {
    let mut builder = EventLoop::<UserEvent>::with_user_event();
    // WSLg 没有 EGL：默认走 X11 + GLX
    if std::env::var_os("ANTTY_WAYLAND").is_none() {
        use winit::platform::x11::EventLoopBuilderExtX11;
        builder.with_x11();
    }
    let el = builder.build().expect("建事件循环失败");
    el.set_control_flow(ControlFlow::Wait);
    let mut app = match App::new(el.create_proxy()) {
        Ok(a) => a,
        Err(e) => {
            eprintln!("{e}");
            std::process::exit(1);
        }
    };
    if let Err(e) = el.run_app(&mut app) {
        eprintln!("事件循环出错：{e}");
    }
    if let Some(e) = app.error {
        eprintln!("{e}");
        std::process::exit(1);
    }
}
