use core::ffi::c_void;
use core::ptr;

use crate::{Error, Rgb, check, sys};

/// 终端的默认颜色（主题）。256 色调色板用 [`crate::xterm_palette`] 从 16 色拼出来。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Theme {
    pub foreground: Rgb,
    pub background: Rgb,
    /// None：光标用前景色
    pub cursor: Option<Rgb>,
    pub palette: [Rgb; 256],
}

/// 回调能碰到的状态。放在 Box 里，地址不随 Terminal 移动而变。
struct Effects {
    /// 程序查询的回应（光标位置、设备属性、模式查询……），等调用方写回 PTY
    responses: Vec<u8>,
}

/// 一个终端：VT 解析、网格、回滚都在 libghostty-vt 里。
/// 不是线程安全的（库本身不加锁），可以移到别的线程，但不能同时在两个线程里用。
pub struct Terminal {
    raw: sys::GhosttyTerminal,
    effects: Box<Effects>,
}

// SAFETY: libghostty-vt 不建线程、不用线程局部状态；回调只在 &mut self 的 write 里同步调用
unsafe impl Send for Terminal {}

unsafe extern "C" fn on_write_pty(
    _t: sys::GhosttyTerminal,
    userdata: *mut c_void,
    data: *const u8,
    len: usize,
) {
    // SAFETY: userdata 是我们设的 Box<Effects> 指针；回调只在 vt_write 期间同步调用，那时 Terminal 被 &mut 借着
    unsafe {
        let fx = &mut *(userdata as *mut Effects);
        fx.responses
            .extend_from_slice(core::slice::from_raw_parts(data, len));
    }
}

impl Terminal {
    pub fn new(cols: u16, rows: u16) -> Result<Self, Error> {
        let mut raw = ptr::null_mut();
        // SAFETY: allocator 传 NULL 用默认分配器；raw 是有效的输出指针
        check(unsafe { sys::ghostty_terminal_new(ptr::null(), &mut raw, cols, rows) })?;
        let mut t = Self {
            raw,
            effects: Box::new(Effects {
                responses: Vec::new(),
            }),
        };
        let ud = &mut *t.effects as *mut Effects as *const c_void;
        let cb: sys::GhosttyTerminalWritePtyFn = Some(on_write_pty);
        // SAFETY: 指针类型的选项直接传值（见 ghostty_terminal_set 的说明）；Box 活得和终端一样久
        unsafe {
            check(sys::ghostty_terminal_set(
                t.raw,
                sys::GhosttyTerminalOption::GHOSTTY_TERMINAL_OPT_USERDATA,
                ud,
            ))?;
            check(sys::ghostty_terminal_set(
                t.raw,
                sys::GhosttyTerminalOption::GHOSTTY_TERMINAL_OPT_WRITE_PTY,
                cb.map_or(ptr::null(), |f| f as *const c_void),
            ))?;
        }
        Ok(t)
    }

    /// 喂给终端程序写出的字节（来自 PTY）。不完整的 UTF-8 / 转义序列会留到下次接着解析。
    /// 写完后用 [`Self::take_responses`] 取出要回给程序的字节。
    pub fn write(&mut self, bytes: &[u8]) {
        // SAFETY: 指针和长度来自同一个切片
        unsafe { sys::ghostty_terminal_vt_write(self.raw, bytes.as_ptr(), bytes.len()) }
    }

    /// 取出（并清空）程序查询的回应，调用方把它们写回 PTY
    pub fn take_responses(&mut self) -> Vec<u8> {
        core::mem::take(&mut self.effects.responses)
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

    /// 设默认前景、背景、光标色和调色板（程序用 OSC 改过的颜色不受影响）
    pub fn set_theme(&mut self, theme: &Theme) -> Result<(), Error> {
        let fg: sys::GhosttyColorRgb = theme.foreground.into();
        let bg: sys::GhosttyColorRgb = theme.background.into();
        let cursor: Option<sys::GhosttyColorRgb> = theme.cursor.map(Into::into);
        let palette: [sys::GhosttyColorRgb; 256] = theme.palette.map(Into::into);
        use sys::GhosttyTerminalOption as O;
        // SAFETY: 非指针类型的选项传值的指针，库会拷走
        unsafe {
            check(sys::ghostty_terminal_set(
                self.raw,
                O::GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND,
                &fg as *const _ as *const c_void,
            ))?;
            check(sys::ghostty_terminal_set(
                self.raw,
                O::GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND,
                &bg as *const _ as *const c_void,
            ))?;
            check(sys::ghostty_terminal_set(
                self.raw,
                O::GHOSTTY_TERMINAL_OPT_COLOR_CURSOR,
                cursor
                    .as_ref()
                    .map_or(ptr::null(), |c| c as *const _ as *const c_void),
            ))?;
            check(sys::ghostty_terminal_set(
                self.raw,
                O::GHOSTTY_TERMINAL_OPT_COLOR_PALETTE,
                palette.as_ptr() as *const c_void,
            ))?;
        }
        Ok(())
    }

    /// 滚动视口：负数往上（看回滚），正数往下
    pub fn scroll_viewport_delta(&mut self, rows: isize) -> Result<(), Error> {
        let sv = sys::GhosttyTerminalScrollViewport {
            tag: sys::GhosttyTerminalScrollViewportTag::GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA,
            value: sys::GhosttyTerminalScrollViewportValue { delta: rows },
        };
        // SAFETY: 句柄有效
        check(unsafe { sys::ghostty_terminal_scroll_viewport(self.raw, sv) })
    }

    /// 查询一个模式现在是否打开。`ansi` 为 false 时是 DEC 私有模式（CSI ? n h），比如 2004 括号粘贴
    pub fn mode(&self, mode: u16, ansi: bool) -> Result<bool, Error> {
        // ghostty_mode_new 是头文件里的 static inline，bindgen 不生成：低 15 位是模式号，最高位表示 ANSI 模式
        let packed = (mode & 0x7FFF) | ((ansi as u16) << 15);
        let mut q = sys::GhosttyTerminalModeConfig {
            mode: packed,
            value: false,
        };
        // SAFETY: DATA_MODE 的输出类型是 GhosttyTerminalModeConfig，mode 已初始化
        check(unsafe {
            sys::ghostty_terminal_get(
                self.raw,
                sys::GhosttyTerminalData::GHOSTTY_TERMINAL_DATA_MODE,
                &mut q as *mut _ as *mut c_void,
            )
        })?;
        Ok(q.value)
    }

    /// 粘贴的文字编码成要写给程序的字节：程序开了括号粘贴（2004）就用 ESC[200~ … ESC[201~ 包起来，
    /// 没开就把换行换成回车；控制字符（ESC、NUL、DEL…）换成空格，免得粘贴内容伪造结束标记注入命令。
    pub fn encode_paste(&self, text: &str) -> Result<Vec<u8>, Error> {
        let bracketed = self.mode(2004, false)?;
        let mut data = text.as_bytes().to_vec();
        let mut needed = 0usize;
        // SAFETY: data 可写、长度对；第一次只问需要多大
        let r = unsafe {
            sys::ghostty_paste_encode(
                data.as_mut_ptr().cast(),
                data.len(),
                bracketed,
                ptr::null_mut(),
                0,
                &mut needed,
            )
        };
        if r != sys::GhosttyResult::GHOSTTY_OUT_OF_SPACE {
            check(r)?;
            return Ok(Vec::new());
        }
        let mut out = vec![0u8; needed];
        let mut written = 0usize;
        // SAFETY: 同上；重新编码改过的 data 结果相同（见头文件）
        check(unsafe {
            sys::ghostty_paste_encode(
                data.as_mut_ptr().cast(),
                data.len(),
                bracketed,
                out.as_mut_ptr(),
                out.len(),
                &mut written,
            )
        })?;
        out.truncate(written);
        Ok(out)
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
        // SAFETY: 句柄只在这里释放一次；释放后回调不会再被调用，effects 随后才释放
        unsafe { sys::ghostty_terminal_free(self.raw) }
    }
}
