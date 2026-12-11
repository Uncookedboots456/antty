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
        // 头文件要求：不传 C0 控制字符和 DEL，这些键交给逻辑键编码
        let text = if text.chars().any(|c| (c as u32) < 0x20 || c == '\u{7f}') {
            ""
        } else {
            text
        };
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
            check(sys::ghostty_key_event_set_mods(self.ev, mods.bits()))?;
            check(sys::ghostty_key_event_set_consumed_mods(
                self.ev,
                consumed.bits(),
            ))?;
            check(sys::ghostty_key_event_set_utf8(
                self.ev,
                sys::GhosttyString {
                    ptr: text.as_ptr(),
                    len: text.len(),
                },
            ))?;
            check(sys::ghostty_key_event_set_unshifted_codepoint(
                self.ev,
                unshifted.map_or(0, |c| c as u32),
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
            Ok(buf)
        }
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
