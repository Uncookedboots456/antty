use core::ffi::c_void;
use core::mem::MaybeUninit;
use core::ptr;

use crate::{Error, Rgb, check, sized, sys};

/// 选区两端在当前视口中的坐标（列, 行）。某端滚出视口外时为 None。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SelectionBounds {
    pub start: Option<(u16, u32)>,
    pub end: Option<(u16, u32)>,
}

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

    /// 设回滚最大行数（对应设置的 terminal.scrollbackRows）
    pub fn set_scrollback_max_lines(&mut self, lines: usize) -> Result<(), Error> {
        // SAFETY: 非指针类型的选项传值的指针
        check(unsafe {
            sys::ghostty_terminal_set(
                self.raw,
                sys::GhosttyTerminalOption::GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES,
                &lines as *const usize as *const c_void,
            )
        })
    }

    /// 当前终端的（列, 行）
    pub fn size(&self) -> Result<(u16, u16), Error> {
        let (mut cols, mut rows) = (0u16, 0u16);
        unsafe {
            check(sys::ghostty_terminal_get(
                self.raw,
                sys::GhosttyTerminalData::GHOSTTY_TERMINAL_DATA_COLS,
                &mut cols as *mut _ as *mut c_void,
            ))?;
            check(sys::ghostty_terminal_get(
                self.raw,
                sys::GhosttyTerminalData::GHOSTTY_TERMINAL_DATA_ROWS,
                &mut rows as *mut _ as *mut c_void,
            ))?;
        }
        Ok((cols, rows))
    }

    /// 当前是否处于备用屏（vim / less / htop / TUI 等全屏程序）
    pub fn is_alternate_screen(&self) -> Result<bool, Error> {
        let mut screen = sys::GhosttyTerminalScreen::GHOSTTY_TERMINAL_SCREEN_PRIMARY;
        unsafe {
            check(sys::ghostty_terminal_get(
                self.raw,
                sys::GhosttyTerminalData::GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN,
                &mut screen as *mut _ as *mut c_void,
            ))?;
        }
        Ok(screen == sys::GhosttyTerminalScreen::GHOSTTY_TERMINAL_SCREEN_ALTERNATE)
    }

    /// 程序当前是否开启了鼠标上报
    pub fn mouse_tracking(&self) -> Result<bool, Error> {
        let mut tracking = false;
        unsafe {
            check(sys::ghostty_terminal_get(
                self.raw,
                sys::GhosttyTerminalData::GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING,
                &mut tracking as *mut _ as *mut c_void,
            ))?;
        }
        Ok(tracking)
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

    /// 视口滚回最底（最新输出处）
    pub fn scroll_viewport_bottom(&mut self) -> Result<(), Error> {
        let sv = sys::GhosttyTerminalScrollViewport {
            tag: sys::GhosttyTerminalScrollViewportTag::GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM,
            value: sys::GhosttyTerminalScrollViewportValue { delta: 0 },
        };
        // SAFETY: 句柄有效
        check(unsafe { sys::ghostty_terminal_scroll_viewport(self.raw, sv) })
    }

    fn grid_ref_viewport(&self, col: u16, row: u32) -> Result<sys::GhosttyGridRef, Error> {
        let (cols, rows) = self.size()?;
        let x = col.min(cols.saturating_sub(1));
        let y = row.min(rows.saturating_sub(1) as u32);
        let pt = sys::GhosttyPoint {
            tag: sys::GhosttyPointTag::GHOSTTY_POINT_TAG_VIEWPORT,
            value: sys::GhosttyPointValue {
                coordinate: sys::GhosttyPointCoordinate { x, y },
            },
        };
        let mut out = MaybeUninit::<sys::GhosttyGridRef>::zeroed();
        // SAFETY: 句柄和输出指针有效
        unsafe {
            check(sys::ghostty_terminal_grid_ref(
                self.raw,
                pt,
                out.as_mut_ptr(),
            ))?;
            Ok(out.assume_init())
        }
    }

    fn active_selection(&self) -> Result<Option<sys::GhosttySelection>, Error> {
        let mut sel = MaybeUninit::<sys::GhosttySelection>::zeroed();
        // SAFETY: 句柄和输出指针有效
        let r = unsafe {
            sys::ghostty_terminal_get(
                self.raw,
                sys::GhosttyTerminalData::GHOSTTY_TERMINAL_DATA_SELECTION,
                sel.as_mut_ptr() as *mut c_void,
            )
        };
        match r {
            sys::GhosttyResult::GHOSTTY_SUCCESS => Ok(Some(unsafe { sel.assume_init() })),
            sys::GhosttyResult::GHOSTTY_NO_VALUE => Ok(None),
            other => Err(Error(other.0)),
        }
    }

    fn set_selection(&mut self, sel: Option<&sys::GhosttySelection>) -> Result<(), Error> {
        // SAFETY: 传 &GhosttySelection 设选区，传 NULL 清选区
        check(unsafe {
            sys::ghostty_terminal_set(
                self.raw,
                sys::GhosttyTerminalOption::GHOSTTY_TERMINAL_OPT_SELECTION,
                sel.map_or(ptr::null(), |s| s as *const _ as *const c_void),
            )
        })
    }

    /// 选中视口 (col, row) 所在的词；如果该处是空白，退回选中这一格。返回是否成功建立选区。
    pub fn select_word_at(&mut self, col: u16, row: u32) -> Result<bool, Error> {
        let gr = self.grid_ref_viewport(col, row)?;
        let mut opts = sized!(sys::GhosttyTerminalSelectWordOptions);
        opts.ref_ = gr;
        let mut sel = MaybeUninit::<sys::GhosttySelection>::zeroed();
        // SAFETY: 句柄有效
        let r = unsafe { sys::ghostty_terminal_select_word(self.raw, &opts, sel.as_mut_ptr()) };
        let selection = match r {
            sys::GhosttyResult::GHOSTTY_SUCCESS => unsafe { sel.assume_init() },
            sys::GhosttyResult::GHOSTTY_NO_VALUE => sys::GhosttySelection {
                start: gr,
                end: gr,
                rectangle: false,
            },
            other => return Err(Error(other.0)),
        };
        self.set_selection(Some(&selection))?;
        Ok(true)
    }

    /// 按视口起止格建立线性选区
    pub fn select_range(
        &mut self,
        start_col: u16,
        start_row: u32,
        end_col: u16,
        end_row: u32,
    ) -> Result<bool, Error> {
        let start = self.grid_ref_viewport(start_col, start_row)?;
        let end = self.grid_ref_viewport(end_col, end_row)?;
        let sel = sys::GhosttySelection {
            start,
            end,
            rectangle: false,
        };
        self.set_selection(Some(&sel))?;
        Ok(true)
    }

    /// 全选（当前屏幕与回滚全部内容）
    pub fn select_all(&mut self) -> Result<bool, Error> {
        let mut sel = MaybeUninit::<sys::GhosttySelection>::zeroed();
        let r = unsafe { sys::ghostty_terminal_select_all(self.raw, sel.as_mut_ptr()) };
        match r {
            sys::GhosttyResult::GHOSTTY_SUCCESS => {
                self.set_selection(Some(&unsafe { sel.assume_init() }))?;
                Ok(true)
            }
            sys::GhosttyResult::GHOSTTY_NO_VALUE => Ok(false),
            other => Err(Error(other.0)),
        }
    }

    /// 拖动选区手柄：把规范化（前→后）的起点或终点改到视口 (col, row)。
    /// 若拖过另一端，会自动保持合法范围；返回是否交换了起止端（手柄是否交叉）。
    pub fn update_selection_endpoint(
        &mut self,
        is_start: bool,
        col: u16,
        row: u32,
    ) -> Result<bool, Error> {
        let Some(cur) = self.active_selection()? else {
            return Ok(false);
        };
        let mut ordered = MaybeUninit::<sys::GhosttySelection>::zeroed();
        // SAFETY: cur 来自本终端
        let mut sel = unsafe {
            check(sys::ghostty_terminal_selection_ordered(
                self.raw,
                &cur,
                sys::GhosttySelectionOrder::GHOSTTY_SELECTION_ORDER_FORWARD,
                ordered.as_mut_ptr(),
            ))?;
            ordered.assume_init()
        };
        let gr = self.grid_ref_viewport(col, row)?;
        if is_start {
            sel.start = gr;
        } else {
            sel.end = gr;
        }
        // 判断拖动后是否交叉（反向），如果是则规范回 FORWARD 并告诉调用方交换正在拖的手柄
        let mut order = sys::GhosttySelectionOrder::GHOSTTY_SELECTION_ORDER_FORWARD;
        let swapped = unsafe {
            check(sys::ghostty_terminal_selection_order(
                self.raw, &sel, &mut order,
            ))?;
            order == sys::GhosttySelectionOrder::GHOSTTY_SELECTION_ORDER_REVERSE
        };
        if swapped {
            let mut norm = MaybeUninit::<sys::GhosttySelection>::zeroed();
            sel = unsafe {
                check(sys::ghostty_terminal_selection_ordered(
                    self.raw,
                    &sel,
                    sys::GhosttySelectionOrder::GHOSTTY_SELECTION_ORDER_FORWARD,
                    norm.as_mut_ptr(),
                ))?;
                norm.assume_init()
            };
        }
        self.set_selection(Some(&sel))?;
        Ok(swapped)
    }

    /// 清除选区
    pub fn clear_selection(&mut self) -> Result<(), Error> {
        self.set_selection(None)
    }

    /// 当前选区两端在视口里的坐标（起、终均已规范为前→后）
    pub fn selection_viewport_bounds(&self) -> Result<Option<SelectionBounds>, Error> {
        let Some(cur) = self.active_selection()? else {
            return Ok(None);
        };
        let mut ordered = MaybeUninit::<sys::GhosttySelection>::zeroed();
        let sel = unsafe {
            check(sys::ghostty_terminal_selection_ordered(
                self.raw,
                &cur,
                sys::GhosttySelectionOrder::GHOSTTY_SELECTION_ORDER_FORWARD,
                ordered.as_mut_ptr(),
            ))?;
            ordered.assume_init()
        };
        let to_vp = |gr: &sys::GhosttyGridRef| -> Result<Option<(u16, u32)>, Error> {
            let mut pt = sys::GhosttyPointCoordinate { x: 0, y: 0 };
            let r = unsafe {
                sys::ghostty_terminal_point_from_grid_ref(
                    self.raw,
                    gr,
                    sys::GhosttyPointTag::GHOSTTY_POINT_TAG_VIEWPORT,
                    &mut pt,
                )
            };
            match r {
                sys::GhosttyResult::GHOSTTY_SUCCESS => Ok(Some((pt.x, pt.y))),
                sys::GhosttyResult::GHOSTTY_NO_VALUE => Ok(None),
                other => Err(Error(other.0)),
            }
        };
        Ok(Some(SelectionBounds {
            start: to_vp(&sel.start)?,
            end: to_vp(&sel.end)?,
        }))
    }

    /// 导出当前选区的纯文本（自动合并折行、去掉行尾空白，和 Ghostty 复制行为一致）
    pub fn selected_text(&self) -> Result<Option<String>, Error> {
        let Some(sel) = self.active_selection()? else {
            return Ok(None);
        };
        let mut fmt = ptr::null_mut();
        // SAFETY: 句柄有效；formatter 在返回前释放
        unsafe {
            check(sys::ghostty_formatter_terminal_new(
                ptr::null(),
                &mut fmt,
                self.raw,
            ))?;
            let unwrap = true;
            let trim = true;
            let r_set = check(sys::ghostty_formatter_set(
                fmt,
                sys::GhosttyFormatterOption::GHOSTTY_FORMATTER_OPT_UNWRAP,
                &unwrap as *const bool as *const c_void,
            ))
            .and_then(|_| {
                check(sys::ghostty_formatter_set(
                    fmt,
                    sys::GhosttyFormatterOption::GHOSTTY_FORMATTER_OPT_TRIM,
                    &trim as *const bool as *const c_void,
                ))
            })
            .and_then(|_| {
                check(sys::ghostty_formatter_set(
                    fmt,
                    sys::GhosttyFormatterOption::GHOSTTY_FORMATTER_OPT_SELECTION,
                    &sel as *const _ as *const c_void,
                ))
            });
            if let Err(e) = r_set {
                sys::ghostty_formatter_free(fmt);
                return Err(e);
            }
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
            Ok(Some(text))
        }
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
