use crate::*;

/// 桌面上是 /bin/sh，Android 上是 /system/bin/sh
const SH: &str = if cfg!(target_os = "android") {
    "/system/bin/sh"
} else {
    "/bin/sh"
};

fn sh(script: &str) -> SpawnSpec {
    SpawnSpec {
        program: SH.into(),
        args: vec!["sh".into(), "-c".into(), script.into()],
        env: vec!["PATH=/usr/bin:/bin:/system/bin".into()],
        cwd: Some("/".into()),
    }
}

/// 开一个管道，返回 (读端, 写端)
fn pipe() -> (std::os::fd::OwnedFd, std::os::fd::OwnedFd) {
    use std::os::fd::FromRawFd;
    let mut p = [-1; 2];
    assert_eq!(unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) }, 0);
    unsafe {
        (
            std::os::fd::OwnedFd::from_raw_fd(p[0]),
            std::os::fd::OwnedFd::from_raw_fd(p[1]),
        )
    }
}

fn read_to_end(fd: std::os::fd::OwnedFd) -> Vec<u8> {
    use std::io::Read;
    let mut out = Vec::new();
    std::fs::File::from(fd).read_to_end(&mut out).unwrap();
    out
}

#[test]
fn child_uses_given_stdio_binary_and_large() {
    use std::io::Write;
    use std::os::fd::AsRawFd;
    let (in_r, in_w) = pipe();
    let (out_r, out_w) = pipe();
    let (err_r, err_w) = pipe();
    let child = Child::spawn(
        &sh("cat; printf '\\000\\001' ; head -c 3000000 /dev/zero; echo oops >&2; exit 5"),
        [in_r.as_raw_fd(), out_w.as_raw_fd(), err_w.as_raw_fd()],
        None,
    )
    .unwrap();
    // 父进程的副本要关掉，读端才能读到 EOF
    drop((in_r, out_w, err_w));
    let writer = std::thread::spawn(move || {
        let mut f = std::fs::File::from(in_w);
        f.write_all(b"hi\n").unwrap();
    });
    let err = std::thread::spawn(move || read_to_end(err_r));
    let out = read_to_end(out_r);
    writer.join().unwrap();
    assert_eq!(&out[..5], b"hi\n\0\x01");
    assert_eq!(out.len(), 5 + 3_000_000);
    assert_eq!(err.join().unwrap(), b"oops\n");
    assert_eq!(child.wait().unwrap(), 5);
    assert_eq!(child.wait().unwrap(), 5);
    assert!(child.exited());
}

#[test]
fn child_exec_failure_is_reported() {
    let (r, w) = pipe();
    use std::os::fd::AsRawFd;
    let spec = SpawnSpec {
        program: "/nonexistent/antty-test".into(),
        args: vec!["x".into()],
        env: vec![],
        cwd: None,
    };
    let e = Child::spawn(&spec, [r.as_raw_fd(), w.as_raw_fd(), w.as_raw_fd()], None)
        .err()
        .expect("spawn should fail");
    assert_eq!(e.raw_os_error(), Some(libc::ENOENT));
    // 无效的 fd 在 fork 之前就报错
    let e = Child::spawn(&sh("true"), [r.as_raw_fd(), 9999, w.as_raw_fd()], None)
        .err()
        .expect("bad fd");
    assert_eq!(e.raw_os_error(), Some(libc::EBADF));
}

#[test]
fn child_signal_kills_group_and_then_reports_esrch() {
    use std::os::fd::AsRawFd;
    let (r, w) = pipe();
    // 子进程的子进程也在同一个进程组里，一起收到信号；输出管道随之关掉
    let child = Child::spawn(
        &sh("sleep 30 & sleep 30; wait"),
        [r.as_raw_fd(), w.as_raw_fd(), w.as_raw_fd()],
        None,
    )
    .unwrap();
    drop(w);
    std::thread::sleep(std::time::Duration::from_millis(200));
    child.signal(libc::SIGTERM).unwrap();
    assert_eq!(child.wait().unwrap(), 128 + libc::SIGTERM);
    // 两个 sleep 都死了，管道写端全部关闭：很快读到 EOF（sleep 还活着的话要等 30 秒）。
    // 内容不管：Android 的 mksh 收到 SIGTERM 时会先给前台的 sleep 打一行「Terminated」
    let t = std::time::Instant::now();
    let _ = read_to_end(r);
    assert!(t.elapsed() < std::time::Duration::from_secs(5));
    assert_eq!(
        child.signal(libc::SIGTERM).unwrap_err().raw_os_error(),
        Some(libc::ESRCH)
    );
}

#[test]
fn child_credentials() {
    use std::os::fd::AsRawFd;
    let (r, w) = pipe();
    let me = unsafe { (libc::getuid(), libc::getgid()) };
    if me.0 == 0 {
        // root 下真的降权：换成 nobody，id 应该跟着变
        let nobody = Credentials {
            uid: 65534,
            gid: 65534,
            groups: vec![65534],
        };
        let child = Child::spawn(
            &sh("id -u; id -g; id -G"),
            [r.as_raw_fd(), w.as_raw_fd(), w.as_raw_fd()],
            Some(&nobody),
        )
        .unwrap();
        drop(w);
        assert_eq!(
            String::from_utf8(read_to_end(r)).unwrap(),
            "65534\n65534\n65534\n"
        );
        assert_eq!(child.wait().unwrap(), 0);
        return;
    }
    // 普通用户：换成别的 uid 没有权限，setgroups 先失败（EPERM），不 exec
    let other = Credentials {
        uid: me.0 + 1,
        gid: me.1,
        groups: vec![],
    };
    let e = Child::spawn(
        &sh("true"),
        [r.as_raw_fd(), w.as_raw_fd(), w.as_raw_fd()],
        Some(&other),
    )
    .err()
    .expect("no permission");
    assert_eq!(e.raw_os_error(), Some(libc::EPERM));
}
