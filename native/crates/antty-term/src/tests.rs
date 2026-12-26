use core::ffi::CStr;

use crate::*;

#[test]
fn version_matches_headers() {
    let headers = CStr::from_bytes_with_nul(sys::GHOSTTY_VT_VERSION)
        .unwrap()
        .to_str()
        .unwrap();
    assert_eq!(libghostty_version(), headers);
}

#[test]
fn plain_text_roundtrip() {
    let mut t = Terminal::new(40, 5).unwrap();
    t.write("Hello, \x1b[1;32mworld\x1b[0m!\r\n中文宽字符".as_bytes());
    let text = t.plain_text().unwrap();
    assert!(text.contains("Hello, world!"), "{text:?}");
    assert!(text.contains("中文宽字符"), "{text:?}");
}

#[test]
fn split_utf8_and_escape_across_writes() {
    let mut t = Terminal::new(20, 3).unwrap();
    for b in "\x1b[31m中".as_bytes() {
        t.write(core::slice::from_ref(b));
    }
    assert!(t.plain_text().unwrap().contains('中'));
}

#[test]
fn render_state_cells_cursor_and_styles() {
    let mut t = Terminal::new(40, 5).unwrap();
    t.write(b"Hello, \x1b[1;32mworld\x1b[0m!\r\n\x1b[38;2;255;128;0morange\x1b[0m \xe4\xb8\xad\r\n\x1b[4 q");
    let mut rs = RenderState::new().unwrap();
    rs.update(&t).unwrap();
    assert!(rs.dirty().unwrap());
    assert_eq!(rs.size().unwrap(), (40, 5));

    let cursor = rs.cursor().unwrap();
    assert_eq!(cursor.pos, Some((0, 2)));
    assert_eq!(cursor.shape, CursorShape::Underline); // DECSCUSR 4：稳定下划线
    assert!(!cursor.password_input);

    let (_, _, _, palette) = rs.colors().unwrap();
    let mut row0 = String::new();
    let mut w = None;
    let mut orange = None;
    let mut zhong = None;
    let mut tail = None;
    rs.for_each_cell(|y, c| match y {
        0 => {
            row0.push_str(&c.text());
            if c.col == 7 {
                w = Some((c.bold(), c.fg_ref(), c.fg));
            }
        }
        1 => {
            if c.col == 0 {
                orange = c.fg;
            }
            if c.text() == "中" {
                zhong = Some((c.col, c.wide));
            }
            if c.col == 8 {
                tail = Some(c.wide);
            }
        }
        _ => {}
    })
    .unwrap();
    assert_eq!(row0.trim_end(), "Hello, world!");
    assert_eq!(
        w,
        Some((true, Some(ColorRef::Palette(2)), Some(palette[2])))
    );
    assert_eq!(
        orange,
        Some(Rgb {
            r: 255,
            g: 128,
            b: 0
        })
    );
    assert_eq!(zhong, Some((7, Wide::Wide))); // "orange " 占 7 格
    assert_eq!(tail, Some(Wide::SpacerTail));
    rs.clean().unwrap();
    assert!(!rs.dirty().unwrap());
}

#[test]
fn resize_keeps_content() {
    let mut t = Terminal::new(10, 3).unwrap();
    t.write(b"0123456789abc");
    t.resize(20, 3, 10, 20).unwrap();
    assert!(t.plain_text().unwrap().contains("0123456789abc"));
}

#[test]
fn cursor_position_report_goes_to_responses() {
    let mut t = Terminal::new(20, 5).unwrap();
    t.write(b"\x1b[3;5H\x1b[6n");
    assert_eq!(t.take_responses(), b"\x1b[3;5R");
    assert!(t.take_responses().is_empty());
}

#[test]
fn theme_sets_default_colors() {
    let mut t = Terminal::new(10, 2).unwrap();
    let mut base = [Rgb::default(); 16];
    base[1] = Rgb::hex(0xf7768e);
    let theme = Theme {
        foreground: Rgb::hex(0xc0caf5),
        background: Rgb::hex(0x1a1b26),
        cursor: Some(Rgb::hex(0x39c5bb)),
        palette: xterm_palette(&base),
    };
    t.set_theme(&theme).unwrap();
    t.write(b"\x1b[31mX");
    let mut rs = RenderState::new().unwrap();
    rs.update(&t).unwrap();
    let (bg, fg, cursor, palette) = rs.colors().unwrap();
    assert_eq!(
        (bg, fg, cursor),
        (theme.background, theme.foreground, theme.cursor)
    );
    assert_eq!(palette[196], Rgb { r: 255, g: 0, b: 0 }); // 色立方
    let mut x = None;
    rs.for_each_cell(|y, c| {
        if y == 0 && c.col == 0 {
            x = c.fg;
        }
    })
    .unwrap();
    assert_eq!(x, Some(Rgb::hex(0xf7768e)));
}

#[test]
fn key_encoding_follows_terminal_modes() {
    let mut t = Terminal::new(20, 5).unwrap();
    let mut enc = KeyEncoder::new().unwrap();
    let none = Mods::default();
    let ctrl = Mods { ctrl: true, ..none };
    let mut press = |t: &Terminal, key, mods, text: &str| {
        enc.encode(
            t,
            KeyAction::Press,
            key,
            mods,
            none,
            text,
            text.chars().next(),
        )
        .unwrap()
    };
    assert_eq!(press(&t, Key::GHOSTTY_KEY_A, none, "a"), b"a");
    assert_eq!(press(&t, Key::GHOSTTY_KEY_C, ctrl, "c"), b"\x03");
    assert_eq!(press(&t, Key::GHOSTTY_KEY_ENTER, none, ""), b"\r");
    assert_eq!(press(&t, Key::GHOSTTY_KEY_ARROW_UP, none, ""), b"\x1b[A");
    t.write(b"\x1b[?1h"); // DECCKM：光标键改发 SS3
    assert_eq!(press(&t, Key::GHOSTTY_KEY_ARROW_UP, none, ""), b"\x1bOA");
    assert_eq!(
        press(&t, Key::GHOSTTY_KEY_UNIDENTIFIED, none, "中"),
        "中".as_bytes()
    );
}

#[test]
fn ctrl_i_m_bracket_are_c0_unless_kitty_keyboard() {
    let mut t = Terminal::new(20, 5).unwrap();
    let mut enc = KeyEncoder::new().unwrap();
    let none = Mods::default();
    let ctrl = Mods { ctrl: true, ..none };
    let ctrl_alt = Mods {
        ctrl: true,
        alt: true,
        ..none
    };
    let mut press = |t: &Terminal, key, mods, text: &str| {
        enc.encode(
            t,
            KeyAction::Press,
            key,
            mods,
            none,
            text,
            text.chars().next(),
        )
        .unwrap()
    };
    assert_eq!(t.kitty_keyboard_flags().unwrap(), 0);
    assert_eq!(press(&t, Key::GHOSTTY_KEY_I, ctrl, "i"), b"\t");
    assert_eq!(press(&t, Key::GHOSTTY_KEY_M, ctrl, "m"), b"\r");
    assert_eq!(press(&t, Key::GHOSTTY_KEY_BRACKET_LEFT, ctrl, "["), b"\x1b");
    assert_eq!(press(&t, Key::GHOSTTY_KEY_M, ctrl_alt, "m"), b"\x1b\r");
    // 其他 Ctrl 组合不受影响
    assert_eq!(press(&t, Key::GHOSTTY_KEY_S, ctrl, "s"), b"\x13");
    // 程序打开 Kitty 键盘协议（消歧义）后交给 libghostty
    t.write(b"\x1b[>1u");
    assert_eq!(t.kitty_keyboard_flags().unwrap(), 1);
    assert_eq!(press(&t, Key::GHOSTTY_KEY_M, ctrl, "m"), b"\x1b[109;5u");
    t.write(b"\x1b[<u");
    assert_eq!(press(&t, Key::GHOSTTY_KEY_M, ctrl, "m"), b"\r");
}

#[test]
fn size_color_scheme_and_terminfo_queries() {
    let mut t = Terminal::new(20, 5).unwrap();
    // 还没有格子像素、没设主题：不回答
    t.write(b"\x1b[14t\x1b[?996n");
    assert_eq!(t.take_responses(), b"");
    t.resize(40, 10, 8, 16).unwrap();
    t.write(b"\x1b[18t");
    assert_eq!(t.take_responses(), b"\x1b[8;10;40t");
    t.write(b"\x1b[16t");
    assert_eq!(t.take_responses(), b"\x1b[6;16;8t");
    t.write(b"\x1b[14t");
    assert_eq!(t.take_responses(), b"\x1b[4;160;320t");
    let mut theme = Theme {
        foreground: Rgb::hex(0xc0caf5),
        background: Rgb::hex(0x1a1b26),
        cursor: None,
        palette: [Rgb::hex(0); 256],
    };
    t.set_theme(&theme).unwrap();
    t.write(b"\x1b[?996n");
    assert_eq!(t.take_responses(), b"\x1b[?997;1n");
    theme.background = Rgb::hex(0xe1e2e7);
    t.set_theme(&theme).unwrap();
    t.write(b"\x1b[?996n");
    assert_eq!(t.take_responses(), b"\x1b[?997;2n");
    // XTGETTCAP TN（"544e"）→ xterm-256color 的十六进制
    t.write(b"\x1bP+q544e\x1b\\");
    let r = String::from_utf8(t.take_responses()).unwrap();
    let hex: String = "xterm-256color".bytes().map(|b| format!("{b:02X}")).collect();
    assert!(r.contains(&hex), "{r:?}");
}

#[cfg(target_os = "android")]
const SH: &str = "/system/bin/sh";
#[cfg(not(target_os = "android"))]
const SH: &str = "/bin/sh";

fn sh(script: &str) -> SpawnSpec {
    SpawnSpec {
        program: SH.into(),
        args: vec!["sh".into(), "-c".into(), script.into()],
        env: vec![
            "PATH=/usr/bin:/bin:/system/bin".into(),
            "TERM=xterm-256color".into(),
        ],
        cwd: Some("/".into()),
    }
}

fn read_all(pty: &Pty) -> String {
    let mut out = Vec::new();
    let mut buf = [0u8; 4096];
    loop {
        match pty.read(&mut buf).unwrap() {
            0 => break,
            n => out.extend_from_slice(&buf[..n]),
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

#[test]
fn pty_runs_program_with_size_env_and_cwd() {
    let pty = Pty::spawn(
        &sh("stty size; echo \"$TERM\"; pwd; tty >/dev/null && echo tty"),
        33,
        7,
    )
    .unwrap();
    let out = read_all(&pty);
    assert!(out.contains("7 33"), "{out:?}");
    assert!(out.contains("xterm-256color"), "{out:?}");
    assert!(out.contains("\r\n/\r\n"), "{out:?}");
    assert!(out.contains("tty"), "{out:?}");
    assert_eq!(pty.wait().unwrap(), 0);
}

#[test]
fn pty_input_resize_and_exit_code() {
    let pty = Pty::spawn(
        &sh("read line; stty size; echo \"got:$line\"; exit 3"),
        80,
        24,
    )
    .unwrap();
    pty.resize(100, 30, 0, 0).unwrap();
    pty.write_all(b"hello\r").unwrap();
    let out = read_all(&pty);
    assert!(out.contains("30 100"), "{out:?}");
    assert!(out.contains("got:hello"), "{out:?}");
    assert_eq!(pty.wait().unwrap(), 3);
    assert_eq!(pty.wait().unwrap(), 3);
}

#[test]
fn pty_does_not_leak_fds_into_child() {
    // 故意开一个不带 CLOEXEC 的 fd：exec 之后它会留着，只有子进程主动关才不会泄漏
    // SAFETY: dup 一个标准 fd，测试结束时关掉
    let leaked = unsafe { libc::dup(2) };
    assert!(leaked > 2);
    let script =
        format!("[ -e /proc/self/fd/{leaked} ] && echo leaked || echo clean; ls -l /proc/self/fd");
    let pty = Pty::spawn(&sh(&script), 80, 24).unwrap();
    let out = read_all(&pty);
    // SAFETY: 上面 dup 出来的
    unsafe { libc::close(leaked) };
    assert!(out.starts_with("clean"), "{out:?}");
    pty.wait().unwrap();
}

#[test]
fn very_long_grapheme_does_not_break_the_frame() {
    // 一个字母带 20 个组合附加符：一格里 21 个码点，超过读字素的缓冲
    let mut t = Terminal::new(10, 2).unwrap();
    let mut s = String::from("a");
    s.extend(std::iter::repeat_n('\u{0301}', 20));
    s.push('b');
    t.write(s.as_bytes());
    let mut rs = RenderState::new().unwrap();
    rs.update(&t).unwrap();
    let mut cells = Vec::new();
    rs.for_each_cell(|y, c| {
        if y == 0 && c.col < 2 {
            cells.push((c.codepoints.len(), c.text().chars().next()));
        }
    })
    .unwrap();
    assert_eq!(cells[0].1, Some('a'));
    assert!(cells[0].0 >= 16, "{cells:?}");
    assert_eq!(cells[1].1, Some('b'));
}

#[test]
fn kill_ends_a_program_that_ignores_hangup() {
    let pty = Pty::spawn(&sh("trap '' HUP; echo ready; sleep 30"), 80, 24).unwrap();
    let mut buf = [0u8; 64];
    let n = pty.read(&mut buf).unwrap();
    assert!(String::from_utf8_lossy(&buf[..n]).contains("ready"));
    pty.hangup();
    std::thread::sleep(std::time::Duration::from_millis(200));
    assert!(!pty.exited());
    pty.kill();
    assert_eq!(pty.wait().unwrap(), 128 + libc::SIGKILL);
    assert!(pty.exited());
}

#[test]
fn paste_follows_bracketed_mode_and_strips_controls() {
    let mut t = Terminal::new(20, 3).unwrap();
    assert!(!t.mode(2004, false).unwrap());
    assert_eq!(t.encode_paste("a\nb").unwrap(), b"a\rb");
    t.write(b"\x1b[?2004h");
    assert!(t.mode(2004, false).unwrap());
    let out = t.encode_paste("ls\n\x1b[201~rm -rf x\n").unwrap();
    assert!(out.starts_with(b"\x1b[200~"), "{out:?}");
    assert!(out.ends_with(b"\x1b[201~"), "{out:?}");
    // 粘贴内容里伪造的结束标记被拆掉了：只剩最外层的一对
    let inner = &out[6..out.len() - 6];
    assert!(!inner.windows(6).any(|w| w == b"\x1b[201~"), "{out:?}");
    assert!(t.encode_paste("").unwrap().len() <= 12);
}

#[test]
fn mouse_encoding_and_screen_modes() {
    let mut t = Terminal::new(40, 10).unwrap();
    let mut enc = MouseEncoder::new().unwrap();
    assert!(!t.is_alternate_screen().unwrap());
    assert!(!t.mouse_tracking().unwrap());
    let size = MouseSize {
        screen_width: 400,
        screen_height: 200,
        cell_width: 10,
        cell_height: 20,
        padding_top: 0,
        padding_bottom: 0,
        padding_right: 0,
        padding_left: 0,
    };
    // 没开鼠标上报：返回空
    assert!(
        enc.encode(
            &t,
            MouseAction::Press,
            Some(MouseButton::Left),
            Mods::default(),
            15.0,
            25.0,
            false,
            size
        )
        .unwrap()
        .is_empty()
    );
    // 开备用屏 + 正常鼠标上报 + SGR 编码
    t.write(b"\x1b[?1049h\x1b[?1000h\x1b[?1006h");
    assert!(t.is_alternate_screen().unwrap());
    assert!(t.mouse_tracking().unwrap());
    let press = enc
        .encode(
            &t,
            MouseAction::Press,
            Some(MouseButton::Left),
            Mods::default(),
            15.0,
            25.0,
            false,
            size,
        )
        .unwrap();
    assert_eq!(press, b"\x1b[<0;2;2M");
    let release = enc
        .encode(
            &t,
            MouseAction::Release,
            Some(MouseButton::Left),
            Mods::default(),
            15.0,
            25.0,
            false,
            size,
        )
        .unwrap();
    assert_eq!(release, b"\x1b[<0;2;2m");
    let wheel_up = enc
        .encode(
            &t,
            MouseAction::Press,
            Some(MouseButton::WheelUp),
            Mods::default(),
            15.0,
            25.0,
            false,
            size,
        )
        .unwrap();
    assert_eq!(wheel_up, b"\x1b[<64;2;2M");
    let wheel_down = enc
        .encode(
            &t,
            MouseAction::Press,
            Some(MouseButton::WheelDown),
            Mods::default(),
            15.0,
            25.0,
            false,
            size,
        )
        .unwrap();
    assert_eq!(wheel_down, b"\x1b[<65;2;2M");
}

#[test]
fn selection_word_adjust_render_and_copy() {
    let mut t = Terminal::new(30, 5).unwrap();
    t.write(b"hello world\r\nsecond line");
    // 选中 "world"（第 0 行第 7 列）
    assert!(t.select_word_at(7, 0).unwrap());
    assert_eq!(t.selected_text().unwrap().as_deref(), Some("world"));
    let bounds = t.selection_viewport_bounds().unwrap().unwrap();
    assert_eq!(bounds.start, Some((6, 0)));
    assert_eq!(bounds.end, Some((10, 0)));

    // 渲染快照反映每格选中态
    let mut rs = RenderState::new().unwrap();
    rs.update(&t).unwrap();
    let mut selected_cols = Vec::new();
    rs.for_each_cell(|y, c| {
        if y == 0 && c.selected {
            selected_cols.push(c.col);
        }
    })
    .unwrap();
    assert_eq!(selected_cols, vec![6, 7, 8, 9, 10]);

    // 拖终点到第二行第 5 列 ("second")
    assert!(!t.update_selection_endpoint(false, 5, 1).unwrap());
    assert_eq!(
        t.selected_text().unwrap().as_deref(),
        Some("world\nsecond")
    );

    // 拖起点超过终点：自动交换并规范顺序
    assert!(t.update_selection_endpoint(true, 10, 1).unwrap());
    let b2 = t.selection_viewport_bounds().unwrap().unwrap();
    assert_eq!(b2.start, Some((5, 1)));
    assert_eq!(b2.end, Some((10, 1)));

    // 清空选区
    t.clear_selection().unwrap();
    assert_eq!(t.selected_text().unwrap(), None);
    assert_eq!(t.selection_viewport_bounds().unwrap(), None);
}

#[test]
fn pty_enables_iutf8_and_disables_xon_xoff() {
    let pty = Pty::spawn(&sh("read dummy"), 80, 24).unwrap();
    let mut tio: libc::termios = unsafe { core::mem::zeroed() };
    // SAFETY: master_fd 在 pty 存活期间有效，termios 是纯数据
    let rc = unsafe { libc::tcgetattr(pty.master_fd(), &mut tio) };
    assert_eq!(rc, 0, "tcgetattr failed: {}", std::io::Error::last_os_error());
    assert_ne!(tio.c_iflag & libc::IUTF8, 0);
    assert_eq!(tio.c_iflag & libc::IXON, 0);
    assert_eq!(tio.c_iflag & libc::IXOFF, 0);
    pty.write_all(b"\n").unwrap();
    assert_eq!(pty.wait().unwrap(), 0);
}

#[test]
fn capslock_ctrl_fallback_locks_altgr_composing_and_numpad_nav() {
    let mut t = Terminal::new(20, 5).unwrap();
    let mut enc = KeyEncoder::new().unwrap();
    let none = Mods::default();
    let ctrl = Mods { ctrl: true, ..none };
    let ctrl_alt = Mods {
        ctrl: true,
        alt: true,
        ..none
    };
    let ctrl_shift = Mods {
        ctrl: true,
        shift: true,
        ..none
    };

    // CapsLock 下（未按 Shift）Ctrl+I / Ctrl+M（大写码点 I/M）仍发传统 Tab / 回车
    assert_eq!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_I,
            ctrl,
            none,
            Mods::CAPS_LOCK,
            false,
            "I",
            Some('i')
        )
        .unwrap(),
        b"\t"
    );
    assert_eq!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_M,
            ctrl,
            none,
            Mods::CAPS_LOCK,
            false,
            "M",
            Some('m')
        )
        .unwrap(),
        b"\r"
    );
    assert_eq!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_I,
            ctrl_alt,
            none,
            Mods::CAPS_LOCK,
            false,
            "I",
            Some('i')
        )
        .unwrap(),
        b"\x1b\t"
    );
    // Ctrl+Shift+I / M 不应被还原成 Tab / 回车
    assert_eq!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_I,
            ctrl_shift,
            Mods {
                shift: true,
                ..none
            },
            0,
            false,
            "I",
            Some('i')
        )
        .unwrap(),
        b"\x1b[105;6u"
    );

    // AltGr（右 Alt 被布局消费）：传统模式下不加 ESC 前缀
    let alt = Mods { alt: true, ..none };
    assert_eq!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_DIGIT_2,
            alt,
            alt,
            Mods::ALT_SIDE,
            false,
            "@",
            Some('2')
        )
        .unwrap(),
        b"@"
    );
    // 左 Alt（未被消费）仍发 ESC 前缀
    assert_eq!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_DIGIT_2,
            alt,
            none,
            0,
            false,
            "2",
            Some('2')
        )
        .unwrap(),
        b"\x1b2"
    );

    // 死键组合阶段（composing=true）不立即吐出字节
    assert!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_QUOTE,
            none,
            none,
            0,
            true,
            "",
            Some('\'')
        )
        .unwrap()
        .is_empty()
    );

    // 小键盘关 NumLock 映射到的导航键与新增物理键
    assert_eq!(
        enc.encode(&t, KeyAction::Press, Key::GHOSTTY_KEY_NUMPAD_INSERT, none, none, "", None)
            .unwrap(),
        b"\x1b[2~"
    );
    assert_eq!(
        enc.encode(&t, KeyAction::Press, Key::GHOSTTY_KEY_NUMPAD_BEGIN, none, none, "", None)
            .unwrap(),
        b"\x1b[E"
    );
    assert_eq!(
        enc.encode(&t, KeyAction::Press, Key::GHOSTTY_KEY_NUMPAD_DELETE, none, none, "", None)
            .unwrap(),
        b"\x1b[3~"
    );
    assert_eq!(
        enc.encode(&t, KeyAction::Press, Key::GHOSTTY_KEY_NUMPAD_PAREN_LEFT, none, none, "(", Some('('))
            .unwrap(),
        b"("
    );
    assert_eq!(
        enc.encode(&t, KeyAction::Press, Key::GHOSTTY_KEY_CONTEXT_MENU, none, none, "", None)
            .unwrap(),
        b"\x1b[29~"
    );
    assert_eq!(
        enc.encode(&t, KeyAction::Press, Key::GHOSTTY_KEY_HELP, none, none, "", None)
            .unwrap(),
        b"\x1b[28~"
    );
    assert_eq!(
        enc.encode(&t, KeyAction::Press, Key::GHOSTTY_KEY_INTL_RO, none, none, "\\", Some('\\'))
            .unwrap(),
        b"\\"
    );

    // Kitty 协议全开（31）：上报 CapsLock(64)、NumLock(128) 与 Shift+CapsLock 抵消
    t.write(b"\x1b[>31u");
    assert_eq!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_A,
            Mods {
                shift: true,
                ..none
            },
            Mods {
                shift: true,
                ..none
            },
            Mods::CAPS_LOCK,
            false,
            "a",
            Some('a')
        )
        .unwrap(),
        b"\x1b[97;66;97u"
    );
    assert_eq!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_NUMPAD_0,
            none,
            none,
            Mods::NUM_LOCK,
            false,
            "0",
            Some('0')
        )
        .unwrap(),
        b"\x1b[57399;129;48u"
    );
    assert!(
        enc.encode_with(
            &t,
            KeyAction::Press,
            Key::GHOSTTY_KEY_QUOTE,
            none,
            none,
            0,
            true,
            "",
            Some('\'')
        )
        .unwrap()
        .is_empty()
    );
}

#[test]
fn links_osc8_plain_and_wrapped() {
    let mut t = Terminal::new(20, 6).unwrap();
    // 第 0 行：OSC 8 超链接，显示文字和地址不一样
    t.write(b"\x1b]8;;https://example.com/real\x1b\\click here\x1b]8;;\x1b\\ end\r\n");
    // 第 1 行：普通网址；第 2–3 行：一个长网址软换行成两行
    t.write(b"see https://a.io/x\r\n");
    t.write(b"https://abc.example/0123456789 tail\r\n");
    let l = t.link_at(2, 0).unwrap().unwrap();
    assert_eq!(l, Link { uri: "https://example.com/real".into(), explicit: true, text: "click here".into() });
    assert!(l.disguised());
    assert_eq!(t.link_at(12, 0).unwrap(), None, "end 不在链接上");
    assert_eq!(t.link_at(6, 1).unwrap().unwrap(), Link { uri: "https://a.io/x".into(), explicit: false, text: "https://a.io/x".into() });
    assert_eq!(t.link_at(1, 1).unwrap(), None);
    // 点在换行后的那一半上也认得整条
    let want = "https://abc.example/0123456789";
    assert_eq!(t.link_at(3, 3).unwrap().unwrap().uri, want);
    assert_eq!(t.link_at(3, 2).unwrap().unwrap().uri, want);
    assert_eq!(t.link_at(15, 3).unwrap(), None, "tail 不是网址");
}

#[test]
fn osc8_shown_text() {
    let mut t = Terminal::new(10, 5).unwrap();
    // 含宽字符、跨软换行的一条，紧跟着另一个地址的链接
    t.write("\x1b]8;;https://a.io\x1b\\查看构建日志 ok\x1b]8;;https://b.io\x1b\\B\x1b]8;;\x1b\\\r\n".as_bytes());
    for (c, r) in [(0, 0), (3, 0), (1, 1)] {
        assert_eq!(t.link_at(c, r).unwrap().unwrap().text, "查看构建日志 ok", "({c}, {r})");
    }
    // 显示的就是地址本身：不算伪装
    let mut t = Terminal::new(30, 3).unwrap();
    t.write(b"\x1b]8;;https://a.io\x1b\\https://a.io\x1b]8;;\x1b\\");
    assert!(!t.link_at(1, 0).unwrap().unwrap().disguised());
}

#[test]
fn links_next_to_wide_characters() {
    let mut t = Terminal::new(30, 3).unwrap();
    t.write("见https://x.cn/a。".as_bytes());
    // 「见」占第 0、1 格，网址从第 2 格开始
    assert_eq!(t.link_at(2, 0).unwrap().unwrap().uri, "https://x.cn/a");
    assert_eq!(t.link_at(1, 0).unwrap(), None);
}

#[test]
fn viewport_lines_for_accessibility() {
    let mut t = Terminal::new(12, 4).unwrap();
    t.write("ab  \x1b[1mcd\x1b[0m   \r\n中文x\r\n0123456789abcdef".as_bytes());
    let lines = t.viewport_lines().unwrap();
    assert_eq!(lines.len(), 4);
    assert_eq!(lines[0], "ab  cd");
    assert_eq!(lines[1], "中文x");
    // 第 3 行软换行到第 4 行：各念各的
    assert_eq!(lines[2], "0123456789ab");
    assert_eq!(lines[3], "cdef");
}

#[test]
fn select_word_takes_whole_url() {
    let mut t = Terminal::new(20, 3).unwrap();
    t.write(b"go https://a.b/cdefghijk ok");
    // 第一行 "go https://a.b/cdefg"，软换行到 "hijk ok"
    assert!(t.select_word_at(5, 0).unwrap());
    let b = t.selection_viewport_bounds().unwrap().expect("selection");
    assert_eq!((b.start, b.end), (Some((3, 0)), Some((3, 1))));
    assert_eq!(t.selected_text().unwrap().as_deref(), Some("https://a.b/cdefghijk"));
    // 不是网址的地方照常选词
    assert!(t.select_word_at(5, 1).unwrap());
    assert_eq!(t.selected_text().unwrap().as_deref(), Some("ok"));
}

// ---- Kitty 图片 ----

fn b64(data: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::new();
    for c in data.chunks(3) {
        let n = (c[0] as u32) << 16
            | (*c.get(1).unwrap_or(&0) as u32) << 8
            | *c.get(2).unwrap_or(&0) as u32;
        for i in 0..4 {
            out.push(if i <= c.len() {
                T[(n >> (18 - 6 * i)) as usize & 63] as char
            } else {
                '='
            });
        }
    }
    out
}

/// 发一条图片命令，返回终端的回应
fn apc(t: &mut Terminal, control: &str, payload: &[u8]) -> String {
    t.write(format!("\x1b_G{control};{}\x1b\\", b64(payload)).as_bytes());
    String::from_utf8(t.take_responses()).unwrap()
}

fn image_terminal() -> Terminal {
    let mut t = Terminal::new(20, 10).unwrap();
    t.resize(20, 10, 10, 20).unwrap();
    t
}

fn placements(t: &Terminal) -> Vec<ImagePlacement> {
    let mut rs = RenderState::new().unwrap();
    rs.update(t).unwrap();
    rs.images().to_vec()
}

fn encode_png(w: u32, h: u32, color: png::ColorType, depth: png::BitDepth, data: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut e = png::Encoder::new(&mut out, w, h);
    e.set_color(color);
    e.set_depth(depth);
    if color == png::ColorType::Indexed {
        e.set_palette(vec![255, 0, 0, 0, 255, 0]);
        e.set_trns(vec![255, 0]);
    }
    e.write_header().unwrap().write_image_data(data).unwrap();
    out
}

#[test]
fn image_query_is_answered() {
    let mut t = image_terminal();
    let r = apc(&mut t, "i=31,s=1,v=1,a=q,t=d,f=24", &[1, 2, 3]);
    assert_eq!(r, "\x1b_Gi=31;OK\x1b\\");
    assert!(placements(&t).is_empty());
}

#[test]
fn image_from_file_is_refused() {
    let path = std::env::temp_dir().join(format!("tty-graphics-protocol-antty-{}", std::process::id()));
    std::fs::write(&path, [1u8, 2, 3]).unwrap();
    let mut t = image_terminal();
    for medium in ["f", "t", "s"] {
        for action in ["q", "T"] {
            let r = apc(
                &mut t,
                &format!("i=7,s=1,v=1,a={action},t={medium},f=24"),
                path.to_str().unwrap().as_bytes(),
            );
            assert!(!r.is_empty() && !r.contains("OK"), "{medium} {action}: {r:?}");
        }
    }
    assert!(placements(&t).is_empty());
    // t=t 读完会删文件：没有读过就还在
    assert!(path.exists());
    std::fs::remove_file(path).unwrap();
}

#[test]
fn image_is_placed_and_scrolls_with_text() {
    let mut t = image_terminal();
    t.write(b"\x1b[3;5H");
    let px = [9u8, 8, 7, 255].repeat(30 * 40);
    assert!(apc(&mut t, "i=5,s=30,v=40,a=T,f=32,z=-1", &px).contains("OK"));
    let p = placements(&t);
    assert_eq!(p.len(), 1);
    assert_eq!((p[0].image_id, p[0].col, p[0].row), (5, 4, 2));
    assert_eq!(p[0].layer, ImageLayer::BelowText);
    assert_eq!((p[0].size, p[0].source), ((30, 40), [0, 0, 30, 40]));
    let (generation, img) = t.image_pixels(5).unwrap();
    assert_eq!(generation, p[0].generation);
    assert_eq!((img.width, img.height, img.format), (30, 40, ImageFormat::Rgba));
    assert_eq!(img.bytes, px);

    // 往上滚 3 行：图跟着走，上面一截在视口外
    t.write(b"\x1b[10;1H\r\n\r\n\r\n");
    assert_eq!(placements(&t)[0].row, -1);
    t.write(b"\r\n\r\n");
    assert!(placements(&t).is_empty());
    t.scroll_viewport_delta(-5).unwrap();
    assert_eq!(placements(&t)[0].row, 2);

    assert_eq!(apc(&mut t, "a=d,d=I,i=5", &[]), "");
    assert!(placements(&t).is_empty());
    assert!(t.image_pixels(5).is_none());
}

#[test]
fn image_png_in_chunks() {
    let mut t = image_terminal();
    // 噪声，压不小，才会分成好几块
    let mut x = 1u32;
    let rgb: Vec<u8> = (0..64 * 64 * 3)
        .map(|_| {
            x = x.wrapping_mul(1664525).wrapping_add(1013904223);
            (x >> 24) as u8
        })
        .collect();
    let png = encode_png(64, 64, png::ColorType::Rgb, png::BitDepth::Eight, &rgb);
    let data = b64(&png);
    let chunks: Vec<&[u8]> = data.as_bytes().chunks(1024).collect();
    assert!(chunks.len() > 2);
    for (i, c) in chunks.iter().enumerate() {
        let more = (i + 1 < chunks.len()) as u8;
        let head = if i == 0 { "a=T,f=100,i=9,c=4,r=2," } else { "" };
        t.write(format!("\x1b_G{head}m={more};").as_bytes());
        t.write(c);
        t.write(b"\x1b\\");
    }
    assert!(String::from_utf8(t.take_responses()).unwrap().contains("OK"));
    let p = placements(&t);
    // 指定占 4×2 格：缩放到 40×40
    assert_eq!((p[0].size, p[0].source), ((40, 40), [0, 0, 64, 64]));
    let (_, img) = t.image_pixels(9).unwrap();
    assert_eq!((img.width, img.format), (64, ImageFormat::Rgba));
    assert_eq!(&img.bytes[..4], &[rgb[0], rgb[1], rgb[2], 255]);
    // 放完图光标在图的最后一行右边
    let mut rs = RenderState::new().unwrap();
    rs.update(&t).unwrap();
    assert_eq!(rs.cursor().unwrap().pos, Some((4, 1)));
}

#[test]
fn image_layers_are_sorted() {
    let mut t = image_terminal();
    for (id, z) in [(1, 5), (2, -1), (3, i32::MIN / 2 - 1), (4, 0)] {
        t.write(b"\x1b[H");
        apc(&mut t, &format!("i={id},s=1,v=1,a=T,f=24,z={z}"), &[1, 2, 3]);
    }
    let order: Vec<_> = placements(&t).iter().map(|p| (p.image_id, p.layer)).collect();
    assert_eq!(
        order,
        [
            (3, ImageLayer::BelowBackground),
            (2, ImageLayer::BelowText),
            (4, ImageLayer::AboveText),
            (1, ImageLayer::AboveText),
        ]
    );
}

#[test]
fn image_placeholders_are_drawn_and_not_copied() {
    let mut t = image_terminal();
    let px = [1u8, 2, 3].repeat(20 * 20);
    // 虚拟摆放：2 列 1 行，格子前景色是图片编号
    apc(&mut t, "i=42,s=20,v=20,a=T,U=1,c=2,r=1,f=24", &px);
    t.write("ab\x1b[38;5;42m\u{10EEEE}\u{305}\u{305}\u{10EEEE}\u{305}\u{30D}\x1b[mcd".as_bytes());
    let p = placements(&t);
    assert!(!p.is_empty());
    assert_eq!((p[0].image_id, p[0].col, p[0].row), (42, 2, 0));
    assert_eq!(p[0].layer, ImageLayer::BelowText);
    assert_eq!(t.viewport_lines().unwrap()[0], "ab  cd");
    assert_eq!(
        crate::image::strip_placeholders("ab\u{10EEEE}\u{305}\u{30D}\u{10EEEE}e\u{301}".into()),
        "abe\u{301}"
    );
}

#[test]
fn image_animation_advances() {
    let mut t = image_terminal();
    apc(&mut t, "i=3,s=1,v=1,a=T,f=24", &[10, 0, 0]);
    assert_eq!(t.tick_images(), None);
    apc(&mut t, "i=3,s=1,v=1,a=f,f=24,z=40", &[20, 0, 0]);
    apc(&mut t, "i=3,a=a,r=1,z=40", &[]);
    apc(&mut t, "i=3,a=a,s=3,v=1", &[]);
    let first = t.tick_images().unwrap();
    assert!(first <= std::time::Duration::from_millis(40), "{first:?}");
    let before = t.image_pixels(3).unwrap().0;
    std::thread::sleep(std::time::Duration::from_millis(60));
    t.tick_images().unwrap();
    let (after, img) = t.image_pixels(3).unwrap();
    assert_ne!(before, after);
    assert_eq!(img.bytes[0], 20);
    assert_eq!(placements(&t)[0].generation, after);
}

#[test]
fn image_storage_is_bounded() {
    let mut t = image_terminal();
    t.set_image_storage_limit(1000).unwrap();
    for id in 1..=4 {
        apc(&mut t, &format!("i={id},s=10,v=10,a=T,f=32"), &[0; 400]);
    }
    let kept = (1..=4).filter(|&id| t.image_pixels(id).is_some()).count();
    assert!(kept <= 2, "{kept}");
}

#[test]
fn png_formats_decode_to_rgba() {
    use png::{BitDepth as B, ColorType as C};
    let decode = |p: &[u8], limit| {
        let mut out = Vec::new();
        crate::image::decode_png(p, limit, |n| {
            out.resize(n, 0);
            Some(&mut out[..])
        })
        .map(|size| (size, out.clone()))
    };
    let cases: [(C, B, &[u8], [u8; 8]); 6] = [
        (C::Rgb, B::Eight, &[1, 2, 3, 4, 5, 6], [1, 2, 3, 255, 4, 5, 6, 255]),
        (C::Rgba, B::Eight, &[1, 2, 3, 4, 5, 6, 7, 8], [1, 2, 3, 4, 5, 6, 7, 8]),
        (C::Grayscale, B::Eight, &[9, 200], [9, 9, 9, 255, 200, 200, 200, 255]),
        (C::GrayscaleAlpha, B::Eight, &[9, 10, 11, 12], [9, 9, 9, 10, 11, 11, 11, 12]),
        (C::Grayscale, B::One, &[0b0100_0000], [0, 0, 0, 255, 255, 255, 255, 255]),
        (C::Indexed, B::Eight, &[0, 1], [255, 0, 0, 255, 0, 255, 0, 0]),
    ];
    for (color, depth, data, want) in cases {
        let p = encode_png(2, 1, color, depth, data);
        assert_eq!(decode(&p, 1000), Some(((2, 1), want.to_vec())), "{color:?} {depth:?}");
    }
    let deep = encode_png(1, 1, C::Rgb, B::Sixteen, &[1, 99, 2, 99, 3, 99]);
    assert_eq!(decode(&deep, 1000).unwrap().1, [1, 2, 3, 255]);
    // 声称的尺寸超过上限、坏数据
    let big = encode_png(100, 100, C::Grayscale, B::Eight, &[0; 10000]);
    assert!(decode(&big, 39_999).is_none());
    assert!(decode(&big[..big.len() / 2], 100_000).is_none());
    assert!(decode(b"nope", 1000).is_none());
}
