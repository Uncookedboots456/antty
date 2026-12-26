use core::ffi::c_void;
use core::mem::MaybeUninit;
use core::ptr;

use crate::{Error, ImagePlacement, Rgb, Terminal, check, sized, sys};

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
    /// 光标在视口里的位置（列, 行）；滚走了看不见时为 None
    pub pos: Option<(u16, u16)>,
    pub visible: bool,
    pub blinking: bool,
    /// 程序在读密码（终端关了回显）：以后锁屏、录屏、给 Agent 看时可以据此遮挡
    pub password_input: bool,
    /// 光标停在宽字符的后半格
    pub wide_tail: bool,
    pub shape: CursorShape,
}

/// 格子的宽度属性
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Wide {
    Narrow,
    /// 宽字符本身（占这一格和右边一格）
    Wide,
    /// 宽字符的后半格：不画字
    SpacerTail,
    /// 行尾放不下宽字符时留的空格：不画字
    SpacerHead,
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

/// 一格的内容，交给回调；`codepoints` 只在回调里有效
pub struct CellView<'a> {
    pub col: u16,
    /// 这格的字素（一个或多个码点）；空格子为空切片
    pub codepoints: &'a [u32],
    pub style: sys::GhosttyStyle,
    pub wide: Wide,
    /// 解析好的前景色（调色板已查表；粗体变亮、反色不在这里处理）；None 用默认前景色
    pub fg: Option<Rgb>,
    /// 解析好的背景色；None 用默认背景色
    pub bg: Option<Rgb>,
    /// 该格是否在当前选区内
    pub selected: bool,
}

impl CellView<'_> {
    pub fn text(&self) -> String {
        self.codepoints
            .iter()
            .filter_map(|&c| char::from_u32(c))
            .collect()
    }

    fn flag(&self, f: sys::GhosttyStyleFlags) -> bool {
        self.style.flags & f != 0
    }
    pub fn bold(&self) -> bool {
        self.flag(sys::GHOSTTY_STYLE_FLAG_BOLD)
    }
    pub fn italic(&self) -> bool {
        self.flag(sys::GHOSTTY_STYLE_FLAG_ITALIC)
    }
    pub fn faint(&self) -> bool {
        self.flag(sys::GHOSTTY_STYLE_FLAG_FAINT)
    }
    pub fn inverse(&self) -> bool {
        self.flag(sys::GHOSTTY_STYLE_FLAG_INVERSE)
    }
    pub fn invisible(&self) -> bool {
        self.flag(sys::GHOSTTY_STYLE_FLAG_INVISIBLE)
    }
    pub fn strikethrough(&self) -> bool {
        self.flag(sys::GHOSTTY_STYLE_FLAG_STRIKETHROUGH)
    }
    /// 下划线样式（GhosttySgrUnderline：0 无、1 单线、2 双线、3 波浪、4 点、5 虚线）
    pub fn underline(&self) -> u16 {
        sys::ghostty_style_underline(&self.style)
    }

    /// 样式里写的前景色（调色板序号或真彩色），没解析
    pub fn fg_ref(&self) -> Option<ColorRef> {
        ColorRef::from_style(self.style.fg_color)
    }
}

/// 渲染快照：一次 `update` 把画一帧要的东西（行、格、光标、颜色）从终端拷出来，
/// 之后读快照不再需要终端，终端可以继续收数据。
pub struct RenderState {
    raw: sys::GhosttyRenderState,
    rows: sys::GhosttyRenderStateRowIterator,
    cells: sys::GhosttyRenderStateRowCells,
    image_iter: sys::GhosttyRenderStateImageIterator,
    images: Vec<ImagePlacement>,
    /// `images` 对应的版本号，没变就不用重读
    images_generation: u64,
    cell_px: (u32, u32),
}

// SAFETY: 同 Terminal
unsafe impl Send for RenderState {}

impl RenderState {
    pub fn new() -> Result<Self, Error> {
        let mut s = Self {
            raw: ptr::null_mut(),
            rows: ptr::null_mut(),
            cells: ptr::null_mut(),
            image_iter: ptr::null_mut(),
            images: Vec::new(),
            images_generation: 0,
            cell_px: (0, 0),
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
            check(sys::ghostty_render_state_image_iterator_new(
                ptr::null(),
                &mut s.image_iter,
            ))?;
        }
        Ok(s)
    }

    pub fn update(&mut self, term: &Terminal) -> Result<(), Error> {
        // SAFETY: 两个句柄都有效；&Terminal 保证这期间没有别人在写终端
        check(unsafe { sys::ghostty_render_state_update(self.raw, term.raw()) })?;
        self.cell_px = term.cell_px();
        self.update_images()
    }

    fn update_images(&mut self) -> Result<(), Error> {
        let mut generation = 0u64;
        self.get(
            sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_IMAGE_PLACEMENTS_GENERATION,
            &mut generation,
        )?;
        if generation == self.images_generation {
            return Ok(());
        }
        self.images.clear();
        // SAFETY: 句柄有效；迭代器由本对象持有并复用
        unsafe {
            check(sys::ghostty_render_state_get(
                self.raw,
                sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_IMAGE_ITERATOR,
                &mut self.image_iter as *mut _ as *mut c_void,
            ))?;
            crate::image::read_placements(self.image_iter, &mut self.images)?;
        }
        self.images_generation = generation;
        Ok(())
    }

    /// 屏幕上的图，已经按该画的先后排好
    pub fn images(&self) -> &[ImagePlacement] {
        &self.images
    }

    /// 取快照时终端认为的格子像素，[`ImagePlacement`] 的尺寸按它算；还没告诉过终端时是 0
    pub fn cell_px(&self) -> (u32, u32) {
        self.cell_px
    }

    fn get<T>(&self, data: sys::GhosttyRenderStateData, out: &mut T) -> Result<(), Error> {
        // SAFETY: 调用方保证 T 是 data 对应的类型
        check(unsafe {
            sys::ghostty_render_state_get(self.raw, data, out as *mut T as *mut c_void)
        })
    }

    /// 自上次 [`Self::clean`] 以来有没有变化（没有就可以不画）
    pub fn dirty(&self) -> Result<bool, Error> {
        let mut d = sys::GhosttyRenderStateDirty(0);
        self.get(
            sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_DIRTY,
            &mut d,
        )?;
        Ok(d != sys::GhosttyRenderStateDirty::GHOSTTY_RENDER_STATE_DIRTY_FALSE)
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

    /// （背景, 前景, 光标色（程序或主题设了才有）, 256 色调色板）
    pub fn colors(&self) -> Result<(Rgb, Rgb, Option<Rgb>, [Rgb; 256]), Error> {
        let mut c = sized!(sys::GhosttyRenderStateColors);
        self.get(
            sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_COLORS,
            &mut c,
        )?;
        Ok((
            c.background.into(),
            c.foreground.into(),
            c.cursor_has_value.then(|| c.cursor.into()),
            c.palette.map(Rgb::from),
        ))
    }

    /// 逐行逐格访问整个视口：`f(行号, 格)`。渲染器以后改成只走脏行。
    pub fn for_each_cell(&mut self, mut f: impl FnMut(u16, &CellView<'_>)) -> Result<(), Error> {
        use sys::GhosttyRenderStateRowCellsData as D;
        let mut buf = [0u32; 16];
        // SAFETY: 句柄都有效；行迭代器和格迭代器由本对象持有并复用；每个 get 的输出类型照头文件
        unsafe {
            check(sys::ghostty_render_state_get(
                self.raw,
                sys::GhosttyRenderStateData::GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR,
                &mut self.rows as *mut _ as *mut c_void,
            ))?;
            let mut y = 0u16;
            while sys::ghostty_render_state_row_iterator_next(self.rows) {
                let mut row_sel = sized!(sys::GhosttyRenderStateRowSelection);
                let sel_range = match sys::ghostty_render_state_row_get(
                    self.rows,
                    sys::GhosttyRenderStateRowData::GHOSTTY_RENDER_STATE_ROW_DATA_SELECTION,
                    &mut row_sel as *mut _ as *mut c_void,
                ) {
                    sys::GhosttyResult::GHOSTTY_SUCCESS => Some((row_sel.start_x, row_sel.end_x)),
                    sys::GhosttyResult::GHOSTTY_NO_VALUE => None,
                    r => return Err(Error(r.0)),
                };
                check(sys::ghostty_render_state_row_get(
                    self.rows,
                    sys::GhosttyRenderStateRowData::GHOSTTY_RENDER_STATE_ROW_DATA_CELLS,
                    &mut self.cells as *mut _ as *mut c_void,
                ))?;
                let mut x = 0u16;
                while sys::ghostty_render_state_row_cells_next(self.cells) {
                    let cells = self.cells;
                    let get = |d: D, out: *mut c_void| {
                        sys::ghostty_render_state_row_cells_get(cells, d, out)
                    };

                    let mut raw: sys::GhosttyCell = 0;
                    check(get(
                        D::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW,
                        &mut raw as *mut _ as *mut c_void,
                    ))?;
                    let mut wide = sys::GhosttyCellWide(0);
                    check(sys::ghostty_cell_get(
                        raw,
                        sys::GhosttyCellData::GHOSTTY_CELL_DATA_WIDE,
                        &mut wide as *mut _ as *mut c_void,
                    ))?;
                    let wide = match wide {
                        sys::GhosttyCellWide::GHOSTTY_CELL_WIDE_WIDE => Wide::Wide,
                        sys::GhosttyCellWide::GHOSTTY_CELL_WIDE_SPACER_TAIL => Wide::SpacerTail,
                        sys::GhosttyCellWide::GHOSTTY_CELL_WIDE_SPACER_HEAD => Wide::SpacerHead,
                        _ => Wide::Narrow,
                    };

                    let mut len = 0u32;
                    check(get(
                        D::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN,
                        &mut len as *mut _ as *mut c_void,
                    ))?;
                    let mut n = 0;
                    if len > 0 {
                        let mut cb = sys::GhosttyCodepointBuffer {
                            ptr: buf.as_mut_ptr(),
                            cap: buf.len(),
                            len: 0,
                        };
                        // 码点比缓冲多（很长的 emoji 组合序列）时库返回「缓冲不够」，但前 cap 个已经写好：
                        // 画前面这些就行，不能让一格拖垮整帧
                        match get(
                            D::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF,
                            &mut cb as *mut _ as *mut c_void,
                        ) {
                            sys::GhosttyResult::GHOSTTY_SUCCESS
                            | sys::GhosttyResult::GHOSTTY_OUT_OF_SPACE => {}
                            r => return Err(Error(r.0)),
                        }
                        n = cb.len.min(cb.cap);
                    }

                    let mut style = MaybeUninit::<sys::GhosttyStyle>::zeroed().assume_init();
                    check(get(
                        D::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE,
                        &mut style as *mut _ as *mut c_void,
                    ))?;

                    let color = |d: D| -> Result<Option<Rgb>, Error> {
                        let mut c = sys::GhosttyColorRgb { r: 0, g: 0, b: 0 };
                        match get(d, &mut c as *mut _ as *mut c_void) {
                            sys::GhosttyResult::GHOSTTY_SUCCESS => Ok(Some(c.into())),
                            sys::GhosttyResult::GHOSTTY_NO_VALUE => Ok(None),
                            r => Err(Error(r.0)),
                        }
                    };
                    let fg = color(D::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR)?;
                    let bg = color(D::GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR)?;

                    f(
                        y,
                        &CellView {
                            col: x,
                            codepoints: &buf[..n],
                            style,
                            wide,
                            fg,
                            bg,
                            selected: sel_range.is_some_and(|(s, e)| x >= s && x <= e),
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
            sys::ghostty_render_state_image_iterator_free(self.image_iter);
            sys::ghostty_render_state_row_cells_free(self.cells);
            sys::ghostty_render_state_row_iterator_free(self.rows);
            sys::ghostty_render_state_free(self.raw);
        }
    }
}
