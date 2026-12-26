//! Kitty 图片协议：解析、存储、摆放、动画都在 libghostty-vt 里，这里补上它不带的 PNG 解码，
//! 再把「屏幕上有哪些图、画在哪」和像素读出来给渲染器。
//!
//! 只收直接传输的数据（`t=d`）。让终端自己去读文件路径 / 共享内存的几种方式保持默认的关闭：路径是环境里或 SSH 远端的程序给的，
//! 库会按 App 的身份打开，等于让它们指使 App 读自己的私有文件。常见工具（kitten icat、yazi、chafa、timg）会先询问，不行就改走直接传输。

use core::ffi::c_void;
use core::{ptr, slice};
use std::sync::{Once, OnceLock};
use std::time::{Duration, Instant};

use crate::{Error, Terminal, check, sys};

/// 占位字符：程序用一片这样的格子标出图片的位置（虚拟摆放），格子本身不画字
pub const PLACEHOLDER: u32 = 0x10EEEE;

/// 画在哪一层，从下往上
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum ImageLayer {
    /// 格子背景色之下（默认背景之上）
    BelowBackground,
    /// 背景色之上、字之下
    BelowText,
    AboveText,
}

/// 屏幕上的一张图（或者占位格子拼出来的一条）。像素都是告诉终端的格子像素，不一定是屏幕像素
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ImagePlacement {
    pub image_id: u32,
    /// 像素的版本号：不会重复使用，换图、动画换帧都会变，可以直接当纹理缓存的键
    pub generation: u64,
    pub layer: ImageLayer,
    pub z: i32,
    /// 左上角在视口的哪一格，图有一部分在外面时可以是负的
    pub col: i32,
    pub row: i32,
    /// 离这格左上角多远
    pub offset: (u32, u32),
    /// 画多大
    pub size: (u32, u32),
    /// 只画图里的这一块：x、y、宽、高（图自己的像素）
    pub source: [u32; 4],
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ImageFormat {
    Rgb,
    Rgba,
    GrayAlpha,
    Gray,
}

impl ImageFormat {
    pub fn bytes_per_pixel(self) -> usize {
        match self {
            Self::Rgb => 3,
            Self::Rgba => 4,
            Self::GrayAlpha => 2,
            Self::Gray => 1,
        }
    }
}

/// 一张图现在的像素（动画是当前帧），没有行间填充，alpha 没有预乘
#[derive(Debug, Clone, Copy)]
pub struct ImagePixels<'a> {
    pub width: u32,
    pub height: u32,
    pub format: ImageFormat,
    pub bytes: &'a [u8],
}

impl Terminal {
    /// 打开图片：装 PNG 解码器（全进程一次），设存储上限（主屏、备用屏各算各的，超了丢最旧的）
    pub(crate) fn enable_images(&mut self) -> Result<(), Error> {
        static DECODER: Once = Once::new();
        DECODER.call_once(|| {
            let f: sys::GhosttySysDecodePngFn = Some(on_decode_png);
            // SAFETY: 函数指针类型的选项直接传值；函数是静态的
            let r = check(unsafe {
                sys::ghostty_sys_set(
                    sys::GhosttySysOption::GHOSTTY_SYS_OPT_DECODE_PNG,
                    f.map_or(ptr::null(), |f| f as *const c_void),
                )
            });
            debug_assert!(r.is_ok(), "{r:?}");
        });
        self.set_image_storage_limit(storage_limit())
    }

    /// 每个屏幕最多存多少字节的图；0 关掉图片协议
    pub fn set_image_storage_limit(&mut self, bytes: u64) -> Result<(), Error> {
        // SAFETY: 非指针类型的选项传值的指针
        check(unsafe {
            sys::ghostty_terminal_set(
                self.raw(),
                sys::GhosttyTerminalOption::GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_STORAGE_LIMIT,
                &bytes as *const u64 as *const c_void,
            )
        })
    }

    fn graphics(&self) -> Option<sys::GhosttyKittyGraphics> {
        let mut g: sys::GhosttyKittyGraphics = ptr::null_mut();
        // SAFETY: 输出类型照头文件
        check(unsafe {
            sys::ghostty_terminal_get(
                self.raw(),
                sys::GhosttyTerminalData::GHOSTTY_TERMINAL_DATA_KITTY_GRAPHICS,
                &mut g as *mut _ as *mut c_void,
            )
        })
        .ok()?;
        (!g.is_null()).then_some(g)
    }

    /// 让正在播放的动画走到现在该显示的帧，返回离下一次换帧还有多久（没有在播的是 None）。
    /// 每次准备画一帧时、更新渲染快照之前调一次。
    pub fn tick_images(&mut self) -> Option<Duration> {
        // 库要求一直用同一个只往前走的时钟
        static EPOCH: OnceLock<Instant> = OnceLock::new();
        let now = EPOCH.get_or_init(Instant::now).elapsed().as_millis() as u64;
        let g = self.graphics()?;
        let mut next = 0u64;
        // SAFETY: 句柄来自本终端，&mut self 保证没有人拿着图片的指针
        check(unsafe { sys::ghostty_kitty_graphics_animation_tick(g, now, &mut next) }).ok()?;
        Some(Duration::from_millis(next.saturating_sub(now)))
    }

    /// 图现在的像素和版本号；没有这张图、还没传完都是 None
    pub fn image_pixels(&self, id: u32) -> Option<(u64, ImagePixels<'_>)> {
        use sys::GhosttyKittyGraphicsImageData as D;
        let g = self.graphics()?;
        let (mut width, mut height, mut generation) = (0u32, 0u32, 0u64);
        let mut format = sys::GhosttyKittyImageFormat(0);
        let mut data = sys::GhosttyString {
            ptr: ptr::null(),
            len: 0,
        };
        // SAFETY: 句柄来自本终端；输出类型照头文件；像素到下次改终端之前有效，由返回值的生命周期保证
        let bytes = unsafe {
            let img = sys::ghostty_kitty_graphics_image(g, id);
            if img.is_null() {
                return None;
            }
            let get = |d: D, out: *mut c_void| {
                check(sys::ghostty_kitty_graphics_image_get(img, d, out)).ok()
            };
            get(
                D::GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_WIDTH,
                &mut width as *mut _ as *mut c_void,
            )?;
            get(
                D::GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_HEIGHT,
                &mut height as *mut _ as *mut c_void,
            )?;
            get(
                D::GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_FORMAT,
                &mut format as *mut _ as *mut c_void,
            )?;
            get(
                D::GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_GENERATION,
                &mut generation as *mut _ as *mut c_void,
            )?;
            get(
                D::GHOSTTY_KITTY_GRAPHICS_IMAGE_DATA_PIXELS,
                &mut data as *mut _ as *mut c_void,
            )?;
            if data.ptr.is_null() {
                return None;
            }
            slice::from_raw_parts(data.ptr, data.len)
        };
        let format = match format {
            sys::GhosttyKittyImageFormat::GHOSTTY_KITTY_IMAGE_FORMAT_RGB => ImageFormat::Rgb,
            sys::GhosttyKittyImageFormat::GHOSTTY_KITTY_IMAGE_FORMAT_RGBA => ImageFormat::Rgba,
            sys::GhosttyKittyImageFormat::GHOSTTY_KITTY_IMAGE_FORMAT_GRAY_ALPHA => {
                ImageFormat::GrayAlpha
            }
            sys::GhosttyKittyImageFormat::GHOSTTY_KITTY_IMAGE_FORMAT_GRAY => ImageFormat::Gray,
            _ => return None,
        };
        // 渲染器按尺寸读，长度对不上的不给
        let want = width as usize * height as usize * format.bytes_per_pixel();
        (want > 0 && bytes.len() == want).then_some((
            generation,
            ImagePixels {
                width,
                height,
                format,
                bytes,
            },
        ))
    }
}

/// 读迭代器里的全部摆放，按该画的先后排好
///
/// # Safety
/// `it` 是刚从渲染状态填好的图片迭代器
pub(crate) unsafe fn read_placements(
    it: sys::GhosttyRenderStateImageIterator,
    out: &mut Vec<ImagePlacement>,
) -> Result<(), Error> {
    use sys::GhosttyRenderStateImageData as D;
    // SAFETY: 调用方保证迭代器有效；每个输出类型照头文件
    unsafe {
        while sys::ghostty_render_state_image_iterator_next(it) {
            macro_rules! get {
                ($key:ident, $v:expr) => {{
                    let mut v = $v;
                    check(sys::ghostty_render_state_image_get(
                        it,
                        D::$key,
                        &mut v as *mut _ as *mut c_void,
                    ))?;
                    v
                }};
            }
            let protocol = get!(
                GHOSTTY_RENDER_STATE_IMAGE_DATA_PROTOCOL,
                sys::GhosttyImageProtocol(0)
            );
            if protocol != sys::GhosttyImageProtocol::GHOSTTY_IMAGE_PROTOCOL_KITTY {
                continue;
            }
            let layer = match get!(
                GHOSTTY_RENDER_STATE_IMAGE_DATA_LAYER,
                sys::GhosttyImageLayer(0)
            ) {
                sys::GhosttyImageLayer::GHOSTTY_IMAGE_LAYER_BELOW_BACKGROUND => {
                    ImageLayer::BelowBackground
                }
                sys::GhosttyImageLayer::GHOSTTY_IMAGE_LAYER_BELOW_TEXT => ImageLayer::BelowText,
                _ => ImageLayer::AboveText,
            };
            out.push(ImagePlacement {
                image_id: get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_IMAGE_ID, 0u32),
                generation: get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_IMAGE_GENERATION, 0u64),
                layer,
                z: get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_Z, 0i32),
                col: get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_VIEWPORT_COL, 0i32),
                row: get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_VIEWPORT_ROW, 0i32),
                offset: (
                    get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_CELL_OFFSET_X, 0u32),
                    get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_CELL_OFFSET_Y, 0u32),
                ),
                size: (
                    get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_PIXEL_WIDTH, 0u32),
                    get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_PIXEL_HEIGHT, 0u32),
                ),
                source: [
                    get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_X, 0u32),
                    get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_Y, 0u32),
                    get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_WIDTH, 0u32),
                    get!(GHOSTTY_RENDER_STATE_IMAGE_DATA_SOURCE_HEIGHT, 0u32),
                ],
            });
        }
    }
    // 库给的顺序不是画的顺序；同层同 z 的按图片编号，免得每帧谁盖住谁来回变
    out.sort_by_key(|p| (p.layer, p.z, p.image_id));
    Ok(())
}

/// 每个屏幕的图片存储上限：内存的 1/64，64 到 256 MB。一张 1200 万像素的照片解开是 48 MB
fn storage_limit() -> u64 {
    static LIMIT: OnceLock<u64> = OnceLock::new();
    *LIMIT.get_or_init(|| {
        // SAFETY: 只查系统参数
        let (pages, page) = unsafe {
            (
                libc::sysconf(libc::_SC_PHYS_PAGES),
                libc::sysconf(libc::_SC_PAGESIZE),
            )
        };
        let total = pages.max(0) as u64 * page.max(0) as u64;
        (total / 64).clamp(64 << 20, 256 << 20)
    })
}

unsafe extern "C" fn on_decode_png(
    _userdata: *mut c_void,
    allocator: *const sys::GhosttyAllocator,
    data: *const u8,
    len: usize,
    out: *mut sys::GhosttySysImage,
) -> bool {
    // SAFETY: data / len 由库给，回调期间有效；缓冲用库给的分配器分配，成功后归库，失败时自己放掉
    unsafe {
        let mut buf = (ptr::null_mut::<u8>(), 0usize);
        let size = decode_png(slice::from_raw_parts(data, len), storage_limit(), |n| {
            let p = sys::ghostty_alloc(allocator, n);
            if p.is_null() {
                return None;
            }
            p.write_bytes(0, n);
            buf = (p, n);
            Some(slice::from_raw_parts_mut(p, n))
        });
        match size {
            Some((width, height)) => {
                *out = sys::GhosttySysImage {
                    width,
                    height,
                    data: buf.0,
                    data_len: buf.1,
                };
                true
            }
            None => {
                if !buf.0.is_null() {
                    sys::ghostty_free(allocator, buf.0, buf.1);
                }
                false
            }
        }
    }
}

/// 解 PNG 成 RGBA，写进 `alloc(字节数)` 给的缓冲，返回（宽, 高）。解开超过 `limit` 字节的不解：
/// 几 KB 的 PNG 就能声称自己有几亿像素。
pub(crate) fn decode_png<'a>(
    data: &[u8],
    limit: u64,
    alloc: impl FnOnce(usize) -> Option<&'a mut [u8]>,
) -> Option<(u32, u32)> {
    let mut d = png::Decoder::new(std::io::Cursor::new(data));
    d.set_transformations(png::Transformations::normalize_to_color8());
    d.set_ignore_text_chunk(true);
    let mut r = d.read_info().ok()?;
    let (w, h) = (r.info().width, r.info().height);
    let bytes = w as u64 * h as u64 * 4;
    if bytes == 0 || bytes > limit {
        return None;
    }
    let out = alloc(bytes as usize)?;
    let color = r.output_color_type().0;
    if color == png::ColorType::Rgba {
        r.next_frame(out).ok()?;
        return Some((w, h));
    }
    let mut raw = vec![0u8; r.output_buffer_size()?];
    r.next_frame(&mut raw).ok()?;
    let px = out.as_chunks_mut::<4>().0.iter_mut();
    match color {
        png::ColorType::Rgb => px
            .zip(raw.as_chunks::<3>().0)
            .for_each(|(o, &[r, g, b])| *o = [r, g, b, 255]),
        png::ColorType::GrayscaleAlpha => px
            .zip(raw.as_chunks::<2>().0)
            .for_each(|(o, &[g, a])| *o = [g, g, g, a]),
        png::ColorType::Grayscale => px
            .zip(&raw)
            .for_each(|(o, &g)| *o = [g, g, g, 255]),
        // 调色板图已经展开成 RGB / RGBA
        _ => return None,
    }
    Some((w, h))
}

/// 去掉占位格子的字符（占位符和后面标行列号的附加符号），复制文字时用
pub(crate) fn strip_placeholders(s: String) -> String {
    let is_placeholder = |c: char| c as u32 == PLACEHOLDER;
    if !s.contains(is_placeholder) {
        return s;
    }
    let mut out = String::with_capacity(s.len());
    let mut after = false;
    for c in s.chars() {
        if is_placeholder(c) {
            after = true;
        } else if !(after && is_diacritic(c)) {
            after = false;
            out.push(c);
        }
    }
    out
}

/// Kitty 的 rowcolumn-diacritics 都落在这些组合附加符号的区段里
fn is_diacritic(c: char) -> bool {
    matches!(c as u32,
        0x300..=0x36F | 0x483..=0x487 | 0x591..=0x5C7 | 0x610..=0x61A | 0x64B..=0x65F | 0x6D6..=0x6ED
        | 0x730..=0x74A | 0x7EB..=0x7F3 | 0x816..=0x82D | 0x951..=0x954 | 0xF82..=0xF87
        | 0x135D..=0x135F | 0x17DD | 0x193A | 0x1A17 | 0x1A75..=0x1A7C | 0x1B6B..=0x1B73
        | 0x1CD0..=0x1CE0 | 0x1DC0..=0x1DFF | 0x20D0..=0x20F0 | 0x2CEF..=0x2CF1 | 0x2DE0..=0x2DFF
        | 0xA66F..=0xA67D | 0xA6F0..=0xA6F1 | 0xA8E0..=0xA8F1 | 0xAAB0..=0xAAC1 | 0xFE20..=0xFE26
        | 0x10A0F | 0x10A38 | 0x1D185..=0x1D189 | 0x1D1AA..=0x1D1AD | 0x1D242..=0x1D244)
}
