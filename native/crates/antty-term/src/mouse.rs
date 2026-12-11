//! 鼠标事件 → 发给程序的转义序列（X10 / UTF-8 / SGR / SGR-Pixels 都由 libghostty-vt 按终端当前模式编码）。

use core::ptr;

use crate::{Error, Mods, Terminal, check, sized, sys};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MouseAction {
    Press,
    Release,
    Motion,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MouseButton {
    Left,
    Right,
    Middle,
    WheelUp,
    WheelDown,
}

/// 渲染区域几何参数，用于把表面像素坐标换算成网格坐标或像素坐标
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MouseSize {
    pub screen_width: u32,
    pub screen_height: u32,
    pub cell_width: u32,
    pub cell_height: u32,
    pub padding_top: u32,
    pub padding_bottom: u32,
    pub padding_right: u32,
    pub padding_left: u32,
}

/// 鼠标编码器。一个会话配一个，复用内部事件对象并做同格去重。
pub struct MouseEncoder {
    enc: sys::GhosttyMouseEncoder,
    ev: sys::GhosttyMouseEvent,
}

// SAFETY: 同 Terminal / KeyEncoder：句柄可整体移交给另一个线程
unsafe impl Send for MouseEncoder {}

impl MouseEncoder {
    pub fn new() -> Result<Self, Error> {
        let mut s = Self {
            enc: ptr::null_mut(),
            ev: ptr::null_mut(),
        };
        // SAFETY: 输出指针有效；失败时 Drop 释放已建好的部分
        unsafe {
            check(sys::ghostty_mouse_encoder_new(ptr::null(), &mut s.enc))?;
            check(sys::ghostty_mouse_event_new(ptr::null(), &mut s.ev))?;
            let track = true;
            check(sys::ghostty_mouse_encoder_set(
                s.enc,
                sys::GhosttyMouseEncoderOption::GHOSTTY_MOUSE_ENCODER_OPT_TRACK_LAST_CELL,
                &track as *const bool as *const core::ffi::c_void,
            ))?;
        }
        Ok(s)
    }

    /// 编码一次鼠标事件；程序没开鼠标上报或该事件无需上报时返回空切片。
    #[allow(clippy::too_many_arguments)]
    pub fn encode(
        &mut self,
        term: &Terminal,
        action: MouseAction,
        button: Option<MouseButton>,
        mods: Mods,
        x: f32,
        y: f32,
        any_button_pressed: bool,
        size: MouseSize,
    ) -> Result<Vec<u8>, Error> {
        let mut sz = sized!(sys::GhosttyMouseEncoderSize);
        sz.screen_width = size.screen_width.max(1);
        sz.screen_height = size.screen_height.max(1);
        sz.cell_width = size.cell_width.max(1);
        sz.cell_height = size.cell_height.max(1);
        sz.padding_top = size.padding_top;
        sz.padding_bottom = size.padding_bottom;
        sz.padding_right = size.padding_right;
        sz.padding_left = size.padding_left;

        let act = match action {
            MouseAction::Press => sys::GhosttyMouseAction::GHOSTTY_MOUSE_ACTION_PRESS,
            MouseAction::Release => sys::GhosttyMouseAction::GHOSTTY_MOUSE_ACTION_RELEASE,
            MouseAction::Motion => sys::GhosttyMouseAction::GHOSTTY_MOUSE_ACTION_MOTION,
        };
        let btn = button.map(|b| match b {
            MouseButton::Left => sys::GhosttyMouseButton::GHOSTTY_MOUSE_BUTTON_LEFT,
            MouseButton::Right => sys::GhosttyMouseButton::GHOSTTY_MOUSE_BUTTON_RIGHT,
            MouseButton::Middle => sys::GhosttyMouseButton::GHOSTTY_MOUSE_BUTTON_MIDDLE,
            MouseButton::WheelUp => sys::GhosttyMouseButton::GHOSTTY_MOUSE_BUTTON_FOUR,
            MouseButton::WheelDown => sys::GhosttyMouseButton::GHOSTTY_MOUSE_BUTTON_FIVE,
        });

        // SAFETY: 句柄有效，指针生命周期覆盖本次调用
        unsafe {
            check(sys::ghostty_mouse_encoder_set_from_terminal(
                self.enc,
                term.raw(),
            ))?;
            check(sys::ghostty_mouse_encoder_set(
                self.enc,
                sys::GhosttyMouseEncoderOption::GHOSTTY_MOUSE_ENCODER_OPT_SIZE,
                &sz as *const _ as *const core::ffi::c_void,
            ))?;
            check(sys::ghostty_mouse_encoder_set(
                self.enc,
                sys::GhosttyMouseEncoderOption::GHOSTTY_MOUSE_ENCODER_OPT_ANY_BUTTON_PRESSED,
                &any_button_pressed as *const bool as *const core::ffi::c_void,
            ))?;
            check(sys::ghostty_mouse_event_set_action(self.ev, act))?;
            match btn {
                Some(b) => check(sys::ghostty_mouse_event_set_button(self.ev, b))?,
                None => check(sys::ghostty_mouse_event_clear_button(self.ev))?,
            }
            check(sys::ghostty_mouse_event_set_mods(self.ev, mods.bits()))?;
            check(sys::ghostty_mouse_event_set_position(
                self.ev,
                sys::GhosttyMousePosition { x, y },
            ))?;

            let mut buf = vec![0u8; 128];
            let mut written = 0usize;
            let mut r = sys::ghostty_mouse_encoder_encode(
                self.enc,
                self.ev,
                buf.as_mut_ptr(),
                buf.len(),
                &mut written,
            );
            if r == sys::GhosttyResult::GHOSTTY_OUT_OF_SPACE {
                buf.resize(written, 0);
                r = sys::ghostty_mouse_encoder_encode(
                    self.enc,
                    self.ev,
                    buf.as_mut_ptr(),
                    buf.len(),
                    &mut written,
                );
            }
            check(r)?;
            buf.truncate(written);
            Ok(buf)
        }
    }
}

impl Drop for MouseEncoder {
    fn drop(&mut self) {
        // SAFETY: 每个句柄只在这里释放一次；释放函数接受 NULL
        unsafe {
            sys::ghostty_mouse_event_free(self.ev);
            sys::ghostty_mouse_encoder_free(self.enc);
        }
    }
}
