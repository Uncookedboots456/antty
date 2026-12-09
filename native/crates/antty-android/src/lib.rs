//! 新终端引擎的 JNI 入口，编成 libantty_engine.so，对应 Kotlin 的 `dev.antty.engine.NativeEngine`。
//!
//! - 会话（`session*`）：libghostty 终端 + PTY（proot）+ 读写线程。句柄是引用计数的（见 session::into_handle）：
//!   `sessionStart` 给调用方一份引用，`sessionRetain` 多拿一份，`sessionRelease` 放掉一份。任何线程都能调。
//! - 渲染器（`renderer*`）：EGL + GL 渲染，句柄是 `Box<RenderCtx>` 的指针。只能在 Kotlin 的渲染线程上调。
//!   `rendererAttach` 拿走传进来的那份会话引用（调用方先 retain）。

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

/// 前景、背景、光标色（ARGB）+ 16 色 → 主题
///
/// # Safety
/// env 是当前线程的，ansi 是 int[] 或 null
unsafe fn theme(env: *mut JNIEnv, fg: jint, bg: jint, cursor: jint, ansi: jintArray) -> Theme {
    let mut base = [0i32; 16];
    unsafe {
        if !ansi.is_null() && ((**env).v1_1.GetArrayLength)(env, ansi) >= 16 {
            ((**env).v1_1.GetIntArrayRegion)(env, ansi, 0, 16, base.as_mut_ptr());
        }
    }
    Theme {
        foreground: argb(fg),
        background: argb(bg),
        cursor: Some(argb(cursor)),
        palette: xterm_palette(&base.map(argb)),
    }
}

/// `sessionStart(program, argv, env, cwd, cols, rows, fg, bg, cursor, ansi16, listener): Long`，失败返回 0（原因在 Logcat）。
/// 返回的句柄里有一份引用，用完 `sessionRelease`。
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
        let theme = theme(env, fg, bg, cursor, ansi);
        let (cols, rows) = (cols.clamp(1, 1000) as u16, rows.clamp(1, 1000) as u16);
        match session::start(&spec, cols, rows, &theme, listener) {
            Ok(s) => session::into_handle(s),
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
/// 只由 JVM 调用；调用方持有 h 的一份引用。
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
    let Some(s) = (unsafe { session::borrow(h) }) else {
        return false;
    };
    let ch = |c: jint| (c > 0).then(|| char::from_u32(c as u32)).flatten();
    s.key(key_code, meta, ch(text), ch(unshifted), down, repeat)
}

/// `sessionWrite(h, bytes)`：原样写给程序
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用，bytes 是 byte[]。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionWrite(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    bytes: jbyteArray,
) {
    if let Some(s) = unsafe { session::borrow(h) } {
        let b = unsafe { from_byte_array(env, bytes) };
        s.write(&b);
    }
}

/// `sessionPaste(h, text)`：粘贴（程序开了括号粘贴就包起来，没开就把换行换成回车；控制字符换成空格）
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionPaste(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    text: jstring,
) {
    if let Some(s) = unsafe { session::borrow(h) } {
        let t = unsafe { from_jstring(env, text) };
        s.paste(&t);
    }
}

/// `sessionSetTheme(h, fg, bg, cursor, ansi16)`：换主题
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionSetTheme(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    fg: jint,
    bg: jint,
    cursor: jint,
    ansi: jintArray,
) {
    if let Some(s) = unsafe { session::borrow(h) } {
        s.set_theme(&unsafe { theme(env, fg, bg, cursor, ansi) });
    }
}

/// `sessionClose(h)`：结束程序（先 SIGHUP，1 秒后 SIGKILL），之后会回调 onExit。不放掉引用。
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionClose(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) {
    // 临时多拿一份引用当 Arc 用，用完放掉
    if let Some(s) = unsafe { session::take(session::retain(h)) } {
        s.close();
    }
}

/// `sessionText(h): String`：当前屏幕的纯文本（测试、无障碍用）
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionText(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jstring {
    let text = unsafe { session::borrow(h) }
        .and_then(|s| s.term.lock().unwrap().plain_text().ok())
        .unwrap_or_default();
    unsafe { to_jstring(env, &text) }
}

/// `sessionRetain(h): Long`：多拿一份引用（返回同一个句柄值；h 为 0 时返回 0）
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionRetain(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jlong {
    unsafe { session::retain(h) }
}

/// `sessionRelease(h)`：放掉一份引用。最后一份放掉时释放会话（不负责结束程序，先 sessionClose）。
///
/// # Safety
/// 只由 JVM 调用；放掉的是调用方持有的一份引用，之后调用方不能再用它。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionRelease(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) {
    drop(unsafe { session::take(h) });
}
