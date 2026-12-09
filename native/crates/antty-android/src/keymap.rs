//! Android 的 KeyEvent 键码 → libghostty 的键（W3C code）。只列终端用得到的键；
//! 没列的返回 UNIDENTIFIED，这时只靠按键产生的文字编码。

use antty_term::Key;

/// android.view.KeyEvent 的 META_* 位
pub const META_SHIFT_ON: i32 = 0x1;
pub const META_ALT_ON: i32 = 0x2;
pub const META_CTRL_ON: i32 = 0x1000;
pub const META_META_ON: i32 = 0x10000;

pub fn ghostty_key(code: i32) -> Key {
    use Key as K;
    match code {
        7 => K::GHOSTTY_KEY_DIGIT_0,
        8 => K::GHOSTTY_KEY_DIGIT_1,
        9 => K::GHOSTTY_KEY_DIGIT_2,
        10 => K::GHOSTTY_KEY_DIGIT_3,
        11 => K::GHOSTTY_KEY_DIGIT_4,
        12 => K::GHOSTTY_KEY_DIGIT_5,
        13 => K::GHOSTTY_KEY_DIGIT_6,
        14 => K::GHOSTTY_KEY_DIGIT_7,
        15 => K::GHOSTTY_KEY_DIGIT_8,
        16 => K::GHOSTTY_KEY_DIGIT_9,
        19 => K::GHOSTTY_KEY_ARROW_UP,
        20 => K::GHOSTTY_KEY_ARROW_DOWN,
        21 => K::GHOSTTY_KEY_ARROW_LEFT,
        22 => K::GHOSTTY_KEY_ARROW_RIGHT,
        // KEYCODE_A(29) .. KEYCODE_Z(54) 和 GHOSTTY_KEY_A .. Z 都是连续的
        29..=54 => sys_key(Key::GHOSTTY_KEY_A.0 + (code - 29)),
        55 => K::GHOSTTY_KEY_COMMA,
        56 => K::GHOSTTY_KEY_PERIOD,
        57 => K::GHOSTTY_KEY_ALT_LEFT,
        58 => K::GHOSTTY_KEY_ALT_RIGHT,
        59 => K::GHOSTTY_KEY_SHIFT_LEFT,
        60 => K::GHOSTTY_KEY_SHIFT_RIGHT,
        61 => K::GHOSTTY_KEY_TAB,
        62 => K::GHOSTTY_KEY_SPACE,
        66 => K::GHOSTTY_KEY_ENTER,
        67 => K::GHOSTTY_KEY_BACKSPACE,
        68 => K::GHOSTTY_KEY_BACKQUOTE,
        69 => K::GHOSTTY_KEY_MINUS,
        70 => K::GHOSTTY_KEY_EQUAL,
        71 => K::GHOSTTY_KEY_BRACKET_LEFT,
        72 => K::GHOSTTY_KEY_BRACKET_RIGHT,
        73 => K::GHOSTTY_KEY_BACKSLASH,
        74 => K::GHOSTTY_KEY_SEMICOLON,
        75 => K::GHOSTTY_KEY_QUOTE,
        76 => K::GHOSTTY_KEY_SLASH,
        92 => K::GHOSTTY_KEY_PAGE_UP,
        93 => K::GHOSTTY_KEY_PAGE_DOWN,
        111 => K::GHOSTTY_KEY_ESCAPE,
        112 => K::GHOSTTY_KEY_DELETE,
        113 => K::GHOSTTY_KEY_CONTROL_LEFT,
        114 => K::GHOSTTY_KEY_CONTROL_RIGHT,
        115 => K::GHOSTTY_KEY_CAPS_LOCK,
        116 => K::GHOSTTY_KEY_SCROLL_LOCK,
        117 => K::GHOSTTY_KEY_META_LEFT,
        118 => K::GHOSTTY_KEY_META_RIGHT,
        120 => K::GHOSTTY_KEY_PRINT_SCREEN,
        121 => K::GHOSTTY_KEY_PAUSE,
        122 => K::GHOSTTY_KEY_HOME,
        123 => K::GHOSTTY_KEY_END,
        124 => K::GHOSTTY_KEY_INSERT,
        // KEYCODE_F1(131) .. F12(142)
        131..=142 => sys_key(Key::GHOSTTY_KEY_F1.0 + (code - 131)),
        143 => K::GHOSTTY_KEY_NUM_LOCK,
        // KEYCODE_NUMPAD_0(144) .. NUMPAD_9(153)
        144..=153 => sys_key(Key::GHOSTTY_KEY_NUMPAD_0.0 + (code - 144)),
        154 => K::GHOSTTY_KEY_NUMPAD_DIVIDE,
        155 => K::GHOSTTY_KEY_NUMPAD_MULTIPLY,
        156 => K::GHOSTTY_KEY_NUMPAD_SUBTRACT,
        157 => K::GHOSTTY_KEY_NUMPAD_ADD,
        158 => K::GHOSTTY_KEY_NUMPAD_DECIMAL,
        159 => K::GHOSTTY_KEY_NUMPAD_COMMA,
        160 => K::GHOSTTY_KEY_NUMPAD_ENTER,
        161 => K::GHOSTTY_KEY_NUMPAD_EQUAL,
        _ => K::GHOSTTY_KEY_UNIDENTIFIED,
    }
}

fn sys_key(v: i32) -> Key {
    Key(v)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn contiguous_ranges_line_up() {
        assert_eq!(ghostty_key(29), Key::GHOSTTY_KEY_A);
        assert_eq!(ghostty_key(54), Key::GHOSTTY_KEY_Z);
        assert_eq!(ghostty_key(131), Key::GHOSTTY_KEY_F1);
        assert_eq!(ghostty_key(142), Key::GHOSTTY_KEY_F12);
        assert_eq!(ghostty_key(144), Key::GHOSTTY_KEY_NUMPAD_0);
        assert_eq!(ghostty_key(153), Key::GHOSTTY_KEY_NUMPAD_9);
    }
}
