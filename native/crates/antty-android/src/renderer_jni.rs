//! 渲染器的 JNI 入口（只在 Android 上编）：句柄是 `Box<RenderCtx>` 的指针，只能在 Kotlin 的渲染线程上调。

use antty_render::CursorStyle;
use antty_term::Rgb;
use jni_sys::{JNIEnv, jboolean, jint, jintArray, jlong, jobject, jstring};

use crate::jni_util::to_jstring;
use crate::render::RenderCtx;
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

/// `rendererFrame(r): Boolean`：画一帧，返回是否还要下一帧
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererFrame(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
) -> jboolean {
    unsafe { renderer(r) }.is_some_and(|ctx| ctx.frame())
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

/// `rendererSetCursor(r, style, animate)`：style: 0=Auto, 1=Block, 2=Soft, 3=Bar, 4=Underline
///
/// # Safety
/// 只由 JVM 在渲染线程上调用；r 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_rendererSetCursor(
    _env: *mut JNIEnv,
    _this: jobject,
    r: jlong,
    style: jint,
    animate: jboolean,
) {
    if let Some(ctx) = unsafe { renderer(r) } {
        let s = match style {
            1 => CursorStyle::Block,
            2 => CursorStyle::Soft,
            3 => CursorStyle::Bar,
            4 => CursorStyle::Underline,
            _ => CursorStyle::Auto,
        };
        ctx.set_cursor(s, animate);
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

/// `rendererMetrics(r): IntArray?`：返回 `[cellW, cellH, cols, rows, padding]`，没有 Surface 时返回 null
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
        let arr = ((**env).v1_1.NewIntArray)(env, 5);
        if !arr.is_null() {
            ((**env).v1_1.SetIntArrayRegion)(env, arr, 0, 5, vals.as_ptr());
        }
        arr
    }
}
