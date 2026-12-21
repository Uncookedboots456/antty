//! 程序化画的字形（像 Ghostty 的 sprite font）：框线（U+2500–257F）、方块（U+2580–259F）、盲文（U+2800–28FF）、
//! 六分块（U+1FB00–1FB3B）和 Powerline 的四个箭头（U+E0B0–E0B3）。
//!
//! 字体里的这些字符按字体自己的字面框画，比格子矮或窄，上下左右接不上（桌面沙盒和真机都看到过断开的框）。
//! 这里按格子尺寸直接画满一格的灰度位图，放进图集和普通字形一样用：直线和方块对齐到整像素（不会糊），
//! 圆角、斜线、三角形用 4×4 超采样抗锯齿。线宽用字体的下划线粗细（[`CellMetrics::stroke`]），粗线是它的两倍。

use crate::raster::{CellMetrics, GlyphPixels, RasterGlyph};

/// 这个字素要不要由这里画。只认单个码点。
pub fn covers(text: &str) -> bool {
    single(text).is_some_and(covered)
}

fn single(text: &str) -> Option<char> {
    let mut it = text.chars();
    let c = it.next()?;
    it.next().is_none().then_some(c)
}

fn covered(c: char) -> bool {
    matches!(c as u32, 0x2500..=0x259F | 0x2800..=0x28FF | 0x1FB00..=0x1FB3B | 0xE0B0..=0xE0B3)
}

/// 画 `text`。不归这里管返回 `None`；归这里管但是空白（U+2800）返回 `Some(None)`。
pub fn draw(text: &str, cells: u8, m: CellMetrics) -> Option<Option<RasterGlyph>> {
    let c = single(text).filter(|&c| covered(c))?;
    let w = m.width * u32::from(cells.max(1));
    let h = m.height;
    if w == 0 || h == 0 {
        return Some(None);
    }
    let mut cv = Canvas::new(w, h, m.stroke.max(1));
    let cp = c as u32;
    match cp {
        0x2500..=0x257F => cv.box_drawing(cp),
        0x2580..=0x259F => cv.block(cp),
        0x2800..=0x28FF => cv.braille(cp - 0x2800),
        0x1FB00..=0x1FB3B => cv.sextant(cp),
        _ => cv.powerline(cp),
    }
    if cv.px.iter().all(|&v| v == 0) {
        return Some(None);
    }
    Some(Some(RasterGlyph {
        width: w,
        height: h,
        left: 0,
        // 位图顶边就是格子顶边
        top: m.baseline as i32,
        pixels: GlyphPixels::Alpha(cv.px),
    }))
}

/// 线的样式：无、细、粗、双线
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum L {
    N,
    S,
    H,
    D,
}

use L::{D, H, N, S};

/// U+2500–257F 里由直线组成的字符：上、右、下、左四个方向的样式。虚线、圆角、斜线另画（这里是 None）。
fn lines(cp: u32) -> Option<[L; 4]> {
    let t = match cp {
        0x2500 => [N, S, N, S],
        0x2501 => [N, H, N, H],
        0x2502 => [S, N, S, N],
        0x2503 => [H, N, H, N],
        0x250C => [N, S, S, N],
        0x250D => [N, H, S, N],
        0x250E => [N, S, H, N],
        0x250F => [N, H, H, N],
        0x2510 => [N, N, S, S],
        0x2511 => [N, N, S, H],
        0x2512 => [N, N, H, S],
        0x2513 => [N, N, H, H],
        0x2514 => [S, S, N, N],
        0x2515 => [S, H, N, N],
        0x2516 => [H, S, N, N],
        0x2517 => [H, H, N, N],
        0x2518 => [S, N, N, S],
        0x2519 => [S, N, N, H],
        0x251A => [H, N, N, S],
        0x251B => [H, N, N, H],
        0x251C => [S, S, S, N],
        0x251D => [S, H, S, N],
        0x251E => [H, S, S, N],
        0x251F => [S, S, H, N],
        0x2520 => [H, S, H, N],
        0x2521 => [H, H, S, N],
        0x2522 => [S, H, H, N],
        0x2523 => [H, H, H, N],
        0x2524 => [S, N, S, S],
        0x2525 => [S, N, S, H],
        0x2526 => [H, N, S, S],
        0x2527 => [S, N, H, S],
        0x2528 => [H, N, H, S],
        0x2529 => [H, N, S, H],
        0x252A => [S, N, H, H],
        0x252B => [H, N, H, H],
        0x252C => [N, S, S, S],
        0x252D => [N, S, S, H],
        0x252E => [N, H, S, S],
        0x252F => [N, H, S, H],
        0x2530 => [N, S, H, S],
        0x2531 => [N, S, H, H],
        0x2532 => [N, H, H, S],
        0x2533 => [N, H, H, H],
        0x2534 => [S, S, N, S],
        0x2535 => [S, S, N, H],
        0x2536 => [S, H, N, S],
        0x2537 => [S, H, N, H],
        0x2538 => [H, S, N, S],
        0x2539 => [H, S, N, H],
        0x253A => [H, H, N, S],
        0x253B => [H, H, N, H],
        0x253C => [S, S, S, S],
        0x253D => [S, S, S, H],
        0x253E => [S, H, S, S],
        0x253F => [S, H, S, H],
        0x2540 => [H, S, S, S],
        0x2541 => [S, S, H, S],
        0x2542 => [H, S, H, S],
        0x2543 => [H, S, S, H],
        0x2544 => [H, H, S, S],
        0x2545 => [S, S, H, H],
        0x2546 => [S, H, H, S],
        0x2547 => [H, H, S, H],
        0x2548 => [S, H, H, H],
        0x2549 => [H, S, H, H],
        0x254A => [H, H, H, S],
        0x254B => [H, H, H, H],
        0x2550 => [N, D, N, D],
        0x2551 => [D, N, D, N],
        0x2552 => [N, D, S, N],
        0x2553 => [N, S, D, N],
        0x2554 => [N, D, D, N],
        0x2555 => [N, N, S, D],
        0x2556 => [N, N, D, S],
        0x2557 => [N, N, D, D],
        0x2558 => [S, D, N, N],
        0x2559 => [D, S, N, N],
        0x255A => [D, D, N, N],
        0x255B => [S, N, N, D],
        0x255C => [D, N, N, S],
        0x255D => [D, N, N, D],
        0x255E => [S, D, S, N],
        0x255F => [D, S, D, N],
        0x2560 => [D, D, D, N],
        0x2561 => [S, N, S, D],
        0x2562 => [D, N, D, S],
        0x2563 => [D, N, D, D],
        0x2564 => [N, D, S, D],
        0x2565 => [N, S, D, S],
        0x2566 => [N, D, D, D],
        0x2567 => [S, D, N, D],
        0x2568 => [D, S, N, S],
        0x2569 => [D, D, N, D],
        0x256A => [S, D, S, D],
        0x256B => [D, S, D, S],
        0x256C => [D, D, D, D],
        0x2574 => [N, N, N, S],
        0x2575 => [S, N, N, N],
        0x2576 => [N, S, N, N],
        0x2577 => [N, N, S, N],
        0x2578 => [N, N, N, H],
        0x2579 => [H, N, N, N],
        0x257A => [N, H, N, N],
        0x257B => [N, N, H, N],
        0x257C => [N, H, N, S],
        0x257D => [S, N, H, N],
        0x257E => [N, S, N, H],
        0x257F => [H, N, S, N],
        _ => return None,
    };
    Some(t)
}

const UP: usize = 0;
const RIGHT: usize = 1;
const DOWN: usize = 2;
const LEFT: usize = 3;

struct Canvas {
    w: u32,
    h: u32,
    /// 细线宽
    t: u32,
    px: Vec<u8>,
}

impl Canvas {
    fn new(w: u32, h: u32, stroke: u32) -> Self {
        // 线宽不超过格子短边的八分之一（双线要三倍宽，粗线两倍），至少 1 像素
        let t = stroke.min((w.min(h) / 8).max(1)).max(1);
        Self { w, h, t, px: vec![0; (w * h) as usize] }
    }

    /// 填整像素矩形 [x0, x1) × [y0, y1)（越界的部分裁掉），取最大值叠加
    fn rect(&mut self, x0: i64, y0: i64, x1: i64, y1: i64, a: u8) {
        let (x0, x1) = (x0.clamp(0, self.w as i64), x1.clamp(0, self.w as i64));
        let (y0, y1) = (y0.clamp(0, self.h as i64), y1.clamp(0, self.h as i64));
        for y in y0..y1 {
            let row = (y as u32 * self.w) as usize;
            for x in x0..x1 {
                let p = &mut self.px[row + x as usize];
                *p = (*p).max(a);
            }
        }
    }

    /// 按格子比例填矩形（0..1 的分数，四舍五入到整像素，相邻的块正好接上）
    fn frac(&mut self, fx0: f32, fy0: f32, fx1: f32, fy1: f32) {
        let (w, h) = (self.w as f32, self.h as f32);
        self.rect(
            (fx0 * w).round() as i64,
            (fy0 * h).round() as i64,
            (fx1 * w).round() as i64,
            (fy1 * h).round() as i64,
            255,
        );
    }

    /// 4×4 超采样：`inside(x, y)`（像素坐标，像素中心在 .5）为真的子样本比例就是覆盖率
    fn shape(&mut self, inside: impl Fn(f32, f32) -> bool) {
        const N: u32 = 4;
        for y in 0..self.h {
            for x in 0..self.w {
                let mut hit = 0;
                for sy in 0..N {
                    for sx in 0..N {
                        let px = x as f32 + (sx as f32 + 0.5) / N as f32;
                        let py = y as f32 + (sy as f32 + 0.5) / N as f32;
                        if inside(px, py) {
                            hit += 1;
                        }
                    }
                }
                if hit > 0 {
                    let a = (hit * 255 / (N * N)) as u8;
                    let p = &mut self.px[(y * self.w + x) as usize];
                    *p = (*p).max(a);
                }
            }
        }
    }

    /// 某种线的粗细
    fn thick(&self, l: L) -> u32 {
        match l {
            N => 0,
            S => self.t,
            H => self.t * 2,
            D => self.t * 3,
        }
    }

    /// 竖线（单 / 粗）在格子里的 x 范围；双线时是两条线各自的范围
    fn vx(&self, l: L) -> [(i64, i64); 2] {
        let tk = self.thick(l) as i64;
        let x0 = (self.w as i64 - tk) / 2;
        if l == D {
            let t = self.t as i64;
            [(x0, x0 + t), (x0 + 2 * t, x0 + 3 * t)]
        } else {
            [(x0, x0 + tk), (x0, x0 + tk)]
        }
    }

    fn hy(&self, l: L) -> [(i64, i64); 2] {
        let tk = self.thick(l) as i64;
        let y0 = (self.h as i64 - tk) / 2;
        if l == D {
            let t = self.t as i64;
            [(y0, y0 + t), (y0 + 2 * t, y0 + 3 * t)]
        } else {
            [(y0, y0 + tk), (y0, y0 + tk)]
        }
    }

    fn box_drawing(&mut self, cp: u32) {
        if let Some(s) = lines(cp) {
            return self.lines(s);
        }
        match cp {
            // 虚线：三段 / 四段 / 两段，细 / 粗，横 / 竖
            0x2504 => self.dashes(3, S, true),
            0x2505 => self.dashes(3, H, true),
            0x2506 => self.dashes(3, S, false),
            0x2507 => self.dashes(3, H, false),
            0x2508 => self.dashes(4, S, true),
            0x2509 => self.dashes(4, H, true),
            0x250A => self.dashes(4, S, false),
            0x250B => self.dashes(4, H, false),
            0x254C => self.dashes(2, S, true),
            0x254D => self.dashes(2, H, true),
            0x254E => self.dashes(2, S, false),
            0x254F => self.dashes(2, H, false),
            // 圆角 ╭╮╯╰：[右, 下] 是否朝那边
            0x256D => self.arc(true, true),
            0x256E => self.arc(false, true),
            0x256F => self.arc(false, false),
            0x2570 => self.arc(true, false),
            0x2571 => self.diagonal(true, false),
            0x2572 => self.diagonal(false, true),
            0x2573 => self.diagonal(true, true),
            _ => {}
        }
    }

    /// 直线组成的字符。每个方向的一段从格子边缘画到中心，中心处按相邻方向的线决定停在哪，
    /// 所以拐角是方的、T 字和十字的交叉处是实心的，双线的内外两条各自接上（╔ 外框接外框、内框接内框）。
    fn lines(&mut self, s: [L; 4]) {
        let (w, h) = (self.w as i64, self.h as i64);
        // 竖向的段（上、下）
        for (dir, toward_end) in [(UP, true), (DOWN, false)] {
            let l = s[dir];
            if l == N {
                continue;
            }
            let xs = self.vx(l);
            for (i, &(x0, x1)) in xs.iter().enumerate() {
                if l != D && i == 1 {
                    break;
                }
                // 双线的左线靠近「左」，右线靠近「右」；单线两边都靠
                let (near, far) = match (l, i) {
                    (D, 0) => (s[LEFT], s[RIGHT]),
                    (D, _) => (s[RIGHT], s[LEFT]),
                    _ => (N, N),
                };
                let reach = if l == D {
                    self.double_reach_v(near, far, toward_end, s[if toward_end { DOWN } else { UP }])
                } else {
                    self.single_reach_v(s[LEFT], s[RIGHT], toward_end, l, s[if toward_end { DOWN } else { UP }])
                };
                if toward_end {
                    self.rect(x0, 0, x1, reach, 255);
                } else {
                    self.rect(x0, reach, x1, h, 255);
                }
            }
        }
        // 横向的段（左、右）：和竖向对称
        for (dir, toward_end) in [(LEFT, true), (RIGHT, false)] {
            let l = s[dir];
            if l == N {
                continue;
            }
            let ys = self.hy(l);
            for (i, &(y0, y1)) in ys.iter().enumerate() {
                if l != D && i == 1 {
                    break;
                }
                let (near, far) = match (l, i) {
                    (D, 0) => (s[UP], s[DOWN]),
                    (D, _) => (s[DOWN], s[UP]),
                    _ => (N, N),
                };
                let reach = if l == D {
                    self.double_reach_h(near, far, toward_end, s[if toward_end { RIGHT } else { LEFT }])
                } else {
                    self.single_reach_h(s[UP], s[DOWN], toward_end, l, s[if toward_end { RIGHT } else { LEFT }])
                };
                if toward_end {
                    self.rect(0, y0, reach, y1, 255);
                } else {
                    self.rect(reach, y0, w, y1, 255);
                }
            }
        }
    }

    /// 单 / 粗竖线从边缘画到哪（`from_top` 为真时是上段的终点 y，否则是下段的起点 y）
    fn single_reach_v(&self, left: L, right: L, from_top: bool, own: L, opposite: L) -> i64 {
        let mut best: Option<i64> = None;
        for l in [left, right] {
            if l == N {
                continue;
            }
            let ys = self.hy(l);
            // 穿过横线：上段到横线（双线取外侧那条）的下边，下段从上边开始
            let v = if from_top { ys[1].1 } else { ys[0].0 };
            best = Some(match best {
                None => v,
                Some(b) if from_top => b.max(v),
                Some(b) => b.min(v),
            });
        }
        best.unwrap_or_else(|| self.center_v(from_top, own, opposite))
    }

    fn single_reach_h(&self, up: L, down: L, from_left: bool, own: L, opposite: L) -> i64 {
        let mut best: Option<i64> = None;
        for l in [up, down] {
            if l == N {
                continue;
            }
            let xs = self.vx(l);
            let v = if from_left { xs[1].1 } else { xs[0].0 };
            best = Some(match best {
                None => v,
                Some(b) if from_left => b.max(v),
                Some(b) => b.min(v),
            });
        }
        best.unwrap_or_else(|| self.center_h(from_left, own, opposite))
    }

    /// 双竖线的一条：`near` 是它那一侧的横线，`far` 是另一侧的
    fn double_reach_v(&self, near: L, far: L, from_top: bool, opposite: L) -> i64 {
        // 靠近的一侧是双线：停在双线里离自己近的那条（内框接内框）
        // 靠近的一侧是单线：穿过它；没有：看另一侧——双线就接外侧那条（外框），单线穿过，都没有就到中心
        let pick = |l: L, inner: bool| -> i64 {
            let ys = self.hy(l);
            let line = if inner == from_top { ys[0] } else { ys[1] };
            if from_top { line.1 } else { line.0 }
        };
        match (near, far) {
            (D, _) => pick(D, true),
            (S | H, _) => pick(near, true),
            (N, D) => pick(D, false),
            (N, S | H) => pick(far, true),
            (N, N) => self.center_v(from_top, D, opposite),
        }
    }

    fn double_reach_h(&self, near: L, far: L, from_left: bool, opposite: L) -> i64 {
        let pick = |l: L, inner: bool| -> i64 {
            let xs = self.vx(l);
            let line = if inner == from_left { xs[0] } else { xs[1] };
            if from_left { line.1 } else { line.0 }
        };
        match (near, far) {
            (D, _) => pick(D, true),
            (S | H, _) => pick(near, true),
            (N, D) => pick(D, false),
            (N, S | H) => pick(far, true),
            (N, N) => self.center_h(from_left, D, opposite),
        }
    }

    /// 没有横线时竖段停在中心：上段到自己（和对面那段）线宽的下边，下段从上边开始，两段正好接上
    fn center_v(&self, from_top: bool, own: L, opposite: L) -> i64 {
        let tk = self.thick(own).max(self.thick(opposite)) as i64;
        let y0 = (self.h as i64 - tk) / 2;
        if from_top { y0 + tk } else { y0 }
    }

    fn center_h(&self, from_left: bool, own: L, opposite: L) -> i64 {
        let tk = self.thick(own).max(self.thick(opposite)) as i64;
        let x0 = (self.w as i64 - tk) / 2;
        if from_left { x0 + tk } else { x0 }
    }

    fn dashes(&mut self, n: u32, l: L, horizontal: bool) {
        let len = if horizontal { self.w } else { self.h } as f32;
        let seg = len / n as f32;
        let gap = (seg / 3.0).max(1.0);
        let r = if horizontal { self.hy(l)[0] } else { self.vx(l)[0] };
        for i in 0..n {
            let a = (i as f32 * seg + gap / 2.0).round() as i64;
            let b = ((i + 1) as f32 * seg - gap / 2.0).round() as i64;
            if horizontal {
                self.rect(a, r.0, b, r.1, 255);
            } else {
                self.rect(r.0, a, r.1, b, 255);
            }
        }
    }

    /// 圆角：从格子一边的中点弯到相邻一边的中点，两头和 │ ─ 对齐
    fn arc(&mut self, right: bool, down: bool) {
        let t = self.t as f32;
        let (w, h) = (self.w as f32, self.h as f32);
        // 线的中心线位置（和 vx / hy 的取整一致）
        let cx = ((self.w as i64 - self.t as i64) / 2) as f32 + t / 2.0;
        let cy = ((self.h as i64 - self.t as i64) / 2) as f32 + t / 2.0;
        let r = (w.min(h) / 2.0).max(t);
        // 圆心在拐角往里 r 的地方
        let ox = if right { cx + r } else { cx - r };
        let oy = if down { cy + r } else { cy - r };
        let half = t / 2.0;
        self.shape(|x, y| {
            let in_quad = (if right { x <= ox } else { x >= ox }) && (if down { y <= oy } else { y >= oy });
            if in_quad {
                let d = ((x - ox).powi(2) + (y - oy).powi(2)).sqrt();
                return (d - r).abs() <= half;
            }
            // 圆弧外到格子边缘的直线段
            let vertical = (x - cx).abs() <= half && (if down { y >= oy } else { y <= oy });
            let horizontal = (y - cy).abs() <= half && (if right { x >= ox } else { x <= ox });
            vertical || horizontal
        });
    }

    /// 斜线：`rising` ╱（左下到右上），`falling` ╲
    fn diagonal(&mut self, rising: bool, falling: bool) {
        let (w, h) = (self.w as f32, self.h as f32);
        let half = self.t as f32 / 2.0;
        let len = (w * w + h * h).sqrt();
        self.shape(|x, y| {
            // 点到对角线的距离
            let d1 = ((h * x + w * y) - w * h).abs() / len; // ╱：过 (0,h) (w,0)
            let d2 = (h * x - w * y).abs() / len; // ╲：过 (0,0) (w,h)
            (rising && d1 <= half) || (falling && d2 <= half)
        });
    }

    fn block(&mut self, cp: u32) {
        let e = |n: u32| n as f32 / 8.0;
        match cp {
            0x2580 => self.frac(0.0, 0.0, 1.0, 0.5),
            0x2581..=0x2588 => self.frac(0.0, 1.0 - e(cp - 0x2580), 1.0, 1.0),
            0x2589..=0x258F => self.frac(0.0, 0.0, e(0x2590 - cp), 1.0),
            0x2590 => self.frac(0.5, 0.0, 1.0, 1.0),
            // 阴影：均匀的灰度（不画点阵，缩放时不出摩尔纹）
            0x2591 => self.rect(0, 0, self.w as i64, self.h as i64, 64),
            0x2592 => self.rect(0, 0, self.w as i64, self.h as i64, 128),
            0x2593 => self.rect(0, 0, self.w as i64, self.h as i64, 191),
            0x2594 => self.frac(0.0, 0.0, 1.0, e(1)),
            0x2595 => self.frac(e(7), 0.0, 1.0, 1.0),
            _ => {
                // 四分块：左上 1、右上 2、左下 4、右下 8
                let q = match cp {
                    0x2596 => 4,
                    0x2597 => 8,
                    0x2598 => 1,
                    0x2599 => 1 | 4 | 8,
                    0x259A => 1 | 8,
                    0x259B => 1 | 2 | 4,
                    0x259C => 1 | 2 | 8,
                    0x259D => 2,
                    0x259E => 2 | 4,
                    _ => 2 | 4 | 8,
                };
                for (bit, x, y) in [(1, 0.0, 0.0), (2, 0.5, 0.0), (4, 0.0, 0.5), (8, 0.5, 0.5)] {
                    if q & bit != 0 {
                        self.frac(x, y, x + 0.5, y + 0.5);
                    }
                }
            }
        }
    }

    /// 盲文：两列四行的点，方点（小字号下比圆点清楚）
    fn braille(&mut self, bits: u32) {
        // 位 → (列, 行)：1 2 3 7 是左列，4 5 6 8 是右列
        const DOTS: [(u32, u32); 8] = [(0, 0), (0, 1), (0, 2), (1, 0), (1, 1), (1, 2), (0, 3), (1, 3)];
        let (w, h) = (self.w as f32, self.h as f32);
        let d = (w / 4.0).min(h / 8.0).round().max(1.0);
        for (i, &(c, r)) in DOTS.iter().enumerate() {
            if bits & (1 << i) == 0 {
                continue;
            }
            let x = (w * (2 * c + 1) as f32 / 4.0 - d / 2.0).round() as i64;
            let y = (h * (2 * r + 1) as f32 / 8.0 - d / 2.0).round() as i64;
            self.rect(x, y, x + d as i64, y + d as i64, 255);
        }
    }

    /// 六分块（两列三行）：U+1FB00 起按位模式 1..62 排，跳过已有的左半（21）和右半（42）
    fn sextant(&mut self, cp: u32) {
        let mut n = cp - 0x1FB00 + 1;
        if n >= 21 {
            n += 1;
        }
        if n >= 42 {
            n += 1;
        }
        let rows = [0.0, 1.0 / 3.0, 2.0 / 3.0, 1.0];
        for i in 0..6 {
            if n & (1 << i) != 0 {
                let (c, r) = ((i % 2) as f32 * 0.5, i / 2);
                self.frac(c, rows[r as usize], c + 0.5, rows[r as usize + 1]);
            }
        }
    }

    /// Powerline： 实心右三角、 细右箭头、 实心左三角、 细左箭头，填满整格高
    fn powerline(&mut self, cp: u32) {
        let (w, h) = (self.w as f32, self.h as f32);
        let mid = h / 2.0;
        let half = self.t as f32 / 2.0;
        let pointing_right = matches!(cp, 0xE0B0 | 0xE0B1);
        let solid = matches!(cp, 0xE0B0 | 0xE0B2);
        let len = (w * w + mid * mid).sqrt();
        self.shape(|x, y| {
            // 从底边一侧量起的水平距离：右三角的尖在右边
            let u = if pointing_right { x } else { w - x };
            let dy = (y - mid).abs();
            if solid {
                // 三角形：|y - mid| <= mid * (1 - u / w)
                dy <= mid * (1.0 - u / w)
            } else {
                // 两条从角到尖的线：到直线 dy = mid - mid * u / w 的距离
                ((mid * u + w * dy) - w * mid).abs() / len <= half
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn m(w: u32, h: u32, stroke: u32) -> CellMetrics {
        CellMetrics { width: w, height: h, baseline: h * 3 / 4, underline_top: h - 2, stroke }
    }

    fn px(text: &str, metrics: CellMetrics) -> Vec<u8> {
        match draw(text, 1, metrics).expect("covered").expect("not blank").pixels {
            GlyphPixels::Alpha(p) => p,
            GlyphPixels::Rgba(_) => panic!("rgba"),
        }
    }

    fn at(p: &[u8], w: u32, x: u32, y: u32) -> u8 {
        p[(y * w + x) as usize]
    }

    #[test]
    fn coverage() {
        assert!(covers("─") && covers("█") && covers("⣿") && covers("\u{E0B0}") && covers("🬀"));
        assert!(!covers("a") && !covers("─a") && !covers("") && !covers("\u{E0B4}"));
        assert!(draw("a", 1, m(10, 20, 1)).is_none());
        // 空盲文归这里管，但没有像素
        assert!(matches!(draw("\u{2800}", 1, m(10, 20, 1)), Some(None)));
    }

    #[test]
    fn glyph_fills_the_cell() {
        let metrics = m(10, 20, 1);
        let g = draw("█", 1, metrics).unwrap().unwrap();
        assert_eq!((g.width, g.height, g.left, g.top), (10, 20, 0, 15));
        assert!(px("█", metrics).iter().all(|&v| v == 255));
        // 宽字符占两格
        let g2 = draw("█", 2, metrics).unwrap().unwrap();
        assert_eq!(g2.width, 20);
    }

    #[test]
    fn horizontal_and_vertical_lines_reach_the_edges() {
        let (w, h) = (9, 19);
        let p = px("─", m(w, h, 1));
        let y = (h - 1) / 2;
        for x in 0..w {
            assert_eq!(at(&p, w, x, y), 255, "x={x}");
        }
        assert_eq!(p.iter().filter(|&&v| v == 255).count() as u32, w);
        let p = px("│", m(w, h, 1));
        let x = (w - 1) / 2;
        for y in 0..h {
            assert_eq!(at(&p, w, x, y), 255, "y={y}");
        }
        // 粗线是两倍宽
        let p = px("━", m(w, h, 1));
        assert_eq!(p.iter().filter(|&&v| v == 255).count() as u32, w * 2);
    }

    #[test]
    fn corners_are_closed() {
        let (w, h) = (16, 20);
        let p = px("┌", m(w, h, 2));
        // 线宽 2：横线在 y = 9..11，竖线在 x = 7..9
        assert_eq!(at(&p, w, 7, 9), 255);
        assert_eq!(at(&p, w, 15, 10), 255);
        assert_eq!(at(&p, w, 8, 19), 255);
        // 拐角外侧（左上）是空的
        assert_eq!(at(&p, w, 6, 8), 0);
        assert_eq!(at(&p, w, 7, 8), 0);
        assert_eq!(at(&p, w, 6, 9), 0);
        // 线宽不超过格子短边的八分之一
        let thin = px("─", m(10, 20, 4));
        assert_eq!(thin.iter().filter(|&&v| v == 255).count(), 10);
    }

    #[test]
    fn tees_and_crosses_connect_across_the_cell() {
        let (w, h) = (10, 20);
        for c in ["┼", "╋", "╬", "╪", "╫", "├", "┤", "┬", "┴"] {
            let p = px(c, m(w, h, 1));
            assert!(p.contains(&255), "{c}");
        }
        // ┼ 横竖都贯通
        let p = px("┼", m(w, h, 1));
        assert!((0..w).all(|x| at(&p, w, x, 9) == 255));
        assert!((0..h).all(|y| at(&p, w, 4, y) == 255));
    }

    #[test]
    fn double_corner_keeps_inner_and_outer_lines_apart() {
        // ╔：线宽 1，双线是 x = 3, 5（w = 10 时 (10-3)/2 = 3）和 y = 8, 10（h = 20 时 (20-3)/2 = 8）
        let (w, h) = (10, 20);
        let p = px("╔", m(w, h, 1));
        // 外框：竖线 x=3 从 y=8 往下，横线 y=8 从 x=3 往右
        assert_eq!(at(&p, w, 3, 8), 255);
        assert_eq!(at(&p, w, 3, 19), 255);
        assert_eq!(at(&p, w, 9, 8), 255);
        // 内框：竖线 x=5 从 y=10 开始，横线 y=10 从 x=5 开始
        assert_eq!(at(&p, w, 5, 10), 255);
        assert_eq!(at(&p, w, 5, 9), 0);
        assert_eq!(at(&p, w, 4, 10), 0);
        // 两条线之间是空的
        assert_eq!(at(&p, w, 4, 15), 0);
        assert_eq!(at(&p, w, 7, 9), 0);
        // ═ 两条横线贯通，中间空
        let p = px("═", m(w, h, 1));
        assert!((0..w).all(|x| at(&p, w, x, 8) == 255 && at(&p, w, x, 10) == 255 && at(&p, w, x, 9) == 0));
        // ║ 两条竖线贯通
        let p = px("║", m(w, h, 1));
        assert!((0..h).all(|y| at(&p, w, 3, y) == 255 && at(&p, w, 5, y) == 255 && at(&p, w, 4, y) == 0));
        // ╠：左边那条竖线不断，右边那条在两条横线之间断开
        let p = px("╠", m(w, h, 1));
        assert!((0..h).all(|y| at(&p, w, 3, y) == 255));
        assert_eq!(at(&p, w, 5, 9), 0);
        assert_eq!(at(&p, w, 9, 8), 255);
        assert_eq!(at(&p, w, 9, 10), 255);
    }

    #[test]
    fn blocks_tile_exactly() {
        let (w, h) = (9, 17);
        let upper = px("▀", m(w, h, 1));
        let lower = px("▄", m(w, h, 1));
        // 上半和下半拼起来正好一整格、不重叠
        for i in 0..(w * h) as usize {
            assert_eq!(upper[i] as u32 + lower[i] as u32, 255, "i={i}");
        }
        let left = px("▌", m(w, h, 1));
        let right = px("▐", m(w, h, 1));
        for i in 0..(w * h) as usize {
            assert_eq!(left[i] as u32 + right[i] as u32, 255);
        }
        // 八分之一、阴影
        let p = px("▁", m(8, 16, 1));
        assert_eq!(p.iter().filter(|&&v| v == 255).count(), 8 * 2);
        assert!(px("▒", m(8, 16, 1)).iter().all(|&v| v == 128));
        // 四分块 ▚ = 左上 + 右下
        let p = px("▚", m(8, 16, 1));
        assert_eq!((at(&p, 8, 0, 0), at(&p, 8, 7, 0), at(&p, 8, 0, 15), at(&p, 8, 7, 15)), (255, 0, 0, 255));
    }

    #[test]
    fn braille_and_sextants() {
        let (w, h) = (8, 16);
        // ⠁ 只有左上一个点；⣿ 八个点
        let one = px("⠁", m(w, h, 1));
        let all = px("⣿", m(w, h, 1));
        let dot = one.iter().filter(|&&v| v == 255).count();
        assert!(dot >= 1);
        assert_eq!(all.iter().filter(|&&v| v == 255).count(), dot * 8);
        assert_eq!(at(&one, w, 7, 15), 0);
        // 🬀 是左上那一块，🬋 是中间一行（位 2、3：模式 12），🬻 是缺左上的满块（62）
        let p = px("🬀", m(w, 15, 1));
        assert_eq!((at(&p, w, 0, 0), at(&p, w, 7, 0), at(&p, w, 0, 7)), (255, 0, 0));
        let p = px("\u{1FB0B}", m(w, 15, 1));
        assert_eq!((at(&p, w, 0, 0), at(&p, w, 0, 7), at(&p, w, 7, 7), at(&p, w, 0, 14)), (0, 255, 255, 0));
        let p = px("\u{1FB3B}", m(w, 15, 1));
        assert_eq!((at(&p, w, 0, 0), at(&p, w, 7, 0), at(&p, w, 0, 14)), (0, 255, 255));
    }

    #[test]
    fn arcs_diagonals_and_powerline() {
        let (w, h) = (10, 20);
        // ╭ 从下边中点弯到右边中点：两头有线，左上角空
        let p = px("╭", m(w, h, 1));
        assert!(at(&p, w, 4, 19) > 0);
        assert!(at(&p, w, 9, 9) > 0);
        assert_eq!(at(&p, w, 0, 0), 0);
        assert_eq!(at(&p, w, 9, 19), 0);
        // ╱ 经过左下和右上
        let p = px("╱", m(w, h, 1));
        assert!(at(&p, w, 0, 19) > 0 && at(&p, w, 9, 0) > 0);
        assert_eq!(at(&p, w, 0, 0), 0);
        //  左边一整列都填满，尖在右边中间
        let p = px("\u{E0B0}", m(w, h, 1));
        assert!((0..h).all(|y| at(&p, w, 0, y) > 128));
        assert!(at(&p, w, 9, 10) > 0 || at(&p, w, 9, 9) > 0);
        assert_eq!(at(&p, w, 9, 0), 0);
        //  是镜像
        let q = px("\u{E0B2}", m(w, h, 1));
        for y in 0..h {
            for x in 0..w {
                assert_eq!(at(&p, w, x, y), at(&q, w, w - 1 - x, y));
            }
        }
    }

    #[test]
    fn every_box_character_draws_something() {
        for cp in (0x2500..=0x259F).chain(0x2801..=0x28FF).chain(0x1FB00..=0x1FB3B).chain(0xE0B0..=0xE0B3) {
            let c = char::from_u32(cp).unwrap().to_string();
            for metrics in [m(7, 15, 1), m(17, 36, 2), m(30, 64, 3)] {
                let g = draw(&c, 1, metrics);
                assert!(matches!(g, Some(Some(_))), "U+{cp:04X} {metrics:?}");
            }
        }
    }
}
