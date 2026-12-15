//! fork / exec 的小工具，不依赖 libghostty：终端的 PTY（antty-term）和桥接在宿主上起命令（antty-host，
//! App 进程和特权 helper 进程都会加载）共用。
//!
//! fork 发生在多线程进程（ART）里，子进程在 exec 之前只能做异步信号安全的系统调用：
//! 要用的 C 字符串、指针数组都在 fork 之前准备好，子进程里不分配内存、不加锁。

use std::ffi::{CString, NulError};
use std::io;
use std::ptr;

mod child;

pub use child::{Child, Credentials};

/// 要起的程序（PTY 和 [`Child`] 共用）
#[derive(Debug, Clone)]
pub struct SpawnSpec {
    /// 可执行文件的绝对路径（不查 PATH）
    pub program: String,
    /// argv，第一个通常是程序名
    pub args: Vec<String>,
    /// 完整的环境变量（KEY=VALUE），不继承当前进程的
    pub env: Vec<String>,
    pub cwd: Option<String>,
}

pub fn cstrings(v: &[String]) -> Result<Vec<CString>, NulError> {
    v.iter().map(|s| CString::new(s.as_str())).collect()
}

pub fn cvt(r: libc::c_int) -> io::Result<libc::c_int> {
    if r < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(r)
    }
}

/// fork 之后的子进程里调用：父进程（ART）屏蔽了一些信号，子进程要全部放开，并恢复默认处理。
/// 只用异步信号安全的系统调用。
///
/// # Safety
/// 只在 fork 之后的子进程里调用。
pub unsafe fn reset_signals() {
    // SAFETY: 都是异步信号安全的系统调用，参数是栈上的纯数据
    unsafe {
        let mut set: libc::sigset_t = core::mem::zeroed();
        libc::sigemptyset(&mut set);
        libc::sigprocmask(libc::SIG_SETMASK, &set, ptr::null_mut());
        let mut dfl: libc::sigaction = core::mem::zeroed();
        dfl.sa_sigaction = libc::SIG_DFL;
        for sig in 1..32 {
            if sig != libc::SIGKILL && sig != libc::SIGSTOP {
                libc::sigaction(sig, &dfl, ptr::null_mut());
            }
        }
    }
}

#[cfg(test)]
mod tests;
