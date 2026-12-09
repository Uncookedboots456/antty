//! antty 新终端引擎的内核封装：把 libghostty-vt 的 C 接口包成安全的 Rust 类型。
//!
//! 阶段 0 只有终端本身（写入字节、改尺寸、导出纯文本）和渲染快照（光标、颜色、逐格读字和样式）。
//! PTY、按键编码、选择等以后按需要加。这个 crate 不依赖 Android，桌面上能直接 `cargo test`。

use core::ffi::{CStr, c_void};
use core::fmt;
use core::mem::{MaybeUninit, size_of};
use core::ptr;

pub use ghostty_vt_sys as sys;

/// libghostty-vt 返回的错误码（`GhosttyResult` 里除 SUCCESS 以外的值）
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Error(pub i32);

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let name = match sys::GhosttyResult(self.0) {
            sys::GhosttyResult::GHOSTTY_OUT_OF_MEMORY => "内存不足",
            sys::GhosttyResult::GHOSTTY_INVALID_VALUE => "参数无效",
            sys::GhosttyResult::GHOSTTY_OUT_OF_SPACE => "缓冲区不够",
            sys::GhosttyResult::GHOSTTY_NO_VALUE => "没有值",
            _ => "其它错误",
        };
        write!(f, "libghostty-vt：{name}（{}）", self.0)
    }
}

impl std::error::Error for Error {}

fn check(r: sys::GhosttyResult) -> Result<(), Error> {
    if r == sys::GhosttyResult::GHOSTTY_SUCCESS {
        Ok(())
    } else {
        Err(Error(r.0))
    }
}

/// 运行时链接的 libghostty-vt 版本
pub fn libghostty_version() -> &'static str {
    // SAFETY: ghostty_version 返回静态的、以 NUL 结尾的字符串
    unsafe { CStr::from_ptr(sys::ghostty_version()) }
        .to_str()
        .unwrap_or("?")
}

/// 带 `size` 字段的结构体（C 里用 GHOSTTY_INIT_SIZED 初始化）：先清零，再把 size 设成结构体大小
macro_rules! sized {
    ($t:ty) => {{
        // SAFETY: 这些结构体都是纯数据（整数、布尔、颜色），全零是合法值
        let mut v: $t = unsafe { MaybeUninit::<$t>::zeroed().assume_init() };
        v.size = size_of::<$t>();
        v
    }};
}

/// 一个终端：VT 解析、网格、回滚都在 libghostty-vt 里。
/// 不是线程安全的（库本身不加锁），可以移到别的线程，但不能同时在两个线程里用。
pub struct Terminal {
    raw: sys::GhosttyTerminal,
}

// SAFETY: libghostty-vt 不建线程、不用线程局部状态，终端句柄可以整体移交给另一个线程
unsafe impl Send for Terminal {}

impl Terminal {
    pub fn new(cols: u16, rows: u16) -> Result<Self, Error> {
        let mut raw = ptr::null_mut();
        // SAFETY: allocator 传 NULL 用默认分配器；raw 是有效的输出指针
        check(unsafe { sys::ghostty_terminal_new(ptr::null(), &mut raw, cols, rows) })?;
        Ok(Self { raw })
    }

    /// 喂给终端程序写出的字节（来自 PTY）。不完整的 UTF-8 / 转义序列会留到下次接着解析。
    pub fn write(&mut self, bytes: &[u8]) {
        // SAFETY: 指针和长度来自同一个切片
        unsafe { sys::ghostty_terminal_vt_write(self.raw, bytes.as_ptr(), bytes.len()) }
    }

    /// 改尺寸（会按 libghostty 的规则重排回滚）。像素尺寸用于回答程序的尺寸查询和图片排版。
    pub fn resize(
        &mut self,
        cols: u16,
        rows: u16,
        cell_w_px: u32,
        cell_h_px: u32,
    ) -> Result<(), Error> {
        // SAFETY: 句柄有效
        check(unsafe { sys::ghostty_terminal_resize(self.raw, cols, rows, cell_w_px, cell_h_px) })
    }

    /// 当前屏幕导出成纯文本（不带样式），测试和无障碍用
    pub fn plain_text(&self) -> Result<String, Error> {
        let mut fmt = ptr::null_mut();
        // SAFETY: 句柄有效；formatter 在本函数结束前释放
        unsafe {
            check(sys::ghostty_formatter_terminal_new(
                ptr::null(),
                &mut fmt,
                self.raw,
            ))?;
            let mut buf: *mut u8 = ptr::null_mut();
            let mut len = 0usize;
            let r = sys::ghostty_formatter_format_alloc(fmt, ptr::null(), &mut buf, &mut len);
            sys::ghostty_formatter_free(fmt);
            check(r)?;
            let text = if buf.is_null() {
                String::new()
            } else {
                String::from_utf8_lossy(core::slice::from_raw_parts(buf, len)).into_owned()
            };
            sys::ghostty_free(ptr::null(), buf, len);
            Ok(text)
        }
    }

    pub(crate) fn raw(&self) -> sys::GhosttyTerminal {
        self.raw
    }
}

impl Drop for Terminal {
    fn drop(&mut self) {
        // SAFETY: 句柄只在这里释放一次
        unsafe { sys::ghostty_terminal_free(self.raw) }
    }
}

/// 光标的形状（DECSCUSR 设的；渲染时还要看用户设置）
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CursorShape {
    Bar,
    Block,
    Underline,
    BlockHollow,
    Unknown(i32),
}

impl From<sys::GhosttyCursorStyle> for CursorShape {
    fn from(s: sys::GhosttyCursorStyle) -> Self {
        match s {
            sys::GhosttyCursorStyle::GHOSTTY_CURSOR_STYLE_BAR => Self::Bar,
            sys::GhosttyCursorStyle::GHOSTTY_CURSOR_STYLE_BLOCK => Self::Block,
            sys::GhosttyCursorStyle::GHOSTTY_CURSOR_STYLE_UNDERLINE => Self::Underline,
            sys::GhosttyCursorStyle::GHOSTTY_CURSOR_STYLE_BLOCK_HOLLOW => Self::BlockHollow,
            other => Self::Unknown(other.0),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Cursor {
    /// 光标在视口里的位置；滚走了看不见时为 None
    pub pos: Option<(u16, u16)>,
    pub visible: bool,
    pub blinking: bool,
    /// 程序在读密码（终端关了回显）：以后锁屏、录屏、给 Agent 看时可以据此遮挡
    pub password_input: bool,
    /// 光标停在宽字符的后半格
    pub wide_tail: bool,
    pub shape: CursorShape,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Rgb {
    pub r: u8,
    pub g: u8,
    pub b: u8,
}

impl From<sys::GhosttyColorRgb> for Rgb {
    fn from(c: sys::GhosttyColorRgb) -> Self {
        Self {
            r: c.r,
            g: c.g,
            b: c.b,
        }
    }
}

/// 一格的内容，交给回调；`codepoints` 只在回调里有效
pub struct CellView<'a> {
    pub col: u16,
    /// 这格的字素（一个或多个码点）；空格子为空切片
    pub codepoints: &'a [u32],
    pub style: sys::GhosttyStyle,
}

impl CellView<'_> {
    pub fn text(&self) -> String {
        self.codepoints
            .iter()
            .filter_map(|&c| char::from_u32(c))
            .collect()
    }

    pub fn bold(&self) -> bool {
        self.style.flags & sys::GHOSTTY_STYLE_FLAG_BOLD != 0
    }

    /// 前景色：调色板序号或真彩色；None 表示用默认前景色
    pub fn fg(&self) -> Option<ColorRef> {
        ColorRef::from_style(self.style.fg_color)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ColorRef {
    Palette(u8),
    Rgb(Rgb),
}

impl ColorRef {
    fn from_style(c: sys::GhosttyStyleColor) -> Option<Self> {
        // SAFETY: 按 tag 读联合体里对应的成员
        unsafe {
            match sys::GhosttyStyleColorTag(c.tag.into()) {
                sys::GhosttyStyleColorTag::GHOSTTY_STYLE_COLOR_PALETTE => {
                    Some(Self::Palette(c.value.palette))
                }
                sys::GhosttyStyleColorTag::GHOSTTY_STYLE_COLOR_RGB => {
                    Some(Self::Rgb(c.value.rgb.into()))
                }
                _ => None,
            }
        }
    }
}

/// 渲染快照：一次 `update` 把画一帧要的东西（行、格、光标、颜色）从终端拷出来，
/// 之后读快照不再需要终端，终端可以继续收数据。
pub struct RenderState {
    raw: sys::GhosttyRenderState,
    rows: sys::GhosttyRenderStateRowIterator,
    cells: sys::GhosttyRenderStateRowCells,
}

// SAFETY: 同 Terminal
unsafe impl Send for RenderState {}

impl RenderState {
    pub fn new() -> Result<Self, Error> {
        let mut s = Self {
            raw: ptr::null_mut(),
            rows: ptr::null_mut(),
            cells: ptr::null_mut(),
        };
        // SAFETY: 输出指针有效；中途失败时 Drop 会释放已经建好的部分（释放函数接受 NULL）
        unsafe {
            check(sys::ghostty_render_state_new(ptr::null(), &mut s.raw))?;
            check(sys::ghostty_render_state_row_iterator_new(
                ptr::null(),
                &mut s.rows,
            ))?;
            check(sys::ghostty_render_state_row_cells_new(
                ptr::null(),
                &mut s.cells,
            ))?;
        }
        Ok(s)
    }

    pub fn update(&mut self, term: &Terminal) -> Result<(), Error> {
        // SAFETY: 两个句柄都有效；&Terminal 保证这期间没有别人在写终端
        check(unsafe { sys::ghostty_render_state_update(self.raw, term.raw()) })
    }

    fn get<T>(&self, data: sys::GhosttyRenderStateData, out: &mut T) -> Result<(), Error> {
        // SAFETY: 调用方保证 T 是 data 对应的类型
        check(unsafe {
            sys::ghostty_render_state_get(self.raw, data, out as *mut T as *mut c_void)
        })
    }

    /// 视口的（列, 行）
    pub fn size(&self) -> Result<(u16, u16), Error> {
        let (mut cols, mut rows) = (0u16, 0u16);
        self.get(
            sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_COLS,
            &mut cols,
        )?;
        self.get(
            sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_ROWS,
            &mut rows,
        )?;
        Ok((cols, rows))
    }

    pub fn cursor(&self) -> Result<Cursor, Error> {
        let mut c = sized!(sys::GhosttyRenderStateCursor);
        self.get(
            sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_CURSOR,
            &mut c,
        )?;
        Ok(Cursor {
            pos: c.viewport_has_value.then_some((c.viewport_x, c.viewport_y)),
            visible: c.visible,
            blinking: c.blinking,
            password_input: c.password_input,
            wide_tail: c.wide_tail,
            shape: c.visual_style.into(),
        })
    }

    /// 背景、前景和 256 色调色板
    pub fn colors(&self) -> Result<(Rgb, Rgb, [Rgb; 256]), Error> {
        let mut c = sized!(sys::GhosttyRenderStateColors);
        self.get(
            sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_COLORS,
            &mut c,
        )?;
        Ok((
            c.background.into(),
            c.foreground.into(),
            c.palette.map(Rgb::from),
        ))
    }

    /// 逐行逐格访问整个视口：`f(行号, 格)`。渲染器以后改成只走脏行。
    pub fn for_each_cell(&mut self, mut f: impl FnMut(u16, &CellView<'_>)) -> Result<(), Error> {
        let mut buf = [0u32; 16];
        // SAFETY: 句柄都有效；行迭代器和格迭代器由本对象持有并复用
        unsafe {
            check(sys::ghostty_render_state_get(
                self.raw,
                sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR,
                &mut self.rows as *mut _ as *mut c_void,
            ))?;
            let mut y = 0u16;
            while sys::ghostty_render_state_row_iterator_next(self.rows) {
                check(sys::ghostty_render_state_row_get(
                    self.rows,
                    sys::GhosttyRenderStateRowData::GHOSTTY_RENDER_STATE_ROW_DATA_CELLS,
                    &mut self.cells as *mut _ as *mut c_void,
                ))?;
                let mut x = 0u16;
                while sys::ghostty_render_state_row_cells_next(self.cells) {
                    let mut len = 0u32;
                    check(sys::ghostty_render_state_row_cells_get(
                        self.cells,
                        sys::GhosttyRenderStateRowCellsData::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN,
                        &mut len as *mut _ as *mut c_void,
                    ))?;
                    let mut style = MaybeUninit::<sys::GhosttyStyle>::zeroed().assume_init();
                    check(sys::ghostty_render_state_row_cells_get(
                        self.cells,
                        sys::GhosttyRenderStateRowCellsData::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE,
                        &mut style as *mut _ as *mut c_void,
                    ))?;
                    let mut n = 0;
                    if len > 0 {
                        let mut cb = sys::GhosttyCodepointBuffer {
                            ptr: buf.as_mut_ptr(),
                            cap: buf.len(),
                            len: 0,
                        };
                        check(sys::ghostty_render_state_row_cells_get(
                            self.cells,
                            sys::GhosttyRenderStateRowCellsData::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF,
                            &mut cb as *mut _ as *mut c_void,
                        ))?;
                        n = cb.len.min(cb.cap);
                    }
                    f(
                        y,
                        &CellView {
                            col: x,
                            codepoints: &buf[..n],
                            style,
                        },
                    );
                    x += 1;
                }
                y += 1;
            }
        }
        Ok(())
    }

    /// 一帧画完后清掉全局和各行的脏标记
    pub fn clean(&mut self) -> Result<(), Error> {
        // SAFETY: 句柄有效
        check(unsafe { sys::ghostty_render_state_clean(self.raw) })
    }
}

impl Drop for RenderState {
    fn drop(&mut self) {
        // SAFETY: 每个句柄只在这里释放一次；释放函数接受 NULL
        unsafe {
            sys::ghostty_render_state_row_cells_free(self.cells);
            sys::ghostty_render_state_row_iterator_free(self.rows);
            sys::ghostty_render_state_free(self.raw);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_matches_headers() {
        let headers = CStr::from_bytes_with_nul(sys::GHOSTTY_VT_VERSION)
            .unwrap()
            .to_str()
            .unwrap();
        assert_eq!(libghostty_version(), headers);
    }

    #[test]
    fn plain_text_roundtrip() {
        let mut t = Terminal::new(40, 5).unwrap();
        t.write("Hello, \x1b[1;32mworld\x1b[0m!\r\n中文宽字符".as_bytes());
        let text = t.plain_text().unwrap();
        assert!(text.contains("Hello, world!"), "{text:?}");
        assert!(text.contains("中文宽字符"), "{text:?}");
    }

    #[test]
    fn split_utf8_and_escape_across_writes() {
        let mut t = Terminal::new(20, 3).unwrap();
        let bytes = "\x1b[31m中".as_bytes();
        for b in bytes {
            t.write(core::slice::from_ref(b));
        }
        assert!(t.plain_text().unwrap().contains('中'));
    }

    #[test]
    fn render_state_cells_cursor_and_styles() {
        let mut t = Terminal::new(40, 5).unwrap();
        t.write(b"Hello, \x1b[1;32mworld\x1b[0m!\r\n\x1b[38;2;255;128;0morange\x1b[0m \xe4\xb8\xad\r\n\x1b[4 q");
        let mut rs = RenderState::new().unwrap();
        rs.update(&t).unwrap();
        assert_eq!(rs.size().unwrap(), (40, 5));

        let cursor = rs.cursor().unwrap();
        assert_eq!(cursor.pos, Some((0, 2)));
        assert_eq!(cursor.shape, CursorShape::Underline); // DECSCUSR 4：稳定下划线
        assert!(!cursor.password_input);

        let (_, _, palette) = rs.colors().unwrap();
        let mut row0 = String::new();
        let mut w_style = None;
        let mut orange = None;
        let mut zhong_col = None;
        rs.for_each_cell(|y, c| match y {
            0 => {
                row0.push_str(&c.text());
                if c.col == 7 {
                    w_style = Some((c.bold(), c.fg()));
                }
            }
            1 => {
                if c.col == 0 {
                    orange = c.fg();
                }
                if c.text() == "中" {
                    zhong_col = Some(c.col);
                }
            }
            _ => {}
        })
        .unwrap();
        assert_eq!(row0.trim_end(), "Hello, world!");
        assert_eq!(w_style, Some((true, Some(ColorRef::Palette(2)))));
        assert_eq!(
            orange,
            Some(ColorRef::Rgb(Rgb {
                r: 255,
                g: 128,
                b: 0
            }))
        );
        assert_eq!(zhong_col, Some(7)); // "orange " 占 7 格
        let _ = palette[2];
        rs.clean().unwrap();
    }

    #[test]
    fn resize_keeps_content() {
        let mut t = Terminal::new(10, 3).unwrap();
        t.write(b"0123456789abc");
        t.resize(20, 3, 10, 20).unwrap();
        assert!(t.plain_text().unwrap().contains("0123456789abc"));
    }
}
