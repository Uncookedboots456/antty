//! 一个新引擎会话：libghostty 终端 + 传输层（[`Io`]：PTY 里跑 proot，或者内置 SSH 客户端的连接）+ 读线程。
//! SSH 会话没有读写线程：antty-ssh 的连接线程直接把输出喂给终端、按键字节经 `Conn::write` 排进它的通道。
//! 读线程把输出喂给终端、把查询的回应写回 PTY，然后通知 Kotlin 的监听者（`onOutput()`：该画了；`onExit(int)`：程序结束了）。
//! 终端状态和界面无关：界面关掉、Surface 没了，会话照样跑；渲染器有 Surface 时再接上来读快照。
//! 写给程序的字节（按键、粘贴、查询的回应）都交给专门的写线程：程序不读输入时 PTY 会写满，
//! 不能让界面线程或读线程卡在 write 上（读线程卡住还会和程序互相等死）。

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Sender};
use std::sync::{Arc, Mutex};

use antty_term::{
    Key, KeyAction, KeyEncoder, Mods, MouseAction, MouseButton, MouseEncoder, MouseSize, Pty,
    PtyWriter, SelectionBounds, SpawnSpec, Terminal, Theme,
};
use jni_sys::{jmethodID, jobject, jvalue};

use crate::jni_util::{self, GlobalRef};
use crate::keymap;

/// 会话的另一头
pub enum Io {
    Pty(Pty),
    Ssh(antty_ssh::Conn),
}

pub struct Shared {
    pub term: Mutex<Terminal>,
    pub io: Io,
    /// SSH 会话失败的原因（`failed:<机器码>:<英文细节>`），给 Kotlin 在 onExit 后读
    exit_reason: Mutex<Option<String>>,
    encoder: Mutex<KeyEncoder>,
    mouse_encoder: Mutex<MouseEncoder>,
    /// 交给写线程的字节（只有 PTY 会话有）；Shared 释放时发送端随之关闭，写线程退出
    writer: Mutex<Option<Sender<Vec<u8>>>>,
    /// 有新输出、渲染线程还没画：避免大量输出时每次 read 都通知 Kotlin
    pub pending: AtomicBool,
    /// 程序切到了备用屏（vim、yazi 这类全屏程序）。画面每帧都要看，不为它抢终端的锁
    alt_screen: AtomicBool,
    listener: GlobalRef,
    on_output: jmethodID,
    on_exit: jmethodID,
}

// SAFETY: jmethodID 在进程里全局有效；其余字段本身是 Send + Sync
unsafe impl Send for Shared {}
unsafe impl Sync for Shared {}

impl Shared {
    fn send(&self, bytes: Vec<u8>) {
        if bytes.is_empty() {
            return;
        }
        match &self.io {
            Io::Ssh(c) => c.write(bytes),
            Io::Pty(_) => {
                if let Some(w) = self.writer.lock().unwrap().as_ref() {
                    let _ = w.send(bytes);
                }
            }
        }
    }

    /// 改远端的窗口尺寸（PTY 的 TIOCSWINSZ / SSH 的 window-change）
    pub fn resize_io(&self, cols: u16, rows: u16, px_w: u16, px_h: u16) {
        match &self.io {
            Io::Pty(p) => {
                let _ = p.resize(cols, rows, px_w, px_h);
            }
            Io::Ssh(c) => c.resize(cols, rows, px_w, px_h),
        }
    }

    /// SSH 会话失败的原因；PTY 会话和正常结束都是 None
    pub fn exit_reason(&self) -> Option<String> {
        self.exit_reason.lock().unwrap().clone()
    }

    /// 程序的输出：喂给终端，把查询的回应写回去，通知界面
    fn feed(&self, data: &[u8]) {
        let responses = {
            let mut t = self.term.lock().unwrap();
            t.write(data);
            self.alt_screen
                .store(t.is_alternate_screen().unwrap_or(false), Ordering::Release);
            t.take_responses()
        };
        self.send(responses);
        self.notify_output();
    }

    pub fn alt_screen(&self) -> bool {
        self.alt_screen.load(Ordering::Acquire)
    }

    fn notify_output(&self) {
        if !self.pending.swap(true, Ordering::AcqRel)
            && let Some(env) = jni_util::current_env()
        {
            // SAFETY: 当前线程挂在 JVM 上；onOutput()V 没有参数
            unsafe { jni_util::call_void(env, self.listener.get(), self.on_output, &[]) };
        }
    }

    /// 按键 → 字节 → PTY。返回 false 表示这个键未由终端消费（让 Kotlin 交给系统处理）。
    #[allow(clippy::too_many_arguments)]
    pub fn key(
        &self,
        key_code: i32,
        meta: i32,
        text: Option<&str>,
        unshifted: Option<char>,
        down: bool,
        repeat: bool,
        composing: bool,
    ) -> bool {
        let key = keymap::ghostty_key(key_code, meta, text.is_some());
        if key == Key::GHOSTTY_KEY_UNIDENTIFIED && text.is_none() {
            return false;
        }
        let (mods, extra_mods) = keymap::extract_mods(meta);
        let consumed = compute_consumed(mods, extra_mods, meta, text, unshifted);
        let action = match (down, repeat) {
            (false, _) => KeyAction::Release,
            (true, true) => KeyAction::Repeat,
            (true, false) => KeyAction::Press,
        };
        let bytes = {
            let mut t = self.term.lock().unwrap();
            let r = self.encoder.lock().unwrap().encode_with(
                &t,
                action,
                key,
                mods,
                consumed,
                extra_mods,
                composing,
                text.unwrap_or(""),
                unshifted,
            );
            if let Ok(b) = &r
                && down
                && !b.is_empty()
            {
                // 只有真正发出输入字节时才回到底部并清选区，免得单按 Shift/Ctrl 破坏浏览/选区
                let _ = t.scroll_viewport_bottom();
                let _ = t.clear_selection();
            }
            r
        };
        match bytes {
            Ok(b) => {
                if !b.is_empty() {
                    self.send(b);
                    // 视口可能滚回了底部，也要画一帧
                    self.notify_output();
                    return true;
                }
                if keymap::is_modifier_key(key) || keymap::is_passthrough_when_empty(key) {
                    return false;
                }
                if composing {
                    return true;
                }
                // 常规终端键松开时也消费，防止 Android View 在 keyup 触发点击或焦点跳转
                !down
            }
            Err(e) => {
                log::warn!("按键编码失败：{e}");
                false
            }
        }
    }

    pub fn write(&self, bytes: &[u8]) {
        {
            let mut t = self.term.lock().unwrap();
            let _ = t.scroll_viewport_bottom();
            let _ = t.clear_selection();
        }
        self.send(bytes.to_vec());
        self.notify_output();
    }
}

/// 会话句柄：`Arc<Shared>` 的裸指针（引用计数）。会话管理器持有一份；渲染器接上会话时另拿一份（[`retain`]），
/// 断开时放掉。谁放掉最后一份谁释放，所以「会话结束被释放」和「渲染器正要接上它」同时发生也不会用到已释放的内存。
pub fn into_handle(s: Arc<Shared>) -> i64 {
    Arc::into_raw(s) as i64
}

/// 借用句柄（调用方必须持有一份引用）
///
/// # Safety
/// h 是仍被调用方持有的句柄，或 0
pub unsafe fn borrow<'a>(h: i64) -> Option<&'a Shared> {
    unsafe { (h as *const Shared).as_ref() }
}

/// 多拿一份引用，返回同一个句柄值
///
/// # Safety
/// h 是仍被调用方持有的句柄，或 0
pub unsafe fn retain(h: i64) -> i64 {
    if h != 0 {
        unsafe { Arc::increment_strong_count(h as *const Shared) };
    }
    h
}

/// 收回一份引用的所有权（析构它就是放掉这份引用）
///
/// # Safety
/// h 是调用方持有、且不再使用的一份引用，或 0
pub unsafe fn take(h: i64) -> Option<Arc<Shared>> {
    (h != 0).then(|| unsafe { Arc::from_raw(h as *const Shared) })
}

/// 起一个会话
///
/// # Safety
/// 在挂在 JVM 上的线程调用；listener 有 `onOutput()V` 和 `onExit(I)V`
pub unsafe fn start(
    spec: &SpawnSpec,
    cols: u16,
    rows: u16,
    scrollback_rows: usize,
    theme: &Theme,
    listener: jobject,
) -> Result<Arc<Shared>, String> {
    let env = jni_util::current_env().ok_or("当前线程没有挂在 JVM 上")?;
    let (on_output, on_exit) = unsafe {
        (
            jni_util::method(env, listener, "onOutput", "()V").ok_or("监听者没有 onOutput()")?,
            jni_util::method(env, listener, "onExit", "(I)V").ok_or("监听者没有 onExit(int)")?,
        )
    };
    let mut term = Terminal::new(cols, rows).map_err(|e| e.to_string())?;
    let _ = term.set_scrollback_max_lines(scrollback_rows);
    term.set_theme(theme).map_err(|e| e.to_string())?;
    let pty = Pty::spawn(spec, cols, rows).map_err(|e| format!("起 {} 失败：{e}", spec.program))?;
    let pty_writer = pty.writer().map_err(|e| e.to_string())?;
    let (tx, rx) = mpsc::channel::<Vec<u8>>();
    std::thread::Builder::new()
        .name("antty-pty-write".into())
        .spawn(move || write_loop(pty_writer, rx))
        .map_err(|e| e.to_string())?;
    let shared = Arc::new(Shared {
        term: Mutex::new(term),
        io: Io::Pty(pty),
        exit_reason: Mutex::new(None),
        encoder: Mutex::new(KeyEncoder::new().map_err(|e| e.to_string())?),
        mouse_encoder: Mutex::new(MouseEncoder::new().map_err(|e| e.to_string())?),
        writer: Mutex::new(Some(tx)),
        pending: AtomicBool::new(false),
        alt_screen: AtomicBool::new(false),
        // SAFETY: env 是当前线程的
        listener: unsafe { GlobalRef::new(env, listener) },
        on_output,
        on_exit,
    });
    let reader = shared.clone();
    std::thread::Builder::new()
        .name("antty-pty".into())
        .spawn(move || read_loop(reader))
        .map_err(|e| e.to_string())?;
    Ok(shared)
}

impl Shared {
    /// 结束程序：先 SIGHUP（shell 能正常退出、存历史），1 秒后还没退就 SIGKILL。
    /// proot 带 --kill-on-exit，它一死环境里的程序都会被结束。读线程读到结束后回调 onExit。
    /// SSH 会话：断开连接，连接线程收尾后回调 onExit。
    pub fn close(self: &Arc<Self>) {
        let pty = match &self.io {
            Io::Ssh(c) => {
                c.close();
                return;
            }
            Io::Pty(p) => p,
        };
        pty.hangup();
        let s = self.clone();
        let _ = std::thread::Builder::new()
            .name("antty-pty-kill".into())
            .spawn(move || {
                std::thread::sleep(std::time::Duration::from_secs(1));
                if let Io::Pty(p) = &s.io
                    && !p.exited()
                {
                    log::warn!("程序没响应 SIGHUP，改用 SIGKILL");
                    p.kill();
                }
            });
    }

    /// 粘贴：按程序是否开了括号粘贴编码（见 Terminal::encode_paste），交给写线程
    pub fn paste(&self, text: &str) {
        let bytes = {
            let mut t = self.term.lock().unwrap();
            let _ = t.scroll_viewport_bottom();
            let _ = t.clear_selection();
            t.encode_paste(text)
        };
        match bytes {
            Ok(b) => {
                self.send(b);
                self.notify_output();
            }
            Err(e) => log::warn!("粘贴编码失败：{e}"),
        }
    }

    /// 换主题（默认前景、背景、光标色、调色板）；程序用 OSC 改过的颜色不受影响
    pub fn set_theme(&self, theme: &Theme) {
        if let Err(e) = self.term.lock().unwrap().set_theme(theme) {
            log::warn!("设置主题失败：{e}");
        }
        self.notify_output();
    }

    /// 滚动：主屏滚视口；程序开了鼠标上报则发滚轮事件；备用屏且未开鼠标上报则发上下方向键（less / man / vim）
    pub fn scroll(&self, rows: i32, x: f32, y: f32, size: MouseSize) {
        if rows == 0 {
            return;
        }
        let steps = rows.unsigned_abs().min(30);
        let mut to_send = Vec::new();
        let mut viewport_moved = false;
        {
            let mut t = self.term.lock().unwrap();
            if t.mouse_tracking().unwrap_or(false) {
                let btn = if rows < 0 {
                    MouseButton::WheelUp
                } else {
                    MouseButton::WheelDown
                };
                let mut menc = self.mouse_encoder.lock().unwrap();
                for _ in 0..steps {
                    if let Ok(b) = menc.encode(
                        &t,
                        MouseAction::Press,
                        Some(btn),
                        Mods::default(),
                        x,
                        y,
                        false,
                        size,
                    ) {
                        to_send.extend_from_slice(&b);
                    }
                }
            } else if t.is_alternate_screen().unwrap_or(false) {
                let key = if rows < 0 {
                    Key::GHOSTTY_KEY_ARROW_UP
                } else {
                    Key::GHOSTTY_KEY_ARROW_DOWN
                };
                let mut kenc = self.encoder.lock().unwrap();
                for _ in 0..steps {
                    if let Ok(b) = kenc.encode(
                        &t,
                        KeyAction::Press,
                        key,
                        Mods::default(),
                        Mods::default(),
                        "",
                        None,
                    ) {
                        to_send.extend_from_slice(&b);
                    }
                }
            } else {
                let _ = t.scroll_viewport_delta(rows as isize);
                viewport_moved = true;
            }
        }
        if !to_send.is_empty() {
            self.send(to_send);
        }
        if viewport_moved {
            self.notify_output();
        }
    }

    /// 鼠标事件上报；仅在程序开启鼠标追踪时发送并返回 true
    #[allow(clippy::too_many_arguments)]
    pub fn mouse(
        &self,
        action: MouseAction,
        button: Option<MouseButton>,
        meta: i32,
        x: f32,
        y: f32,
        any_pressed: bool,
        size: MouseSize,
    ) -> bool {
        let (mods, _) = keymap::extract_mods(meta);
        let bytes = {
            let t = self.term.lock().unwrap();
            if !t.mouse_tracking().unwrap_or(false) {
                return false;
            }
            self.mouse_encoder
                .lock()
                .unwrap()
                .encode(&t, action, button, mods, x, y, any_pressed, size)
                .ok()
        };
        if let Some(b) = bytes {
            self.send(b);
        }
        true
    }

    pub fn mouse_tracking(&self) -> bool {
        self.term.lock().unwrap().mouse_tracking().unwrap_or(false)
    }

    pub fn grid_size(&self) -> (u16, u16) {
        self.term.lock().unwrap().size().unwrap_or((0, 0))
    }

    pub fn select_word(&self, col: u16, row: u32) -> bool {
        let ok = self
            .term
            .lock()
            .unwrap()
            .select_word_at(col, row)
            .unwrap_or(false);
        if ok {
            self.notify_output();
        }
        ok
    }

    /// 视口每一行的文字，用换行连起来（读屏用）
    pub fn viewport_lines(&self) -> Option<String> {
        self.term.lock().unwrap().viewport_lines().ok().map(|l| l.join("\n"))
    }

    /// 视口 (col, row) 上的链接地址（OSC 8 或认出来的网址）
    pub fn link_at(&self, col: u16, row: u32) -> Option<antty_term::Link> {
        self.term.lock().unwrap().link_at(col, row).ok().flatten()
    }

    pub fn select_range(&self, sc: u16, sr: u32, ec: u16, er: u32) -> bool {
        let ok = self
            .term
            .lock()
            .unwrap()
            .select_range(sc, sr, ec, er)
            .unwrap_or(false);
        if ok {
            self.notify_output();
        }
        ok
    }

    pub fn select_all(&self) -> bool {
        let ok = self.term.lock().unwrap().select_all().unwrap_or(false);
        if ok {
            self.notify_output();
        }
        ok
    }

    pub fn update_selection(&self, is_start: bool, col: u16, row: u32) -> bool {
        let swapped = self
            .term
            .lock()
            .unwrap()
            .update_selection_endpoint(is_start, col, row)
            .unwrap_or(false);
        self.notify_output();
        swapped
    }

    pub fn clear_selection(&self) {
        let _ = self.term.lock().unwrap().clear_selection();
        self.notify_output();
    }

    pub fn selected_text(&self) -> Option<String> {
        self.term.lock().unwrap().selected_text().ok().flatten()
    }

    pub fn selection_bounds(&self) -> Option<SelectionBounds> {
        self.term
            .lock()
            .unwrap()
            .selection_viewport_bounds()
            .ok()
            .flatten()
    }
}

fn read_loop(s: Arc<Shared>) {
    let attached = jni_util::attach_daemon().is_some();
    let Io::Pty(pty) = &s.io else { return };
    let mut buf = vec![0u8; 64 * 1024];
    loop {
        let n = match pty.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => n,
            Err(e) => {
                log::warn!("读 PTY 失败：{e}");
                break;
            }
        };
        s.feed(&buf[..n]);
    }
    let code = pty.wait().unwrap_or(-1);
    log::info!("会话结束，退出码 {code}");
    if let Some(env) = jni_util::current_env() {
        // SAFETY: 当前线程挂在 JVM 上；onExit(I)V
        unsafe { jni_util::call_void(env, s.listener.get(), s.on_exit, &[jvalue { i: code }]) };
    }
    // 析构 GlobalRef 要在挂着的时候
    drop(s);
    if attached {
        jni_util::detach();
    }
}

fn write_loop(w: PtyWriter, rx: mpsc::Receiver<Vec<u8>>) {
    for bytes in rx {
        if let Err(e) = w.write_all(&bytes) {
            log::info!("写 PTY 结束：{e}");
            break;
        }
    }
}

/// 推算生成 `text` 时消费掉的修饰键（Shift / AltGr）。
fn compute_consumed(
    mods: Mods,
    extra_mods: u16,
    meta: i32,
    text: Option<&str>,
    unshifted: Option<char>,
) -> Mods {
    let text_str = text.unwrap_or("");
    let mut chars = text_str.chars();
    let single_char = match (chars.next(), chars.next()) {
        (Some(c), None) => Some(c),
        _ => None,
    };
    let printable = !text_str.is_empty()
        && !text_str
            .chars()
            .any(|c| (c as u32) < 0x20 || c == '\u{7f}');
    let caps_lock = (extra_mods & Mods::CAPS_LOCK) != 0;
    let alt_right = (extra_mods & Mods::ALT_SIDE) != 0 && (meta & keymap::META_ALT_LEFT_ON) == 0;

    // 打出的字和 unshifted 不同，或者 CapsLock + Shift 相互抵消回小写字母时，说明 Shift 被用掉了
    let shift_consumed = mods.shift
        && printable
        && (single_char != unshifted
            || (caps_lock
                && single_char.is_some_and(|c| c.to_uppercase().ne(c.to_lowercase()))));

    // 仅右 Alt（AltGr）且产生了非大小写变换的新字符时，认为 Alt 已被布局消费（不加 ESC 前缀）
    let capslock_case_only = caps_lock
        && !mods.shift
        && single_char.is_some()
        && unshifted.is_some_and(|u| single_char == u.to_uppercase().next());
    let alt_consumed = mods.alt
        && alt_right
        && printable
        && single_char != unshifted
        && !shift_consumed
        && !capslock_case_only;

    Mods {
        shift: shift_consumed,
        alt: alt_consumed,
        ..Mods::default()
    }
}

// ---------- SSH 会话 ----------

/// 连接线程拿到 Shared 之前（connect 返回之后才建得出 Shared）先在这里等
type Slot = (Mutex<Option<Arc<Shared>>>, std::sync::Condvar);

struct SshEvents {
    slot: Arc<Slot>,
    on_host_key: jmethodID,
    attached: bool,
}

// SAFETY: jmethodID 在进程里全局有效
unsafe impl Send for SshEvents {}

impl SshEvents {
    fn shared(&self) -> Arc<Shared> {
        let (m, cv) = &*self.slot;
        let mut g = m.lock().unwrap();
        while g.is_none() {
            g = cv.wait(g).unwrap();
        }
        g.as_ref().unwrap().clone()
    }

    /// 连接线程第一次回调 Java 时挂到 JVM 上（守护线程），结束时摘下
    fn env(&mut self) -> Option<*mut jni_sys::JNIEnv> {
        if !self.attached {
            self.attached = jni_util::attach_daemon().is_some();
        }
        jni_util::current_env()
    }
}

impl antty_ssh::Events for SshEvents {
    fn host_key(&mut self, key: &antty_ssh::HostKey) -> bool {
        let s = self.shared();
        // 这个回调在 tokio 的阻塞线程上（不是连接线程），不能用 self.env()：它的 attached 记的是连接线程。
        // 这里自己挂、用完自己摘（阻塞线程会被复用，也可能先退出）
        let attached_here = jni_util::current_env().is_none();
        let Some(env) = jni_util::attach_daemon() else { return false };
        // SAFETY: 当前线程挂在 JVM 上；onHostKey(String,String,String)Z
        let ok = unsafe {
            let a = jni_util::to_jstring(env, &key.algorithm);
            let f = jni_util::to_jstring(env, &key.fingerprint);
            let o = jni_util::to_jstring(env, &key.openssh);
            let ok = jni_util::call_boolean(env, s.listener.get(), self.on_host_key, &[jvalue { l: a }, jvalue { l: f }, jvalue { l: o }]);
            jni_util::delete_local(env, a);
            jni_util::delete_local(env, f);
            jni_util::delete_local(env, o);
            ok
        };
        // Shared 里有 GlobalRef，最后一份引用在这里放掉的话析构要在挂着的时候
        drop(s);
        if attached_here {
            jni_util::detach();
        }
        ok
    }

    fn output(&mut self, data: &[u8]) {
        let s = self.shared();
        self.env();
        s.feed(data);
    }

    fn closed(&mut self, end: antty_ssh::End) {
        let s = self.shared();
        let code = match &end {
            antty_ssh::End::Exit(Some(c)) => *c as i32,
            antty_ssh::End::Exit(None) | antty_ssh::End::Closed => 0,
            antty_ssh::End::Failed(kind, detail) => {
                *s.exit_reason.lock().unwrap() = Some(format!("failed:{}:{detail}", kind.code()));
                -1
            }
        };
        if let Some(env) = self.env() {
            // SAFETY: 当前线程挂在 JVM 上；onExit(I)V
            unsafe { jni_util::call_void(env, s.listener.get(), s.on_exit, &[jvalue { i: code }]) };
        }
        // 放掉连接线程手里的引用（析构 GlobalRef 要在挂着的时候），再摘下
        drop(s);
        self.slot.0.lock().unwrap().take();
        if self.attached {
            jni_util::detach();
            self.attached = false;
        }
    }
}

/// 开一个 SSH 会话（连接在后台进行；连上之前按的键排队）。
///
/// # Safety
/// 在挂在 JVM 上的线程调用；listener 有 `onOutput()V`、`onExit(I)V` 和 `onHostKey(String,String,String)Z`
pub unsafe fn start_ssh(
    cfg: antty_ssh::Config,
    scrollback_rows: usize,
    theme: &Theme,
    listener: jobject,
) -> Result<Arc<Shared>, String> {
    let env = jni_util::current_env().ok_or("当前线程没有挂在 JVM 上")?;
    let (on_output, on_exit, on_host_key) = unsafe {
        (
            jni_util::method(env, listener, "onOutput", "()V").ok_or("监听者没有 onOutput()")?,
            jni_util::method(env, listener, "onExit", "(I)V").ok_or("监听者没有 onExit(int)")?,
            jni_util::method(env, listener, "onHostKey", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Z")
                .ok_or("监听者没有 onHostKey(String, String, String)")?,
        )
    };
    let mut term = Terminal::new(cfg.cols, cfg.rows).map_err(|e| e.to_string())?;
    let _ = term.set_scrollback_max_lines(scrollback_rows);
    term.set_theme(theme).map_err(|e| e.to_string())?;
    let slot: Arc<Slot> = Arc::new((Mutex::new(None), std::sync::Condvar::new()));
    let conn = antty_ssh::connect(cfg, SshEvents { slot: slot.clone(), on_host_key, attached: false })
        .map_err(|e| e.to_string())?;
    let shared = Arc::new(Shared {
        term: Mutex::new(term),
        io: Io::Ssh(conn),
        exit_reason: Mutex::new(None),
        encoder: Mutex::new(KeyEncoder::new().map_err(|e| e.to_string())?),
        mouse_encoder: Mutex::new(MouseEncoder::new().map_err(|e| e.to_string())?),
        writer: Mutex::new(None),
        pending: AtomicBool::new(false),
        alt_screen: AtomicBool::new(false),
        // SAFETY: env 是当前线程的
        listener: unsafe { GlobalRef::new(env, listener) },
        on_output,
        on_exit,
    });
    *slot.0.lock().unwrap() = Some(shared.clone());
    slot.1.notify_all();
    Ok(shared)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn consumed_handles_capslock_shift_cancel_and_altgr() {
        let shift_caps = Mods {
            shift: true,
            ..Mods::default()
        };
        let c = compute_consumed(shift_caps, Mods::CAPS_LOCK, 0, Some("a"), Some('a'));
        assert!(c.shift);
        assert!(!c.alt);

        // Shift + Space 不应算作消费 Shift
        let space = compute_consumed(shift_caps, Mods::CAPS_LOCK, 0, Some(" "), Some(' '));
        assert!(!space.shift);

        // AltGr + '2' -> '@'：消费 alt，不发 ESC 前缀
        let alt = Mods {
            alt: true,
            ..Mods::default()
        };
        let altgr = compute_consumed(
            alt,
            Mods::ALT_SIDE,
            keymap::META_ALT_RIGHT_ON,
            Some("@"),
            Some('2'),
        );
        assert!(altgr.alt);

        // 左 Alt + Shift + '2' -> '@'：Shift 被消费，左 Alt 不被消费
        let left_alt_shift = Mods {
            alt: true,
            shift: true,
            ..Mods::default()
        };
        let las = compute_consumed(
            left_alt_shift,
            0,
            keymap::META_ALT_LEFT_ON | keymap::META_SHIFT_ON,
            Some("@"),
            Some('2'),
        );
        assert!(las.shift);
        assert!(!las.alt);

        // CapsLock + 右 Alt + 'a' -> 'A'：仅 CapsLock 变大写，不算 AltGr 消费
        let caps_ralt = compute_consumed(
            alt,
            Mods::CAPS_LOCK | Mods::ALT_SIDE,
            keymap::META_ALT_RIGHT_ON | keymap::META_CAPS_LOCK_ON,
            Some("A"),
            Some('a'),
        );
        assert!(!caps_ralt.alt);
    }
}
