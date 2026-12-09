//! 新终端引擎的 JNI 入口，编成 libantty_engine.so，对应 Kotlin 的 `dev.antty.engine.NativeEngine`。
//!
//! - 会话（`session*`）：libghostty 终端 + PTY（proot）+ 读线程，句柄是 `Box<Session>` 的指针。任何线程都能调。
//! - 渲染器（`renderer*`）：EGL + GL 渲染，句柄是 `Box<RenderCtx>` 的指针。只能在 Kotlin 的渲染线程上调。
//!
//! 句柄由 Kotlin 管生命周期：`*New` / `sessionStart` 建，`*Free` 释放，释放后不能再用。

// 桌面上编只为跑测试：渲染相关的代码只在 Android 上用得到
#![cfg_attr(not(target_os = "android"), allow(dead_code))]

mod jni_util;
mod keymap;
mod raster;
#[cfg(target_os = "android")]
mod render;
#[cfg(target_os = "android")]
mod renderer_jni;
mod session;

use antty_term::{Rgb, SpawnSpec, Terminal, Theme, libghostty_version, xterm_palette};
use jni_sys::{
    JNI_VERSION_1_6, JNIEnv, JavaVM, jboolean, jbyteArray, jint, jintArray, jlong, jobject,
    jobjectArray, jstring,
};

use jni_util::{from_byte_array, from_jstring, from_string_array, to_jstring};
use session::Session;

/// 库加载时：记下 JavaVM，日志接到 Logcat，panic 打到 Logcat（release 是 panic=abort）
#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: *mut JavaVM, _reserved: *mut std::ffi::c_void) -> jint {
    jni_util::set_vm(vm);
    #[cfg(target_os = "android")]
    android_logger::init_once(
        android_logger::Config::default()
            .with_tag("antty-engine")
            .with_max_level(log::LevelFilter::Info),
    );
    std::panic::set_hook(Box::new(|info| log::error!("panic：{info}")));
    JNI_VERSION_1_6
}

/// `version()`：引擎和 libghostty-vt 的版本
///
/// # Safety
/// 只由 JVM 调用：`env` 必须是当前线程有效的 JNIEnv。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_version(
    env: *mut JNIEnv,
    _this: jobject,
) -> jstring {
    let s = format!(
        "antty-engine {} / libghostty-vt {}",
        env!("CARGO_PKG_VERSION"),
        libghostty_version()
    );
    unsafe { to_jstring(env, &s) }
}

/// `smoke(input)`：把 input 当作程序输出喂给 80x24 的终端，返回屏幕上的纯文本
///
/// # Safety
/// 只由 JVM 调用：`env` 必须是当前线程有效的 JNIEnv，`input` 是有效的 jstring 或 null。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_smoke(
    env: *mut JNIEnv,
    _this: jobject,
    input: jstring,
) -> jstring {
    let input = unsafe { from_jstring(env, input) };
    let text = match Terminal::new(80, 24) {
        Ok(mut t) => {
            t.write(input.as_bytes());
            t.plain_text().unwrap_or_else(|e| format!("错误：{e}"))
        }
        Err(e) => format!("错误：{e}"),
    };
    unsafe { to_jstring(env, &text) }
}

fn argb(c: jint) -> Rgb {
    Rgb::hex(c as u32 & 0xFF_FFFF)
}

/// `sessionStart(program, argv, env, cwd, cols, rows, fg, bg, cursor, ansi16, listener): Long`，失败返回 0（原因在 Logcat）
///
/// # Safety
/// 只由 JVM 调用；参数类型照 NativeEngine.kt 的声明，listener 有 `onOutput()` 和 `onExit(int)`。
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionStart(
    env: *mut JNIEnv,
    _this: jobject,
    program: jstring,
    argv: jobjectArray,
    envp: jobjectArray,
    cwd: jstring,
    cols: jint,
    rows: jint,
    fg: jint,
    bg: jint,
    cursor: jint,
    ansi: jintArray,
    listener: jobject,
) -> jlong {
    unsafe {
        let spec = SpawnSpec {
            program: from_jstring(env, program),
            args: from_string_array(env, argv),
            env: from_string_array(env, envp),
            cwd: Some(from_jstring(env, cwd)).filter(|s| !s.is_empty()),
        };
        let mut base = [0i32; 16];
        if !ansi.is_null() && ((**env).v1_1.GetArrayLength)(env, ansi) >= 16 {
            ((**env).v1_1.GetIntArrayRegion)(env, ansi, 0, 16, base.as_mut_ptr());
        }
        let theme = Theme {
            foreground: argb(fg),
            background: argb(bg),
            cursor: Some(argb(cursor)),
            palette: xterm_palette(&base.map(argb)),
        };
        let (cols, rows) = (cols.clamp(1, 1000) as u16, rows.clamp(1, 1000) as u16);
        match Session::start(&spec, cols, rows, &theme, listener) {
            Ok(s) => Box::into_raw(Box::new(s)) as jlong,
            Err(e) => {
                log::error!("新引擎会话启动失败：{e}");
                0
            }
        }
    }
}

/// `sessionKey(h, keyCode, meta, text, unshifted, down, repeat): Boolean`。
/// text / unshifted 是 KeyEvent.getUnicodeChar 的结果（0 表示没有）。
///
/// # Safety
/// 只由 JVM 调用；h 是 sessionStart 返回、还没 sessionFree 的句柄。
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionKey(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    key_code: jint,
    meta: jint,
    text: jint,
    unshifted: jint,
    down: jboolean,
    repeat: jboolean,
) -> jboolean {
    let Some(s) = (unsafe { session::from_handle(h) }) else {
        return false;
    };
    let ch = |c: jint| (c > 0).then(|| char::from_u32(c as u32)).flatten();
    s.shared
        .key(key_code, meta, ch(text), ch(unshifted), down, repeat)
}

/// `sessionWrite(h, bytes)`：直接写给程序（粘贴、「插一句」）
///
/// # Safety
/// 只由 JVM 调用；h 有效，bytes 是 byte[]。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionWrite(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    bytes: jbyteArray,
) {
    if let Some(s) = unsafe { session::from_handle(h) } {
        let b = unsafe { from_byte_array(env, bytes) };
        s.shared.write(&b);
    }
}

/// `sessionClose(h)`：结束程序（之后会回调 onExit）。句柄仍有效，要再 sessionFree。
///
/// # Safety
/// 只由 JVM 调用；h 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionClose(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) {
    if let Some(s) = unsafe { session::from_handle(h) } {
        s.close();
    }
}

/// `sessionText(h): String`：当前屏幕的纯文本（测试、无障碍用）
///
/// # Safety
/// 只由 JVM 调用；h 有效。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionText(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jstring {
    let text = unsafe { session::from_handle(h) }
        .and_then(|s| s.shared.term.lock().unwrap().plain_text().ok())
        .unwrap_or_default();
    unsafe { to_jstring(env, &text) }
}

/// `sessionFree(h)`：释放句柄（程序还在跑的话先结束它）。之后不能再用 h。
///
/// # Safety
/// 只由 JVM 调用；h 有效且只释放一次；渲染器要先 rendererAttach(r, 0) 断开。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionFree(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) {
    if h != 0 {
        let s = unsafe { Box::from_raw(h as *mut Session) };
        s.close();
    }
}
