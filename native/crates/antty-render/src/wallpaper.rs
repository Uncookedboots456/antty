//! 终端背景图：一张图铺在底色之上、字之下。裁剪、模糊都在界面那边做好了，这里只按给的位置和不透明度贴上去。

use glow::HasContext;

use crate::cursor::Rect;
use crate::glass::{PX, QUAD_VS};
use crate::shaders::{self, GlFlavor};

const IMAGE_FS: &str = r#"
uniform sampler2D u_tex;
uniform vec4 u_place; // 图在画面里的位置：x、y、宽、高
uniform float u_opacity;
out vec4 o_color;
void main() { o_color = texture(u_tex, (frag_px() - u_place.xy) / u_place.zw) * u_opacity; }
"#;

pub(crate) struct Wallpaper {
    program: glow::Program,
    tex: glow::Texture,
    /// 图在表面里的位置（像素，可以比表面大）
    pub(crate) place: Rect,
    pub(crate) opacity: f32,
}

impl Wallpaper {
    /// `rgba`：预乘 alpha，从上到下一行接一行，正好 `w * h * 4` 字节
    pub(crate) fn new(
        gl: &glow::Context,
        flavor: GlFlavor,
        w: u32,
        h: u32,
        rgba: &[u8],
    ) -> Result<Self, String> {
        if w == 0 || h == 0 || rgba.len() as u64 != w as u64 * h as u64 * 4 {
            return Err(format!("背景图的数据不对：{w}×{h}，{} 字节", rgba.len()));
        }
        // SAFETY: 上下文在当前线程上；出错时删掉建好的对象
        unsafe {
            let max = gl.get_parameter_i32(glow::MAX_TEXTURE_SIZE) as u32;
            if w > max || h > max {
                return Err(format!("背景图 {w}×{h} 超过上限 {max}"));
            }
            let program = shaders::program(gl, flavor, QUAD_VS, &format!("{PX}{IMAGE_FS}"), false)?;
            let tex = match gl.create_texture() {
                Ok(t) => t,
                Err(e) => {
                    gl.delete_program(program);
                    return Err(e);
                }
            };
            gl.active_texture(glow::TEXTURE0);
            gl.bind_texture(glow::TEXTURE_2D, Some(tex));
            gl.tex_storage_2d(glow::TEXTURE_2D, 1, glow::RGBA8, w as i32, h as i32);
            // 图集按单字节对齐上传过，这里每行正好 4 的倍数，不用管对齐
            gl.tex_sub_image_2d(
                glow::TEXTURE_2D,
                0,
                0,
                0,
                w as i32,
                h as i32,
                glow::RGBA,
                glow::UNSIGNED_BYTE,
                glow::PixelUnpackData::Slice(Some(rgba)),
            );
            for (k, v) in [
                (glow::TEXTURE_MIN_FILTER, glow::LINEAR),
                (glow::TEXTURE_MAG_FILTER, glow::LINEAR),
                (glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE),
                (glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE),
            ] {
                gl.tex_parameter_i32(glow::TEXTURE_2D, k, v as i32);
            }
            Ok(Self {
                program,
                tex,
                place: Rect {
                    x: 0.0,
                    y: 0.0,
                    w: 0.0,
                    h: 0.0,
                },
                opacity: 0.0,
            })
        }
    }

    /// 贴在清过屏的底色上。混合要开着，VAO 由调用方绑好
    pub(crate) fn draw(&self, gl: &glow::Context, w: f32, h: f32) {
        let r = self.place;
        if r.w <= 0.0 || r.h <= 0.0 || self.opacity <= 0.0 {
            return;
        }
        // SAFETY: 上下文 current，对象是自己建的
        unsafe {
            let p = self.program;
            gl.active_texture(glow::TEXTURE0);
            gl.bind_texture(glow::TEXTURE_2D, Some(self.tex));
            gl.use_program(Some(p));
            for n in ["u_viewport", "u_viewport_fs"] {
                gl.uniform_2_f32(gl.get_uniform_location(p, n).as_ref(), w, h);
            }
            for n in ["u_bounds", "u_place"] {
                gl.uniform_4_f32(gl.get_uniform_location(p, n).as_ref(), r.x, r.y, r.w, r.h);
            }
            gl.uniform_1_f32(
                gl.get_uniform_location(p, "u_opacity").as_ref(),
                self.opacity,
            );
            gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
        }
    }

    pub(crate) fn destroy(&self, gl: &glow::Context) {
        // SAFETY: 自己建的对象，上下文 current
        unsafe {
            gl.delete_texture(self.tex);
            gl.delete_program(self.program);
        }
    }
}
