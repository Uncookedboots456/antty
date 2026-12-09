//! xterm 的 256 色调色板：0–15 由主题给，16–231 是 6×6×6 色立方，232–255 是 24 级灰。

use crate::Rgb;

/// 用主题的 16 色拼出完整的 256 色调色板
pub fn xterm_palette(base16: &[Rgb; 16]) -> [Rgb; 256] {
    let mut p = [Rgb::default(); 256];
    p[..16].copy_from_slice(base16);
    const STEPS: [u8; 6] = [0, 95, 135, 175, 215, 255];
    for i in 0..216 {
        p[16 + i] = Rgb {
            r: STEPS[i / 36],
            g: STEPS[(i / 6) % 6],
            b: STEPS[i % 6],
        };
    }
    for i in 0..24 {
        let v = 8 + 10 * i as u8;
        p[232 + i] = Rgb { r: v, g: v, b: v };
    }
    p
}
