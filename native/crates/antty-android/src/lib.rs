//! 新终端引擎的 JNI 入口，编成 libantty_engine.so，对应 Kotlin 的 `dev.antty.engine.NativeEngine`。
//!
//! - 会话（`session*`）：libghostty 终端 + PTY（proot）+ 读写线程。句柄是引用计数的（见 session::into_handle）：
//!   `sessionStart` 给调用方一份引用，`sessionRetain` 多拿一份，`sessionRelease` 放掉一份。任何线程都能调。
//! - 渲染器（`renderer*`）：EGL + GL 渲染，句柄是 `Box<RenderCtx>` 的指针。只能在 Kotlin 的渲染线程上调。
//!   `rendererAttach` 拿走传进来的那份会话引用（调用方先 retain）。
//! - 宿主进程（`host*`，见 host_process.rs）：桥接把环境交来的 0 / 1 / 2 接给宿主上的命令，对应 `dev.antty.bridge.HostProcess`。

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

use antty_term::{
    MouseAction, MouseButton, MouseSize, Rgb, SpawnSpec, Terminal, Theme, libghostty_version,
    xterm_palette,
};
use jni_sys::{
    JNI_VERSION_1_6, JNIEnv, JavaVM, jboolean, jbyteArray, jfloat, jint, jintArray, jlong,
    jobject, jobjectArray, jstring,
};

use jni_util::{from_byte_array, from_jstring, from_string_array, to_jstring};

/// 库加载时：记下 JavaVM，日志接到 Logcat，panic 打到 Logcat。
/// release 是 panic=unwind，但只有 SSH 连接线程上的 panic 展开（只结束那一条连接，报「会话出错」）；
/// 别的线程（渲染、PTY 读写、JNI 调用）照旧立即 abort，不让它们半死不活。
#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: *mut JavaVM, _reserved: *mut std::ffi::c_void) -> jint {
    jni_util::set_vm(vm);
    #[cfg(target_os = "android")]
    android_logger::init_once(
        android_logger::Config::default()
            .with_tag("antty-engine")
            .with_max_level(log::LevelFilter::Info),
    );
    std::panic::set_hook(Box::new(|info| {
        log::error!("panic：{info}");
        if std::thread::current().name() == Some(antty_ssh::THREAD_NAME) {
            antty_ssh::record_panic(&info.to_string());
        } else {
            std::process::abort();
        }
    }));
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
    scrollback_rows: jint,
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
        let scrollback = scrollback_rows.clamp(100, 50_000) as usize;
        match session::start(&spec, cols, rows, scrollback, &theme, listener) {
            Ok(s) => session::into_handle(s),
            Err(e) => {
                log::error!("新引擎会话启动失败：{e}");
                0
            }
        }
    }
}

/// `sshStart(host, port, user, password, keyPem, cols, rows, scrollback, fg, bg, cursor, ansi16, listener): Long`：
/// 内置 SSH 客户端开一个会话（连接在后台进行）。password / keyPem 恰好给一个（另一个 null）。失败返回 0。
/// listener 除了 onOutput / onExit 还要有 `onHostKey(algorithm, fingerprint, openssh): Boolean`（在连接线程上阻塞调用）。
///
/// # Safety
/// 只由 JVM 调用；参数类型照 NativeEngine.kt 的声明。
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sshStart(
    env: *mut JNIEnv,
    _this: jobject,
    host: jstring,
    port: jint,
    user: jstring,
    password: jstring,
    key_pem: jstring,
    cols: jint,
    rows: jint,
    scrollback_rows: jint,
    fg: jint,
    bg: jint,
    cursor: jint,
    ansi: jintArray,
    listener: jobject,
) -> jlong {
    unsafe {
        let auth = if !key_pem.is_null() {
            antty_ssh::Auth::Key(from_jstring(env, key_pem))
        } else {
            antty_ssh::Auth::Password(from_jstring(env, password))
        };
        let cfg = antty_ssh::Config {
            host: from_jstring(env, host),
            port: port.clamp(1, 65535) as u16,
            user: from_jstring(env, user),
            auth,
            cols: cols.clamp(1, 1000) as u16,
            rows: rows.clamp(1, 1000) as u16,
            term: "xterm-256color".into(),
        };
        let theme = theme(env, fg, bg, cursor, ansi);
        match session::start_ssh(cfg, scrollback_rows.clamp(100, 50_000) as usize, &theme, listener) {
            Ok(s) => session::into_handle(s),
            Err(e) => {
                log::error!("SSH 会话启动失败：{e}");
                0
            }
        }
    }
}

/// `sessionExitReason(h): String?`：SSH 会话失败的原因 `failed:<机器码>:<英文细节>`（机器码 connect / host_key / auth / session）；
/// 其余情况 null。
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionExitReason(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jstring {
    match unsafe { session::borrow(h) }.and_then(|s| s.exit_reason()) {
        Some(r) => unsafe { to_jstring(env, &r) },
        None => std::ptr::null_mut(),
    }
}

fn key_result(env: *mut JNIEnv, r: Result<antty_ssh::KeyPair, antty_ssh::KeyError>) -> jobjectArray {
    // ["ok", 私钥, 公钥, 算法, 指纹] 或 ["err", 机器码, 细节]
    unsafe {
        match r {
            Ok(k) => jni_util::to_string_array(env, &[Some("ok"), Some(&k.private_openssh), Some(&k.public_openssh), Some(&k.algorithm), Some(&k.fingerprint)]),
            Err(e) => {
                let detail = match &e {
                    antty_ssh::KeyError::Invalid(d) => d.clone(),
                    _ => String::new(),
                };
                jni_util::to_string_array(env, &[Some("err"), Some(e.code()), Some(&detail)])
            }
        }
    }
}

/// `sshGenerateKey(comment): Array<String?>`：新的 Ed25519 密钥，结果格式见 key_result
///
/// # Safety
/// 只由 JVM 调用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sshGenerateKey(
    env: *mut JNIEnv,
    _this: jobject,
    comment: jstring,
) -> jobjectArray {
    let comment = unsafe { from_jstring(env, comment) };
    key_result(env, antty_ssh::generate_ed25519(&comment))
}

/// `sshImportKey(text, passphrase): Array<String?>`：读用户给的私钥（passphrase 可以是 null），结果格式见 key_result；
/// 机器码 need_passphrase / bad_passphrase / invalid
///
/// # Safety
/// 只由 JVM 调用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sshImportKey(
    env: *mut JNIEnv,
    _this: jobject,
    text: jstring,
    passphrase: jstring,
) -> jobjectArray {
    let text = unsafe { from_jstring(env, text) };
    let pass = (!passphrase.is_null()).then(|| unsafe { from_jstring(env, passphrase) });
    key_result(env, antty_ssh::import_key(&text, pass.as_deref()))
}

/// `sessionKey(h, keyCode, meta, text, unshifted, down, repeat, composing): Boolean`。
/// text 为当前布局产出的 UTF-8 字符串（null / 空串表示没有），unshifted 为不带修饰键时的标量码点（0 表示没有）。
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用，text 是有效的 jstring 或 null。
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionKey(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    key_code: jint,
    meta: jint,
    text: jstring,
    unshifted: jint,
    down: jboolean,
    repeat: jboolean,
    composing: jboolean,
) -> jboolean {
    let Some(s) = (unsafe { session::borrow(h) }) else {
        return false;
    };
    let text_s = unsafe { from_jstring(env, text) };
    let text_opt = (!text_s.is_empty()).then_some(text_s.as_str());
    let unshifted_ch = (unshifted > 0)
        .then(|| char::from_u32(unshifted as u32))
        .flatten();
    s.key(
        key_code,
        meta,
        text_opt,
        unshifted_ch,
        down,
        repeat,
        composing,
    )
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

fn mouse_size(
    screen_w: jint,
    screen_h: jint,
    cell_w: jint,
    cell_h: jint,
    padding: jint,
) -> MouseSize {
    let p = padding.max(0) as u32;
    MouseSize {
        screen_width: screen_w.max(1) as u32,
        screen_height: screen_h.max(1) as u32,
        cell_width: cell_w.max(1) as u32,
        cell_height: cell_h.max(1) as u32,
        padding_top: p,
        padding_bottom: p,
        padding_right: p,
        padding_left: p,
    }
}

/// `sessionScroll(h, rows, x, y, screenW, screenH, cellW, cellH, padding)`
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionScroll(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    rows: jint,
    x: jfloat,
    y: jfloat,
    screen_w: jint,
    screen_h: jint,
    cell_w: jint,
    cell_h: jint,
    padding: jint,
) {
    if let Some(s) = unsafe { session::borrow(h) } {
        s.scroll(rows, x, y, mouse_size(screen_w, screen_h, cell_w, cell_h, padding));
    }
}

/// `sessionMouse(h, action, button, meta, x, y, anyPressed, screenW, screenH, cellW, cellH, padding): Boolean`
/// action: 0=Press, 1=Release, 2=Motion; button: 0=None, 1=Left, 2=Right, 3=Middle, 4=WheelUp, 5=WheelDown
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionMouse(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    action: jint,
    button: jint,
    meta: jint,
    x: jfloat,
    y: jfloat,
    any_pressed: jboolean,
    screen_w: jint,
    screen_h: jint,
    cell_w: jint,
    cell_h: jint,
    padding: jint,
) -> jboolean {
    let Some(s) = (unsafe { session::borrow(h) }) else {
        return false;
    };
    let act = match action {
        1 => MouseAction::Release,
        2 => MouseAction::Motion,
        _ => MouseAction::Press,
    };
    let btn = match button {
        1 => Some(MouseButton::Left),
        2 => Some(MouseButton::Right),
        3 => Some(MouseButton::Middle),
        4 => Some(MouseButton::WheelUp),
        5 => Some(MouseButton::WheelDown),
        _ => None,
    };
    s.mouse(
        act,
        btn,
        meta,
        x,
        y,
        any_pressed,
        mouse_size(screen_w, screen_h, cell_w, cell_h, padding),
    )
}

/// `sessionMouseTracking(h): Boolean`
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionMouseTracking(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jboolean {
    unsafe { session::borrow(h) }.is_some_and(|s| s.mouse_tracking())
}

/// `sessionAltScreen(h): Boolean`：现在是不是全屏程序（备用屏）
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionAltScreen(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jboolean {
    unsafe { session::borrow(h) }.is_some_and(|s| s.alt_screen())
}

/// `sessionGridSize(h): Long`：高 32 位是列、低 32 位是行
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionGridSize(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jlong {
    let Some(s) = (unsafe { session::borrow(h) }) else {
        return 0;
    };
    let (c, r) = s.grid_size();
    ((c as i64) << 32) | r as i64
}

/// `sessionSelectWord(h, col, row): Boolean`
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionSelectWord(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    col: jint,
    row: jint,
) -> jboolean {
    unsafe { session::borrow(h) }
        .is_some_and(|s| s.select_word(col.max(0) as u16, row.max(0) as u32))
}

/// `sessionViewportLines(h): String?`：视口每一行的文字，`\n` 分隔（行里不会有换行）；会话已没了返回 null
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionViewportLines(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jstring {
    let Some(text) = unsafe { session::borrow(h) }.and_then(|s| s.viewport_lines()) else {
        return std::ptr::null_mut();
    };
    unsafe { to_jstring(env, &text) }
}

/// `sessionLinkAt(h, col, row): String?`：视口 (col, row) 上的链接地址，不在链接上返回 null。
/// 显示的文字和地址不一样时（OSC 8）地址后面跟换行和那段文字（最多 200 字，可能是空的）。
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionLinkAt(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    col: jint,
    row: jint,
) -> jstring {
    let Some(link) = unsafe { session::borrow(h) }.and_then(|s| s.link_at(col.max(0) as u16, row.max(0) as u32)) else {
        return std::ptr::null_mut();
    };
    let mut out = link.uri.clone();
    if link.disguised() {
        out.push('\n');
        out.extend(link.text.chars().take(200));
    }
    unsafe { to_jstring(env, &out) }
}

/// `sessionSelectRange(h, startCol, startRow, endCol, endRow): Boolean`
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionSelectRange(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    start_col: jint,
    start_row: jint,
    end_col: jint,
    end_row: jint,
) -> jboolean {
    unsafe { session::borrow(h) }.is_some_and(|s| {
        s.select_range(
            start_col.max(0) as u16,
            start_row.max(0) as u32,
            end_col.max(0) as u16,
            end_row.max(0) as u32,
        )
    })
}

/// `sessionSelectAll(h): Boolean`
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionSelectAll(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jboolean {
    unsafe { session::borrow(h) }.is_some_and(|s| s.select_all())
}

/// `sessionUpdateSelection(h, isStart, col, row): Boolean`（返回起止手柄是否发生交叉互换）
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionUpdateSelection(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
    is_start: jboolean,
    col: jint,
    row: jint,
) -> jboolean {
    unsafe { session::borrow(h) }
        .is_some_and(|s| s.update_selection(is_start, col.max(0) as u16, row.max(0) as u32))
}

/// `sessionClearSelection(h)`
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionClearSelection(
    _env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) {
    if let Some(s) = unsafe { session::borrow(h) } {
        s.clear_selection();
    }
}

/// `sessionSelectedText(h): String?`
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionSelectedText(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jstring {
    let Some(text) = unsafe { session::borrow(h) }.and_then(|s| s.selected_text()) else {
        return std::ptr::null_mut();
    };
    unsafe { to_jstring(env, &text) }
}

/// `sessionSelectionBounds(h): IntArray?`：返回 `[startCol, startRow, endCol, endRow]`（滚出视口的端点为 -1, -1）；无选区返回 null
///
/// # Safety
/// 只由 JVM 调用；调用方持有 h 的一份引用。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_engine_NativeEngine_sessionSelectionBounds(
    env: *mut JNIEnv,
    _this: jobject,
    h: jlong,
) -> jintArray {
    let Some(b) = unsafe { session::borrow(h) }.and_then(|s| s.selection_bounds()) else {
        return std::ptr::null_mut();
    };
    let (sc, sr) = b.start.map_or((-1, -1), |(c, r)| (c as i32, r as i32));
    let (ec, er) = b.end.map_or((-1, -1), |(c, r)| (c as i32, r as i32));
    let vals = [sc, sr, ec, er];
    unsafe {
        let arr = ((**env).v1_1.NewIntArray)(env, 4);
        if !arr.is_null() {
            ((**env).v1_1.SetIntArrayRegion)(env, arr, 0, 4, vals.as_ptr());
        }
        arr
    }
}
