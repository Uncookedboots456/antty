//! 渲染器的 JNI 入口（只在 Android 上编）：句柄是 `Box<RenderCtx>` 的指针，只能在 Kotlin 的渲染线程上调。

use std::time::Duration;

use antty_render::cursor::Rect;
use antty_render::{CursorEffect, CursorStyle, GlassScene};
use antty_term::Rgb;
use jni_sys::{JNIEnv, jboolean, jfloat, jfloatArray, jint, jintArray, jlong, jobject, jstring};

use crate::jni_util::to_jstring;
use crate::render::{Canvas, RenderCtx};
use crate::session;

unsafe fn renderer<'a>(r: jlong) -> Option<&'a mut RenderCtx> {
    unsafe { (r as *mut RenderCtx).as_mut() }
}

/// `rendererNew(): Long`
///
/// # Safety
/// 只由 JVM 在渲染线程上调用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererNew(
    _env: *mut JNIEnv,
    _this: jobject,
) -> jlong {
    match RenderCtx::new() {
        Ok(r) => Box::into_raw(Box::new(r)) as jlong,
        Err(e) => {
            log::error!("建渲染器失败：{e}");
            0
        }
    }
}

/// `rendererFree(r)`
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效且只释放一次。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererFree(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) {
    if r != 0 {
        drop(unsafe { Box::from_raw(r as *mut RenderCtx) });
    }
}

/// `rendererSurfaceCreated(r, surface, rasterizer): String?`：成功返回 null，失败返回原因
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；surface 是 android.view.Surface，rasterizer 是 GlyphRasterizer。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSurfaceCreated(
    env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    surface: jobject,
    rasterizer: jobject,
) -> jstring {
    let Some(ctx) = (unsafe { renderer(r) }) else {
        return unsafe { to_jstring(env, "渲染器没有建起来（rendererNew 失败）") };
    };
    match unsafe { ctx.surface_created(env, surface, rasterizer) } {
        Ok(()) => std::ptr::null_mut(),
        Err(e) => {
            log::error!("新引擎 Surface 初始化失败：{e}");
            unsafe { to_jstring(env, &e) }
        }
    }
}

/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSurfaceChanged(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    w: jint,
    h: jint,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        ctx.surface_changed(w.max(1) as u32, h.max(1) as u32);
    }
}

/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSurfaceDestroyed(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        ctx.surface_destroyed();
    }
}

/// `rendererAttach(r, session)`：把会话接到渲染器上（0 = 断开）
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效，session 是有效句柄或 0。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererAttach(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    h: jlong,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        ctx.attach(unsafe { session::take(h) });
    }
}

/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererFocus(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    focused: jboolean,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        ctx.set_focused(focused);
    }
}

/// `rendererFrame(r): Long`：画一帧，返回什么时候再画：<0 不用再画（直到有新输出或设置变化），
/// 0 下一个 vsync，>0 过这么多毫秒再画（闪烁平台期、低帧率特效）
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererFrame(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) -> jlong {
    unsafe { renderer(r) }.map_or(-1, |ctx| ctx.frame())
}

/// `rendererPoke(r)`：有按键 / 粘贴等用户活动，光标常亮、闪烁重新计时、闲置计时清零
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererPoke(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        ctx.poke();
    }
}

/// `rendererCellSize(r): Long`：高 32 位是格子宽、低 32 位是格子高（像素），还没有 Surface 时为 0
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererCellSize(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) -> jlong {
    unsafe { renderer(r) }
        .and_then(|ctx| ctx.cell_size())
        .map_or(0, |(w, h)| ((w as i64) << 32) | h as i64)
}

/// `rendererSetRasterizer(r, rasterizer): Boolean`：字体或字号变化后替换光栅器并重新算行列
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效，rasterizer 是 GlyphRasterizer。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSetRasterizer(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    rasterizer: jobject,
) -> jboolean {
    unsafe { renderer(r) }.is_some_and(|ctx| unsafe { ctx.set_rasterizer(rasterizer) })
}

/// `rendererSetCursor(r, style, blink, blinkPeriodMs, animate, trail, effect, glow)`
/// - style：0=Auto, 1=Block, 2=Soft, 3=Bar, 4=Underline
/// - blinkPeriodMs：一个完整闪烁周期（毫秒），夹到 200..5000
/// - animate：false 时光标直接到位
/// - trail：拖尾 0..1，0 表示没有拖尾
/// - effect：0 无、1 彩虹、2 脉冲
/// - glow：光晕强度 0..1，0 表示不画
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSetCursor(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    style: jint,
    blink: jboolean,
    blink_period_ms: jint,
    animate: jboolean,
    trail: jfloat,
    effect: jint,
    glow: jfloat,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        let s = match style {
            1 => CursorStyle::Block,
            2 => CursorStyle::Soft,
            3 => CursorStyle::Bar,
            4 => CursorStyle::Underline,
            _ => CursorStyle::Auto,
        };
        let period = Duration::from_millis(blink_period_ms.clamp(200, 5000) as u64);
        ctx.set_cursor(
            s,
            blink,
            period,
            animate,
            trail,
            CursorEffect::from_code(effect),
            glow,
        );
    }
}

/// `rendererSetSelectionColor(r, argb)`：设置选区高亮颜色
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSetSelectionColor(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    argb: jint,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        ctx.set_selection_color(Rgb::hex(argb as u32 & 0xFF_FFFF));
    }
}

/// `rendererSetContent(r, x, y, w, h)`：网格只排在表面里的这一块，变了就重算行列；宽或高不是正数 = 整个表面
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSetContent(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    x: jint,
    y: jint,
    w: jint,
    h: jint,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        ctx.set_content((w > 0 && h > 0).then(|| [x, y, w, h].map(|v| v.max(0) as u32)));
    }
}

/// 读 float[]；null 返回 None
///
/// # Safety
/// env 是当前线程的，arr 是 float[] 或 null
unsafe fn floats(env: *mut JNIEnv, arr: jfloatArray) -> Option<Vec<f32>> {
    if arr.is_null() {
        return None;
    }
    let n = unsafe { ((**env).v1_1.GetArrayLength)(env, arr) }.max(0);
    let mut v = vec![0f32; n as usize];
    // SAFETY: 缓冲正好 n 个
    unsafe { ((**env).v1_1.GetFloatArrayRegion)(env, arr, 0, n, v.as_mut_ptr()) };
    Some(v)
}

/// `rendererSetCanvas(r, canvas: FloatArray?, rasterizer: GlyphRasterizer?): Boolean`：换界面给定的网格和画面，
/// 格式见 [`Canvas::from_floats`]，null 是回到按表面算；rasterizer 为 null 就不换字号
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效，canvas 是 float[] 或 null，rasterizer 是 GlyphRasterizer 或 null。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSetCanvas(
    env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    canvas: jfloatArray,
    rasterizer: jobject,
) -> jboolean {
    let Some(ctx) = (unsafe { renderer(r) }) else {
        return false;
    };
    let parsed = match unsafe { floats(env, canvas) } {
        None => None,
        Some(v) => match Canvas::from_floats(&v) {
            Some(c) => Some(c),
            None => {
                // 不能当成 null：那会按表面重算行列，给程序发一次尺寸变化
                log::warn!("画面参数不对：{v:?}");
                return false;
            }
        },
    };
    unsafe { ctx.set_canvas(parsed, rasterizer) }
}

/// `rendererCursorCell(r): Long`：上一帧光标在视口的哪一格，`列 | 行 << 16 | 看得见 << 32`；看不到光标那一屏时 -1
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererCursorCell(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) -> jlong {
    unsafe { renderer(r) }
        .and_then(|ctx| ctx.cursor_cell())
        .map_or(-1, |(c, r, v)| {
            c as i64 | (r as i64) << 16 | (v as i64) << 32
        })
}

/// `rendererAltScreen(r): Boolean`：接着的会话现在是不是全屏程序（备用屏）
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererAltScreen(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) -> jboolean {
    unsafe { renderer(r) }.is_some_and(|ctx| ctx.alt_screen())
}

/// `rendererSetGlass(r, scene: FloatArray?)`：换玻璃场景，格式见 [`GlassScene::from_floats`]；
/// null 或格式不对就关掉
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效，scene 是 float[] 或 null。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSetGlass(
    env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    scene: jfloatArray,
) {
    let Some(ctx) = (unsafe { renderer(r) }) else {
        return;
    };
    let parsed = unsafe { floats(env, scene) }.and_then(|v| {
        let s = GlassScene::from_floats(&v);
        if s.is_none() {
            log::warn!("玻璃场景的格式不对（{} 个数）", v.len());
        }
        s
    });
    ctx.set_glass(parsed);
}

/// `rendererSetWallpaper(r, pixels: ByteBuffer?, w, h): Boolean`：换终端背景图。pixels 是直接缓冲、
/// 预乘 alpha 的 RGBA（`Bitmap.copyPixelsToBuffer` 的顺序），null 是不要图；还没有 Surface 或用不了返回 false
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效，pixels 是直接 ByteBuffer 或 null。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSetWallpaper(
    env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    pixels: jobject,
    w: jint,
    h: jint,
) -> jboolean {
    let Some(ctx) = (unsafe { renderer(r) }) else {
        return false;
    };
    if pixels.is_null() {
        return ctx.set_wallpaper(None);
    }
    let (p, len) = unsafe {
        (
            ((**env).v1_4.GetDirectBufferAddress)(env, pixels),
            ((**env).v1_4.GetDirectBufferCapacity)(env, pixels),
        )
    };
    if p.is_null() || len <= 0 {
        return false;
    }
    // SAFETY: 直接缓冲的地址和容量由 JVM 给出，这次调用期间调用方一直持有它、不改它
    let bytes = unsafe { std::slice::from_raw_parts(p.cast::<u8>(), len as usize) };
    ctx.set_wallpaper(Some((w.max(0) as u32, h.max(0) as u32, bytes)))
}

/// `rendererPlaceWallpaper(r, x, y, w, h, opacity)`：背景图放在表面里的哪一块（像素，可以超出去）
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererPlaceWallpaper(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    x: jfloat,
    y: jfloat,
    w: jfloat,
    h: jfloat,
    opacity: jfloat,
) {
    if [x, y, w, h, opacity].iter().all(|v| v.is_finite())
        && let Some(ctx) = unsafe { renderer(r) }
    {
        ctx.place_wallpaper(Rect { x, y, w, h }, opacity);
    }
}

/// `rendererGlassFailed(r): Boolean`：玻璃画不了（界面要退回实底）
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererGlassFailed(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) -> jboolean {
    unsafe { renderer(r) }.is_some_and(|ctx| ctx.glass_failed()) as jboolean
}

/// `rendererMetrics(r): IntArray?`：返回 `[cellW, cellH, cols, rows, padding, left]`（left 是第 0 列离内容区左边多远），没有 Surface 时返回 null
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererMetrics(
    env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) -> jintArray {
    let Some(vals) = unsafe { renderer(r) }.and_then(|ctx| ctx.metrics()) else {
        return std::ptr::null_mut();
    };
    unsafe {
        let arr = ((**env).v1_1.NewIntArray)(env, vals.len() as i32);
        if !arr.is_null() {
            ((**env).v1_1.SetIntArrayRegion)(env, arr, 0, vals.len() as i32, vals.as_ptr());
        }
        arr
    }
}

/// `rendererHideCursor(r, hidden)`：先不画光标 / 恢复
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererHideCursor(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    hidden: jboolean,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        ctx.set_cursor_hidden(hidden);
    }
}

/// `rendererCursor(r): FloatArray?`：上一帧的光标 `[x, y, 宽, 高, r, g, b, 不透明度]`，没有时返回 null
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererCursor(
    env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) -> jfloatArray {
    let Some(vals) = unsafe { renderer(r) }.and_then(|ctx| ctx.cursor_look()) else {
        return std::ptr::null_mut();
    };
    unsafe {
        let arr = ((**env).v1_1.NewFloatArray)(env, vals.len() as i32);
        if !arr.is_null() {
            ((**env).v1_1.SetFloatArrayRegion)(env, arr, 0, vals.len() as i32, vals.as_ptr());
        }
        arr
    }
}
