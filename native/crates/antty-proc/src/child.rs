//! 把调用方给的三个 fd 接成子进程的 0 / 1 / 2，再 exec。给桥接用：环境里的 antty 经 SCM_RIGHTS 把自己的
//! 标准输入输出交给 App，App 在宿主上起的命令直接读写它们（流式、二进制安全、没有长度上限）。
//!
//! 和 antty-term 的 PTY 一样，fork 发生在多线程进程（ART）里，子进程在 exec 之前只做异步信号安全的系统调用。
//! 子进程开新会话（没有控制终端）：标准输入是调用方的终端时照样能读写，但不会抢它的前台进程组。
//! exec 失败的原因经一个 CLOEXEC 管道传回父进程（exec 成功时管道自动关掉，父进程读到 EOF）。

use std::ffi::{CString, NulError};
use std::io;
use std::os::fd::RawFd;
use std::ptr;
use std::sync::Mutex;

use crate::{SpawnSpec, cstrings, cvt, reset_signals};

/// exec 之前换成的身份（root helper 把 adb 命令降到 shell 时用）。顺序是 setgroups → setresgid → setresuid，
/// 任何一步失败都不 exec，errno 回报给调用方。从 root 换到别的 uid 时内核会清掉所有 capability。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Credentials {
    pub uid: u32,
    pub gid: u32,
    /// 附加组，完整替换（空表示没有附加组）
    pub groups: Vec<u32>,
}

pub struct Child {
    pid: libc::pid_t,
    /// 收过尸后的退出码。收尸和发信号都拿着它：收尸之前 pid 不会被复用，所以 [`Self::signal`] 不会打到别的进程
    reaped: Mutex<Option<i32>>,
}

impl Child {
    /// 起 `spec` 指定的程序，标准输入、输出、错误分别是 `stdio` 里的三个 fd（调用方仍然拥有它们，用完自己关）。
    /// `creds` 不为空时子进程在 exec 之前换成那个身份（调用方必须有权限，通常是 root）。
    pub fn spawn(
        spec: &SpawnSpec,
        stdio: [RawFd; 3],
        creds: Option<&Credentials>,
    ) -> io::Result<Self> {
        let nul = |e: NulError| io::Error::new(io::ErrorKind::InvalidInput, e);
        let program = CString::new(spec.program.as_str()).map_err(nul)?;
        let args = cstrings(&spec.args).map_err(nul)?;
        let env = cstrings(&spec.env).map_err(nul)?;
        let cwd = spec
            .cwd
            .as_deref()
            .map(CString::new)
            .transpose()
            .map_err(nul)?;
        let mut argv: Vec<*const libc::c_char> = args.iter().map(|s| s.as_ptr()).collect();
        argv.push(ptr::null());
        let mut envp: Vec<*const libc::c_char> = env.iter().map(|s| s.as_ptr()).collect();
        envp.push(ptr::null());
        for &fd in &stdio {
            // 先在父进程里确认三个 fd 都有效，子进程里出错只能报一个 errno
            // SAFETY: 只查询 fd 标志
            cvt(unsafe { libc::fcntl(fd, libc::F_GETFD) })?;
        }

        // SAFETY: 只读查询（sysconf 不是异步信号安全的，在 fork 之前算好）
        let max_fd = match unsafe { libc::sysconf(libc::_SC_OPEN_MAX) } {
            n if n > 0 => n.min(65536) as libc::c_int,
            _ => 1024,
        };
        // 附加组在 fork 之前转成 gid_t 数组
        let groups: Vec<libc::gid_t> = creds
            .map(|c| c.groups.iter().map(|&g| g as libc::gid_t).collect())
            .unwrap_or_default();
        let ids = creds.map(|c| (c.uid as libc::uid_t, c.gid as libc::gid_t));
        let mut pipe = [-1; 2];
        // SAFETY: 输出数组有效
        cvt(unsafe { libc::pipe2(pipe.as_mut_ptr(), libc::O_CLOEXEC) })?;
        let [err_r, err_w] = pipe;

        // SAFETY: fork 之后子进程只做异步信号安全的系统调用，然后 exec 或 _exit
        let pid = match cvt(unsafe { libc::fork() }) {
            Ok(pid) => pid,
            Err(e) => {
                // SAFETY: 两个 fd 是刚开的
                unsafe {
                    libc::close(err_r);
                    libc::close(err_w);
                }
                return Err(e);
            }
        };
        if pid == 0 {
            // SAFETY: 见 child_after_fork
            unsafe {
                child_after_fork(
                    stdio,
                    err_r,
                    err_w,
                    &program,
                    argv.as_ptr(),
                    envp.as_ptr(),
                    cwd.as_ref(),
                    max_fd,
                    ids,
                    &groups,
                )
            }
        }

        // SAFETY: 写端只属于子进程；读端读完就关
        unsafe { libc::close(err_w) };
        let mut errno = [0u8; 4];
        let mut got = 0usize;
        while got < errno.len() {
            // SAFETY: 缓冲区有效
            let n =
                unsafe { libc::read(err_r, errno[got..].as_mut_ptr().cast(), errno.len() - got) };
            if n < 0 && io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            if n <= 0 {
                break;
            }
            got += n as usize;
        }
        // SAFETY: 同上
        unsafe { libc::close(err_r) };
        if got == errno.len() {
            // exec 失败：子进程已经 _exit，收尸后把原因交给调用方
            let mut status = 0;
            // SAFETY: pid 是我们的子进程
            while unsafe { libc::waitpid(pid, &mut status, 0) } < 0
                && io::Error::last_os_error().raw_os_error() == Some(libc::EINTR)
            {}
            return Err(io::Error::from_raw_os_error(i32::from_ne_bytes(errno)));
        }
        Ok(Self {
            pid,
            reaped: Mutex::new(None),
        })
    }

    pub fn pid(&self) -> libc::pid_t {
        self.pid
    }

    /// 已经收过尸（程序已退出）
    pub fn exited(&self) -> bool {
        self.reaped.lock().unwrap().is_some()
    }

    /// 等程序退出，但不收尸（WNOWAIT）：返回后 pid 仍然保留，[`Self::signal`] 照样安全。
    /// 等的时候不拿锁，别的线程这时还能 signal()。
    pub fn wait_exited(&self) -> io::Result<()> {
        if self.reaped.lock().unwrap().is_some() {
            return Ok(());
        }
        loop {
            // SAFETY: siginfo 是纯数据；pid 是我们的子进程
            let mut info: libc::siginfo_t = unsafe { core::mem::zeroed() };
            let r = unsafe {
                libc::waitid(
                    libc::P_PID,
                    self.pid as libc::id_t,
                    &mut info,
                    libc::WEXITED | libc::WNOWAIT,
                )
            };
            if r == 0 {
                return Ok(());
            }
            let e = io::Error::last_os_error();
            match e.raw_os_error() {
                Some(libc::EINTR) => continue,
                // 另一个线程已经收过尸了
                Some(libc::ECHILD) if self.reaped.lock().unwrap().is_some() => return Ok(()),
                _ => return Err(e),
            }
        }
    }

    /// 等程序退出并收尸，返回退出码（被信号杀死时是 128 + 信号）。可以多次调用，可以在别的线程调用。
    pub fn wait(&self) -> io::Result<i32> {
        self.wait_exited()?;
        let mut reaped = self.reaped.lock().unwrap();
        if let Some(code) = *reaped {
            return Ok(code);
        }
        let mut status = 0;
        loop {
            // SAFETY: pid 是我们的子进程，已经退出，不会阻塞
            let r = unsafe { libc::waitpid(self.pid, &mut status, 0) };
            if r == self.pid {
                break;
            }
            let e = io::Error::last_os_error();
            if e.raw_os_error() != Some(libc::EINTR) {
                return Err(e);
            }
        }
        let code = if libc::WIFEXITED(status) {
            libc::WEXITSTATUS(status)
        } else if libc::WIFSIGNALED(status) {
            128 + libc::WTERMSIG(status)
        } else {
            -1
        };
        *reaped = Some(code);
        Ok(code)
    }

    /// 给程序的进程组和程序本身发信号 `sig`。至少一个发到了返回 Ok；已经收过尸返回 ESRCH；
    /// 程序换成了别的用户（例如宿主的 su 原地提权成 root）时是 EPERM。
    pub fn signal(&self, sig: libc::c_int) -> io::Result<()> {
        let reaped = self.reaped.lock().unwrap();
        if reaped.is_some() {
            return Err(io::Error::from_raw_os_error(libc::ESRCH));
        }
        // SAFETY: 子进程是新会话的组长，进程组 id 等于 pid；还没收尸，pid 不会被复用
        let group = unsafe { libc::kill(-self.pid, sig) };
        let group_err = io::Error::last_os_error();
        let own = unsafe { libc::kill(self.pid, sig) };
        if group == 0 || own == 0 {
            Ok(())
        } else {
            Err(group_err)
        }
    }
}

impl Drop for Child {
    fn drop(&mut self) {
        // 调用方应该先 wait；没等的话不阻塞地收一次尸，不杀程序
        if self.reaped.get_mut().map(|r| r.is_none()).unwrap_or(true) {
            // SAFETY: pid 是我们的子进程
            unsafe { libc::waitpid(self.pid, ptr::null_mut(), libc::WNOHANG) };
        }
    }
}

/// fork 之后的子进程：只做异步信号安全的系统调用，最后 exec；失败就把 errno 写进 `err_w` 再 _exit(127)
#[allow(clippy::too_many_arguments)]
unsafe fn child_after_fork(
    stdio: [RawFd; 3],
    err_r: RawFd,
    err_w: RawFd,
    program: &CString,
    argv: *const *const libc::c_char,
    envp: *const *const libc::c_char,
    cwd: Option<&CString>,
    max_fd: libc::c_int,
    ids: Option<(libc::uid_t, libc::gid_t)>,
    groups: &[libc::gid_t],
) -> ! {
    // SAFETY: 都是异步信号安全的系统调用，参数在 fork 前准备好
    unsafe {
        let fail = || -> ! {
            // last_os_error 只读 errno，不分配内存
            let e = io::Error::last_os_error().raw_os_error().unwrap_or(0);
            let b = e.to_ne_bytes();
            libc::write(err_w, b.as_ptr().cast(), b.len());
            libc::_exit(127);
        };
        libc::close(err_r);
        libc::setsid();
        // 先复制到 3 以上，再放到 0 / 1 / 2：传进来的 fd 可能正好是 0..2 里的某个，直接 dup2 会互相覆盖
        let mut tmp = [-1; 3];
        for i in 0..3 {
            tmp[i] = libc::fcntl(stdio[i], libc::F_DUPFD, 3);
            if tmp[i] < 0 {
                fail();
            }
        }
        for (i, &fd) in tmp.iter().enumerate() {
            if libc::dup2(fd, i as libc::c_int) < 0 {
                fail();
            }
        }
        reset_signals();
        // 关掉 0、1、2 以外继承来的 fd（不用 close_range，原因见 pty.rs），报错用的管道留着，exec 时自动关
        for fd in 3..max_fd {
            if fd != err_w {
                libc::close(fd);
            }
        }
        // 换身份：先附加组和组，最后 uid（换掉 uid 以后就没权限改组了）
        if let Some((uid, gid)) = ids
            && (libc::setgroups(groups.len() as _, groups.as_ptr()) != 0
                || libc::setresgid(gid, gid, gid) != 0
                || libc::setresuid(uid, uid, uid) != 0)
        {
            fail();
        }
        if let Some(dir) = cwd {
            libc::chdir(dir.as_ptr());
        }
        libc::execve(program.as_ptr(), argv, envp);
        fail();
    }
}
