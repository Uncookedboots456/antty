//! JNI 小工具（直接用 jni-sys）：JavaVM、字符串、全局引用、方法调用、异常检查。

use std::ffi::CString;
use std::sync::OnceLock;

use jni_sys::{
    JNI_OK, JNI_VERSION_1_6, JNIEnv, JavaVM, jbyteArray, jmethodID, jobject, jobjectArray, jsize,
    jstring, jvalue,
};

static VM: OnceLock<usize> = OnceLock::new();

pub fn set_vm(vm: *mut JavaVM) {
    let _ = VM.set(vm as usize);
}

fn vm() -> Option<*mut JavaVM> {
    VM.get().map(|&p| p as *mut JavaVM)
}

/// 当前线程的 JNIEnv（线程必须已经挂在 JVM 上，比如 Kotlin 调进来的线程）
pub fn current_env() -> Option<*mut JNIEnv> {
    let vm = vm()?;
    let mut env: *mut std::ffi::c_void = std::ptr::null_mut();
    // SAFETY: vm 是 JNI_OnLoad 给的
    let r = unsafe { ((**vm).v1_2.GetEnv)(vm, &mut env, JNI_VERSION_1_6) };
    (r == JNI_OK && !env.is_null()).then_some(env as *mut JNIEnv)
}

/// 把当前（Rust 建的）线程挂到 JVM 上，作为守护线程。线程结束前要调 [`detach`] 摘下来
pub fn attach_daemon() -> Option<*mut JNIEnv> {
    if let Some(env) = current_env() {
        return Some(env);
    }
    let vm = vm()?;
    let mut env: *mut std::ffi::c_void = std::ptr::null_mut();
    // SAFETY: vm 有效；args 传 NULL 用默认
    let r =
        unsafe { ((**vm).v1_4.AttachCurrentThreadAsDaemon)(vm, &mut env, std::ptr::null_mut()) };
    (r == JNI_OK && !env.is_null()).then_some(env as *mut JNIEnv)
}

pub fn detach() {
    if let Some(vm) = vm() {
        // SAFETY: 只在自己挂上去的线程结束前调用
        unsafe { ((**vm).v1_1.DetachCurrentThread)(vm) };
    }
}

/// 有未处理的 Java 异常就打到 Logcat 并清掉，返回 true
///
/// # Safety
/// env 是当前线程的
pub unsafe fn clear_exception(env: *mut JNIEnv) -> bool {
    unsafe {
        if ((**env).v1_2.ExceptionCheck)(env) {
            ((**env).v1_1.ExceptionDescribe)(env);
            ((**env).v1_1.ExceptionClear)(env);
            return true;
        }
    }
    false
}

/// # Safety
/// env 是当前线程的，s 是有效的 jstring 或 null
pub unsafe fn from_jstring(env: *mut JNIEnv, s: jstring) -> String {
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

/// 走 UTF-16，补充平面字符不会坏
///
/// # Safety
/// env 是当前线程的
pub unsafe fn to_jstring(env: *mut JNIEnv, s: &str) -> jstring {
    let utf16: Vec<u16> = s.encode_utf16().collect();
    unsafe { ((**env).v1_1.NewString)(env, utf16.as_ptr(), utf16.len() as jsize) }
}

/// # Safety
/// env 是当前线程的，arr 是 String[] 或 null
pub unsafe fn from_string_array(env: *mut JNIEnv, arr: jobjectArray) -> Vec<String> {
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
/// env 是当前线程的，arr 是 byte[] 或 null
pub unsafe fn from_byte_array(env: *mut JNIEnv, arr: jbyteArray) -> Vec<u8> {
    if arr.is_null() {
        return Vec::new();
    }
    unsafe {
        let n = ((**env).v1_1.GetArrayLength)(env, arr) as usize;
        let mut v = vec![0u8; n];
        ((**env).v1_1.GetByteArrayRegion)(env, arr, 0, n as jsize, v.as_mut_ptr().cast());
        v
    }
}

/// 全局引用：可以存起来跨调用、跨线程用；析构时在当前线程（必须挂在 JVM 上）删掉
pub struct GlobalRef(jobject);

// SAFETY: 全局引用在任何挂到 JVM 的线程上都有效
unsafe impl Send for GlobalRef {}
unsafe impl Sync for GlobalRef {}

impl GlobalRef {
    /// # Safety
    /// env 是当前线程的，obj 是有效的引用
    pub unsafe fn new(env: *mut JNIEnv, obj: jobject) -> Self {
        Self(unsafe { ((**env).v1_1.NewGlobalRef)(env, obj) })
    }

    pub fn get(&self) -> jobject {
        self.0
    }
}

impl Drop for GlobalRef {
    fn drop(&mut self) {
        let env = current_env().or_else(attach_daemon);
        if let Some(env) = env {
            // SAFETY: 全局引用只删一次
            unsafe { ((**env).v1_1.DeleteGlobalRef)(env, self.0) };
        }
    }
}

/// 查对象上的方法 id（找不到时清掉异常，返回 None）
///
/// # Safety
/// env 是当前线程的，obj 有效
pub unsafe fn method(env: *mut JNIEnv, obj: jobject, name: &str, sig: &str) -> Option<jmethodID> {
    let (name, sig) = (CString::new(name).ok()?, CString::new(sig).ok()?);
    unsafe {
        let cls = ((**env).v1_1.GetObjectClass)(env, obj);
        let id = ((**env).v1_1.GetMethodID)(env, cls, name.as_ptr(), sig.as_ptr());
        ((**env).v1_1.DeleteLocalRef)(env, cls);
        if id.is_null() {
            clear_exception(env);
            None
        } else {
            Some(id)
        }
    }
}

/// # Safety
/// env 是当前线程的；mid 属于 obj，签名返回 void，参数和 args 对得上
pub unsafe fn call_void(env: *mut JNIEnv, obj: jobject, mid: jmethodID, args: &[jvalue]) {
    unsafe {
        ((**env).v1_1.CallVoidMethodA)(env, obj, mid, args.as_ptr());
        clear_exception(env);
    }
}

/// # Safety
/// env 是当前线程的；mid 属于 obj，签名返回 boolean，参数和 args 对得上。出异常算 false
pub unsafe fn call_boolean(env: *mut JNIEnv, obj: jobject, mid: jmethodID, args: &[jvalue]) -> bool {
    unsafe {
        let r = ((**env).v1_1.CallBooleanMethodA)(env, obj, mid, args.as_ptr());
        !clear_exception(env) && r
    }
}

/// 字符串数组（元素可以是 None → null）；失败返回 null
///
/// # Safety
/// env 是当前线程的
pub unsafe fn to_string_array(env: *mut JNIEnv, items: &[Option<&str>]) -> jobjectArray {
    unsafe {
        let class = ((**env).v1_1.FindClass)(env, c"java/lang/String".as_ptr());
        if class.is_null() {
            clear_exception(env);
            return std::ptr::null_mut();
        }
        let arr = ((**env).v1_1.NewObjectArray)(env, items.len() as i32, class, std::ptr::null_mut());
        delete_local(env, class);
        if arr.is_null() {
            clear_exception(env);
            return std::ptr::null_mut();
        }
        for (i, it) in items.iter().enumerate() {
            if let Some(t) = it {
                let js = to_jstring(env, t);
                ((**env).v1_1.SetObjectArrayElement)(env, arr, i as i32, js);
                delete_local(env, js);
            }
        }
        arr
    }
}

/// # Safety
/// env 是当前线程的；mid 属于 obj，签名返回对象，参数和 args 对得上。返回局部引用，调用方负责删
pub unsafe fn call_object(
    env: *mut JNIEnv,
    obj: jobject,
    mid: jmethodID,
    args: &[jvalue],
) -> jobject {
    unsafe {
        let r = ((**env).v1_1.CallObjectMethodA)(env, obj, mid, args.as_ptr());
        if clear_exception(env) {
            std::ptr::null_mut()
        } else {
            r
        }
    }
}

/// # Safety
/// env 是当前线程的
pub unsafe fn delete_local(env: *mut JNIEnv, obj: jobject) {
    if !obj.is_null() {
        unsafe { ((**env).v1_1.DeleteLocalRef)(env, obj) };
    }
}
