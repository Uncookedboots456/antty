//! Android 的 KeyEvent 键码 → libghostty 的键（W3C code）。只列终端用得到的键；
//! 没列的返回 UNIDENTIFIED，这时只靠按键产生的文字编码。

use antty_term::{Key, Mods};

/// android.view.KeyEvent 的 META_* 位
pub const META_SHIFT_ON: i32 = 0x1;
pub const META_ALT_ON: i32 = 0x2;
pub const META_ALT_LEFT_ON: i32 = 0x10;
pub const META_ALT_RIGHT_ON: i32 = 0x20;
pub const META_ALT_MASK: i32 = META_ALT_ON | META_ALT_LEFT_ON | META_ALT_RIGHT_ON;
pub const META_SHIFT_LEFT_ON: i32 = 0x40;
pub const META_SHIFT_RIGHT_ON: i32 = 0x80;
pub const META_SHIFT_MASK: i32 = META_SHIFT_ON | META_SHIFT_LEFT_ON | META_SHIFT_RIGHT_ON;
pub const META_CTRL_ON: i32 = 0x1000;
pub const META_CTRL_LEFT_ON: i32 = 0x2000;
pub const META_CTRL_RIGHT_ON: i32 = 0x4000;
pub const META_CTRL_MASK: i32 = META_CTRL_ON | META_CTRL_LEFT_ON | META_CTRL_RIGHT_ON;
pub const META_META_ON: i32 = 0x1_0000;
pub const META_META_LEFT_ON: i32 = 0x2_0000;
pub const META_META_RIGHT_ON: i32 = 0x4_0000;
pub const META_META_MASK: i32 = META_META_ON | META_META_LEFT_ON | META_META_RIGHT_ON;
pub const META_CAPS_LOCK_ON: i32 = 0x10_0000;
pub const META_NUM_LOCK_ON: i32 = 0x20_0000;

/// 从 Android `KeyEvent.metaState` 拆出基本修饰键与锁定/左右侧扩展位
pub fn extract_mods(meta: i32) -> (Mods, u16) {
    let mods = Mods {
        shift: meta & META_SHIFT_MASK != 0,
        ctrl: meta & META_CTRL_MASK != 0,
        alt: meta & META_ALT_MASK != 0,
        meta: meta & META_META_MASK != 0,
    };
    let mut extra = 0u16;
    if meta & META_CAPS_LOCK_ON != 0 {
        extra |= Mods::CAPS_LOCK;
    }
    if meta & META_NUM_LOCK_ON != 0 {
        extra |= Mods::NUM_LOCK;
    }
    if meta & META_SHIFT_RIGHT_ON != 0 && meta & META_SHIFT_LEFT_ON == 0 {
        extra |= Mods::SHIFT_SIDE;
    }
    if meta & META_CTRL_RIGHT_ON != 0 && meta & META_CTRL_LEFT_ON == 0 {
        extra |= Mods::CTRL_SIDE;
    }
    if meta & META_ALT_RIGHT_ON != 0 && meta & META_ALT_LEFT_ON == 0 {
        extra |= Mods::ALT_SIDE;
    }
    if meta & META_META_RIGHT_ON != 0 && meta & META_META_LEFT_ON == 0 {
        extra |= Mods::SUPER_SIDE;
    }
    (mods, extra)
}

pub fn ghostty_key(code: i32, meta: i32, has_text: bool) -> Key {
    use Key as K;
    // NumLock 关闭且按键没产出数字/小数点文字时，小键盘 0-9 / . 按导航键映射
    if (meta & META_NUM_LOCK_ON) == 0 && !has_text {
        match code {
            144 => return K::GHOSTTY_KEY_NUMPAD_INSERT,
            145 => return K::GHOSTTY_KEY_NUMPAD_END,
            146 => return K::GHOSTTY_KEY_NUMPAD_DOWN,
            147 => return K::GHOSTTY_KEY_NUMPAD_PAGE_DOWN,
            148 => return K::GHOSTTY_KEY_NUMPAD_LEFT,
            149 => return K::GHOSTTY_KEY_NUMPAD_BEGIN,
            150 => return K::GHOSTTY_KEY_NUMPAD_RIGHT,
            151 => return K::GHOSTTY_KEY_NUMPAD_HOME,
            152 => return K::GHOSTTY_KEY_NUMPAD_UP,
            153 => return K::GHOSTTY_KEY_NUMPAD_PAGE_UP,
            158 => return K::GHOSTTY_KEY_NUMPAD_DELETE,
            _ => {}
        }
    }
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
        28 => K::GHOSTTY_KEY_NUMPAD_CLEAR,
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
        82 => K::GHOSTTY_KEY_CONTEXT_MENU,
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
        119 => K::GHOSTTY_KEY_FN,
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
        162 => K::GHOSTTY_KEY_NUMPAD_PAREN_LEFT,
        163 => K::GHOSTTY_KEY_NUMPAD_PAREN_RIGHT,
        213 => K::GHOSTTY_KEY_NON_CONVERT,
        214 => K::GHOSTTY_KEY_CONVERT,
        215 | 218 => K::GHOSTTY_KEY_KANA_MODE,
        216 => K::GHOSTTY_KEY_INTL_YEN,
        217 => K::GHOSTTY_KEY_INTL_RO,
        259 => K::GHOSTTY_KEY_HELP,
        277 => K::GHOSTTY_KEY_CUT,
        278 => K::GHOSTTY_KEY_COPY,
        279 => K::GHOSTTY_KEY_PASTE,
        _ => K::GHOSTTY_KEY_UNIDENTIFIED,
    }
}

pub fn is_modifier_key(key: Key) -> bool {
    matches!(
        key,
        Key::GHOSTTY_KEY_SHIFT_LEFT
            | Key::GHOSTTY_KEY_SHIFT_RIGHT
            | Key::GHOSTTY_KEY_CONTROL_LEFT
            | Key::GHOSTTY_KEY_CONTROL_RIGHT
            | Key::GHOSTTY_KEY_ALT_LEFT
            | Key::GHOSTTY_KEY_ALT_RIGHT
            | Key::GHOSTTY_KEY_META_LEFT
            | Key::GHOSTTY_KEY_META_RIGHT
            | Key::GHOSTTY_KEY_CAPS_LOCK
            | Key::GHOSTTY_KEY_NUM_LOCK
            | Key::GHOSTTY_KEY_SCROLL_LOCK
            | Key::GHOSTTY_KEY_FN
            | Key::GHOSTTY_KEY_FN_LOCK
    )
}

pub fn is_passthrough_when_empty(key: Key) -> bool {
    matches!(
        key,
        Key::GHOSTTY_KEY_COPY
            | Key::GHOSTTY_KEY_CUT
            | Key::GHOSTTY_KEY_PASTE
            | Key::GHOSTTY_KEY_PRINT_SCREEN
            | Key::GHOSTTY_KEY_PAUSE
    )
}

fn sys_key(v: i32) -> Key {
    Key(v)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn contiguous_ranges_line_up() {
        assert_eq!(ghostty_key(29, 0, true), Key::GHOSTTY_KEY_A);
        assert_eq!(ghostty_key(54, 0, true), Key::GHOSTTY_KEY_Z);
        assert_eq!(ghostty_key(131, 0, false), Key::GHOSTTY_KEY_F1);
        assert_eq!(ghostty_key(142, 0, false), Key::GHOSTTY_KEY_F12);
        assert_eq!(
            ghostty_key(144, META_NUM_LOCK_ON, true),
            Key::GHOSTTY_KEY_NUMPAD_0
        );
        assert_eq!(
            ghostty_key(153, META_NUM_LOCK_ON, true),
            Key::GHOSTTY_KEY_NUMPAD_9
        );
    }

    #[test]
    fn numpad_without_numlock_maps_to_nav_when_no_text() {
        assert_eq!(ghostty_key(144, 0, false), Key::GHOSTTY_KEY_NUMPAD_INSERT);
        assert_eq!(ghostty_key(145, 0, false), Key::GHOSTTY_KEY_NUMPAD_END);
        assert_eq!(ghostty_key(146, 0, false), Key::GHOSTTY_KEY_NUMPAD_DOWN);
        assert_eq!(
            ghostty_key(147, 0, false),
            Key::GHOSTTY_KEY_NUMPAD_PAGE_DOWN
        );
        assert_eq!(ghostty_key(148, 0, false), Key::GHOSTTY_KEY_NUMPAD_LEFT);
        assert_eq!(ghostty_key(149, 0, false), Key::GHOSTTY_KEY_NUMPAD_BEGIN);
        assert_eq!(ghostty_key(150, 0, false), Key::GHOSTTY_KEY_NUMPAD_RIGHT);
        assert_eq!(ghostty_key(151, 0, false), Key::GHOSTTY_KEY_NUMPAD_HOME);
        assert_eq!(ghostty_key(152, 0, false), Key::GHOSTTY_KEY_NUMPAD_UP);
        assert_eq!(ghostty_key(153, 0, false), Key::GHOSTTY_KEY_NUMPAD_PAGE_UP);
        assert_eq!(ghostty_key(158, 0, false), Key::GHOSTTY_KEY_NUMPAD_DELETE);
        // 虚拟/外置小键盘没设 NumLock 位但已给出数字文字时保留数字键
        assert_eq!(ghostty_key(144, 0, true), Key::GHOSTTY_KEY_NUMPAD_0);
    }

    #[test]
    fn extract_mods_parses_locks_and_sides() {
        let (mods, extra) = extract_mods(
            META_SHIFT_RIGHT_ON | META_ALT_RIGHT_ON | META_CAPS_LOCK_ON | META_NUM_LOCK_ON,
        );
        assert!(mods.shift);
        assert!(mods.alt);
        assert!(!mods.ctrl);
        assert!(!mods.meta);
        assert_eq!(
            extra,
            Mods::CAPS_LOCK | Mods::NUM_LOCK | Mods::SHIFT_SIDE | Mods::ALT_SIDE
        );
    }

    #[test]
    fn maps_extended_physical_keycodes() {
        assert_eq!(ghostty_key(28, 0, false), Key::GHOSTTY_KEY_NUMPAD_CLEAR);
        assert_eq!(ghostty_key(82, 0, false), Key::GHOSTTY_KEY_CONTEXT_MENU);
        assert_eq!(ghostty_key(119, 0, false), Key::GHOSTTY_KEY_FN);
        assert_eq!(
            ghostty_key(162, 0, true),
            Key::GHOSTTY_KEY_NUMPAD_PAREN_LEFT
        );
        assert_eq!(
            ghostty_key(163, 0, true),
            Key::GHOSTTY_KEY_NUMPAD_PAREN_RIGHT
        );
        assert_eq!(ghostty_key(213, 0, false), Key::GHOSTTY_KEY_NON_CONVERT);
        assert_eq!(ghostty_key(214, 0, false), Key::GHOSTTY_KEY_CONVERT);
        assert_eq!(ghostty_key(215, 0, false), Key::GHOSTTY_KEY_KANA_MODE);
        assert_eq!(ghostty_key(216, 0, true), Key::GHOSTTY_KEY_INTL_YEN);
        assert_eq!(ghostty_key(217, 0, true), Key::GHOSTTY_KEY_INTL_RO);
        assert_eq!(ghostty_key(218, 0, false), Key::GHOSTTY_KEY_KANA_MODE);
        assert_eq!(ghostty_key(259, 0, false), Key::GHOSTTY_KEY_HELP);
        assert_eq!(ghostty_key(277, 0, false), Key::GHOSTTY_KEY_CUT);
        assert_eq!(ghostty_key(278, 0, false), Key::GHOSTTY_KEY_COPY);
        assert_eq!(ghostty_key(279, 0, false), Key::GHOSTTY_KEY_PASTE);
    }
}
