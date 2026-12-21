use super::*;
use std::process::Command;

fn keygen(dir: &std::path::Path, name: &str, kind: &str, pass: &str) -> String {
    let path = dir.join(name);
    let ok = Command::new("ssh-keygen")
        .args(["-q", "-t", kind, "-N", pass, "-C", "test", "-f"])
        .arg(&path)
        .status()
        .expect("ssh-keygen")
        .success();
    assert!(ok);
    std::fs::read_to_string(path).unwrap()
}

fn tmpdir(tag: &str) -> std::path::PathBuf {
    let d = std::env::temp_dir().join(format!("antty-ssh-test-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    std::fs::create_dir_all(&d).unwrap();
    d
}

#[test]
fn generate_and_reimport() {
    let k = generate_ed25519("antty").unwrap();
    assert_eq!(k.algorithm, "ssh-ed25519");
    assert!(k.public_openssh.starts_with("ssh-ed25519 AAAA"));
    assert!(k.fingerprint.starts_with("SHA256:"));
    assert!(k.private_openssh.contains("BEGIN OPENSSH PRIVATE KEY"));
    let again = import_key(&k.private_openssh, None).unwrap();
    assert_eq!(again.public_openssh, k.public_openssh);
    // 两次生成不一样
    assert_ne!(generate_ed25519("antty").unwrap().public_openssh, k.public_openssh);
}

#[test]
fn import_passphrase_keys() {
    let d = tmpdir("keys");
    for kind in ["ed25519", "rsa", "ecdsa"] {
        let text = keygen(&d, &format!("{kind}_enc"), kind, "secret");
        assert_eq!(import_key(&text, None).unwrap_err(), KeyError::NeedPassphrase, "{kind}");
        assert_eq!(import_key(&text, Some("wrong")).unwrap_err(), KeyError::BadPassphrase, "{kind}");
        let k = import_key(&text, Some("secret")).unwrap();
        // 导出的是不带口令的私钥，再读不要口令
        let plain = import_key(&k.private_openssh, None).unwrap();
        assert_eq!(plain.fingerprint, k.fingerprint, "{kind}");
        let pubfile = std::fs::read_to_string(d.join(format!("{kind}_enc.pub"))).unwrap();
        assert!(pubfile.starts_with(&k.public_openssh.split(' ').take(2).collect::<Vec<_>>().join(" ")), "{kind}");

        let text = keygen(&d, &format!("{kind}_plain"), kind, "");
        assert!(import_key(&text, None).is_ok(), "{kind}");
    }
    assert!(matches!(import_key("not a key", None), Err(KeyError::Invalid(_))));
    let _ = std::fs::remove_dir_all(&d);
}

// ---------- 对着真的 sshd（tools/terminal/ssh-test.sh 起好后设环境变量再跑） ----------

struct Rec {
    trust: bool,
    seen: Arc<Mutex<Vec<HostKey>>>,
    out: Arc<Mutex<Vec<u8>>>,
    end: std::sync::mpsc::Sender<End>,
}

impl Events for Rec {
    fn host_key(&mut self, key: &HostKey) -> bool {
        self.seen.lock().unwrap().push(key.clone());
        self.trust
    }
    fn output(&mut self, data: &[u8]) {
        self.out.lock().unwrap().extend_from_slice(data);
    }
    fn closed(&mut self, end: End) {
        let _ = self.end.send(end);
    }
}

struct Server {
    port: u16,
    user: String,
    key: String,
    host_pub: String,
}

fn server() -> Option<Server> {
    let port = std::env::var("ANTTY_SSH_TEST_PORT").ok()?.parse().ok()?;
    let dir = std::path::PathBuf::from(std::env::var("ANTTY_SSH_TEST_DIR").ok()?);
    Some(Server {
        port,
        user: std::env::var("USER").unwrap_or_default(),
        key: std::fs::read_to_string(dir.join("user")).ok()?,
        host_pub: std::fs::read_to_string(dir.join("host.pub")).ok()?,
    })
}

#[allow(clippy::type_complexity)]
fn session(s: &Server, auth: Auth, trust: bool, port: u16) -> (Conn, std::sync::mpsc::Receiver<End>, Arc<Mutex<Vec<HostKey>>>, Arc<Mutex<Vec<u8>>>) {
    let (tx, rx) = std::sync::mpsc::channel();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let out = Arc::new(Mutex::new(Vec::new()));
    let cfg = Config { host: "127.0.0.1".into(), port, user: s.user.clone(), auth, cols: 80, rows: 24, term: "xterm-256color".into() };
    let conn = connect(cfg, Rec { trust, seen: seen.clone(), out: out.clone(), end: tx }).unwrap();
    (conn, rx, seen, out)
}

const WAIT: Duration = Duration::from_secs(20);

#[test]
#[ignore]
fn live_key_login_runs_shell() {
    let Some(s) = server() else { panic!("先跑 tools/terminal/ssh-test.sh") };
    let (conn, end, seen, out) = session(&s, Auth::Key(s.key.clone()), true, s.port);
    conn.write(b"stty size; echo $TERM; echo $((6*7)); exit 3\n".to_vec());
    assert_eq!(end.recv_timeout(WAIT).unwrap(), End::Exit(Some(3)));
    let text = String::from_utf8_lossy(&out.lock().unwrap()).to_string();
    assert!(text.contains("24 80"), "{text}");
    assert!(text.contains("xterm-256color"), "{text}");
    assert!(text.contains("42"), "{text}");
    let seen = seen.lock().unwrap();
    assert_eq!(seen.len(), 1);
    assert_eq!(seen[0].algorithm, "ssh-ed25519");
    // 和 host.pub 的前两段相同
    let want: Vec<&str> = s.host_pub.split_whitespace().take(2).collect();
    assert_eq!(seen[0].openssh.split_whitespace().take(2).collect::<Vec<_>>(), want);
}

#[test]
#[ignore]
fn live_resize_and_close() {
    let Some(s) = server() else { panic!("先跑 tools/terminal/ssh-test.sh") };
    let (conn, end, _, out) = session(&s, Auth::Key(s.key.clone()), true, s.port);
    conn.resize(100, 30, 0, 0);
    conn.write(b"sleep 0.3; stty size\n".to_vec());
    let deadline = std::time::Instant::now() + WAIT;
    while !String::from_utf8_lossy(&out.lock().unwrap()).contains("30 100") {
        assert!(std::time::Instant::now() < deadline, "{}", String::from_utf8_lossy(&out.lock().unwrap()));
        std::thread::sleep(Duration::from_millis(50));
    }
    conn.close();
    assert_eq!(end.recv_timeout(WAIT).unwrap(), End::Closed);
}

#[test]
#[ignore]
fn live_failures() {
    let Some(s) = server() else { panic!("先跑 tools/terminal/ssh-test.sh") };
    let other = generate_ed25519("x").unwrap().private_openssh;
    let (_c, end, _, _) = session(&s, Auth::Key(other), true, s.port);
    assert!(matches!(end.recv_timeout(WAIT).unwrap(), End::Failed(Failure::Auth, _)));
    let (_c, end, _, _) = session(&s, Auth::Password("nope".into()), true, s.port);
    assert!(matches!(end.recv_timeout(WAIT).unwrap(), End::Failed(Failure::Auth, _)));
    let (_c, end, seen, _) = session(&s, Auth::Key(s.key.clone()), false, s.port);
    assert!(matches!(end.recv_timeout(WAIT).unwrap(), End::Failed(Failure::HostKeyRejected, _)));
    assert_eq!(seen.lock().unwrap().len(), 1);
    // 没人监听的端口
    let (_c, end, _, _) = session(&s, Auth::Key(s.key.clone()), true, 1);
    assert!(matches!(end.recv_timeout(WAIT).unwrap(), End::Failed(Failure::Connect, _)));
}

#[test]
fn guard_turns_panic_into_session_failure() {
    let prev = std::panic::take_hook();
    std::panic::set_hook(Box::new(|_| {}));
    let end = guard(|| panic!("boom"));
    std::panic::set_hook(prev);
    assert_eq!(end, End::Failed(Failure::Session, "internal error: boom".into()));
}

#[test]
fn guard_reports_panic_recorded_in_task() {
    // tokio 任务里的 panic：钩子记下了，外面只看到连接断了
    let end = guard(|| {
        record_panic("task boom");
        End::Closed
    });
    assert_eq!(end, End::Failed(Failure::Session, "internal error: task boom".into()));
    // 下一条连接不受上一条的影响
    assert_eq!(guard(|| End::Exit(Some(0))), End::Exit(Some(0)));
}

#[test]
fn guard_keeps_real_failure() {
    let end = guard(|| {
        record_panic("late");
        End::Failed(Failure::Auth, "denied".into())
    });
    assert_eq!(end, End::Failed(Failure::Auth, "denied".into()));
}

#[test]
fn import_encrypted_pkcs8_asks_for_passphrase() {
    let d = tmpdir("pkcs8");
    let path = d.join("k");
    let ok = Command::new("ssh-keygen")
        .args(["-q", "-t", "rsa", "-b", "2048", "-m", "PKCS8", "-N", "pk8-pass", "-C", "", "-f"])
        .arg(&path)
        .status()
        .expect("ssh-keygen")
        .success();
    assert!(ok);
    let text = std::fs::read_to_string(&path).unwrap();
    assert!(text.contains("BEGIN ENCRYPTED PRIVATE KEY"));
    assert!(matches!(import_key(&text, None), Err(KeyError::NeedPassphrase)));
    assert!(matches!(import_key(&text, Some("nope")), Err(KeyError::BadPassphrase)));
    let k = import_key(&text, Some("pk8-pass")).unwrap();
    assert_eq!(k.algorithm, "ssh-rsa");
    let fp = Command::new("ssh-keygen").arg("-lf").arg(d.join("k.pub")).output().unwrap();
    assert!(String::from_utf8_lossy(&fp.stdout).contains(&k.fingerprint));
    let _ = std::fs::remove_dir_all(&d);
}

/// 服务器接了 TCP 却一个字节都不回（握手挂住）：点关闭要立刻结束，不能等握手超时
#[test]
fn close_while_server_hangs() {
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let hold = std::thread::spawn(move || {
        let (sock, _) = listener.accept().unwrap();
        std::thread::sleep(Duration::from_secs(5));
        drop(sock);
    });
    let s = Server { port, user: "nobody".into(), key: String::new(), host_pub: String::new() };
    let (conn, end, seen, _) = session(&s, Auth::Password("x".into()), true, port);
    conn.resize(100, 30, 0, 0);
    conn.write(b"early".to_vec());
    std::thread::sleep(Duration::from_millis(300));
    let t = std::time::Instant::now();
    conn.close();
    assert_eq!(end.recv_timeout(Duration::from_secs(2)).unwrap(), End::Closed);
    assert!(t.elapsed() < Duration::from_secs(1), "{:?}", t.elapsed());
    assert!(seen.lock().unwrap().is_empty());
    hold.join().unwrap();
}

/// 丢掉 Conn 也算关闭
#[test]
fn drop_conn_while_server_hangs() {
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    let hold = std::thread::spawn(move || {
        let (sock, _) = listener.accept().unwrap();
        std::thread::sleep(Duration::from_secs(3));
        drop(sock);
    });
    let s = Server { port, user: "nobody".into(), key: String::new(), host_pub: String::new() };
    let (conn, end, _, _) = session(&s, Auth::Password("x".into()), true, port);
    std::thread::sleep(Duration::from_millis(200));
    drop(conn);
    assert_eq!(end.recv_timeout(Duration::from_secs(2)).unwrap(), End::Closed);
    hold.join().unwrap();
}

/// 等用户确认主机公钥时点关闭：连接线程不被回调卡住，回调一返回就报 Closed（不是「不信任主机」）
#[test]
#[ignore]
fn live_close_during_host_key_prompt() {
    let Some(s) = server() else { panic!("先跑 tools/terminal/ssh-test.sh") };
    struct Slow {
        release: Arc<(Mutex<bool>, std::sync::Condvar)>,
        asked: std::sync::mpsc::Sender<()>,
        end: std::sync::mpsc::Sender<End>,
    }
    impl Events for Slow {
        fn host_key(&mut self, _: &HostKey) -> bool {
            let _ = self.asked.send(());
            let (m, cv) = &*self.release;
            let mut g = m.lock().unwrap();
            while !*g {
                g = cv.wait(g).unwrap();
            }
            false
        }
        fn output(&mut self, _: &[u8]) {}
        fn closed(&mut self, end: End) {
            let _ = self.end.send(end);
        }
    }
    let release = Arc::new((Mutex::new(false), std::sync::Condvar::new()));
    let (asked_tx, asked) = std::sync::mpsc::channel();
    let (end_tx, end) = std::sync::mpsc::channel();
    let cfg = Config { host: "127.0.0.1".into(), port: s.port, user: s.user.clone(), auth: Auth::Key(s.key.clone()), cols: 80, rows: 24, term: "xterm".into() };
    let conn = connect(cfg, Slow { release: release.clone(), asked: asked_tx, end: end_tx }).unwrap();
    asked.recv_timeout(WAIT).unwrap();
    conn.close();
    // 回调还卡着：还没结束
    assert!(end.recv_timeout(Duration::from_millis(300)).is_err());
    // App 关连接时取消确认（回调返回 false）：报的是 Closed
    *release.0.lock().unwrap() = true;
    release.1.notify_all();
    assert_eq!(end.recv_timeout(Duration::from_secs(2)).unwrap(), End::Closed);
}
