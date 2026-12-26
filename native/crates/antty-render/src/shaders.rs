//! 着色器。源码写在 GLSL ES 3.00 和 GLSL 3.30 core 的共同子集里，运行时按平台加版本头：
//! Android 是 GLES 3，桌面沙盒（WSLg 只有 GLX）是 GL 3.3 core。
//!
//! 三个程序都不用顶点缓冲：四个顶点由 gl_VertexID 生成单位方块（三角形带），每个实例一个方块。
//! 颜色全部是预乘 alpha，混合用 (ONE, ONE_MINUS_SRC_ALPHA)。

use glow::HasContext;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GlFlavor {
    /// GLES 3.0（Android）
    Es300,
    /// 桌面 GL 3.3 core
    Core330,
}

impl GlFlavor {
    fn header(self) -> &'static str {
        match self {
            GlFlavor::Es300 => "#version 300 es\nprecision highp float;\nprecision highp int;\n",
            GlFlavor::Core330 => "#version 330 core\n",
        }
    }
}

/// 视口像素坐标（左上为原点，y 向下）→ 裁剪坐标
/// u_xf 是画面缩放：表面坐标 = 排版坐标 × (1 + z) + xy。没设过就是全 0，也就是原样
const COMMON_VS: &str = r#"
uniform vec2 u_viewport;
uniform vec3 u_xf;
vec2 corner() { return vec2(float(gl_VertexID & 1), float((gl_VertexID >> 1) & 1)); }
vec4 to_clip(vec2 px) {
    vec2 ndc = (px * (1.0 + u_xf.z) + u_xf.xy) / u_viewport * 2.0 - 1.0;
    return vec4(ndc.x, -ndc.y, 0.0, 1.0);
}
"#;

/// 圆角凸四边形的有向距离（内部为负，单位像素），光标和「光标下的字反色」共用。
/// u_corners 是已经往里收了 u_radius 的四边形（cursor::rounded_inset）：先算到它的精确距离
/// （外面取到四条边线段的最短距离，里面取半平面的最大值），再减去半径，角就是半径为 u_radius 的圆弧，边的位置不变。
/// 四边形和半径是排版坐标；frag_px 把屏幕像素换回排版坐标，返回的距离换成屏幕像素（抗锯齿按屏幕像素算）。
const CURSOR_SDF: &str = r#"
uniform vec2 u_viewport_fs;
uniform vec2 u_corners[4];
uniform float u_radius;
uniform vec3 u_xf_fs;
float cursor_sd(vec2 p) {
    float inside = -1e9;
    float outside = 1e9;
    for (int i = 0; i < 4; i++) {
        vec2 a = u_corners[i];
        vec2 e = u_corners[(i + 1) & 3] - a;
        vec2 pa = p - a;
        float len = max(length(e), 1e-4);
        vec2 n = vec2(e.y, -e.x) / len; // 左上→右上→右下→左下 的顺序下，这是朝外的法线
        inside = max(inside, dot(pa, n));
        float h = clamp(dot(pa, e) / max(dot(e, e), 1e-8), 0.0, 1.0);
        outside = min(outside, length(pa - e * h));
    }
    return ((inside > 0.0 ? outside : inside) - u_radius) * (1.0 + u_xf_fs.z);
}
vec2 frag_px() { return (vec2(gl_FragCoord.x, u_viewport_fs.y - gl_FragCoord.y) - u_xf_fs.xy) / (1.0 + u_xf_fs.z); }
"#;

pub const RECT_VS: &str = r#"
layout(location = 0) in vec4 a_rect;   // x, y, w, h（像素）
layout(location = 1) in vec4 a_color;  // 预乘
out vec4 v_color;
void main() {
    vec2 p = a_rect.xy + corner() * a_rect.zw;
    gl_Position = to_clip(p);
    v_color = a_color;
}
"#;

pub const RECT_FS: &str = r#"
in vec4 v_color;
out vec4 o_color;
void main() { o_color = v_color; }
"#;

pub const GLYPH_VS: &str = r#"
layout(location = 0) in vec4 a_rect;   // x, y, w, h（像素）
layout(location = 1) in vec4 a_uv;     // u0, v0, u1, v1（归一化）
layout(location = 2) in vec4 a_color;  // 前景色，预乘
layout(location = 3) in float a_kind;  // 0 灰度，1 彩色
out vec2 v_uv;
out vec4 v_color;
flat out float v_kind;
void main() {
    vec2 c = corner();
    gl_Position = to_clip(a_rect.xy + c * a_rect.zw);
    v_uv = mix(a_uv.xy, a_uv.zw, c);
    v_color = a_color;
    v_kind = a_kind;
}
"#;

pub const GLYPH_FS: &str = r#"
uniform sampler2D u_atlas;
uniform vec4 u_cursor_text;   // 块光标下字的颜色，预乘
uniform float u_invert;       // 1：光标是实心块，盖住的字反色
in vec2 v_uv;
in vec4 v_color;
flat in float v_kind;
out vec4 o_color;
void main() {
    vec4 t = texture(u_atlas, v_uv);
    if (v_kind > 0.5) { o_color = t; return; }
    float inside = clamp(0.5 - cursor_sd(frag_px()), 0.0, 1.0) * u_invert;
    o_color = mix(v_color, u_cursor_text, inside) * t.a;
}
"#;

pub const CURSOR_VS: &str = r#"
uniform vec4 u_bounds; // 覆盖光标的方块：x, y, w, h（像素）
void main() { gl_Position = to_clip(u_bounds.xy + corner() * u_bounds.zw); }
"#;

pub const CURSOR_FS: &str = r#"
uniform vec4 u_color;   // 预乘
uniform float u_hollow; // >0：空心框，值是线宽（像素）
uniform float u_glow;   // >0：画光晕（特效），值是衰减半径（像素）；u_color 的 alpha 是光晕强度
out vec4 o_color;
void main() {
    vec2 p = frag_px();
    float sd = cursor_sd(p);
    if (u_glow > 0.0) {
        // 只画在光标外面；指数衰减，到覆盖范围（3 个半径）边上平滑归零。sd 在外面就是到圆角形状的距离
        float dist = max(sd, 0.0);
        float outside = clamp(0.5 + sd, 0.0, 1.0);
        float fall = exp(-dist / u_glow) * (1.0 - smoothstep(2.0 * u_glow, 3.0 * u_glow, dist));
        o_color = u_color * (fall * outside);
        return;
    }
    float cov = clamp(0.5 - sd, 0.0, 1.0);
    if (u_hollow > 0.0) cov *= clamp(0.5 + sd + u_hollow, 0.0, 1.0);
    o_color = u_color * cov;
}
"#;

pub fn program(
    gl: &glow::Context,
    flavor: GlFlavor,
    vs: &str,
    fs: &str,
    sdf: bool,
) -> Result<glow::Program, String> {
    let vs_src = format!("{}{}{}", flavor.header(), COMMON_VS, vs);
    let fs_src = format!(
        "{}{}{}",
        flavor.header(),
        if sdf { CURSOR_SDF } else { "" },
        fs
    );
    // SAFETY: GL 上下文在当前线程上；失败时删掉建了一半的对象
    unsafe {
        let prog = gl.create_program()?;
        let mut shaders = Vec::new();
        for (kind, src) in [
            (glow::VERTEX_SHADER, vs_src),
            (glow::FRAGMENT_SHADER, fs_src),
        ] {
            let s = gl.create_shader(kind)?;
            gl.shader_source(s, &src);
            gl.compile_shader(s);
            if !gl.get_shader_compile_status(s) {
                let log = gl.get_shader_info_log(s);
                gl.delete_shader(s);
                gl.delete_program(prog);
                return Err(format!("着色器编译失败：{log}\n{src}"));
            }
            gl.attach_shader(prog, s);
            shaders.push(s);
        }
        gl.link_program(prog);
        for s in shaders {
            gl.detach_shader(prog, s);
            gl.delete_shader(s);
        }
        if !gl.get_program_link_status(prog) {
            let log = gl.get_program_info_log(prog);
            gl.delete_program(prog);
            return Err(format!("着色器链接失败：{log}"));
        }
        Ok(prog)
    }
}
