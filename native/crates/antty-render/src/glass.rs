//! 液态玻璃（设置里的界面主题 Liquid Glass，默认关）：终端先画进一张纹理，再在上面画玻璃片——折射、色散、模糊、染色、边缘高光。
//! 没有玻璃片时 [`crate::Renderer`] 完全不走这里，直接画到屏幕，和原来一样。
//!
//! 为什么在这里画：终端是单独一层 Surface，View 层的模糊和 RuntimeShader 读不到它的像素。
//! 玻璃片上的字和图标仍由 View 画，这里只画材质。
//!
//! 折射的公式（圆角矩形 SDF → 斜面 → 沿法线偏移取样、三通道错开、两道高光瓣）改编自
//! QWEA0/Liquid-Glass-Android 的 GlassLensRenderer.kt（MIT，见 licenses/MIT-liquid-glass-android.txt），
//! 从 AGSL 改写成 GLSL ES 3.00 / GLSL 3.30 的共同子集。模糊、阴影、底图是自己写的。

use glow::HasContext;

use crate::cursor::Rect;
use crate::shaders::{self, GlFlavor};

/// 模糊核（见 BLUR_FS）在缩小图上的 σ 和半径，单位像素
const SIGMA: f32 = 2.5;
const REACH: f32 = 7.0;

/// 模糊在多小的图上做（边长除以它）：核的大小不变，要糊得更开就缩得更小。取偶数，缩小时正好每 2×2 取一次样
fn down_factor(blur: f32) -> u32 {
    ((blur / SIGMA / 2.0).round() as u32 * 2).clamp(2, 16)
}

/// 一片玻璃，坐标是物理像素、左上为原点
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct GlassPane {
    pub rect: Rect,
    /// 圆角半径，画的时候夹到短边的一半
    pub radius: f32,
    /// 0 完全清楚，1 全用模糊过的背景（上面要放字的用大一点）
    pub frost: f32,
    /// 染色，直通 alpha：掺进玻璃里的颜色和分量
    pub tint: [f32; 4],
    /// 整片（连阴影）的不透明度，淡入淡出用
    pub alpha: f32,
    /// 只画在这个范围里（卡片滚出可见区的部分不画）；None 不限
    pub clip: Option<Rect>,
}

/// 所有玻璃片共用的光学参数，长度都是物理像素
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct GlassStyle {
    /// 边缘斜面的宽度，折射只发生在这条带里
    pub bevel: f32,
    /// 贴边处的最大偏移。超过 bevel / 2 时背景在边缘会翻折成倒影
    pub refract: f32,
    /// 三个颜色通道的偏移差，0 没有彩边
    pub dispersion: f32,
    /// 模糊的 σ
    pub blur: f32,
    /// 1 不变，大于 1 更鲜艳
    pub saturation: f32,
    /// 边缘高光强度
    pub specular: f32,
    /// 阴影：往外散多远、多浓
    pub shadow: f32,
    pub shadow_alpha: f32,
}

impl GlassStyle {
    /// `density`：每 dp 多少像素
    pub fn new(density: f32) -> Self {
        Self {
            bevel: 18.0 * density,
            refract: 16.0 * density,
            dispersion: 0.04,
            blur: 6.0 * density,
            saturation: 1.35,
            specular: 1.0,
            shadow: 16.0 * density,
            shadow_alpha: 0.32,
        }
    }
}

/// 终端底下的彩色光带。`strength` 0 就是纯背景色
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Backdrop {
    pub colors: [[f32; 3]; 3],
    pub strength: f32,
    /// 上下多高的一段放亮（像素）：玻璃都在那里；中间压暗，免得影响读字
    pub top: f32,
    pub bottom: f32,
    /// 光带按多高来排（像素）：键盘盖住下面时只算到键盘上沿
    pub height: f32,
}

/// 玻璃场景：画什么、长什么样
#[derive(Debug, Clone, PartialEq)]
pub struct GlassScene {
    pub panes: Vec<GlassPane>,
    pub style: GlassStyle,
    pub backdrop: Option<Backdrop>,
}

impl GlassScene {
    /// 开头几个数是整个场景的，后面每片玻璃一组
    pub const HEAD: usize = 15;
    pub const PANE: usize = 15;

    /// 从界面那边传来的一串数还原（顺序和 Kotlin 的 `ui/GlassScene.kt` 一致）：
    /// 密度、底图强度、上段、下段、高度、阴影浓度，三个光带颜色各 rgb；
    /// 每片：x y w h、圆角、磨砂、染色 rgba、不透明度、裁剪 x y w h。长度不对或有不是数的返回 None
    pub fn from_floats(v: &[f32]) -> Option<Self> {
        if v.len() < Self::HEAD
            || !(v.len() - Self::HEAD).is_multiple_of(Self::PANE)
            || v.iter().any(|f| !f.is_finite())
        {
            return None;
        }
        let (head, rest) = v.split_at(Self::HEAD);
        let rect = |r: &[f32]| Rect {
            x: r[0],
            y: r[1],
            w: r[2],
            h: r[3],
        };
        let rgb = |i: usize| [head[i], head[i + 1], head[i + 2]];
        let mut style = GlassStyle::new(head[0].clamp(0.5, 8.0));
        style.shadow_alpha = head[5].clamp(0.0, 1.0);
        Some(Self {
            panes: rest
                .as_chunks::<{ Self::PANE }>()
                .0
                .iter()
                .map(|p| GlassPane {
                    rect: rect(p),
                    radius: p[4],
                    frost: p[5],
                    tint: [p[6], p[7], p[8], p[9]],
                    alpha: p[10].clamp(0.0, 1.0),
                    clip: Some(rect(&p[11..])),
                })
                .collect(),
            style,
            backdrop: Some(Backdrop {
                colors: [rgb(6), rgb(9), rgb(12)],
                strength: head[1].clamp(0.0, 1.0),
                top: head[2],
                bottom: head[3],
                height: head[4].max(1.0),
            }),
        })
    }
}

/// 演示用的场景（桌面沙盒）：顶栏三片、一张批准卡片、底部输入行。
/// `density` 每 dp 多少像素；`card` 是卡片离默认位置的偏移（像素），拖动或自动移动用。
/// 颜色是 Tokyo Night，和设计稿 v1.1 的主屏对应
pub fn demo_scene(w: f32, h: f32, density: f32, card: (f32, f32)) -> GlassScene {
    let dp = |v: f32| v * density;
    let hex = |c: u32| [16, 8, 0].map(|s| ((c >> s) & 0xff) as f32 / 255.0);
    let dark = |a: f32| {
        let c = hex(0x1a1b26);
        [c[0], c[1], c[2], a]
    };
    let pane =
        |x: f32, y: f32, w: f32, h: f32, radius: f32, frost: f32, tint: [f32; 4]| GlassPane {
            rect: Rect { x, y, w, h },
            radius,
            frost,
            tint,
            alpha: 1.0,
            clip: None,
        };
    let m = dp(12.0);
    let bar = dp(44.0);
    let tabs = (w - m * 2.0 - (bar + dp(8.0)) * 2.0).max(bar);
    let card_h = dp(188.0);
    let input_y = h - m - dp(52.0);
    let mut accent = hex(0x39c5bb).to_vec();
    accent.push(0.55);
    GlassScene {
        panes: vec![
            pane(m, m, tabs, bar, bar * 0.5, 1.0, dark(0.12)),
            pane(
                w - m - bar * 2.0 - dp(8.0),
                m,
                bar,
                bar,
                bar * 0.5,
                1.0,
                dark(0.12),
            ),
            pane(w - m - bar, m, bar, bar, bar * 0.5, 1.0, dark(0.12)),
            pane(
                m,
                input_y,
                w - m * 2.0 - dp(60.0),
                dp(52.0),
                dp(26.0),
                1.0,
                dark(0.16),
            ),
            pane(
                w - m - dp(52.0),
                input_y,
                dp(52.0),
                dp(52.0),
                dp(26.0),
                0.2,
                [accent[0], accent[1], accent[2], accent[3]],
            ),
            pane(
                m + card.0,
                input_y - dp(12.0) - card_h + card.1,
                w - m * 2.0,
                card_h,
                dp(30.0),
                1.0,
                dark(0.26),
            ),
        ],
        style: GlassStyle::new(density),
        backdrop: Some(Backdrop {
            colors: [hex(0x39c5bb), hex(0x7aa2f7), hex(0xbb9af7)],
            strength: 0.8,
            top: dp(76.0),
            bottom: dp(280.0),
            height: h,
        }),
    }
}

fn intersect(a: Rect, b: Rect) -> Option<Rect> {
    let (x0, y0) = (a.x.max(b.x), a.y.max(b.y));
    let (x1, y1) = ((a.x + a.w).min(b.x + b.w), (a.y + a.h).min(b.y + b.h));
    (x1 > x0 && y1 > y0).then_some(Rect {
        x: x0,
        y: y0,
        w: x1 - x0,
        h: y1 - y0,
    })
}

/// 往四周扩 `m` 像素，再裁到画面里；完全在外面时返回 None
fn grow(r: Rect, m: f32, w: f32, h: f32) -> Option<Rect> {
    let (x0, y0) = ((r.x - m).max(0.0), (r.y - m).max(0.0));
    let (x1, y1) = ((r.x + r.w + m).min(w), (r.y + r.h + m).min(h));
    (x1 > x0 && y1 > y0).then_some(Rect {
        x: x0,
        y: y0,
        w: x1 - x0,
        h: y1 - y0,
    })
}

pub(crate) const PX: &str = r#"
uniform vec2 u_viewport_fs;
vec2 frag_px() { return vec2(gl_FragCoord.x, u_viewport_fs.y - gl_FragCoord.y); }
"#;

const BACKDROP_FS: &str = r#"
uniform vec3 u_bg;
uniform vec3 u_c0;
uniform vec3 u_c1;
uniform vec3 u_c2;
uniform vec4 u_shape; // 强度、上段高、下段高、总高
out vec4 o_color;
// 一条光带：中线是两个正弦叠出来的曲线，越往下越淡，上沿利落
float band(vec2 p, float y, float amp, float phase, float thick) {
    float line = y + amp * (sin(p.x * 4.2 + phase) + 0.4 * sin(p.x * 7.7 - phase));
    float d = p.y - line;
    return smoothstep(-0.004, 0.004, d) * exp(-max(d, 0.0) / thick);
}
void main() {
    vec2 px = frag_px();
    vec2 p = px / u_viewport_fs.x; // 按宽度归一，横竖屏形状一致
    float hgt = u_shape.w / u_viewport_fs.x;
    vec3 col = u_bg;
    col = mix(col, u_c1, 0.55 * band(p, -0.03, 0.03, 0.4, 0.34));
    col = mix(col, u_c0, 0.60 * band(p, 0.10, 0.045, 2.2, 0.20));
    col = mix(col, u_c2, 0.55 * band(p, hgt - 0.74, 0.05, 1.1, 0.30));
    col = mix(col, u_c0, 0.65 * band(p, hgt - 0.42, 0.05, 3.7, 0.26));
    col = mix(col, u_c1, 0.70 * band(p, hgt - 0.17, 0.04, 5.2, 0.30));
    float edge = max(1.0 - smoothstep(u_shape.y * 0.7, u_shape.y * 1.5, px.y),
                     u_shape.z > 1.0 ? smoothstep(u_shape.w - u_shape.z * 1.25, u_shape.w - u_shape.z * 0.8, px.y) : 0.0);
    o_color = vec4(mix(u_bg, col, u_shape.x * mix(0.22, 1.0, edge)), 1.0);
}
"#;

pub(crate) const QUAD_VS: &str = r#"
uniform vec4 u_bounds;
void main() { gl_Position = to_clip(u_bounds.xy + corner() * u_bounds.zw); }
"#;

const COPY_FS: &str = r#"
uniform sampler2D u_tex;
out vec4 o_color;
void main() { o_color = texture(u_tex, gl_FragCoord.xy / u_viewport_fs); }
"#;

/// 缩小：每次双线性取样盖 2×2 个源像素，u_scale / 2 见方次取样正好盖满
const DOWN_FS: &str = r#"
uniform sampler2D u_tex;
uniform vec2 u_texel; // 源图一个像素
uniform float u_scale;
out vec4 o_color;
void main() {
    vec2 base = (gl_FragCoord.xy - 0.5) * u_scale + 1.0;
    int n = int(u_scale) / 2;
    vec4 sum = vec4(0.0);
    for (int y = 0; y < n; y++)
        for (int x = 0; x < n; x++)
            sum += texture(u_tex, (base + 2.0 * vec2(float(x), float(y))) * u_texel);
    o_color = sum / float(n * n);
}
"#;

/// 高斯（σ = 2.5），13 个点用双线性并成 7 次取样；u_dir 是一个像素的横或竖
const BLUR_FS: &str = r#"
uniform sampler2D u_tex;
uniform vec2 u_texel;
uniform vec2 u_dir;
out vec4 o_color;
void main() {
    vec2 uv = gl_FragCoord.xy * u_texel;
    vec4 c = texture(u_tex, uv) * 0.161003;
    c += (texture(u_tex, uv + u_dir * 1.440286) + texture(u_tex, uv - u_dir * 1.440286)) * 0.265537;
    c += (texture(u_tex, uv + u_dir * 3.363547) + texture(u_tex, uv - u_dir * 3.363547)) * 0.123134;
    c += (texture(u_tex, uv + u_dir * 5.293178) + texture(u_tex, uv - u_dir * 5.293178)) * 0.030827;
    o_color = c;
}
"#;

const GLASS_FS: &str = r#"
uniform sampler2D u_scene;
uniform sampler2D u_blurred;
uniform vec4 u_pane;     // 中心 x、y，半宽、半高
uniform float u_corner;
uniform float u_frost;
uniform vec4 u_tint;
uniform vec2 u_soft_uv;  // 场景的 uv → 缩小图的 uv
uniform vec4 u_lens;     // 斜面宽、偏移、色散、饱和度
uniform vec3 u_light;    // 光的方向 x、y，强度
uniform vec2 u_shadow;   // 散开多远、浓度
uniform float u_alpha;
out vec4 o_color;

float sd_round(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + r;
    return length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}
vec2 to_uv(vec2 px) {
    vec2 c = clamp(px, vec2(0.5), u_viewport_fs - 0.5) / u_viewport_fs;
    return vec2(c.x, 1.0 - c.y);
}
vec3 behind(vec2 px, float frost) {
    vec2 uv = to_uv(px);
    if (frost <= 0.0) return texture(u_scene, uv).rgb;
    vec3 soft = texture(u_blurred, uv * u_soft_uv).rgb;
    if (frost >= 1.0) return soft;
    return mix(texture(u_scene, uv).rgb, soft, frost);
}
void main() {
    vec2 px = frag_px();
    vec2 p = px - u_pane.xy;
    vec2 b = u_pane.zw;
    float d = sd_round(p, b, u_corner);
    float cov = clamp(0.5 - d, 0.0, 1.0);

    // 阴影只落在玻璃外面，往下偏一点
    float sd = sd_round(p - vec2(0.0, u_shadow.x * 0.35), b, u_corner);
    float fall = clamp(1.0 - max(sd, 0.0) / max(u_shadow.x, 1.0), 0.0, 1.0);
    float shadow = u_shadow.y * fall * fall * (1.0 - cov);
    if (cov <= 0.0) { o_color = vec4(0.0, 0.0, 0.0, shadow * u_alpha); return; }

    // 离边越近斜面越陡；沿法线往里取样，边缘就成了里侧背景的压缩像
    float edge = 1.0 - clamp(-d / max(u_lens.x, 1.0), 0.0, 1.0);
    float slope = edge * edge;
    vec2 n = vec2(0.0, -1.0);
    vec3 col;
    if (slope > 0.0) {
        n = vec2(sd_round(p + vec2(1.0, 0.0), b, u_corner) - sd_round(p - vec2(1.0, 0.0), b, u_corner),
                 sd_round(p + vec2(0.0, 1.0), b, u_corner) - sd_round(p - vec2(0.0, 1.0), b, u_corner));
        n /= max(length(n), 1e-4);
        vec2 off = -n * slope * u_lens.y;
        // 越靠边越清透：折射和彩边只有清楚的像才看得见，字都在中间，不受影响
        float frost = u_frost * (1.0 - 0.85 * smoothstep(0.05, 0.55, slope));
        float disp = u_lens.z * slope;
        if (disp > 0.004) {
            col = vec3(behind(px + off * (1.0 - disp), frost).r, behind(px + off, frost).g, behind(px + off * (1.0 + disp), frost).b);
        } else {
            col = behind(px + off, frost);
        }
    } else {
        col = behind(px, u_frost);
    }

    float lum = dot(col, vec3(0.2126, 0.7152, 0.0722));
    col = clamp(mix(vec3(lum), col, u_lens.w), 0.0, 1.0);
    col = mix(col, u_tint.rgb, u_tint.a);

    // 高光：迎光、背光两道对称的亮线，迎光侧里面再带一点辉光；侧面归零，不是一圈死描边
    float facing = dot(n, -u_light.xy);
    float front = pow(max(facing, 0.0), 3.0);
    float back = pow(max(-facing, 0.0), 3.0);
    float line_w = max(u_lens.x * 0.055, 1.5);
    float hair = clamp(1.0 - abs(d + line_w * 0.6) / line_w, 0.0, 1.0);
    float glow = slope * slope * front;
    col += vec3(u_light.z * (hair * (0.12 + 0.62 * (front + back)) + glow * 0.16));

    col = clamp(col, 0.0, 1.0);
    o_color = vec4(col * cov, cov + shadow) * u_alpha;
}
"#;

struct Target {
    fbo: glow::Framebuffer,
    tex: glow::Texture,
    w: u32,
    h: u32,
}

impl Target {
    fn new(gl: &glow::Context, w: u32, h: u32) -> Result<Self, String> {
        // SAFETY: 上下文在当前线程上；出错时删掉建好的对象
        unsafe {
            let tex = gl.create_texture()?;
            gl.active_texture(glow::TEXTURE0);
            gl.bind_texture(glow::TEXTURE_2D, Some(tex));
            gl.tex_storage_2d(glow::TEXTURE_2D, 1, glow::RGBA8, w as i32, h as i32);
            for (k, v) in [
                (glow::TEXTURE_MIN_FILTER, glow::LINEAR),
                (glow::TEXTURE_MAG_FILTER, glow::LINEAR),
                (glow::TEXTURE_WRAP_S, glow::CLAMP_TO_EDGE),
                (glow::TEXTURE_WRAP_T, glow::CLAMP_TO_EDGE),
            ] {
                gl.tex_parameter_i32(glow::TEXTURE_2D, k, v as i32);
            }
            let fbo = match gl.create_framebuffer() {
                Ok(f) => f,
                Err(e) => {
                    gl.delete_texture(tex);
                    return Err(e);
                }
            };
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(fbo));
            gl.framebuffer_texture_2d(
                glow::FRAMEBUFFER,
                glow::COLOR_ATTACHMENT0,
                glow::TEXTURE_2D,
                Some(tex),
                0,
            );
            let status = gl.check_framebuffer_status(glow::FRAMEBUFFER);
            gl.bind_framebuffer(glow::FRAMEBUFFER, None);
            let t = Self { fbo, tex, w, h };
            if status != glow::FRAMEBUFFER_COMPLETE {
                t.destroy(gl);
                return Err(format!("玻璃的离屏缓冲不完整：{status:#x}"));
            }
            Ok(t)
        }
    }

    fn destroy(&self, gl: &glow::Context) {
        // SAFETY: 对象是自己建的，上下文 current
        unsafe {
            gl.delete_framebuffer(self.fbo);
            gl.delete_texture(self.tex);
        }
    }
}

/// GL 对象。第一次有玻璃片时才建
pub(crate) struct GlassLayer {
    flavor: GlFlavor,
    backdrop: glow::Program,
    copy: glow::Program,
    down: glow::Program,
    blur: glow::Program,
    glass: glow::Program,
    scene: Option<Target>,
    small: Option<[Target; 2]>,
    down_by: u32,
    /// 画好的底图（长宽各一半，光带都很柔和）和画它时的参数：参数没变就不重画
    baked: Option<(Target, BackdropKey)>,
}

/// 背景色、底图参数、画面大小
type BackdropKey = ([f32; 3], Backdrop, u32, u32);

impl GlassLayer {
    pub(crate) fn new(gl: &glow::Context, flavor: GlFlavor) -> Result<Self, String> {
        let mut made: Vec<glow::Program> = Vec::new();
        for fs in [BACKDROP_FS, COPY_FS, DOWN_FS, BLUR_FS, GLASS_FS] {
            match shaders::program(gl, flavor, QUAD_VS, &format!("{PX}{fs}"), false) {
                Ok(p) => made.push(p),
                Err(e) => {
                    for p in made {
                        // SAFETY: 刚建的程序
                        unsafe { gl.delete_program(p) };
                    }
                    return Err(e);
                }
            }
        }
        Ok(Self {
            flavor,
            backdrop: made[0],
            copy: made[1],
            down: made[2],
            blur: made[3],
            glass: made[4],
            scene: None,
            small: None,
            down_by: 1,
            baked: None,
        })
    }

    /// 之后的绘制都进场景纹理。尺寸变了就重建
    pub(crate) fn begin(
        &mut self,
        gl: &glow::Context,
        w: u32,
        h: u32,
        blur: f32,
    ) -> Result<(), String> {
        let k = down_factor(blur);
        if self.down_by != k || self.scene.as_ref().is_none_or(|t| (t.w, t.h) != (w, h)) {
            self.free_targets(gl);
            let scene = Target::new(gl, w, h)?;
            let (sw, sh) = (w.div_ceil(k), h.div_ceil(k));
            let a = match Target::new(gl, sw, sh) {
                Ok(t) => t,
                Err(e) => {
                    scene.destroy(gl);
                    return Err(e);
                }
            };
            let b = match Target::new(gl, sw, sh) {
                Ok(t) => t,
                Err(e) => {
                    scene.destroy(gl);
                    a.destroy(gl);
                    return Err(e);
                }
            };
            self.scene = Some(scene);
            self.small = Some([a, b]);
            self.down_by = k;
        }
        if let Some(t) = &self.scene {
            // SAFETY: 上下文 current
            unsafe { gl.bind_framebuffer(glow::FRAMEBUFFER, Some(t.fbo)) };
        }
        Ok(())
    }

    /// 底图没画过、或参数变了就重画一次。要在 [`Self::begin`] 之前调（会换帧缓冲），VAO 由调用方绑好
    pub(crate) fn bake_backdrop(
        &mut self,
        gl: &glow::Context,
        bg: [f32; 3],
        b: &Backdrop,
        w: u32,
        h: u32,
    ) -> Result<(), String> {
        let key = (bg, *b, w, h);
        if self.baked.as_ref().is_some_and(|(_, k)| *k == key) {
            return Ok(());
        }
        let (tw, th) = (w.div_ceil(2), h.div_ceil(2));
        let target = match self.baked.take() {
            Some((t, _)) if (t.w, t.h) == (tw, th) => t,
            old => {
                if let Some((t, _)) = old {
                    t.destroy(gl);
                }
                Target::new(gl, tw, th)?
            }
        };
        let k = tw as f32 / w as f32;
        let (tw, th) = (tw as f32, th as f32);
        // SAFETY: 上下文 current，VAO 由调用方绑好
        unsafe {
            gl.disable(glow::BLEND);
            self.target(gl, &target);
            let p = self.start(gl, self.backdrop, tw, th);
            let v3 = |n: &str, c: [f32; 3]| {
                gl.uniform_3_f32(gl.get_uniform_location(p, n).as_ref(), c[0], c[1], c[2]);
            };
            v3("u_bg", bg);
            v3("u_c0", b.colors[0]);
            v3("u_c1", b.colors[1]);
            v3("u_c2", b.colors[2]);
            gl.uniform_4_f32(
                gl.get_uniform_location(p, "u_shape").as_ref(),
                b.strength,
                (b.top * k).max(1.0),
                (b.bottom * k).max(1.0),
                b.height * k,
            );
            self.quad(
                gl,
                p,
                Rect {
                    x: 0.0,
                    y: 0.0,
                    w: tw,
                    h: th,
                },
            );
            gl.bind_framebuffer(glow::FRAMEBUFFER, None);
            gl.enable(glow::BLEND);
        }
        self.baked = Some((target, key));
        Ok(())
    }

    /// 贴底图：代替纯色清屏后的背景（清屏仍然要做，瓦片式 GPU 靠它知道不用读旧内容）
    pub(crate) fn draw_backdrop(&self, gl: &glow::Context, w: f32, h: f32) {
        let Some((t, _)) = &self.baked else { return };
        // SAFETY: 上下文 current，VAO 由调用方绑好
        unsafe {
            gl.active_texture(glow::TEXTURE0);
            gl.bind_texture(glow::TEXTURE_2D, Some(t.tex));
            let p = self.start(gl, self.copy, w, h);
            let full = Rect {
                x: 0.0,
                y: 0.0,
                w,
                h,
            };
            self.quad(gl, p, full);
        }
    }

    /// 场景画完了：模糊需要的部分，把场景贴到屏幕，再逐片画玻璃
    pub(crate) fn finish(&self, gl: &glow::Context, s: &GlassScene) {
        let (Some(scene), Some([a, b])) = (&self.scene, &self.small) else {
            return;
        };
        let (w, h) = (scene.w as f32, scene.h as f32);
        let (sw, sh) = (a.w as f32, a.h as f32);
        let k = self.down_by as f32;
        let reach = REACH * k;
        // SAFETY: 上下文 current，VAO 由调用方绑好；纹理和缓冲都是自己的
        unsafe {
            gl.disable(glow::BLEND);
            gl.active_texture(glow::TEXTURE0);
            if s.panes.iter().any(|p| p.frost > 0.0) {
                // 缩小图上的一块：玻璃片加上折射和模糊会取到的范围
                let small = |r: Rect, extra: f32| {
                    let g = grow(r, s.style.refract + extra, w, h)?;
                    // GL 的原点在左下，缩小图高度向上取整后顶边会多出一点，所以按底边换算
                    let bottom = ((h - g.y - g.h) / k).floor() - 1.0;
                    let top = ((h - g.y) / k).ceil() + 1.0;
                    Some(Rect {
                        x: (g.x / k).floor() - 1.0,
                        y: sh - top,
                        w: (g.w / k).ceil() + 3.0,
                        h: top - bottom,
                    })
                };
                let frosted = || s.panes.iter().filter(|p| p.frost > 0.0);

                self.target(gl, a);
                let p = self.start(gl, self.down, sw, sh);
                gl.uniform_2_f32(
                    gl.get_uniform_location(p, "u_texel").as_ref(),
                    1.0 / w,
                    1.0 / h,
                );
                gl.uniform_1_f32(gl.get_uniform_location(p, "u_scale").as_ref(), k);
                gl.bind_texture(glow::TEXTURE_2D, Some(scene.tex));
                for r in frosted().filter_map(|p| small(p.rect, reach)) {
                    self.quad(gl, p, r);
                }
                for (dst, src, dir) in [(b, a, (1.0 / sw, 0.0)), (a, b, (0.0, 1.0 / sh))] {
                    self.target(gl, dst);
                    let p = self.start(gl, self.blur, sw, sh);
                    gl.uniform_2_f32(
                        gl.get_uniform_location(p, "u_texel").as_ref(),
                        1.0 / sw,
                        1.0 / sh,
                    );
                    gl.uniform_2_f32(gl.get_uniform_location(p, "u_dir").as_ref(), dir.0, dir.1);
                    gl.bind_texture(glow::TEXTURE_2D, Some(src.tex));
                    // 横向那遍还要给竖向那遍留够上下
                    let extra = if dst.fbo == b.fbo { reach } else { k };
                    for r in frosted().filter_map(|p| small(p.rect, extra)) {
                        self.quad(gl, p, r);
                    }
                }
            }

            gl.bind_framebuffer(glow::FRAMEBUFFER, None);
            gl.viewport(0, 0, scene.w as i32, scene.h as i32);
            if self.flavor == GlFlavor::Es300 {
                gl.invalidate_framebuffer(glow::FRAMEBUFFER, &[glow::COLOR]);
            }
            let full = Rect {
                x: 0.0,
                y: 0.0,
                w,
                h,
            };
            let p = self.start(gl, self.copy, w, h);
            gl.bind_texture(glow::TEXTURE_2D, Some(scene.tex));
            self.quad(gl, p, full);

            gl.enable(glow::BLEND);
            let p = self.start(gl, self.glass, w, h);
            let loc = |n: &str| gl.get_uniform_location(p, n);
            gl.uniform_1_i32(loc("u_scene").as_ref(), 0);
            gl.uniform_1_i32(loc("u_blurred").as_ref(), 1);
            gl.active_texture(glow::TEXTURE1);
            gl.bind_texture(glow::TEXTURE_2D, Some(a.tex));
            gl.active_texture(glow::TEXTURE0);
            gl.uniform_2_f32(loc("u_soft_uv").as_ref(), w / k / sw, h / k / sh);
            let st = &s.style;
            // 光从左上来
            let len = 0.5f32.hypot(0.86);
            gl.uniform_3_f32(loc("u_light").as_ref(), 0.5 / len, 0.86 / len, st.specular);
            gl.uniform_2_f32(loc("u_shadow").as_ref(), st.shadow, st.shadow_alpha);
            for pane in &s.panes {
                let r = pane.rect;
                let short = r.w.min(r.h) * 0.5;
                let bounds = grow(r, st.shadow * 1.35 + 1.0, w, h);
                let Some(bounds) = (match pane.clip {
                    Some(c) => bounds.and_then(|b| intersect(b, c)),
                    None => bounds,
                }) else {
                    continue;
                };
                if short <= 0.0 || pane.alpha <= 0.0 {
                    continue;
                }
                gl.uniform_4_f32(
                    loc("u_pane").as_ref(),
                    r.x + r.w * 0.5,
                    r.y + r.h * 0.5,
                    r.w * 0.5,
                    r.h * 0.5,
                );
                gl.uniform_1_f32(loc("u_alpha").as_ref(), pane.alpha);
                gl.uniform_1_f32(loc("u_corner").as_ref(), pane.radius.clamp(0.0, short));
                gl.uniform_1_f32(loc("u_frost").as_ref(), pane.frost.clamp(0.0, 1.0));
                let t = pane.tint;
                gl.uniform_4_f32(loc("u_tint").as_ref(), t[0], t[1], t[2], t[3]);
                // 小片按短边收窄斜面，免得整片都在弯、中间没有平的地方
                let bevel = st.bevel.min(short * 0.9);
                gl.uniform_4_f32(
                    loc("u_lens").as_ref(),
                    bevel,
                    st.refract * bevel / st.bevel.max(1.0),
                    st.dispersion,
                    st.saturation,
                );
                self.quad(gl, p, bounds);
            }
        }
    }

    unsafe fn target(&self, gl: &glow::Context, t: &Target) {
        // SAFETY: 调用方保证上下文 current
        unsafe {
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(t.fbo));
            gl.viewport(0, 0, t.w as i32, t.h as i32);
            // 只有要用的几块会重画，别的地方不读：告诉瓦片式 GPU 不用把旧内容载入
            if self.flavor == GlFlavor::Es300 {
                gl.invalidate_framebuffer(glow::FRAMEBUFFER, &[glow::COLOR_ATTACHMENT0]);
            }
        }
    }

    unsafe fn start(&self, gl: &glow::Context, p: glow::Program, w: f32, h: f32) -> glow::Program {
        // SAFETY: 调用方保证上下文 current
        unsafe {
            gl.use_program(Some(p));
            for n in ["u_viewport", "u_viewport_fs"] {
                gl.uniform_2_f32(gl.get_uniform_location(p, n).as_ref(), w, h);
            }
        }
        p
    }

    unsafe fn quad(&self, gl: &glow::Context, p: glow::Program, r: Rect) {
        // SAFETY: 调用方保证上下文 current、VAO 已绑定
        unsafe {
            gl.uniform_4_f32(
                gl.get_uniform_location(p, "u_bounds").as_ref(),
                r.x,
                r.y,
                r.w,
                r.h,
            );
            gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
        }
    }

    fn free_targets(&mut self, gl: &glow::Context) {
        if let Some(t) = self.scene.take() {
            t.destroy(gl);
        }
        for t in self.small.take().into_iter().flatten() {
            t.destroy(gl);
        }
    }

    pub(crate) fn destroy(&mut self, gl: &glow::Context) {
        self.free_targets(gl);
        if let Some((t, _)) = self.baked.take() {
            t.destroy(gl);
        }
        for p in [self.backdrop, self.copy, self.down, self.blur, self.glass] {
            // SAFETY: 自己建的程序，上下文 current
            unsafe { gl.delete_program(p) };
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const R: Rect = Rect {
        x: 10.0,
        y: 20.0,
        w: 100.0,
        h: 40.0,
    };

    #[test]
    fn grow_clamps_to_screen() {
        assert_eq!(
            grow(R, 30.0, 120.0, 200.0),
            Some(Rect {
                x: 0.0,
                y: 0.0,
                w: 120.0,
                h: 90.0
            })
        );
    }

    #[test]
    fn grow_rejects_offscreen() {
        let gone = Rect { x: 500.0, ..R };
        assert_eq!(grow(gone, 30.0, 120.0, 200.0), None);
        assert!(grow(gone, 400.0, 120.0, 200.0).is_some());
    }

    /// 高斯权重加起来是 1，模糊不改变亮度
    #[test]
    fn blur_weights_sum_to_one() {
        let sum: f64 = 0.161003 + 2.0 * (0.265537 + 0.123134 + 0.030827);
        assert!((sum - 1.0).abs() < 1e-5, "{sum}");
    }

    #[test]
    fn intersect_clips() {
        let c = Rect {
            x: 0.0,
            y: 30.0,
            w: 50.0,
            h: 100.0,
        };
        assert_eq!(
            intersect(R, c),
            Some(Rect {
                x: 10.0,
                y: 30.0,
                w: 40.0,
                h: 30.0
            })
        );
        assert_eq!(intersect(R, Rect { y: 60.0, ..c }), None);
    }

    #[test]
    fn scene_from_floats() {
        let mut v = vec![2.0, 0.7, 80.0, 120.0, 900.0, 0.3];
        v.extend([0.1; 9]);
        assert!(GlassScene::from_floats(&v).unwrap().panes.is_empty());
        v.extend([
            1.0, 2.0, 30.0, 40.0, 9.0, 1.0, 0.1, 0.2, 0.3, 0.4, 0.5, 0.0, 5.0, 100.0, 200.0,
        ]);
        let s = GlassScene::from_floats(&v).unwrap();
        let p = s.panes[0];
        assert_eq!((p.rect.w, p.radius, p.alpha), (30.0, 9.0, 0.5));
        assert_eq!(p.tint, [0.1, 0.2, 0.3, 0.4]);
        assert_eq!(p.clip.unwrap().h, 200.0);
        assert_eq!(s.style.bevel, GlassStyle::new(2.0).bevel);
        assert_eq!(s.backdrop.unwrap().height, 900.0);
        // 少一个数、混进 NaN 都不收
        assert!(GlassScene::from_floats(&v[..v.len() - 1]).is_none());
        v[3] = f32::NAN;
        assert!(GlassScene::from_floats(&v).is_none());
    }

    #[test]
    fn blur_picks_even_factor() {
        assert_eq!(down_factor(6.0), 2);
        assert_eq!(down_factor(6.0 * 3.5), 8);
        assert_eq!(down_factor(0.0), 2);
        assert_eq!(down_factor(1000.0), 16);
    }

    #[test]
    fn style_scales_with_density() {
        let (a, b) = (GlassStyle::new(1.0), GlassStyle::new(3.0));
        assert_eq!(b.bevel, a.bevel * 3.0);
        assert_eq!(b.refract, a.refract * 3.0);
        assert_eq!(b.dispersion, a.dispersion);
    }
}
