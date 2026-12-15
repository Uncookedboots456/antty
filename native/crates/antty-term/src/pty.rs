//! 伪终端：openpty + fork/exec。Android 上起 proot，桌面沙盒里起 shell。
//!
//! fork 发生在多线程进程里（Android 上是 ART），子进程在 exec 之前只能做异步信号安全的事：
//! 所有要用的 C 字符串、指针数组都在 fork 之前准备好，子进程里只调系统调用，不分配内存、不加锁。
//! 做法参考 Termux 的 subprocess.c：新会话、设控制终端、解除信号屏蔽、恢复默认信号处理、关掉多余的 fd。

use std::ffi::{CString, NulError};
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::ptr;

/// 要在 PTY 里跑的程序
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

/// PTY 的独立写端（见 [`Pty::writer`]）
pub struct PtyWriter {
    fd: OwnedFd,
}

impl PtyWriter {
    pub fn write_all(&self, data: &[u8]) -> io::Result<()> {
        write_all_fd(self.fd.as_raw_fd(), data)
    }
}

fn write_all_fd(fd: RawFd, mut data: &[u8]) -> io::Result<()> {
    while !data.is_empty() {
        // SAFETY: 缓冲区有效
        let n = unsafe { libc::write(fd, data.as_ptr().cast(), data.len()) };
        if n < 0 {
            let e = io::Error::last_os_error();
            if e.raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            return Err(e);
        }
        data = &data[n as usize..];
    }
    Ok(())
}

pub struct Pty {
    master: OwnedFd,
    pid: libc::pid_t,
    /// 收过尸后的退出码（读线程和关闭的一方可能在不同线程，所以加锁）
    reaped: std::sync::Mutex<Option<i32>>,
}

pub(crate) fn cstrings(v: &[String]) -> Result<Vec<CString>, NulError> {
    v.iter().map(|s| CString::new(s.as_str())).collect()
}

fn winsize(cols: u16, rows: u16, px_w: u16, px_h: u16) -> libc::winsize {
    libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: px_w,
        ws_ypixel: px_h,
    }
}

pub(crate) fn cvt(r: libc::c_int) -> io::Result<libc::c_int> {
    if r < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(r)
    }
}

impl Pty {
    /// 开一个 cols×rows 的伪终端，在里面起 `spec` 指定的程序
    pub fn spawn(spec: &SpawnSpec, cols: u16, rows: u16) -> io::Result<Self> {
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

        let (mut master, mut slave) = (-1, -1);
        let ws = winsize(cols, rows, 0, 0);
        // SAFETY: 输出指针有效；termios 传 NULL 用默认值
        cvt(unsafe { libc::openpty(&mut master, &mut slave, ptr::null_mut(), ptr::null(), &ws) })?;
        // SAFETY: openpty 成功后两个 fd 归我们所有
        let master = unsafe { OwnedFd::from_raw_fd(master) };
        let slave = unsafe { OwnedFd::from_raw_fd(slave) };
        // 主端不让以后起的其它子进程继承（openpty 不设 CLOEXEC）
        // SAFETY: fd 有效
        unsafe {
            let flags = cvt(libc::fcntl(master.as_raw_fd(), libc::F_GETFD))?;
            cvt(libc::fcntl(
                master.as_raw_fd(),
                libc::F_SETFD,
                flags | libc::FD_CLOEXEC,
            ))?;
        }
        // UTF-8 模式：退格按字符删，不按字节；关掉 IXON/IXOFF 软件流控，避免 Ctrl+S 冻住终端输出
        // SAFETY: fd 有效；termios 是纯数据
        unsafe {
            let mut tio: libc::termios = core::mem::zeroed();
            if libc::tcgetattr(slave.as_raw_fd(), &mut tio) == 0 {
                tio.c_iflag |= libc::IUTF8;
                tio.c_iflag &= !(libc::IXON | libc::IXOFF);
                libc::tcsetattr(slave.as_raw_fd(), libc::TCSANOW, &tio);
            }
        }

        // 子进程要关的 fd 上限，在 fork 之前算好（sysconf 不是异步信号安全的）
        // SAFETY: 只读查询
        let max_fd = match unsafe { libc::sysconf(libc::_SC_OPEN_MAX) } {
            n if n > 0 => n.min(65536) as libc::c_int,
            _ => 1024,
        };
        // SAFETY: fork 之后子进程只调下面这些系统调用（都是异步信号安全的），然后 exec 或 _exit
        let pid = cvt(unsafe { libc::fork() })?;
        if pid == 0 {
            unsafe {
                child_after_fork(
                    master.as_raw_fd(),
                    slave.as_raw_fd(),
                    &program,
                    argv.as_ptr(),
                    envp.as_ptr(),
                    cwd.as_ref(),
                    max_fd,
                )
            }
        }
        drop(slave);
        Ok(Self {
            master,
            pid,
            reaped: std::sync::Mutex::new(None),
        })
    }

    /// 读程序的输出。没有数据时阻塞；程序退出（所有从端都关了）时返回 Ok(0)。
    pub fn read(&self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            // SAFETY: 缓冲区有效
            let n =
                unsafe { libc::read(self.master.as_raw_fd(), buf.as_mut_ptr().cast(), buf.len()) };
            if n >= 0 {
                return Ok(n as usize);
            }
            let e = io::Error::last_os_error();
            match e.raw_os_error() {
                Some(libc::EINTR) => continue,
                // Linux 上从端全关以后读主端是 EIO，当作结束
                Some(libc::EIO) => return Ok(0),
                _ => return Err(e),
            }
        }
    }

    /// 写给程序（按键、粘贴、查询的回应）。程序不读输入时会阻塞：界面线程上请用 [`Self::writer`] 交给专门的线程写。
    pub fn write_all(&self, data: &[u8]) -> io::Result<()> {
        write_all_fd(self.master.as_raw_fd(), data)
    }

    /// 另开一个写端（dup 主端），可以移到专门的写线程上；PTY 关掉后写会失败
    pub fn writer(&self) -> io::Result<PtyWriter> {
        // SAFETY: fd 有效；F_DUPFD_CLOEXEC 返回新的、带 CLOEXEC 的 fd
        let fd = cvt(unsafe { libc::fcntl(self.master.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 0) })?;
        // SAFETY: 新 fd 归我们所有
        Ok(PtyWriter {
            fd: unsafe { OwnedFd::from_raw_fd(fd) },
        })
    }

    /// 改终端尺寸（TIOCSWINSZ），内核给前台进程组发 SIGWINCH
    pub fn resize(&self, cols: u16, rows: u16, px_w: u16, px_h: u16) -> io::Result<()> {
        let ws = winsize(cols, rows, px_w, px_h);
        // SAFETY: fd 和 winsize 有效
        cvt(unsafe { libc::ioctl(self.master.as_raw_fd(), libc::TIOCSWINSZ, &ws) }).map(|_| ())
    }

    pub fn pid(&self) -> libc::pid_t {
        self.pid
    }

    pub fn master_fd(&self) -> RawFd {
        self.master.as_raw_fd()
    }

    /// 结束程序：给它的整个进程组发 SIGHUP（和关掉终端窗口一样）。读端随后会读到结束。
    pub fn hangup(&self) {
        if self.reaped.lock().unwrap().is_none() {
            // SAFETY: 子进程是新会话的组长，进程组 id 等于 pid
            unsafe { libc::kill(-self.pid, libc::SIGHUP) };
        }
    }

    /// 强制结束：给进程组和进程本身发 SIGKILL（[`Self::hangup`] 之后程序还不退时用）
    pub fn kill(&self) {
        if self.reaped.lock().unwrap().is_none() {
            // SAFETY: 同 hangup
            unsafe {
                libc::kill(-self.pid, libc::SIGKILL);
                libc::kill(self.pid, libc::SIGKILL);
            }
        }
    }

    /// 已经收过尸（程序已退出）
    pub fn exited(&self) -> bool {
        self.reaped.lock().unwrap().is_some()
    }

    /// 等程序退出，返回退出码（被信号杀死时是 128 + 信号）。可以多次调用，可以在别的线程调用。
    pub fn wait(&self) -> io::Result<i32> {
        if let Some(code) = *self.reaped.lock().unwrap() {
            return Ok(code);
        }
        // 等的时候不拿锁：别的线程这时还能 hangup()
        let mut status = 0;
        loop {
            // SAFETY: pid 是我们 fork 出来的子进程
            let r = unsafe { libc::waitpid(self.pid, &mut status, 0) };
            if r == self.pid {
                break;
            }
            let e = io::Error::last_os_error();
            match e.raw_os_error() {
                Some(libc::EINTR) => continue,
                // 另一个线程同时在等，已经收过尸了
                Some(libc::ECHILD) => {
                    if let Some(code) = *self.reaped.lock().unwrap() {
                        return Ok(code);
                    }
                    return Err(e);
                }
                _ => return Err(e),
            }
        }
        let code = if libc::WIFEXITED(status) {
            libc::WEXITSTATUS(status)
        } else if libc::WIFSIGNALED(status) {
            128 + libc::WTERMSIG(status)
        } else {
            -1
        };
        *self.reaped.lock().unwrap() = Some(code);
        Ok(code)
    }
}

impl Drop for Pty {
    fn drop(&mut self) {
        // 主端随后关闭，程序收到 SIGHUP；这里再给整个进程组发一次，免得忽略 SIGHUP 的程序留下来
        if self.reaped.get_mut().map(|r| r.is_none()).unwrap_or(true) {
            // SAFETY: 子进程是新会话的组长，进程组 id 等于 pid
            unsafe {
                libc::kill(-self.pid, libc::SIGHUP);
                // 不阻塞地收尸；还没退出的由 init 接管（我们这边不会留下僵尸以外的东西）
                libc::waitpid(self.pid, ptr::null_mut(), libc::WNOHANG);
            }
        }
    }
}

/// fork 之后的子进程：只做异步信号安全的系统调用，最后 exec，失败就 _exit(127)
unsafe fn child_after_fork(
    master: RawFd,
    slave: RawFd,
    program: &CString,
    argv: *const *const libc::c_char,
    envp: *const *const libc::c_char,
    cwd: Option<&CString>,
    max_fd: libc::c_int,
) -> ! {
    // SAFETY: 都是异步信号安全的系统调用，参数在 fork 前准备好
    unsafe {
        libc::close(master);
        libc::setsid();
        libc::ioctl(slave, libc::TIOCSCTTY as _, 0);
        libc::dup2(slave, 0);
        libc::dup2(slave, 1);
        libc::dup2(slave, 2);
        if slave > 2 {
            libc::close(slave);
        }

        reset_signals();

        // 关掉 0、1、2 以外继承来的 fd。不用 close_range：bionic 到 API 34 才有它，
        // Android 10–13 的应用 seccomp 过滤器会直接用 SIGSYS 杀掉子进程（而 SIGSYS 刚恢复成默认处理）
        for fd in 3..max_fd {
            libc::close(fd);
        }

        if let Some(dir) = cwd {
            libc::chdir(dir.as_ptr());
        }
        libc::execve(program.as_ptr(), argv, envp);
        libc::_exit(127);
    }
}

/// fork 之后的子进程里调用：父进程（ART）屏蔽了一些信号，子进程要全部放开，并恢复默认处理。
/// 只用异步信号安全的系统调用。
pub(crate) unsafe fn reset_signals() {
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
