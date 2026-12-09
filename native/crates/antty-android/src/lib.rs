//! 新终端引擎的 JNI 入口，编成 libantty_engine.so，对应 Kotlin 的 `dev.antty.engine.NativeEngine`。
//! 阶段 0 只有冒烟测试用的两个函数：确认库能在设备上加载、libghostty-vt 能工作。

use antty_term::{Terminal, libghostty_version};
use jni_sys::{JNIEnv, jclass, jsize, jstring};

/// Rust 字符串转 Java 字符串（走 UTF-16，不用 NewStringUTF 的「修改版 UTF-8」，表情等补充平面字符不会坏）
unsafe fn to_jstring(env: *mut JNIEnv, s: &str) -> jstring {
    let utf16: Vec<u16> = s.encode_utf16().collect();
    // SAFETY: env 是 JVM 传进来的当前线程的 JNIEnv
    unsafe { ((**env).v1_1.NewString)(env, utf16.as_ptr(), utf16.len() as jsize) }
}

/// Java 字符串转 Rust 字符串；null 当成空串
unsafe fn from_jstring(env: *mut JNIEnv, s: jstring) -> String {
    if s.is_null() {
        return String::new();
    }
    // SAFETY: s 是有效的 jstring；拿到的字符在 Release 之前一直有效
    unsafe {
        let len = ((**env).v1_1.GetStringLength)(env, s) as usize;
        let chars = ((**env).v1_1.GetStringChars)(env, s, core::ptr::null_mut());
        if chars.is_null() {
            return String::new();
        }
        let out = String::from_utf16_lossy(core::slice::from_raw_parts(chars, len));
        ((**env).v1_1.ReleaseStringChars)(env, s, chars);
        out
    }
}

/// `NativeEngine.version()`：引擎和 libghostty-vt 的版本
///
/// # Safety
/// 只由 JVM 调用：`env` 必须是当前线程有效的 JNIEnv。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_version(
    env: *mut JNIEnv,
    _cls: jclass,
) -> jstring {
    let s = format!(
        "antty-engine {} / libghostty-vt {}",
        env!("CARGO_PKG_VERSION"),
        libghostty_version()
    );
    // SAFETY: env 由 JVM 传入
    unsafe { to_jstring(env, &s) }
}

/// `NativeEngine.smoke(input)`：把 input 当作程序输出喂给 80x24 的终端，返回屏幕上的纯文本
///
/// # Safety
/// 只由 JVM 调用：`env` 必须是当前线程有效的 JNIEnv，`input` 是有效的 jstring 或 null。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_smoke(
    env: *mut JNIEnv,
    _cls: jclass,
    input: jstring,
) -> jstring {
    // SAFETY: env、input 由 JVM 传入
    let input = unsafe { from_jstring(env, input) };
    let text = match Terminal::new(80, 24) {
        Ok(mut t) => {
            t.write(input.as_bytes());
            t.plain_text().unwrap_or_else(|e| format!("错误：{e}"))
        }
        Err(e) => format!("错误：{e}"),
    };
    // SAFETY: 同上
    unsafe { to_jstring(env, &text) }
}
