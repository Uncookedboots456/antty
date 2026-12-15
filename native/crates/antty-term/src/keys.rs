//! 按键 → 发给程序的字节。编码交给 libghostty-vt（光标键模式、Kitty 键盘协议、modifyOtherKeys 都由它按终端当前状态处理），
//! 这里只负责把平台的按键事件填成 libghostty 的事件。键名用 W3C 的 code（和 winit、浏览器一致），Android 的键码在 JNI 那边映射。

use core::ptr;

use crate::{Error, Terminal, check, sys};

/// 物理键（W3C code），例如 `Key::GHOSTTY_KEY_A`、`Key::GHOSTTY_KEY_ARROW_UP`；不认识的键用 `GHOSTTY_KEY_UNIDENTIFIED`
pub use sys::GhosttyKey as Key;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Mods {
    pub shift: bool,
    pub ctrl: bool,
    pub alt: bool,
    pub meta: bool,
}

impl Mods {
    pub const CAPS_LOCK: u16 = sys::GHOSTTY_MODS_CAPS_LOCK as u16;
    pub const NUM_LOCK: u16 = sys::GHOSTTY_MODS_NUM_LOCK as u16;
    pub const SHIFT_SIDE: u16 = sys::GHOSTTY_MODS_SHIFT_SIDE as u16;
    pub const CTRL_SIDE: u16 = sys::GHOSTTY_MODS_CTRL_SIDE as u16;
    pub const ALT_SIDE: u16 = sys::GHOSTTY_MODS_ALT_SIDE as u16;
    pub const SUPER_SIDE: u16 = sys::GHOSTTY_MODS_SUPER_SIDE as u16;

    pub(crate) fn bits(self) -> sys::GhosttyMods {
        let mut m = 0u32;
        if self.shift {
            m |= sys::GHOSTTY_MODS_SHIFT;
        }
        if self.ctrl {
            m |= sys::GHOSTTY_MODS_CTRL;
        }
        if self.alt {
            m |= sys::GHOSTTY_MODS_ALT;
        }
        if self.meta {
            m |= sys::GHOSTTY_MODS_SUPER;
        }
        m as sys::GhosttyMods
    }

    fn combine_extra(self, extra: u16) -> sys::GhosttyMods {
        let mut mask = Self::CAPS_LOCK | Self::NUM_LOCK;
        if self.shift {
            mask |= Self::SHIFT_SIDE;
        }
        if self.ctrl {
            mask |= Self::CTRL_SIDE;
        }
        if self.alt {
            mask |= Self::ALT_SIDE;
        }
        if self.meta {
            mask |= Self::SUPER_SIDE;
        }
        self.bits() | (extra & mask)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyAction {
    Press,
    Repeat,
    Release,
}

/// 按键编码器。一个终端配一个，复用里面的事件对象。
pub struct KeyEncoder {
    enc: sys::GhosttyKeyEncoder,
    ev: sys::GhosttyKeyEvent,
}

// SAFETY: 同 Terminal：句柄可以整体移交给另一个线程
unsafe impl Send for KeyEncoder {}

impl KeyEncoder {
    pub fn new() -> Result<Self, Error> {
        let mut s = Self {
            enc: ptr::null_mut(),
            ev: ptr::null_mut(),
        };
        // SAFETY: 输出指针有效；失败时 Drop 释放已建好的部分（释放函数接受 NULL）
        unsafe {
            check(sys::ghostty_key_encoder_new(ptr::null(), &mut s.enc))?;
            check(sys::ghostty_key_event_new(ptr::null(), &mut s.ev))?;
        }
        Ok(s)
    }

    /// 编码一次按键，返回要写给程序的字节（可能为空，比如 Kitty 协议没要求上报的松开事件）。
    ///
    /// - `text`：这个键在当前布局下产生的文字（已含 shift 的效果，不含 Ctrl 的变换），功能键和控制字符传空串
    /// - `unshifted`：不按 shift 时这个键的字符（Kitty 协议上报用），没有就 None
    /// - `consumed`：产生 `text` 时用掉的修饰键（例如打出 "A" 的 shift）
    #[allow(clippy::too_many_arguments)]
    pub fn encode(
        &mut self,
        term: &Terminal,
        action: KeyAction,
        key: Key,
        mods: Mods,
        consumed: Mods,
        text: &str,
        unshifted: Option<char>,
    ) -> Result<Vec<u8>, Error> {
        self.encode_with(
            term, action, key, mods, consumed, 0, false, text, unshifted,
        )
    }

    /// 完整按键编码：在 [`Self::encode`] 基础上支持 `Mods::CAPS_LOCK` / `NUM_LOCK` / `*_SIDE`
    /// 与死键组合状态 `composing`。
    #[allow(clippy::too_many_arguments)]
    pub fn encode_with(
        &mut self,
        term: &Terminal,
        action: KeyAction,
        key: Key,
        mods: Mods,
        consumed: Mods,
        extra_mods: u16,
        composing: bool,
        text: &str,
        unshifted: Option<char>,
    ) -> Result<Vec<u8>, Error> {
        // 头文件要求：不传 C0 控制字符和 DEL，这些键交给逻辑键编码
        let text = if text.chars().any(|c| (c as u32) < 0x20 || c == '\u{7f}') {
            ""
        } else {
            text
        };
        let unshifted_cp = unshifted
            .filter(|&c| (c as u32) >= 0x20 && c != '\u{7f}')
            .map_or(0, |c| c as u32);
        let action = match action {
            KeyAction::Press => sys::GhosttyKeyAction::GHOSTTY_KEY_ACTION_PRESS,
            KeyAction::Repeat => sys::GhosttyKeyAction::GHOSTTY_KEY_ACTION_REPEAT,
            KeyAction::Release => sys::GhosttyKeyAction::GHOSTTY_KEY_ACTION_RELEASE,
        };
        // SAFETY: 句柄有效；事件不拷贝 text，text 在本函数里一直有效，返回前清掉
        unsafe {
            check(sys::ghostty_key_encoder_set_from_terminal(
                self.enc,
                term.raw(),
            ))?;
            check(sys::ghostty_key_event_set_action(self.ev, action))?;
            check(sys::ghostty_key_event_set_key(self.ev, key))?;
            check(sys::ghostty_key_event_set_mods(
                self.ev,
                mods.combine_extra(extra_mods),
            ))?;
            check(sys::ghostty_key_event_set_consumed_mods(
                self.ev,
                consumed.bits(),
            ))?;
            check(sys::ghostty_key_event_set_composing(self.ev, composing))?;
            check(sys::ghostty_key_event_set_utf8(
                self.ev,
                sys::GhosttyString {
                    ptr: text.as_ptr(),
                    len: text.len(),
                },
            ))?;
            check(sys::ghostty_key_event_set_unshifted_codepoint(
                self.ev,
                unshifted_cp,
            ))?;

            let mut buf = vec![0u8; 64];
            let mut written = 0usize;
            let mut r = sys::ghostty_key_encoder_encode(
                self.enc,
                self.ev,
                buf.as_mut_ptr(),
                buf.len(),
                &mut written,
            );
            if r == sys::GhosttyResult::GHOSTTY_OUT_OF_SPACE {
                buf.resize(written, 0);
                r = sys::ghostty_key_encoder_encode(
                    self.enc,
                    self.ev,
                    buf.as_mut_ptr(),
                    buf.len(),
                    &mut written,
                );
            }
            sys::ghostty_key_event_set_utf8(
                self.ev,
                sys::GhosttyString {
                    ptr: ptr::null(),
                    len: 0,
                },
            );
            check(r)?;
            buf.truncate(written);
            Ok(legacy_ctrl_fallback(term, mods, buf))
        }
    }
}

/// libghostty 按 fixterms 把 Ctrl+I / Ctrl+M / Ctrl+[（以及加 Alt）编成 CSI u（`ESC [ 105;5 u` 等），
/// 以便和 Tab / 回车 / ESC 区分。但程序没开 Kitty 键盘协议时，bash、cat、vi 都不认 CSI u：
/// Ctrl+M 提交不了一行、Ctrl+[ 不是 ESC。这时按 xterm 的传统方式发 C0 字节（Alt 加 ESC 前缀）。
/// 开着 CapsLock 且没按 Shift 时，libghostty 会把 Ctrl+I/M 编成大写码点 73/77，一并还原。
/// 程序开了 Kitty 键盘协议就保留 CSI u；modifyOtherKeys 2 下 libghostty 发的是 `CSI 27;…~`，不会走到这里。
fn legacy_ctrl_fallback(term: &Terminal, mods: Mods, encoded: Vec<u8>) -> Vec<u8> {
    let byte = match encoded.as_slice() {
        b"\x1b[105;5u" | b"\x1b[105;7u" => 0x09,
        b"\x1b[73;5u" | b"\x1b[73;7u" if !mods.shift => 0x09,
        b"\x1b[109;5u" | b"\x1b[109;7u" => 0x0d,
        b"\x1b[77;5u" | b"\x1b[77;7u" if !mods.shift => 0x0d,
        b"\x1b[91;5u" | b"\x1b[91;7u" => 0x1b,
        _ => return encoded,
    };
    if term.kitty_keyboard_flags().unwrap_or(0) != 0 {
        return encoded;
    }
    if encoded.ends_with(b";7u") {
        vec![0x1b, byte]
    } else {
        vec![byte]
    }
}

impl Drop for KeyEncoder {
    fn drop(&mut self) {
        // SAFETY: 每个句柄只在这里释放一次；释放函数接受 NULL
        unsafe {
            sys::ghostty_key_event_free(self.ev);
            sys::ghostty_key_encoder_free(self.enc);
        }
    }
}
