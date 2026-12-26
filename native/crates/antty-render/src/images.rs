//! 程序画的图（Kitty 图片协议）：每张图一张纹理，按「背景色之下 / 字之下 / 字之上」三层插进一帧里画。
//!
//! 像素在终端锁里才读得到：[`Images::collect`] 在锁里把还没有纹理的图拷出来，上传等到画的时候。
//! 图的尺寸按告诉程序的格子像素算，和屏幕上的格子可能不一样大（终端大小固定、放大画面时），这里换算。

use antty_term::{ImageFormat, ImageLayer, ImagePixels, ImagePlacement, RenderState, Terminal};
use glow::HasContext;

use crate::shaders::{self, GlFlavor};

const IMAGE_VS: &str = r#"
layout(location = 0) in vec4 a_edges; // 左、上、右、下（像素）
layout(location = 1) in vec4 a_uv;    // u0, v0, u1, v1（归一化）
out vec2 v_uv;
void main() {
    vec2 c = corner();
    gl_Position = to_clip(mix(a_edges.xy, a_edges.zw, c));
    v_uv = mix(a_uv.xy, a_uv.zw, c);
}
"#;

const IMAGE_FS: &str = r#"
uniform sampler2D u_tex;
in vec2 v_uv;
out vec4 o_color;
void main() { o_color = texture(u_tex, v_uv); }
"#;

const FLOATS: usize = 8;

/// 离开屏幕的图最多留这么多字节的纹理：翻回来、来回切换不用重传
const SPARE_BYTES: usize = 32 << 20;

/// 图片像素按哪个尺度换到排版坐标
#[derive(Debug, Clone, Copy, PartialEq)]
pub(crate) struct Geometry {
    /// 网格左上角
    pub origin: (f32, f32),
    /// 屏幕上的格子像素
    pub cell: (f32, f32),
    /// 告诉程序的格子像素
    pub told: (u32, u32),
}

impl Geometry {
    /// 图的四条边：左、上、右、下。每条边单独从整数算，同一张图拆成的几条才不会露缝
    fn edges(&self, p: &ImagePlacement) -> [f32; 4] {
        let axis = |origin: f32, cell: f32, told: u32, at: i32, offset: u32, size: u32| {
            // 没告诉过程序格子多大：按一比一画
            let (k, step) = if told == 0 {
                (1.0, cell as f64)
            } else {
                (cell as f64 / told as f64, told as f64)
            };
            let start = at as f64 * step + offset as f64;
            let edge = |v: f64| (origin as f64 + v * k) as f32;
            (edge(start), edge(start + size as f64))
        };
        let (x0, x1) = axis(self.origin.0, self.cell.0, self.told.0, p.col, p.offset.0, p.size.0);
        let (y0, y1) = axis(self.origin.1, self.cell.1, self.told.1, p.row, p.offset.1, p.size.1);
        [x0, y0, x1, y1]
    }
}

struct Texture {
    tex: glow::Texture,
    generation: u64,
    /// 图原来的大小（纹理可能缩小过）
    image: (u32, u32),
    size: (u32, u32),
    /// 上次用到是第几帧
    used: u64,
}

impl Texture {
    fn bytes(&self) -> usize {
        // 加上各级缩小图
        self.size.0 as usize * self.size.1 as usize * 4 * 4 / 3
    }
}

struct Staged {
    generation: u64,
    image: (u32, u32),
    size: (u32, u32),
    /// 预乘 alpha 的 RGBA
    rgba: Vec<u8>,
}

/// 用同一张纹理连着画的一批
struct Batch {
    layer: ImageLayer,
    tex: glow::Texture,
    first: usize,
    count: usize,
}

pub(crate) struct Images {
    program: glow::Program,
    vbo: glow::Buffer,
    max_size: u32,
    textures: Vec<Texture>,
    staged: Vec<Staged>,
    /// 传不上去的图，不要每帧都试
    failed: Vec<u64>,
    error: Option<String>,
    frame: u64,
    batches: Vec<Batch>,
    data: Vec<f32>,
}

impl Images {
    pub(crate) fn new(gl: &glow::Context, flavor: GlFlavor) -> Result<Self, String> {
        // SAFETY: 上下文在当前线程上；出错时删掉建好的对象
        unsafe {
            let program = shaders::program(gl, flavor, IMAGE_VS, IMAGE_FS, false)?;
            let vbo = gl.create_buffer().inspect_err(|_| gl.delete_program(program))?;
            Ok(Self {
                program,
                vbo,
                max_size: gl.get_parameter_i32(glow::MAX_TEXTURE_SIZE).max(1) as u32,
                textures: Vec::new(),
                staged: Vec::new(),
                failed: Vec::new(),
                error: None,
                frame: 0,
                batches: Vec::new(),
                data: Vec::new(),
            })
        }
    }

    /// 把屏幕上还没有纹理的图拷出来。`rs` 是刚从 `term` 取的快照，中间没有放开过终端的锁
    pub(crate) fn collect(&mut self, rs: &RenderState, term: &Terminal) {
        self.failed
            .retain(|g| rs.images().iter().any(|p| p.generation == *g));
        for p in rs.images() {
            let g = p.generation;
            if self.textures.iter().any(|t| t.generation == g)
                || self.staged.iter().any(|s| s.generation == g)
                || self.failed.contains(&g)
            {
                continue;
            }
            // 还没传完的下一帧再看
            if let Some((generation, px)) = term.image_pixels(p.image_id)
                && generation == g
            {
                let (size, rgba) = premultiplied(&px, self.max_size);
                self.staged.push(Staged {
                    generation,
                    image: (px.width, px.height),
                    size,
                    rgba,
                });
            }
        }
    }

    /// 上传拷出来的像素，排好这一帧要画的
    pub(crate) fn prepare(&mut self, gl: &glow::Context, images: &[ImagePlacement], geo: Geometry) {
        self.frame += 1;
        for t in &mut self.textures {
            if images.iter().any(|p| p.generation == t.generation) {
                t.used = self.frame;
            }
        }
        for s in std::mem::take(&mut self.staged) {
            if let Err(e) = self.upload(gl, &s) {
                self.error = Some(e);
                self.failed.push(s.generation);
            }
        }
        self.drop_spare(gl);

        self.batches.clear();
        self.data.clear();
        for p in images {
            let Some(t) = self.textures.iter().find(|t| t.generation == p.generation) else {
                continue;
            };
            let first = self.data.len() / FLOATS;
            self.data.extend_from_slice(&geo.edges(p));
            self.data.extend_from_slice(&uv(p.source, t.image));
            match self.batches.last_mut() {
                Some(b) if b.layer == p.layer && b.tex == t.tex => b.count += 1,
                _ => self.batches.push(Batch {
                    layer: p.layer,
                    tex: t.tex,
                    first,
                    count: 1,
                }),
            }
        }
        if !self.data.is_empty() {
            // SAFETY: 上下文 current，缓冲是自己建的
            unsafe {
                gl.bind_buffer(glow::ARRAY_BUFFER, Some(self.vbo));
                gl.buffer_data_u8_slice(
                    glow::ARRAY_BUFFER,
                    crate::as_bytes(&self.data),
                    glow::STREAM_DRAW,
                );
            }
        }
    }

    fn upload(&mut self, gl: &glow::Context, s: &Staged) -> Result<(), String> {
        // 动画每帧大小一样：接着用上一帧的纹理
        let reuse = self
            .textures
            .iter()
            .position(|t| t.size == s.size && t.used != self.frame);
        let (w, h) = (s.size.0 as i32, s.size.1 as i32);
        // SAFETY: 上下文 current；像素长度在 premultiplied 里就是 w * h * 4
        unsafe {
            gl.active_texture(glow::TEXTURE0);
            let i = match reuse {
                Some(i) => {
                    gl.bind_texture(glow::TEXTURE_2D, Some(self.textures[i].tex));
                    i
                }
                None => {
                    while gl.get_error() != glow::NO_ERROR {}
                    let tex = gl.create_texture()?;
                    gl.bind_texture(glow::TEXTURE_2D, Some(tex));
                    let levels = s.size.0.max(s.size.1).ilog2() as i32 + 1;
                    gl.tex_storage_2d(glow::TEXTURE_2D, levels, glow::RGBA8, w, h);
                    let e = gl.get_error();
                    if e != glow::NO_ERROR {
                        gl.delete_texture(tex);
                        return Err(format!("{w}×{h} 的纹理建不出来（0x{e:x}）"));
                    }
                    for (k, v) in [
                        // 照片常常要缩小好几倍，不用缩小图会满是锯齿
                        (glow::TEXTURE_MIN_FILTER, glow::LINEAR_MIPMAP_LINEAR),
                        (glow::TEXTURE_MAG_FILTER, glow::LINEAR),
                        (glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE),
                        (glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE),
                    ] {
                        gl.tex_parameter_i32(glow::TEXTURE_2D, k, v as i32);
                    }
                    self.textures.push(Texture {
                        tex,
                        generation: 0,
                        image: (0, 0),
                        size: s.size,
                        used: 0,
                    });
                    self.textures.len() - 1
                }
            };
            gl.tex_sub_image_2d(
                glow::TEXTURE_2D,
                0,
                0,
                0,
                w,
                h,
                glow::RGBA,
                glow::UNSIGNED_BYTE,
                glow::PixelUnpackData::Slice(Some(&s.rgba)),
            );
            gl.generate_mipmap(glow::TEXTURE_2D);
            let t = &mut self.textures[i];
            t.generation = s.generation;
            t.image = s.image;
            t.used = self.frame;
        }
        Ok(())
    }

    /// 屏幕上不用的纹理超过上限就从最旧的开始删
    fn drop_spare(&mut self, gl: &glow::Context) {
        let mut spare: usize = self
            .textures
            .iter()
            .filter(|t| t.used != self.frame)
            .map(Texture::bytes)
            .sum();
        while spare > SPARE_BYTES {
            let Some(i) = (0..self.textures.len())
                .filter(|&i| self.textures[i].used != self.frame)
                .min_by_key(|&i| self.textures[i].used)
            else {
                return;
            };
            let t = self.textures.swap_remove(i);
            spare -= t.bytes();
            // SAFETY: 自己建的纹理，上下文 current
            unsafe { gl.delete_texture(t.tex) };
        }
    }

    pub(crate) fn take_error(&mut self) -> Option<String> {
        self.error.take()
    }

    pub(crate) fn is_empty(&self) -> bool {
        self.batches.is_empty()
    }

    /// 画一层。混合开着、VAO 绑好、裁剪设好，都由调用方负责
    pub(crate) fn draw(&self, gl: &glow::Context, layer: ImageLayer, w: f32, h: f32, xf: [f32; 3]) {
        if !self.batches.iter().any(|b| b.layer == layer) {
            return;
        }
        // SAFETY: 上下文 current，对象是自己建的
        unsafe {
            let p = self.program;
            gl.use_program(Some(p));
            gl.uniform_2_f32(gl.get_uniform_location(p, "u_viewport").as_ref(), w, h);
            crate::set_xf(gl, p, xf);
            gl.uniform_1_i32(gl.get_uniform_location(p, "u_tex").as_ref(), 0);
            gl.active_texture(glow::TEXTURE0);
            gl.bind_buffer(glow::ARRAY_BUFFER, Some(self.vbo));
            for b in self.batches.iter().filter(|b| b.layer == layer) {
                gl.bind_texture(glow::TEXTURE_2D, Some(b.tex));
                for loc in 0..2u32 {
                    gl.enable_vertex_attrib_array(loc);
                    let offset = (b.first * FLOATS + loc as usize * 4) * 4;
                    gl.vertex_attrib_pointer_f32(
                        loc,
                        4,
                        glow::FLOAT,
                        false,
                        (FLOATS * 4) as i32,
                        offset as i32,
                    );
                    gl.vertex_attrib_divisor(loc, 1);
                }
                gl.draw_arrays_instanced(glow::TRIANGLE_STRIP, 0, 4, b.count as i32);
            }
            gl.disable_vertex_attrib_array(0);
            gl.disable_vertex_attrib_array(1);
        }
    }

    pub(crate) fn destroy(&self, gl: &glow::Context) {
        // SAFETY: 自己建的对象，上下文 current
        unsafe {
            for t in &self.textures {
                gl.delete_texture(t.tex);
            }
            gl.delete_buffer(self.vbo);
            gl.delete_program(self.program);
        }
    }
}

/// 图里的一块 → 纹理坐标
fn uv(source: [u32; 4], image: (u32, u32)) -> [f32; 4] {
    let [x, y, w, h] = source.map(|v| v as f32);
    let (iw, ih) = (image.0.max(1) as f32, image.1.max(1) as f32);
    [x / iw, y / ih, (x + w) / iw, (y + h) / ih]
}

/// 换成预乘 alpha 的 RGBA。比纹理上限还大的图每隔几个像素取一个
fn premultiplied(px: &ImagePixels, max: u32) -> ((u32, u32), Vec<u8>) {
    let step = px.width.max(px.height).div_ceil(max.max(1)).max(1) as usize;
    let (w, h) = (px.width as usize, px.height as usize);
    let (tw, th) = (w.div_ceil(step), h.div_ceil(step));
    let bpp = px.format.bytes_per_pixel();
    let mut out = vec![0u8; tw * th * 4];
    let mul = |c: u8, a: u8| ((c as u32 * a as u32 + 127) / 255) as u8;
    let rows = px.bytes.chunks_exact(w * bpp).step_by(step);
    for (dst, src) in out.chunks_exact_mut(tw * 4).zip(rows) {
        let dst = dst.as_chunks_mut::<4>().0.iter_mut();
        let src = src.chunks_exact(bpp).step_by(step);
        match px.format {
            ImageFormat::Rgb => dst
                .zip(src)
                .for_each(|(d, s)| *d = [s[0], s[1], s[2], 255]),
            ImageFormat::Rgba => dst.zip(src).for_each(|(d, s)| {
                let a = s[3];
                *d = [mul(s[0], a), mul(s[1], a), mul(s[2], a), a];
            }),
            ImageFormat::GrayAlpha => dst.zip(src).for_each(|(d, s)| {
                let g = mul(s[0], s[1]);
                *d = [g, g, g, s[1]];
            }),
            ImageFormat::Gray => dst
                .zip(src)
                .for_each(|(d, s)| *d = [s[0], s[0], s[0], 255]),
        }
    }
    ((tw as u32, th as u32), out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn placement(col: i32, row: i32, offset: (u32, u32), size: (u32, u32)) -> ImagePlacement {
        ImagePlacement {
            image_id: 1,
            generation: 1,
            layer: ImageLayer::BelowText,
            z: -1,
            col,
            row,
            offset,
            size,
            source: [0, 0, size.0, size.1],
        }
    }

    #[test]
    fn edges_follow_the_cells_on_screen() {
        // 程序以为格子是 10×20，屏幕上画成 15×30：图跟着放大 1.5 倍，仍盖住同样的格子
        let g = Geometry {
            origin: (100.0, 50.0),
            cell: (15.0, 30.0),
            told: (10, 20),
        };
        assert_eq!(
            g.edges(&placement(2, 1, (0, 0), (40, 40))),
            [130.0, 80.0, 190.0, 140.0]
        );
        assert_eq!(
            g.edges(&placement(-1, -1, (5, 10), (10, 20))),
            [92.5, 35.0, 107.5, 65.0]
        );
        let unknown = Geometry { told: (0, 0), ..g };
        assert_eq!(
            unknown.edges(&placement(2, 1, (3, 4), (40, 40))),
            [133.0, 84.0, 173.0, 124.0]
        );
    }

    #[test]
    fn neighbouring_slices_share_an_edge() {
        let g = Geometry {
            origin: (3.0, 7.0),
            cell: (17.0, 37.0),
            told: (13, 29),
        };
        for row in 0..60 {
            let a = g.edges(&placement(0, row, (0, 0), (13, 29)));
            let b = g.edges(&placement(1, row + 1, (0, 0), (13, 29)));
            assert_eq!((a[2], a[3]), (b[0], b[1]), "{row}");
        }
    }

    #[test]
    fn pixels_become_premultiplied_rgba() {
        let run = |format, bytes: &[u8]| {
            let px = ImagePixels {
                width: 2,
                height: 1,
                format,
                bytes,
            };
            premultiplied(&px, 4096).1
        };
        assert_eq!(
            run(ImageFormat::Rgba, &[200, 100, 0, 128, 9, 9, 9, 0]),
            [100, 50, 0, 128, 0, 0, 0, 0]
        );
        assert_eq!(
            run(ImageFormat::Rgb, &[1, 2, 3, 4, 5, 6]),
            [1, 2, 3, 255, 4, 5, 6, 255]
        );
        assert_eq!(
            run(ImageFormat::GrayAlpha, &[200, 128, 7, 255]),
            [100, 100, 100, 128, 7, 7, 7, 255]
        );
        assert_eq!(
            run(ImageFormat::Gray, &[1, 2]),
            [1, 1, 1, 255, 2, 2, 2, 255]
        );
    }

    #[test]
    fn oversized_images_are_thinned_out() {
        let bytes: Vec<u8> = (0..5 * 3).collect();
        let px = ImagePixels {
            width: 5,
            height: 3,
            format: ImageFormat::Gray,
            bytes: &bytes,
        };
        let (size, rgba) = premultiplied(&px, 3);
        assert_eq!(size, (3, 2));
        let gray: Vec<u8> = rgba.chunks(4).map(|p| p[0]).collect();
        assert_eq!(gray, [0, 2, 4, 10, 12, 14]);
    }

    #[test]
    fn uv_picks_the_source_rect() {
        assert_eq!(uv([10, 20, 30, 40], (40, 80)), [0.25, 0.25, 1.0, 0.75]);
    }
}
