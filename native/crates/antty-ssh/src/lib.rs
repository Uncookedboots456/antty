//! antty 内置的 SSH 客户端（2026-12-21 用户定：App 内置 Rust 客户端，不依赖任何 Linux 环境；私钥由 App 用
//! Keystore 加密保存，这里只在内存里拿到解开的 OpenSSH 私钥）。
//!
//! 对外是同步接口：[`connect`] 起一个线程，里面跑单线程的 tokio 运行时和 russh；输入、改尺寸、关闭经 [`Conn`]
//! 的通道送进去，输出、主机公钥确认、结束经 [`Events`] 回调出来（都在连接线程上）。
//! 首版只做交互式终端：密码（含 keyboard-interactive 里的密码提示）和公钥登录、主机公钥确认；
//! 端口转发、ProxyJump、agent 转发以后再说。

use std::future::Future;
use std::io::{self, Read};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use russh::client::{self, KeyboardInteractiveAuthResponse};
use russh::keys::ssh_key::{self, LineEnding};
use russh::keys::{HashAlg, PrivateKey, PrivateKeyWithHashAlg, PublicKeyOrCertificate};
use russh::{ChannelMsg, Disconnect};
use tokio::sync::mpsc;

/// 连接参数
#[derive(Clone)]
pub struct Config {
    pub host: String,
    pub port: u16,
    pub user: String,
    pub auth: Auth,
    pub cols: u16,
    pub rows: u16,
    /// 告诉服务器的 TERM
    pub term: String,
}

/// 登录方式
#[derive(Clone)]
pub enum Auth {
    Password(String),
    /// 解开的 OpenSSH 私钥（`-----BEGIN OPENSSH PRIVATE KEY-----`，不带口令）
    Key(String),
}

/// 服务器的主机公钥
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HostKey {
    /// 算法名，如 `ssh-ed25519`
    pub algorithm: String,
    /// `SHA256:…`（和 OpenSSH 显示的一样）
    pub fingerprint: String,
    /// 一行 OpenSSH 公钥（`ssh-ed25519 AAAA…`），存进已知主机
    pub openssh: String,
}

/// 连接为什么结束
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum End {
    /// 远端 shell 退出（退出码；被信号结束时是 None）
    Exit(Option<u32>),
    /// 本端关闭
    Closed,
    Failed(Failure, String),
}

/// 失败的种类（机器码，界面按它翻译；后面的字符串是英文细节）
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Failure {
    /// 连不上（DNS、拒绝、超时）
    Connect,
    /// 用户没有信任主机公钥
    HostKeyRejected,
    /// 密码 / 密钥不对
    Auth,
    /// 连上之后出错（协议、断线）
    Session,
}

impl Failure {
    pub fn code(self) -> &'static str {
        match self {
            Failure::Connect => "connect",
            Failure::HostKeyRejected => "host_key",
            Failure::Auth => "auth",
            Failure::Session => "session",
        }
    }
}

/// 连接线程上的回调
pub trait Events: Send + 'static {
    /// 服务器给出主机公钥：返回是否信任（可以阻塞等用户决定）。
    /// 在 tokio 的阻塞线程上调用，等的时候连接照样收命令；但 [`Conn::close`] 之后 [`Events::closed`] 要等它返回，
    /// 所以调用方关连接时要让它尽快返回（见 App 的 `SessionManager.closeEngine`）。
    fn host_key(&mut self, key: &HostKey) -> bool;
    /// 远端输出（stdout 和 stderr 都在这里）
    fn output(&mut self, data: &[u8]);
    /// 连接结束（只调一次，之后不再有回调）
    fn closed(&mut self, end: End);
}

enum Cmd {
    Data(Vec<u8>),
    Resize(u16, u16, u16, u16),
    Close,
}

/// 一个连接；丢掉它等于关闭
pub struct Conn {
    tx: mpsc::UnboundedSender<Cmd>,
}

impl Conn {
    /// 发给远端的字节（按键、粘贴、终端查询的回应）
    pub fn write(&self, bytes: Vec<u8>) {
        if !bytes.is_empty() {
            let _ = self.tx.send(Cmd::Data(bytes));
        }
    }

    pub fn resize(&self, cols: u16, rows: u16, px_w: u16, px_h: u16) {
        let _ = self.tx.send(Cmd::Resize(cols, rows, px_w, px_h));
    }

    pub fn close(&self) {
        let _ = self.tx.send(Cmd::Close);
    }
}

impl Drop for Conn {
    fn drop(&mut self) {
        let _ = self.tx.send(Cmd::Close);
    }
}

/// 连接线程的名字。panic 钩子按它认出 SSH 线程：这里的 panic 只结束这一条连接，不结束整个 App。
pub const THREAD_NAME: &str = "antty-ssh";

thread_local! {
    /// 本线程上发生过的 panic（钩子记下）。russh 的会话跑在 tokio 任务里，任务里的 panic 被 tokio 接住，
    /// 外面只看到连接断了；靠它把「断了」改报成内部错误。
    static PANICKED: std::cell::RefCell<Option<String>> = const { std::cell::RefCell::new(None) };
}

/// panic 钩子在 SSH 线程上调用：记下消息（之后照常展开，由 [`guard`] 报成会话出错）
pub fn record_panic(message: &str) {
    PANICKED.with(|p| *p.borrow_mut() = Some(message.to_string()));
}

/// 跑完连接：panic（直接展开上来的，或 tokio 任务里被接住、经 [`record_panic`] 记下的）都报成 `Failed(Session, "internal error: …")`。
/// 远端恶意或出错的数据只能让这一条连接失败，不连累别的会话。
fn guard(f: impl FnOnce() -> End) -> End {
    PANICKED.with(|p| p.borrow_mut().take());
    let end = match std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)) {
        Ok(end) => end,
        Err(payload) => {
            let msg = payload
                .downcast_ref::<&str>()
                .map(|s| s.to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "panic".into());
            PANICKED.with(|p| p.borrow_mut().get_or_insert(msg).clone());
            End::Closed
        }
    };
    match PANICKED.with(|p| p.borrow_mut().take()) {
        Some(msg) if !matches!(end, End::Failed(..)) => End::Failed(Failure::Session, format!("internal error: {msg}")),
        _ => end,
    }
}

/// 起连接线程。返回后立即可以写（连上之前写的字节先排队，连上后发出去）。
pub fn connect<E: Events>(cfg: Config, events: E) -> io::Result<Conn> {
    let (tx, rx) = mpsc::unbounded_channel();
    std::thread::Builder::new().name(THREAD_NAME.into()).spawn(move || {
        let events = Arc::new(Mutex::new(events));
        let ev = events.clone();
        // 阻塞线程（等用户确认主机公钥）也用这个名字：panic 钩子按名字认 SSH 线程
        let end = guard(move || match tokio::runtime::Builder::new_current_thread().enable_all().thread_name(THREAD_NAME).build() {
            Ok(rt) => rt.block_on(run(cfg, ev, rx)),
            Err(e) => End::Failed(Failure::Connect, e.to_string()),
        });
        log::info!("SSH 连接结束：{end:?}");
        // panic 可能发生在回调里、锁还拿着：毒化了也照样通知结束
        events.lock().unwrap_or_else(|e| e.into_inner()).closed(end);
    })?;
    Ok(Conn { tx })
}

struct Client<E: Events> {
    events: Arc<Mutex<E>>,
    rejected: Arc<AtomicBool>,
}

impl<E: Events> client::Handler for Client<E> {
    type Error = russh::Error;

    async fn check_server_key(&mut self, key: &PublicKeyOrCertificate) -> Result<bool, Self::Error> {
        let public = match key {
            PublicKeyOrCertificate::PublicKey { key, .. } => key.clone(),
            // 证书：按它签的那把公钥确认（首版不校验 CA）
            PublicKeyOrCertificate::Certificate(c) => ssh_key::PublicKey::from(c.public_key().clone()),
        };
        let Some(host) = host_key_of(&public) else {
            self.rejected.store(true, Ordering::Release);
            return Ok(false);
        };
        // 等用户决定可能要好一会儿：放到阻塞线程上，连接线程照样收「关闭」（见 run 里的 watching）
        let events = self.events.clone();
        let ok = match tokio::task::spawn_blocking(move || events.lock().unwrap_or_else(|e| e.into_inner()).host_key(&host)).await {
            Ok(ok) => ok,
            Err(e) => {
                if e.is_panic() {
                    // 阻塞线程上的 panic 记在那个线程上，这里（连接线程）补记一次，guard 才报得出来
                    record_panic("host key callback panicked");
                }
                false
            }
        };
        if !ok {
            self.rejected.store(true, Ordering::Release);
        }
        Ok(ok)
    }
}

fn host_key_of(key: &ssh_key::PublicKey) -> Option<HostKey> {
    Some(HostKey {
        algorithm: key.algorithm().as_str().to_string(),
        fingerprint: key.fingerprint(HashAlg::Sha256).to_string(),
        openssh: key.to_openssh().ok()?,
    })
}

const CONNECT_TIMEOUT: Duration = Duration::from_secs(20);
/// 等用户确认主机公钥、输入的时间不算在连接超时里，所以握手整体给长一点
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(180);
/// 登录、开会话通道、要 PTY 和 shell：都不用等人，服务器挂住时不能一直等
const SETUP_TIMEOUT: Duration = Duration::from_secs(45);

/// 连接、登录、开 shell 期间收到的命令：尺寸以最后一次为准，按键排队等 shell 起来再发
struct Early {
    cols: u16,
    rows: u16,
    px: (u16, u16),
    data: Vec<Vec<u8>>,
}

/// 等 `fut` 的同时照看命令通道：收到关闭（或 [`Conn`] 被丢掉）立刻放弃，返回 `Err(End::Closed)`；
/// 尺寸和按键记进 `early`。关闭优先：和失败同时到时按关闭算（用户关的标签不弹失败框）。
async fn watching<T>(
    fut: impl Future<Output = Result<T, End>>,
    rx: &mut mpsc::UnboundedReceiver<Cmd>,
    early: &mut Early,
) -> Result<T, End> {
    tokio::pin!(fut);
    loop {
        tokio::select! {
            biased;
            cmd = rx.recv() => match cmd {
                Some(Cmd::Resize(c, r, w, h)) => (early.cols, early.rows, early.px) = (c, r, (w, h)),
                Some(Cmd::Data(b)) => early.data.push(b),
                Some(Cmd::Close) | None => return Err(End::Closed),
            },
            r = &mut fut => return r,
        }
    }
}

/// 超时报成 `Failed(Session, what)`
async fn within<T>(what: &str, fut: impl Future<Output = Result<T, End>>) -> Result<T, End> {
    tokio::time::timeout(SETUP_TIMEOUT, fut)
        .await
        .unwrap_or_else(|_| Err(End::Failed(Failure::Session, format!("{what} timed out"))))
}

fn session_err(e: russh::Error) -> End {
    End::Failed(Failure::Session, e.to_string())
}

/// 建 TCP、握手（含主机公钥确认）、登录、开会话通道
async fn open<E: Events>(
    cfg: &Config,
    events: Arc<Mutex<E>>,
) -> Result<(client::Handle<Client<E>>, russh::Channel<client::Msg>), End> {
    let config = Arc::new(client::Config {
        // 手机切网络、休眠时及时发现断线：30 秒一次，连续 3 次没回应算断
        keepalive_interval: Some(Duration::from_secs(30)),
        keepalive_max: 3,
        inactivity_timeout: None,
        ..Default::default()
    });
    let rejected = Arc::new(AtomicBool::new(false));
    let handler = Client { events, rejected: rejected.clone() };

    // 先建 TCP（单独计时），再握手
    let tcp = match tokio::time::timeout(CONNECT_TIMEOUT, tokio::net::TcpStream::connect((cfg.host.as_str(), cfg.port))).await {
        Err(_) => return Err(End::Failed(Failure::Connect, "connection timed out".into())),
        Ok(Err(e)) => return Err(End::Failed(Failure::Connect, e.to_string())),
        Ok(Ok(s)) => s,
    };
    let _ = tcp.set_nodelay(true);
    let mut session = match tokio::time::timeout(HANDSHAKE_TIMEOUT, client::connect_stream(config, tcp, handler)).await {
        Err(_) => return Err(End::Failed(Failure::Connect, "handshake timed out".into())),
        Ok(Err(e)) => {
            if rejected.load(Ordering::Acquire) {
                return Err(End::Failed(Failure::HostKeyRejected, "host key not trusted".into()));
            }
            return Err(End::Failed(Failure::Connect, e.to_string()));
        }
        Ok(Ok(s)) => s,
    };

    let authed = within("authentication", async {
        match &cfg.auth {
            Auth::Password(pw) => match session.authenticate_password(cfg.user.as_str(), pw.as_str()).await {
                Ok(r) if r.success() => Ok(true),
                // 很多服务器只开了 keyboard-interactive：遇到不回显的提示就答密码
                Ok(_) => keyboard_interactive(&mut session, &cfg.user, pw).await.map_err(session_err),
                Err(e) => Err(session_err(e)),
            },
            Auth::Key(pem) => match russh::keys::decode_secret_key(pem, None) {
                Err(e) => Err(End::Failed(Failure::Auth, format!("private key: {e}"))),
                Ok(key) => {
                    let hash = session.best_supported_rsa_hash().await.ok().flatten().flatten();
                    session
                        .authenticate_publickey(cfg.user.as_str(), PrivateKeyWithHashAlg::new(Arc::new(key), hash))
                        .await
                        .map(|r| r.success())
                        .map_err(session_err)
                }
            },
        }
    })
    .await?;
    if !authed {
        return Err(End::Failed(Failure::Auth, "authentication failed".into()));
    }
    let channel = within("opening the session channel", async { session.channel_open_session().await.map_err(session_err) }).await?;
    Ok((session, channel))
}

async fn run<E: Events>(cfg: Config, events: Arc<Mutex<E>>, mut rx: mpsc::UnboundedReceiver<Cmd>) -> End {
    // 连接、登录期间一直收命令：点关闭立刻生效（服务器挂住、等用户确认主机公钥时也是），
    // 界面发来的尺寸按最新的要 PTY（欢迎词不会按 80 列排版再折行），先按的键等 shell 起来再发
    let mut early = Early { cols: cfg.cols, rows: cfg.rows, px: (0, 0), data: Vec::new() };
    let (session, channel) = match watching(open(&cfg, events.clone()), &mut rx, &mut early).await {
        Ok(v) => v,
        Err(end) => return end,
    };
    let (cols, rows, px) = (early.cols, early.rows, early.px);
    let started = within("starting the shell", async {
        channel
            .request_pty(false, &cfg.term, cols as u32, rows as u32, px.0 as u32, px.1 as u32, &[])
            .await
            .map_err(session_err)?;
        channel.request_shell(false).await.map_err(session_err)
    });
    if let Err(end) = watching(started, &mut rx, &mut early).await {
        let _ = session.disconnect(Disconnect::ByApplication, "", "en").await;
        return end;
    }
    let (mut read, write) = channel.split();
    // 要 PTY 之后尺寸又变过
    if (early.cols, early.rows, early.px) != (cols, rows, px) {
        let _ = write.window_change(early.cols as u32, early.rows as u32, early.px.0 as u32, early.px.1 as u32).await;
    }
    for b in early.data {
        if let Err(e) = write.data(&b[..]).await {
            return End::Failed(Failure::Session, e.to_string());
        }
    }

    let mut exit: Option<u32> = None;
    // 远端 shell 被信号杀掉时服务器发 exit-signal 而不是 exit-status；这也算正常结束
    let mut signaled = false;
    loop {
        tokio::select! {
            cmd = rx.recv() => match cmd {
                Some(Cmd::Data(b)) => {
                    if let Err(e) = write.data(&b[..]).await {
                        return End::Failed(Failure::Session, e.to_string());
                    }
                }
                Some(Cmd::Resize(c, r, w, h)) => {
                    let _ = write.window_change(c as u32, r as u32, w as u32, h as u32).await;
                }
                Some(Cmd::Close) | None => {
                    let _ = session.disconnect(Disconnect::ByApplication, "", "en").await;
                    return End::Closed;
                }
            },
            msg = read.wait() => match msg {
                Some(ChannelMsg::Data { data }) => events.lock().unwrap().output(&data),
                Some(ChannelMsg::ExtendedData { data, .. }) => events.lock().unwrap().output(&data),
                Some(ChannelMsg::ExitStatus { exit_status }) => exit = Some(exit_status),
                Some(ChannelMsg::ExitSignal { .. }) => signaled = true,
                msg @ (Some(ChannelMsg::Close) | None) => {
                    let close = matches!(msg, Some(ChannelMsg::Close));
                    let _ = session.disconnect(Disconnect::ByApplication, "", "en").await;
                    // 正常的远端退出会带 exit-status（或被信号结束的 exit-signal）；
                    // 都没有就是连接断了（服务端被杀、网络断、保活超时），要报出来，不能当正常退出悄悄关掉
                    return match exit {
                        Some(code) => End::Exit(Some(code)),
                        None if signaled => End::Exit(None),
                        None if close => End::Failed(Failure::Session, "connection closed".into()),
                        None => End::Failed(Failure::Session, "connection lost".into()),
                    };
                }
                Some(_) => {}
            },
        }
    }
}

async fn keyboard_interactive<H: client::Handler>(
    session: &mut client::Handle<H>,
    user: &str,
    password: &str,
) -> Result<bool, russh::Error> {
    let mut reply = session.authenticate_keyboard_interactive_start(user, None).await?;
    // 服务器可能连发几轮（含空的一轮）；答过一次密码还在问就是密码不对
    let mut answered = false;
    for _ in 0..6 {
        match reply {
            KeyboardInteractiveAuthResponse::Success => return Ok(true),
            KeyboardInteractiveAuthResponse::Failure { .. } => return Ok(false),
            KeyboardInteractiveAuthResponse::InfoRequest { prompts, .. } => {
                let secret = prompts.iter().any(|p| !p.echo);
                if secret && answered {
                    return Ok(false);
                }
                answered |= secret;
                let answers = prompts.iter().map(|p| if p.echo { String::new() } else { password.to_string() }).collect();
                reply = session.authenticate_keyboard_interactive_respond(answers).await?;
            }
        }
    }
    Ok(false)
}

// ---------- 密钥 ----------

/// 导入 / 生成密钥的结果：解开的 OpenSSH 私钥（App 再用 Keystore 加密保存）和一行公钥
#[derive(Debug, Clone)]
pub struct KeyPair {
    pub private_openssh: String,
    pub public_openssh: String,
    pub algorithm: String,
    pub fingerprint: String,
}

/// 读私钥失败
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum KeyError {
    /// 加了口令，要先问口令
    NeedPassphrase,
    /// 口令不对
    BadPassphrase,
    /// 不是认得的私钥
    Invalid(String),
}

impl KeyError {
    pub fn code(&self) -> &'static str {
        match self {
            KeyError::NeedPassphrase => "need_passphrase",
            KeyError::BadPassphrase => "bad_passphrase",
            KeyError::Invalid(_) => "invalid",
        }
    }
}

fn pair_of(key: &PrivateKey) -> Result<KeyPair, KeyError> {
    let private_openssh = key.to_openssh(LineEnding::LF).map_err(|e| KeyError::Invalid(e.to_string()))?.to_string();
    let public = key.public_key();
    Ok(KeyPair {
        private_openssh,
        public_openssh: public.to_openssh().map_err(|e| KeyError::Invalid(e.to_string()))?,
        algorithm: public.algorithm().as_str().to_string(),
        fingerprint: public.fingerprint(HashAlg::Sha256).to_string(),
    })
}

/// 新生成一把 Ed25519 密钥
pub fn generate_ed25519(comment: &str) -> Result<KeyPair, KeyError> {
    let mut seed = [0u8; 32];
    std::fs::File::open("/dev/urandom")
        .and_then(|mut f| f.read_exact(&mut seed))
        .map_err(|e| KeyError::Invalid(format!("random: {e}")))?;
    let pair = ssh_key::private::Ed25519Keypair::from_seed(&seed);
    seed.fill(0);
    let mut key = PrivateKey::from(pair);
    key.set_comment(comment);
    pair_of(&key)
}

/// 读用户给的私钥（OpenSSH、PEM / PKCS#8、PuTTY），统一成不带口令的 OpenSSH 格式
pub fn import_key(text: &str, passphrase: Option<&str>) -> Result<KeyPair, KeyError> {
    match russh::keys::decode_secret_key(text, passphrase) {
        Ok(key) => {
            let key = if key.is_encrypted() {
                let Some(p) = passphrase else { return Err(KeyError::NeedPassphrase) };
                key.decrypt(p).map_err(|_| KeyError::BadPassphrase)?
            } else {
                key
            };
            pair_of(&key)
        }
        Err(russh::keys::Error::KeyIsEncrypted) => {
            Err(if passphrase.is_some() { KeyError::BadPassphrase } else { KeyError::NeedPassphrase })
        }
        Err(e) => {
            // 加密的 PKCS#8 / PuTTY 不带口令时 russh 不报 KeyIsEncrypted（当成没加密去解、报格式错），这里按外观认出来
            let encrypted = text.contains("-----BEGIN ENCRYPTED PRIVATE KEY-----")
                || text.contains("Proc-Type: 4,ENCRYPTED")
                || (text.trim_start().starts_with("PuTTY-User-Key-File-") && !text.contains("Encryption: none"));
            match passphrase {
                None if encrypted => Err(KeyError::NeedPassphrase),
                // 有口令时解不开多半是口令不对
                Some(_) if encrypted || text.contains("OPENSSH") => Err(KeyError::BadPassphrase),
                _ => Err(KeyError::Invalid(e.to_string())),
            }
        }
    }
}

#[cfg(test)]
mod tests;
