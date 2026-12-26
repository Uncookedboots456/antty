//! 字形图集：一张 RGBA8 纹理，etagere 做矩形装箱。灰度字形存成预乘的白色（a,a,a,a），着色时乘前景色；
//! 彩色 emoji 原样存（预乘）。满了就整张清空、换大一号（最大 4096）重新填，这一帧的字形会重新光栅化。

use std::collections::HashMap;

use etagere::{AtlasAllocator, size2};
use glow::HasContext;

use crate::raster::{FontStyle, GlyphPixels, RasterGlyph, Rasterizer};

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct GlyphKey {
    pub text: String,
    pub style: FontStyle,
    pub cells: u8,
}

/// 图集里的一个字形
#[derive(Debug, Clone, Copy)]
pub struct AtlasGlyph {
    /// 图集里的像素位置
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
    pub left: i32,
    pub top: i32,
    pub color: bool,
}

pub struct Atlas {
    pub texture: glow::Texture,
    pub size: u32,
    alloc: AtlasAllocator,
    cache: HashMap<GlyphKey, Option<AtlasGlyph>>,
    /// 这一帧图集被清空过（调用方要重新构建这一帧的字形列表）
    pub reset: bool,
    /// 采样方式：平时一个像素对一个像素，画面正在缩放时才插值
    linear: bool,
}

const START: u32 = 1024;
const MAX: u32 = 4096;
/// 字形之间留 1 像素，免得采样串色
const GAP: u32 = 1;

impl Atlas {
    pub fn new(gl: &glow::Context) -> Result<Self, String> {
        // SAFETY: GL 上下文在当前线程上
        let texture = unsafe { gl.create_texture()? };
        let mut a = Self {
            texture,
            size: 0,
            alloc: AtlasAllocator::new(size2(1, 1)),
            cache: HashMap::new(),
            reset: false,
            linear: false,
        };
        a.recreate(gl, START);
        Ok(a)
    }

    fn recreate(&mut self, gl: &glow::Context, size: u32) {
        self.size = size;
        self.alloc = AtlasAllocator::new(size2(size as i32, size as i32));
        self.cache.clear();
        self.linear = false;
        // SAFETY: 纹理是我们建的
        unsafe {
            gl.bind_texture(glow::TEXTURE_2D, Some(self.texture));
            gl.tex_image_2d(
                glow::TEXTURE_2D,
                0,
                glow::RGBA8 as i32,
                size as i32,
                size as i32,
                0,
                glow::RGBA,
                glow::UNSIGNED_BYTE,
                glow::PixelUnpackData::Slice(None),
            );
            gl.tex_parameter_i32(
                glow::TEXTURE_2D,
                glow::TEXTURE_MIN_FILTER,
                glow::NEAREST as i32,
            );
            gl.tex_parameter_i32(
                glow::TEXTURE_2D,
                glow::TEXTURE_MAG_FILTER,
                glow::NEAREST as i32,
            );
            gl.tex_parameter_i32(
                glow::TEXTURE_2D,
                glow::TEXTURE_WRAP_S,
                glow::CLAMP_TO_EDGE as i32,
            );
            gl.tex_parameter_i32(
                glow::TEXTURE_2D,
                glow::TEXTURE_WRAP_T,
                glow::CLAMP_TO_EDGE as i32,
            );
        }
    }

    /// 换采样方式（见 `linear`），和现在一样就什么也不做
    pub fn set_linear(&mut self, gl: &glow::Context, linear: bool) {
        if self.linear == linear {
            return;
        }
        self.linear = linear;
        let f = if linear { glow::LINEAR } else { glow::NEAREST } as i32;
        // SAFETY: 纹理是我们建的
        unsafe {
            gl.bind_texture(glow::TEXTURE_2D, Some(self.texture));
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, f);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, f);
        }
    }

    /// 字号变了：清空重来
    pub fn clear(&mut self, gl: &glow::Context) {
        self.recreate(gl, self.size);
    }

    /// 取字形，没有就光栅化并上传。空白字形返回 None。
    pub fn get(
        &mut self,
        gl: &glow::Context,
        raster: &mut dyn Rasterizer,
        key: &GlyphKey,
    ) -> Option<AtlasGlyph> {
        if let Some(g) = self.cache.get(key) {
            return *g;
        }
        // 框线、方块、盲文等按格子画，不交给字体（字体里的接不上）
        let glyph = match crate::sprite::draw(&key.text, key.cells, raster.metrics()) {
            Some(g) => g,
            None => raster.rasterize(&key.text, key.style, key.cells),
        };
        let placed = glyph.and_then(|g| self.place(gl, g));
        self.cache.insert(key.clone(), placed);
        placed
    }

    fn place(&mut self, gl: &glow::Context, g: RasterGlyph) -> Option<AtlasGlyph> {
        if g.width == 0 || g.height == 0 {
            return None;
        }
        let want = size2((g.width + GAP) as i32, (g.height + GAP) as i32);
        let alloc = match self.alloc.allocate(want) {
            Some(a) => a,
            None => {
                // 满了：换大一号（或同样大小）清空重来，这一帧要重建
                let next = (self.size * 2).min(MAX);
                self.recreate(gl, next);
                self.reset = true;
                self.alloc.allocate(want)?
            }
        };
        let (x, y) = (alloc.rectangle.min.x as u32, alloc.rectangle.min.y as u32);
        let (rgba, color) = match g.pixels {
            GlyphPixels::Alpha(a) => (
                a.iter().flat_map(|&v| [v, v, v, v]).collect::<Vec<u8>>(),
                false,
            ),
            GlyphPixels::Rgba(p) => (p, true),
        };
        debug_assert_eq!(rgba.len(), (g.width * g.height * 4) as usize);
        // SAFETY: 纹理已绑定过；数据大小和宽高一致
        unsafe {
            gl.bind_texture(glow::TEXTURE_2D, Some(self.texture));
            gl.pixel_store_i32(glow::UNPACK_ALIGNMENT, 1);
            gl.tex_sub_image_2d(
                glow::TEXTURE_2D,
                0,
                x as i32,
                y as i32,
                g.width as i32,
                g.height as i32,
                glow::RGBA,
                glow::UNSIGNED_BYTE,
                glow::PixelUnpackData::Slice(Some(&rgba)),
            );
        }
        Some(AtlasGlyph {
            x,
            y,
            width: g.width,
            height: g.height,
            left: g.left,
            top: g.top,
            color,
        })
    }

    pub fn destroy(&self, gl: &glow::Context) {
        // SAFETY: 纹理是我们建的，只删一次
        unsafe { gl.delete_texture(self.texture) }
    }
}
