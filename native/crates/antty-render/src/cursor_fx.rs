//! 光标的闪烁、拖尾参数和特效（纯函数，有测试）。
//!
//! 闪烁节奏移植自 App 的 `ui/CursorBlink.kt`：时间从「最近一次活动」（按键、光标移动、获得焦点、改设置）算起，
//! 一个周期是 常亮 → 渐隐 → 暗 → 渐现，基准周期 1200 ms 时各段是 500 / 200 / 300 / 200 ms，其他周期按比例缩放，
//! 渐变用余弦缓动。闲置 [`IDLE_PERIODS`] 个周期后停在常亮、不再重画（周期的整数倍，停下时正好在常亮段开头）。
//!
//! 特效（霓虹、彩虹、脉冲）也在这里算颜色和光晕强度，渲染器只管画。

use std::f32::consts::PI;
use std::time::Duration;

use crate::cursor::SpringParams;

/// 闲置多少个闪烁周期后停下（闪烁停在常亮，彩虹停在当前色相，脉冲停在最亮）
pub const IDLE_PERIODS: u32 = 25;
/// 基准周期 1200 ms 里各段的份额：常亮 500、渐变 200、暗 300（渐变出现两次）
const BASE_PERIOD_MS: u128 = 1200;
const BASE_ON_MS: u128 = 500;
const BASE_FADE_MS: u128 = 200;
const BASE_OFF_MS: u128 = 300;
/// 周期允许的范围
pub const MIN_PERIOD: Duration = Duration::from_millis(200);
pub const MAX_PERIOD: Duration = Duration::from_millis(5000);
/// 彩虹、脉冲的出帧间隔（约 30 fps，省电）
pub const FX_FRAME: Duration = Duration::from_millis(33);
/// 彩虹转一圈的时间（秒）
const RAINBOW_SECS: f32 = 4.0;

/// 光标特效
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum CursorEffect {
    #[default]
    None,
    /// 色相随时间连续旋转
    Rainbow,
    /// 亮度（和光晕，若开着）随闪烁周期呼吸
    Pulse,
}

impl CursorEffect {
    /// JNI 的编号：0 无、1 彩虹、2 脉冲；其他按「无」
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::Rainbow,
            2 => Self::Pulse,
            _ => Self::None,
        }
    }
}

/// 画完这一帧之后什么时候再画
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NextFrame {
    /// 下一个 vsync（有动画在走）
    Vsync,
    /// 过这么久再画（闪烁平台期、低帧率特效）
    After(Duration),
    /// 不用再画，直到有新输出或设置变化
    Idle,
}

impl NextFrame {
    /// 取两者里更早的那个
    pub fn earliest(self, other: NextFrame) -> NextFrame {
        use NextFrame::*;
        match (self, other) {
            (Vsync, _) | (_, Vsync) => Vsync,
            (After(a), After(b)) => After(a.min(b)),
            (After(a), Idle) | (Idle, After(a)) => After(a),
            (Idle, Idle) => Idle,
        }
    }
}

/// 把周期夹到允许范围
pub fn clamp_period(period: Duration) -> Duration {
    period.clamp(MIN_PERIOD, MAX_PERIOD)
}

/// 闲置多久后停下
pub fn idle_stop(period: Duration) -> Duration {
    clamp_period(period) * IDLE_PERIODS
}

/// 一个周期里三段的长度（纳秒）：常亮、渐变、暗，以及整个周期
fn phases(period: Duration) -> (u128, u128, u128, u128) {
    let p = clamp_period(period).as_nanos();
    let k = |base: u128| p * base / BASE_PERIOD_MS;
    let (on, fade, off) = (k(BASE_ON_MS), k(BASE_FADE_MS), k(BASE_OFF_MS));
    (on, fade, off, on + 2 * fade + off)
}

/// 余弦缓动：两端平缓，0 → 0，1 → 1
fn ease(x: f32) -> f32 {
    0.5 - 0.5 * (PI * x.clamp(0.0, 1.0)).cos()
}

fn nanos(n: u128) -> Duration {
    Duration::from_nanos(n.min(u64::MAX as u128) as u64)
}

/// 距最近一次活动 `since` 时光标的不透明度（0..1）
pub fn blink_alpha(since: Duration, period: Duration) -> f32 {
    if since.is_zero() || since >= idle_stop(period) {
        return 1.0;
    }
    let (on, fade, off, p) = phases(period);
    let t = since.as_nanos() % p;
    let frac = |x: u128| x as f32 / fade.max(1) as f32;
    if t < on {
        1.0
    } else if t < on + fade {
        ease(1.0 - frac(t - on))
    } else if t < on + fade + off {
        0.0
    } else {
        ease(frac(t - on - fade - off))
    }
}

/// 闪烁画完这一帧后多久再画：渐变中 → 下一 vsync；平台期 → 到平台结束；停了 → 不用再画
pub fn blink_next(since: Duration, period: Duration) -> NextFrame {
    if since >= idle_stop(period) {
        return NextFrame::Idle;
    }
    let (on, fade, off, p) = phases(period);
    let t = since.as_nanos() % p;
    let wait = |end: u128| NextFrame::After(nanos(end - t));
    if t < on {
        wait(on)
    } else if t < on + fade {
        NextFrame::Vsync
    } else if t < on + fade + off {
        wait(on + fade + off)
    } else {
        NextFrame::Vsync
    }
}

/// 特效画完这一帧后多久再画：彩虹 / 脉冲在闲置停下前按约 30 fps 出帧，正好在停下的时刻补画一帧静止态
pub fn effect_next(effect: CursorEffect, since: Duration, period: Duration) -> NextFrame {
    match effect {
        CursorEffect::Rainbow | CursorEffect::Pulse => {
            let stop = idle_stop(period);
            if since >= stop {
                NextFrame::Idle
            } else {
                NextFrame::After(FX_FRAME.min(stop - since).max(Duration::from_millis(1)))
            }
        }
        CursorEffect::None => NextFrame::Idle,
    }
}

/// 特效此刻的样子
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct EffectLook {
    /// 光标颜色（线性 0..1，未预乘）
    pub color: [f32; 3],
    /// 光晕强度（0 = 不画光晕）
    pub glow: f32,
}

/// 算特效此刻的颜色和光晕。光晕和特效分开：光晕强度由用户设置（`glow`，0 = 不画，默认关），特效只改颜色和节奏。
/// - `base`：光标本色（0..1）
/// - `glow`：用户设的光晕强度 0..1
/// - `since`：距最近一次活动（脉冲用，闲置停下后停在最亮）
/// - `clock`：特效时钟，只在特效运行时前进（彩虹用，停下后停在当前色相，恢复时接着转、不跳色）
/// - `motion`：光标移动的快慢，0..1（移动时光晕加强）
pub fn effect_look(
    effect: CursorEffect,
    base: [f32; 3],
    glow: f32,
    since: Duration,
    period: Duration,
    clock: Duration,
    motion: f32,
) -> EffectLook {
    let motion = motion.clamp(0.0, 1.0);
    let glow = if glow.is_finite() {
        glow.clamp(0.0, 1.0)
    } else {
        0.0
    };
    // 静止时 0.6，移动时加到 1.0，再乘用户强度
    let halo = glow * (0.6 + 0.4 * motion);
    match effect {
        CursorEffect::None => EffectLook {
            color: base,
            glow: halo,
        },
        CursorEffect::Rainbow => {
            let hue = (clock.as_secs_f32() / RAINBOW_SECS).fract();
            EffectLook {
                color: hsv(hue, 0.6, 1.0),
                glow: halo,
            }
        }
        CursorEffect::Pulse => {
            let b = pulse_level(since, period);
            EffectLook {
                color: base.map(|c| c * (0.6 + 0.4 * b)),
                glow: halo * (0.3 + 0.7 * b),
            }
        }
    }
}

/// 脉冲的亮度（0..1）：活动时最亮，随闪烁周期呼吸，闲置停下后停在最亮
pub fn pulse_level(since: Duration, period: Duration) -> f32 {
    if since >= idle_stop(period) {
        return 1.0;
    }
    let p = clamp_period(period).as_secs_f32();
    let x = (since.as_secs_f32() / p).fract();
    0.5 + 0.5 * (2.0 * PI * x).cos()
}

/// HSV → RGB（都在 0..1）
pub fn hsv(h: f32, s: f32, v: f32) -> [f32; 3] {
    let h = h.rem_euclid(1.0) * 6.0;
    let i = h.floor();
    let f = h - i;
    let p = v * (1.0 - s);
    let q = v * (1.0 - s * f);
    let t = v * (1.0 - s * (1.0 - f));
    match i as i32 {
        0 => [v, t, p],
        1 => [q, v, p],
        2 => [p, v, t],
        3 => [p, q, v],
        4 => [t, p, v],
        _ => [v, p, q],
    }
}

/// 拖尾长度（0..1）→ 弹簧参数：拖尾角的角频率 = 前导角 × (1 − 0.8 × trail)。
/// 0 时四个角同频（整体平移，不拉伸）；0.6 约等于原来的默认 42 / 22。
pub fn spring_for_trail(base: SpringParams, trail: f32) -> SpringParams {
    let trail = if trail.is_finite() {
        trail.clamp(0.0, 1.0)
    } else {
        0.0
    };
    SpringParams {
        trailing_omega: base.leading_omega * (1.0 - 0.8 * trail),
        ..base
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const BASE: Duration = Duration::from_millis(1200);

    fn d(ms: u64) -> Duration {
        Duration::from_millis(ms)
    }

    fn near(a: f32, b: f32) -> bool {
        (a - b).abs() < 1e-3
    }

    #[test]
    fn base_period_phases() {
        assert_eq!(blink_alpha(d(0), BASE), 1.0);
        assert_eq!(blink_alpha(d(250), BASE), 1.0);
        assert_eq!(blink_alpha(d(499), BASE), 1.0);
        assert!(near(blink_alpha(d(600), BASE), 0.5), "渐隐中点");
        assert!(blink_alpha(d(650), BASE) < 0.5);
        assert_eq!(blink_alpha(d(700), BASE), 0.0);
        assert_eq!(blink_alpha(d(850), BASE), 0.0);
        assert!(near(blink_alpha(d(1100), BASE), 0.5), "渐现中点");
        assert!(blink_alpha(d(1199), BASE) > 0.99);
        // 第二个周期和第一个一样
        assert_eq!(blink_alpha(d(1200 + 250), BASE), 1.0);
        assert_eq!(blink_alpha(d(1200 + 800), BASE), 0.0);
    }

    #[test]
    fn period_scales_phases() {
        let slow = d(1800); // ×1.5：常亮 750、渐变 300、暗 450
        assert_eq!(blink_alpha(d(740), slow), 1.0);
        assert!(near(blink_alpha(d(900), slow), 0.5));
        assert_eq!(blink_alpha(d(1100), slow), 0.0);
        assert!(near(blink_alpha(d(1650), slow), 0.5));
        let fast = d(700); // 常亮 ~291.7、渐变 ~116.7、暗 175
        assert_eq!(blink_alpha(d(280), fast), 1.0);
        assert!(near(blink_alpha(d(350), fast), 0.5));
        assert_eq!(blink_alpha(d(500), fast), 0.0);
        // 超出范围的周期被夹住
        assert_eq!(clamp_period(d(10)), MIN_PERIOD);
        assert_eq!(clamp_period(d(60_000)), MAX_PERIOD);
    }

    #[test]
    fn idle_stops_on() {
        let stop = idle_stop(BASE);
        assert_eq!(stop, d(1200 * 25));
        assert_eq!(blink_alpha(stop, BASE), 1.0);
        assert_eq!(blink_alpha(stop + d(800), BASE), 1.0, "停下后不再暗");
        assert_eq!(blink_next(stop, BASE), NextFrame::Idle);
        assert_eq!(blink_next(stop + d(5000), BASE), NextFrame::Idle);
        // 停下前最后一段渐现还要出帧
        assert_eq!(blink_next(stop - d(50), BASE), NextFrame::Vsync);
        assert_eq!(idle_stop(d(700)), d(700 * 25));
    }

    #[test]
    fn next_wakeup() {
        assert_eq!(blink_next(d(0), BASE), NextFrame::After(d(500)));
        assert_eq!(blink_next(d(100), BASE), NextFrame::After(d(400)));
        assert_eq!(blink_next(d(550), BASE), NextFrame::Vsync);
        assert_eq!(blink_next(d(700), BASE), NextFrame::After(d(300)));
        assert_eq!(blink_next(d(900), BASE), NextFrame::After(d(100)));
        assert_eq!(blink_next(d(1050), BASE), NextFrame::Vsync);
        assert_eq!(blink_next(d(1200), BASE), NextFrame::After(d(500)));
        // 慢速周期的平台也按比例变长
        assert_eq!(blink_next(d(0), d(1800)), NextFrame::After(d(750)));
    }

    #[test]
    fn next_frame_earliest() {
        use NextFrame::*;
        assert_eq!(Idle.earliest(Idle), Idle);
        assert_eq!(Idle.earliest(After(d(5))), After(d(5)));
        assert_eq!(After(d(30)).earliest(After(d(5))), After(d(5)));
        assert_eq!(After(d(30)).earliest(Vsync), Vsync);
        assert_eq!(Vsync.earliest(Idle), Vsync);
    }

    #[test]
    fn effects_frame_until_idle() {
        let stop = idle_stop(BASE);
        for fx in [CursorEffect::Rainbow, CursorEffect::Pulse] {
            assert_eq!(effect_next(fx, d(0), BASE), NextFrame::After(FX_FRAME));
            assert_eq!(effect_next(fx, stop - d(10), BASE), NextFrame::After(d(10)));
            assert_eq!(effect_next(fx, stop, BASE), NextFrame::Idle);
        }
        assert_eq!(effect_next(CursorEffect::None, d(0), BASE), NextFrame::Idle);
    }

    #[test]
    fn effect_looks() {
        let white = [1.0, 1.0, 1.0];
        // 光晕默认关：强度 0 时任何特效都不画光晕
        for fx in [
            CursorEffect::None,
            CursorEffect::Rainbow,
            CursorEffect::Pulse,
        ] {
            assert_eq!(effect_look(fx, white, 0.0, d(0), BASE, d(0), 1.0).glow, 0.0);
        }
        let none = effect_look(CursorEffect::None, white, 0.0, d(0), BASE, d(0), 1.0);
        assert_eq!(none.color, white);

        // 光晕跟用户强度成正比，移动时加强
        let still = effect_look(CursorEffect::None, white, 1.0, d(0), BASE, d(0), 0.0);
        let moving = effect_look(CursorEffect::None, white, 1.0, d(0), BASE, d(0), 5.0);
        let half = effect_look(CursorEffect::None, white, 0.5, d(0), BASE, d(0), 0.0);
        assert!(near(still.glow, 0.6));
        assert!(near(moving.glow, 1.0), "移动时加强，上限 1.0");
        assert!(near(half.glow, 0.3));

        // 脉冲：活动时最亮，半个周期最暗，闲置停下后最亮
        let p0 = effect_look(CursorEffect::Pulse, white, 1.0, d(0), BASE, d(0), 0.0);
        let mid = effect_look(CursorEffect::Pulse, white, 1.0, d(600), BASE, d(0), 0.0);
        let idle = effect_look(
            CursorEffect::Pulse,
            white,
            1.0,
            idle_stop(BASE),
            BASE,
            d(0),
            0.0,
        );
        assert!(near(p0.color[0], 1.0));
        assert!(near(mid.color[0], 0.6));
        assert!(near(idle.color[0], 1.0));
        assert!(p0.glow > mid.glow);

        // 彩虹：4 秒一圈，色相跟特效时钟走
        let r0 = effect_look(CursorEffect::Rainbow, white, 0.0, d(0), BASE, d(0), 0.0);
        let r4 = effect_look(CursorEffect::Rainbow, white, 0.0, d(0), BASE, d(4000), 0.0);
        let r2 = effect_look(CursorEffect::Rainbow, white, 0.0, d(0), BASE, d(2000), 0.0);
        assert!(r0.color.iter().zip(r4.color).all(|(a, b)| near(*a, b)));
        assert!(!near(r0.color[0], r2.color[0]));
    }

    #[test]
    fn hsv_primaries() {
        let red = hsv(0.0, 1.0, 1.0);
        let green = hsv(1.0 / 3.0, 1.0, 1.0);
        let blue = hsv(2.0 / 3.0, 1.0, 1.0);
        assert!(near(red[0], 1.0) && near(red[1], 0.0) && near(red[2], 0.0));
        assert!(near(green[1], 1.0) && near(green[0], 0.0));
        assert!(near(blue[2], 1.0) && near(blue[1], 0.0));
    }

    #[test]
    fn trail_maps_to_omega() {
        let base = SpringParams::default();
        let none = spring_for_trail(base, 0.0);
        assert_eq!(
            none.trailing_omega, none.leading_omega,
            "没有拖尾时四角同频"
        );
        let def = spring_for_trail(base, 0.6);
        assert!(
            (def.trailing_omega - 22.0).abs() < 0.5,
            "0.6 约等于原来的 22"
        );
        let full = spring_for_trail(base, 1.0);
        assert!(near(full.trailing_omega, base.leading_omega * 0.2));
        // 越界、NaN 夹回
        assert_eq!(spring_for_trail(base, 3.0), full);
        assert_eq!(spring_for_trail(base, f32::NAN), none);
        assert_eq!(def.leading_omega, base.leading_omega);
        assert_eq!(def.damping, base.damping);
    }

    #[test]
    fn no_trail_moves_rigidly() {
        use crate::cursor::{CursorSpring, Rect};
        let mut s = CursorSpring::new(spring_for_trail(SpringParams::default(), 0.0));
        let r = |x: f32| Rect {
            x,
            y: 0.0,
            w: 10.0,
            h: 20.0,
        };
        s.set_target(r(0.0), 20.0);
        s.set_target(r(30.0), 20.0);
        for _ in 0..6 {
            s.step(1.0 / 120.0);
            let c = s.corners();
            assert!((c[1].x - c[0].x - 10.0).abs() < 1e-3, "不该被拉长");
        }
    }
}
