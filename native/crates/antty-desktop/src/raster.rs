//! 桌面沙盒的光栅器（swash）。只供预览：Android 上用 Paint，字体回退交给系统。
//! 主字体是 App 自带的 JetBrains Mono（app/src/main/assets/fonts），回退字体按顺序找第一个有这个字的。

use antty_render::{CellMetrics, FontStyle, GlyphPixels, RasterGlyph, Rasterizer};
use swash::scale::{Render, ScaleContext, Source, StrikeWith};
use swash::zeno::Format;
use swash::{CacheKey, FontRef};

struct Font {
    data: Vec<u8>,
    offset: u32,
    key: CacheKey,
}

impl Font {
    fn load(path: &str) -> Option<Self> {
        let data = std::fs::read(path).ok()?;
        let font = FontRef::from_index(&data, 0)?;
        let (offset, key) = (font.offset, font.key);
        Some(Self { data, offset, key })
    }

    fn as_ref(&self) -> FontRef<'_> {
        FontRef {
            data: &self.data,
            offset: self.offset,
            key: self.key,
        }
    }
}

pub struct SwashRasterizer {
    regular: Font,
    bold: Font,
    fallbacks: Vec<Font>,
    px: f32,
    metrics: CellMetrics,
    ctx: ScaleContext,
}

const ASSETS: &str = concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/../../../app/src/main/assets/fonts"
);

/// 回退字体：环境变量 ANTTY_FALLBACK_FONTS（冒号分隔）优先，否则用常见路径里存在的
const DEFAULT_FALLBACKS: &[&str] = &[
    "/usr/share/fonts/truetype/droid/DroidSansFallbackFull.ttf",
    "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
    "/usr/share/fonts/truetype/noto/NotoColorEmoji.ttf",
    "/usr/share/fonts/truetype/noto/NotoSansMono-Regular.ttf",
];

impl SwashRasterizer {
    /// `px`：字号（物理像素，即每 em 的像素数）
    pub fn new(px: f32) -> Result<Self, String> {
        let regular = Font::load(&format!("{ASSETS}/JetBrainsMono-Regular.ttf"))
            .ok_or("读不到 JetBrainsMono-Regular.ttf")?;
        let bold = Font::load(&format!("{ASSETS}/JetBrainsMono-Bold.ttf"))
            .ok_or("读不到 JetBrainsMono-Bold.ttf")?;
        let paths: Vec<String> = match std::env::var("ANTTY_FALLBACK_FONTS") {
            Ok(v) => v
                .split(':')
                .filter(|s| !s.is_empty())
                .map(String::from)
                .collect(),
            Err(_) => DEFAULT_FALLBACKS.iter().map(|s| s.to_string()).collect(),
        };
        let fallbacks = paths.iter().filter_map(|p| Font::load(p)).collect();

        let f = regular.as_ref();
        let m = f.metrics(&[]).scale(px);
        let advance = f
            .glyph_metrics(&[])
            .scale(px)
            .advance_width(f.charmap().map('M'));
        let width = advance.round().max(1.0) as u32;
        let height = (m.ascent + m.descent + m.leading).ceil().max(1.0) as u32;
        let baseline = (m.ascent + m.leading / 2.0).round() as u32;
        let stroke = (px / 14.0).round().max(1.0) as u32;
        let underline_top = (baseline as f32 - m.underline_offset)
            .round()
            .clamp(0.0, (height - stroke) as f32) as u32;
        let metrics = CellMetrics {
            width,
            height,
            baseline,
            underline_top,
            stroke,
        };
        Ok(Self {
            regular,
            bold,
            fallbacks,
            px,
            metrics,
            ctx: ScaleContext::new(),
        })
    }
}

impl Rasterizer for SwashRasterizer {
    fn metrics(&self) -> CellMetrics {
        self.metrics
    }

    fn rasterize(&mut self, text: &str, style: FontStyle, cells: u8) -> Option<RasterGlyph> {
        let ch = text.chars().next()?;
        if ch.is_whitespace() {
            return None;
        }
        let primary = if style.bold {
            &self.bold
        } else {
            &self.regular
        };
        // 先主字体，再按顺序找回退字体
        let (font, gid, is_primary) = std::iter::once((primary, true))
            .chain(self.fallbacks.iter().map(|f| (f, false)))
            .find_map(|(f, p)| {
                let gid = f.as_ref().charmap().map(ch);
                (gid != 0).then_some((f, gid, p))
            })?;
        let font = font.as_ref();
        let mut scaler = self.ctx.builder(font).size(self.px).hint(true).build();
        let image = Render::new(&[
            Source::ColorOutline(0),
            Source::ColorBitmap(StrikeWith::BestFit),
            Source::Outline,
        ])
        .format(Format::Alpha)
        .render(&mut scaler, gid)?;
        let (mut w, mut h) = (image.placement.width, image.placement.height);
        if w == 0 || h == 0 {
            return None;
        }
        let box_w = self.metrics.width * cells as u32;
        let mut left = image.placement.left;
        let mut top = image.placement.top;
        let mut pixels = match image.content {
            swash::scale::image::Content::Color => {
                let mut p = image.data;
                for px in p.as_chunks_mut::<4>().0 {
                    let a = px[3] as u16;
                    for c in &mut px[..3] {
                        *c = ((*c as u16 * a + 127) / 255) as u8;
                    }
                }
                GlyphPixels::Rgba(p)
            }
            _ => GlyphPixels::Alpha(image.data),
        };
        // 彩色位图（emoji）按固定尺寸存，缩到格子里
        if let GlyphPixels::Rgba(ref p) = pixels {
            let max_h = self.metrics.height;
            if w > box_w || h > max_h {
                let scale = (box_w as f32 / w as f32).min(max_h as f32 / h as f32);
                let (nw, nh) = (
                    ((w as f32 * scale).round() as u32).max(1),
                    ((h as f32 * scale).round() as u32).max(1),
                );
                pixels = GlyphPixels::Rgba(downscale(p, w, h, nw, nh));
                (w, h) = (nw, nh);
                top = self.metrics.baseline as i32 - ((self.metrics.height - nh) / 2) as i32;
                left = 0;
            }
        }
        // 回退字体的字（CJK 等）在占的格子里水平居中
        if !is_primary {
            left = (box_w as i32 - w as i32) / 2;
        }
        Some(RasterGlyph {
            width: w,
            height: h,
            left,
            top,
            pixels,
        })
    }
}

/// 简单的盒式缩小（预乘 RGBA）
fn downscale(src: &[u8], w: u32, h: u32, nw: u32, nh: u32) -> Vec<u8> {
    let mut out = vec![0u8; (nw * nh * 4) as usize];
    for y in 0..nh {
        for x in 0..nw {
            let (x0, x1) = (x * w / nw, ((x + 1) * w / nw).max(x * w / nw + 1));
            let (y0, y1) = (y * h / nh, ((y + 1) * h / nh).max(y * h / nh + 1));
            let mut acc = [0u32; 4];
            let mut n = 0;
            for sy in y0..y1.min(h) {
                for sx in x0..x1.min(w) {
                    let i = ((sy * w + sx) * 4) as usize;
                    for c in 0..4 {
                        acc[c] += src[i + c] as u32;
                    }
                    n += 1;
                }
            }
            let o = ((y * nw + x) * 4) as usize;
            for c in 0..4 {
                out[o + c] = (acc[c] / n.max(1)) as u8;
            }
        }
    }
    out
}
