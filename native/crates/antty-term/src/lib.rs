//! antty 新终端引擎的内核封装：把 libghostty-vt 的 C 接口包成安全的 Rust 类型，再加上 PTY。
//!
//! - [`Terminal`]：VT 解析、网格、回滚（libghostty-vt），程序查询（光标位置、设备属性……）的回应攒在里面，由调用方写回 PTY
//! - [`RenderState`]：画一帧要的快照（行、格、光标、颜色），拷出来以后不再需要终端
//! - [`KeyEncoder`]：按键 → 发给程序的字节（跟着终端的 DECCKM、Kitty 键盘协议等模式走）
//! - [`Pty`]：openpty + fork/exec，Android 上用来起 proot，桌面沙盒里起 shell
//!
//! 这个 crate 不依赖 Android，桌面上能直接 `cargo test`。

use core::ffi::CStr;
use core::fmt;

pub use ghostty_vt_sys as sys;

mod image;
mod keys;
mod link;
mod mouse;
mod palette;
mod pty;
mod render;
mod terminal;

pub use antty_proc::{Child, Credentials};
pub use image::{ImageFormat, ImageLayer, ImagePixels, ImagePlacement, PLACEHOLDER};
pub use keys::{Key, KeyAction, KeyEncoder, Mods};
pub use mouse::{MouseAction, MouseButton, MouseEncoder, MouseSize};
pub use palette::xterm_palette;
pub use pty::{Pty, PtyWriter, SpawnSpec};
pub use render::{CellView, ColorRef, Cursor, CursorShape, RenderState, Wide};
pub use terminal::{Link, SelectionBounds, Terminal, Theme};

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

pub(crate) fn check(r: sys::GhosttyResult) -> Result<(), Error> {
    if r == sys::GhosttyResult::GHOSTTY_SUCCESS {
        Ok(())
    } else {
        Err(Error(r.0))
    }
}

/// 带 `size` 字段的结构体（C 里用 GHOSTTY_INIT_SIZED 初始化）：先清零，再把 size 设成结构体大小
macro_rules! sized {
    ($t:ty) => {{
        // SAFETY: 这些结构体都是纯数据（整数、布尔、颜色），全零是合法值
        #[allow(unused_unsafe)]
        let mut v: $t = unsafe { core::mem::MaybeUninit::<$t>::zeroed().assume_init() };
        v.size = core::mem::size_of::<$t>();
        v
    }};
}
pub(crate) use sized;

/// 运行时链接的 libghostty-vt 版本
pub fn libghostty_version() -> &'static str {
    // SAFETY: ghostty_version 返回静态的、以 NUL 结尾的字符串
    unsafe { CStr::from_ptr(sys::ghostty_version()) }
        .to_str()
        .unwrap_or("?")
}

/// 一个 24 位颜色
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Rgb {
    pub r: u8,
    pub g: u8,
    pub b: u8,
}

impl Rgb {
    pub const fn hex(v: u32) -> Self {
        Self {
            r: (v >> 16) as u8,
            g: (v >> 8) as u8,
            b: v as u8,
        }
    }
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

impl From<Rgb> for sys::GhosttyColorRgb {
    fn from(c: Rgb) -> Self {
        Self {
            r: c.r,
            g: c.g,
            b: c.b,
        }
    }
}

#[cfg(test)]
mod tests;
