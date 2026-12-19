//! 桥接在宿主上起命令的 JNI（对应 Kotlin 的 `dev.antty.bridge.HostProcess`），编成 libantty_host.so。
//! 环境里的 antty 经 SCM_RIGHTS 交来的 0 / 1 / 2 直接接成子进程的标准输入输出（见 antty_proc::Child）。
//! 单独一个小 so，不带 libghostty：特权 helper 进程（root / Shizuku 起的 app_process）也加载它，
//! 在那边起命令时可以带身份（root helper 把 adb 命令降到 shell）。
//!
//! 句柄是 `Box<Child>` 的指针。`hostWaitExited` 阻塞到程序退出（不收尸），`hostWait` 收尸；`hostSignal` 可以在别的线程同时调；
//! `hostFree` 只能在 `hostWait` 返回、且不会再有 `hostSignal` 之后调（Kotlin 那边用锁保证）。

use antty_proc::{Child, Credentials, SpawnSpec};
use jni_sys::{JNIEnv, jint, jintArray, jlong, jobject, jobjectArray, jstring};

/// # Safety
/// env 是当前线程的，s 是有效的 jstring 或 null
unsafe fn from_jstring(env: *mut JNIEnv, s: jstring) -> String {
    if s.is_null() {
        return String::new();
    }
    unsafe {
        let len = ((**env).v1_1.GetStringLength)(env, s) as usize;
        let chars = ((**env).v1_1.GetStringChars)(env, s, std::ptr::null_mut());
        if chars.is_null() {
            return String::new();
        }
        let out = String::from_utf16_lossy(std::slice::from_raw_parts(chars, len));
        ((**env).v1_1.ReleaseStringChars)(env, s, chars);
        out
    }
}

/// # Safety
/// env 是当前线程的，arr 是 String[] 或 null
unsafe fn from_string_array(env: *mut JNIEnv, arr: jobjectArray) -> Vec<String> {
    if arr.is_null() {
        return Vec::new();
    }
    unsafe {
        let n = ((**env).v1_1.GetArrayLength)(env, arr);
        (0..n)
            .map(|i| {
                let s = ((**env).v1_1.GetObjectArrayElement)(env, arr, i);
                let v = from_jstring(env, s);
                ((**env).v1_1.DeleteLocalRef)(env, s);
                v
            })
            .collect()
    }
}

/// # Safety
/// env 是当前线程的，arr 是 int[] 或 null
unsafe fn from_int_array(env: *mut JNIEnv, arr: jintArray) -> Vec<i32> {
    if arr.is_null() {
        return Vec::new();
    }
    unsafe {
        let n = ((**env).v1_1.GetArrayLength)(env, arr);
        let mut v = vec![0; n as usize];
        ((**env).v1_1.GetIntArrayRegion)(env, arr, 0, n, v.as_mut_ptr());
        v
    }
}

/// `hostSpawn(program, argv, env, cwd, fd0, fd1, fd2, uid, gid, groups, err): Long`：成功返回句柄（非 0），失败返回 0、errno 写进 `err[0]`。
/// 句柄不能按正负判断：Android 的堆指针带标签（最高字节 0xB4），转成 jlong 是负数。三个 fd 仍归调用方，起完就可以关。
/// `uid` 小于 0 时不换身份；否则子进程 exec 之前换成 uid / gid / groups（调用方要有权限，失败是 EPERM）。
///
/// # Safety
/// 只由 JVM 调用；参数类型照 HostProcess.kt 的声明。
#[unsafe(no_mangle)]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_dev_antty_bridge_HostProcess_hostSpawn(
    env: *mut JNIEnv,
    _class: jobject,
    program: jstring,
    argv: jobjectArray,
    envp: jobjectArray,
    cwd: jstring,
    fd0: jint,
    fd1: jint,
    fd2: jint,
    uid: jint,
    gid: jint,
    groups: jintArray,
    err: jintArray,
) -> jlong {
    let spec = unsafe {
        SpawnSpec {
            program: from_jstring(env, program),
            args: from_string_array(env, argv),
            env: from_string_array(env, envp),
            cwd: Some(from_jstring(env, cwd)).filter(|s| !s.is_empty()),
        }
    };
    let creds = (uid >= 0).then(|| Credentials {
        uid: uid as u32,
        gid: gid as u32,
        // SAFETY: groups 是 Kotlin 传来的 int[]
        groups: unsafe { from_int_array(env, groups) }
            .into_iter()
            .map(|g| g as u32)
            .collect(),
    });
    match Child::spawn(&spec, [fd0, fd1, fd2], creds.as_ref()) {
        Ok(c) => Box::into_raw(Box::new(c)) as jlong,
        Err(e) => {
            let code: jint = e.raw_os_error().unwrap_or(EIO);
            // SAFETY: err 是 Kotlin 传来的至少一个元素的 int[]
            unsafe { ((**env).v1_1.SetIntArrayRegion)(env, err, 0, 1, &code) };
            0
        }
    }
}

/// 拿不到 errno 时用 EIO
const EIO: i32 = 5;

/// `hostPid(h): Int`
///
/// # Safety
/// h 是 hostSpawn 返回、还没 free 的句柄。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_bridge_HostProcess_hostPid(
    _env: *mut JNIEnv,
    _class: jobject,
    h: jlong,
) -> jint {
    unsafe { &*(h as *const Child) }.pid()
}

/// `hostWaitExited(h): Int`：阻塞到程序退出，但不收尸（pid 仍然保留）。返回 0 或 errno。
///
/// # Safety
/// 同 hostPid。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_bridge_HostProcess_hostWaitExited(
    _env: *mut JNIEnv,
    _class: jobject,
    h: jlong,
) -> jint {
    match unsafe { &*(h as *const Child) }.wait_exited() {
        Ok(()) => 0,
        Err(e) => e.raw_os_error().unwrap_or(EIO),
    }
}

/// `hostWait(h): Int`：阻塞到程序退出并收尸，返回退出码（被信号杀死是 128 + 信号，出错 -1）
///
/// # Safety
/// 同 hostPid。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_bridge_HostProcess_hostWait(
    _env: *mut JNIEnv,
    _class: jobject,
    h: jlong,
) -> jint {
    unsafe { &*(h as *const Child) }.wait().unwrap_or(-1)
}

/// `hostSignal(h, sig): Int`：给进程组和程序发信号，返回 0 或 errno（EPERM 表示程序已经换成了别的用户，例如 su 提权后）
///
/// # Safety
/// 同 hostPid。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_bridge_HostProcess_hostSignal(
    _env: *mut JNIEnv,
    _class: jobject,
    h: jlong,
    sig: jint,
) -> jint {
    match unsafe { &*(h as *const Child) }.signal(sig) {
        Ok(()) => 0,
        Err(e) => e.raw_os_error().unwrap_or(EIO),
    }
}

/// `hostFree(h)`
///
/// # Safety
/// 同 hostPid；之后不能再用 h。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_bridge_HostProcess_hostFree(
    _env: *mut JNIEnv,
    _class: jobject,
    h: jlong,
) {
    if h != 0 {
        drop(unsafe { Box::from_raw(h as *mut Child) });
    }
}

/// `hostSetDumpable(on): Int`：设本进程（App 主进程）的 dumpable 标志，返回 0 或 errno。
///
/// 关掉以后，同 uid 的进程（也就是环境里的进程）不能再打开 `/proc/<App>/fd/*`、`mem`、`root` 等，
/// 也不能 ptrace / process_vm_readv App：App 手里的 binder 不会被环境拿走（release 包本来就是关的，debug 包要自己关）。
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_antty_bridge_HostProcess_hostSetDumpable(
    _env: *mut JNIEnv,
    _class: jobject,
    on: jni_sys::jboolean,
) -> jint {
    // SAFETY: prctl(PR_SET_DUMPABLE) 只改本进程的一个标志
    if unsafe { libc::prctl(libc::PR_SET_DUMPABLE, libc::c_ulong::from(on), 0, 0, 0) } == 0 {
        0
    } else {
        std::io::Error::last_os_error()
            .raw_os_error()
            .unwrap_or(EIO)
    }
}

/// `hostGetDumpable(): Int`：0 / 1，失败时 -errno。
#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_antty_bridge_HostProcess_hostGetDumpable(
    _env: *mut JNIEnv,
    _class: jobject,
) -> jint {
    // SAFETY: 只读本进程的标志
    let r = unsafe { libc::prctl(libc::PR_GET_DUMPABLE, 0, 0, 0, 0) };
    if r >= 0 {
        r
    } else {
        -std::io::Error::last_os_error()
            .raw_os_error()
            .unwrap_or(EIO)
    }
}

/// # Safety
/// env 是当前线程的，arr 是 byte[] 或 null
unsafe fn from_byte_array(env: *mut JNIEnv, arr: jni_sys::jbyteArray) -> Vec<u8> {
    if arr.is_null() {
        return Vec::new();
    }
    unsafe {
        let n = ((**env).v1_1.GetArrayLength)(env, arr);
        let mut v = vec![0i8; n as usize];
        ((**env).v1_1.GetByteArrayRegion)(env, arr, 0, n, v.as_mut_ptr());
        v.into_iter().map(|b| b as u8).collect()
    }
}

/// `dev.antty.sandbox.Minisign.nativeVerify(publicKeys, data, signature): String`：验 minisign 签名（发行版目录用，逻辑在 antty-sign）。
/// [publicKeys] 是受信公钥，一行一把（换钥期间有两把），按签名的 key id 挑。
/// 成功返回 "ok:" + 可信注释；失败返回 "err:" + 机器码。
///
/// # Safety
/// 只由 JVM 调用；参数类型照 Minisign.kt 的声明。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_dev_antty_sandbox_Minisign_nativeVerify(
    env: *mut JNIEnv,
    _class: jobject,
    public_keys: jstring,
    data: jni_sys::jbyteArray,
    signature: jstring,
) -> jstring {
    let (keys, bytes, sig) = unsafe { (from_jstring(env, public_keys), from_byte_array(env, data), from_jstring(env, signature)) };
    let keys: Vec<&str> = keys.lines().map(str::trim).filter(|k| !k.is_empty()).collect();
    let text = match antty_sign::verify_any(&keys, &bytes, &sig) {
        Ok(trusted) => format!("ok:{trusted}"),
        Err(e) => format!("err:{}", e.code()),
    };
    let utf16: Vec<u16> = text.encode_utf16().collect();
    unsafe { ((**env).v1_1.NewString)(env, utf16.as_ptr(), utf16.len() as jni_sys::jsize) }
}
