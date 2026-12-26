//! 光标的四顶点弹簧动画（纯数学，有测试）。
//!
//! 光标是一个四边形，四个角各自用欠阻尼弹簧追自己的目标角。目标变了以后按移动方向给角分配刚度：
//! 朝移动方向的两个角（前导角）刚度高、先冲出去，背后的两个角（拖尾角）刚度低、后跟上，
//! 中途光标被拉成梯形，到位时略微过冲再回弹。跳得太远（比如清屏、全屏滚动）时先瞬移一段，只留最后一小段做动画。

use glam::Vec2;

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Rect {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
}

impl Rect {
    /// 左上、右上、右下、左下（屏幕坐标，y 向下）
    pub fn corners(&self) -> [Vec2; 4] {
        [
            Vec2::new(self.x, self.y),
            Vec2::new(self.x + self.w, self.y),
            Vec2::new(self.x + self.w, self.y + self.h),
            Vec2::new(self.x, self.y + self.h),
        ]
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SpringParams {
    /// 前导角的固有角频率（rad/s），越大越快
    pub leading_omega: f32,
    /// 拖尾角的固有角频率
    pub trailing_omega: f32,
    /// 阻尼比：小于 1 会过冲回弹，1 刚好不过冲
    pub damping: f32,
    /// 超过这么多个格子高的跳转先瞬移，只留这么长做动画
    pub teleport_cells: f32,
}

impl Default for SpringParams {
    fn default() -> Self {
        Self {
            leading_omega: 42.0,
            trailing_omega: 22.0,
            damping: 0.7,
            teleport_cells: 3.5,
        }
    }
}

#[derive(Debug, Clone)]
pub struct CursorSpring {
    pub params: SpringParams,
    pos: [Vec2; 4],
    vel: [Vec2; 4],
    target: [Vec2; 4],
    omega: [f32; 4],
    placed: bool,
}

/// 位移和速度都小于这些值时认为停下
const REST_DIST: f32 = 0.01;
const REST_SPEED: f32 = 0.5;
/// 积分的最大步长（秒）：帧间隔再长也分成小步算，免得发散
const MAX_STEP: f32 = 1.0 / 480.0;

impl CursorSpring {
    pub fn new(params: SpringParams) -> Self {
        Self {
            params,
            pos: [Vec2::ZERO; 4],
            vel: [Vec2::ZERO; 4],
            target: [Vec2::ZERO; 4],
            omega: [params.leading_omega; 4],
            placed: false,
        }
    }

    /// 设新的目标。`cell_h` 用来算瞬移阈值。第一次设目标直接到位。
    pub fn set_target(&mut self, rect: Rect, cell_h: f32) {
        let target = rect.corners();
        if !self.placed {
            self.pos = target;
            self.target = target;
            self.vel = [Vec2::ZERO; 4];
            self.placed = true;
            return;
        }
        if target == self.target {
            return;
        }
        let center = |c: &[Vec2; 4]| (c[0] + c[1] + c[2] + c[3]) * 0.25;
        let delta = center(&target) - center(&self.pos);

        // 太远先瞬移：四个角一起平移，只留 teleport_cells 个格子高的距离
        let limit = self.params.teleport_cells * cell_h;
        let dist = delta.length();
        if dist > limit && limit > 0.0 {
            let shift = delta * (1.0 - limit / dist);
            for p in &mut self.pos {
                *p += shift;
            }
        }

        // 按移动方向排前导 / 拖尾：角相对目标中心的位置投影到移动方向上，靠前的两个是前导角
        let dir = delta.normalize_or_zero();
        let tc = center(&target);
        if dir == Vec2::ZERO {
            self.omega = [self.params.leading_omega; 4];
        } else {
            let mut order = [0usize, 1, 2, 3];
            order.sort_by(|&a, &b| {
                let pa = (target[a] - tc).dot(dir);
                let pb = (target[b] - tc).dot(dir);
                pb.total_cmp(&pa)
            });
            for (rank, &i) in order.iter().enumerate() {
                self.omega[i] = if rank < 2 {
                    self.params.leading_omega
                } else {
                    self.params.trailing_omega
                };
            }
        }
        self.target = target;
    }

    /// 整个画面挪了：位置和目标一起平移，不算光标移动
    pub fn translate(&mut self, d: Vec2) {
        for p in self.pos.iter_mut().chain(&mut self.target) {
            *p += d;
        }
    }

    /// 直接到位（不动画），比如关掉动画或程序隐藏光标后再出现
    pub fn snap(&mut self) {
        self.pos = self.target;
        self.vel = [Vec2::ZERO; 4];
    }

    /// 推进 `dt` 秒，返回是否还在动
    pub fn step(&mut self, dt: f32) -> bool {
        if !self.is_moving() {
            return false;
        }
        let steps = (dt / MAX_STEP).ceil().max(1.0) as u32;
        let h = dt / steps as f32;
        let zeta = self.params.damping;
        for _ in 0..steps {
            for i in 0..4 {
                let w = self.omega[i];
                let a = -w * w * (self.pos[i] - self.target[i]) - 2.0 * zeta * w * self.vel[i];
                self.vel[i] += a * h;
                self.pos[i] += self.vel[i] * h;
            }
        }
        if !self.is_moving() {
            self.snap();
            return false;
        }
        true
    }

    pub fn is_moving(&self) -> bool {
        (0..4).any(|i| {
            self.pos[i].distance(self.target[i]) > REST_DIST || self.vel[i].length() > REST_SPEED
        })
    }

    /// 当前四个角：左上、右上、右下、左下
    pub fn corners(&self) -> [Vec2; 4] {
        self.pos
    }

    /// 四个角的平均速度（像素/秒），以后画拖尾、发光用
    pub fn speed(&self) -> f32 {
        self.vel.iter().map(|v| v.length()).sum::<f32>() / 4.0
    }
}

/// 光标圆角：半径取格宽的这个比例（块光标的角明显是圆的，竖线、下划线的半径受短边限制，变成两头圆的细条）
pub const CORNER_RATIO: f32 = 0.25;

/// 圆角四边形 = 把四边形每条边往里收 `radius`，再整体往外扩 `radius`（着色器里 SDF 减半径）。
/// 返回往里收好的四个角和实际用的半径：半径不超过最短边的一半（略小一点，免得收成零面积），
/// 所以细长的竖线、下划线自动变成两头圆。角的顺序同 [Rect::corners]（左上、右上、右下、左下，y 向下）。
pub fn rounded_inset(corners: [Vec2; 4], radius: f32) -> ([Vec2; 4], f32) {
    let min_edge = (0..4)
        .map(|i| (corners[(i + 1) % 4] - corners[i]).length())
        .fold(f32::MAX, f32::min);
    let r = radius.min(min_edge * 0.49).max(0.0);
    if r <= 0.0 {
        return (corners, 0.0);
    }
    // 朝外的法线：这个顺序下边 e 的外法线是 (e.y, -e.x)，和着色器一致
    let normal = |a: Vec2, b: Vec2| {
        let e = b - a;
        let len = e.length();
        if len < 1e-6 {
            Vec2::ZERO
        } else {
            Vec2::new(e.y, -e.x) / len
        }
    };
    let mut out = corners;
    for i in 0..4 {
        let prev = corners[(i + 3) % 4];
        let c = corners[i];
        let next = corners[(i + 1) % 4];
        let n0 = normal(prev, c);
        let n1 = normal(c, next);
        // 解 dot(x, n0) = -r、dot(x, n1) = -r：两条边各往里平移 r 后的交点
        let det = n0.x * n1.y - n0.y * n1.x;
        let x = if det.abs() < 1e-3 {
            -r * if n1 == Vec2::ZERO { n0 } else { n1 }
        } else {
            Vec2::new(-r * (n1.y - n0.y) / det, -r * (n0.x - n1.x) / det)
        };
        out[i] = c + x;
    }
    (out, r)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rounded_inset_rect_corners_move_in_by_radius() {
        let r = Rect { x: 10.0, y: 20.0, w: 30.0, h: 60.0 };
        let (c, used) = rounded_inset(r.corners(), 6.0);
        assert_eq!(used, 6.0);
        let close = |a: Vec2, b: Vec2| (a - b).length() < 1e-4;
        assert!(close(c[0], Vec2::new(16.0, 26.0)));
        assert!(close(c[1], Vec2::new(34.0, 26.0)));
        assert!(close(c[2], Vec2::new(34.0, 74.0)));
        assert!(close(c[3], Vec2::new(16.0, 74.0)));
    }

    #[test]
    fn rounded_inset_thin_bar_becomes_pill() {
        // 4px 宽的竖线：半径被限制在不到 2px，收完还有一点宽度（不翻转）
        let r = Rect { x: 0.0, y: 0.0, w: 4.0, h: 60.0 };
        let (c, used) = rounded_inset(r.corners(), 8.0);
        assert!(used < 2.0 && used > 1.9);
        assert!(c[1].x > c[0].x);
        assert!(c[3].y > c[0].y);
    }

    #[test]
    fn rounded_inset_zero_radius_is_identity() {
        let r = Rect { x: 1.0, y: 2.0, w: 3.0, h: 4.0 };
        assert_eq!(rounded_inset(r.corners(), 0.0), (r.corners(), 0.0));
    }

    #[test]
    fn rounded_inset_handles_stretched_trail() {
        // 拖尾时的梯形：每个角都往形状里面收
        let q = [
            Vec2::new(0.0, 0.0),
            Vec2::new(80.0, 10.0),
            Vec2::new(80.0, 70.0),
            Vec2::new(0.0, 60.0),
        ];
        let (c, used) = rounded_inset(q, 6.0);
        assert_eq!(used, 6.0);
        let center = q.iter().fold(Vec2::ZERO, |a, &b| a + b) / 4.0;
        for i in 0..4 {
            assert!((c[i] - center).length() < (q[i] - center).length());
        }
    }

    const CELL: Rect = Rect {
        x: 0.0,
        y: 0.0,
        w: 10.0,
        h: 20.0,
    };

    fn at(col: f32, row: f32) -> Rect {
        Rect {
            x: col * 10.0,
            y: row * 20.0,
            ..CELL
        }
    }

    fn run(s: &mut CursorSpring, secs: f32) {
        let mut t = 0.0;
        while t < secs {
            s.step(1.0 / 120.0);
            t += 1.0 / 120.0;
        }
    }

    #[test]
    fn first_target_snaps() {
        let mut s = CursorSpring::new(SpringParams::default());
        s.set_target(at(3.0, 2.0), 20.0);
        assert_eq!(s.corners(), at(3.0, 2.0).corners());
        assert!(!s.is_moving());
    }

    #[test]
    fn panning_the_view_is_not_a_move() {
        let mut s = CursorSpring::new(SpringParams::default());
        s.set_target(at(3.0, 2.0), 20.0);
        let d = Vec2::new(-15.0, 40.0);
        s.translate(d);
        s.set_target(
            Rect {
                x: 15.0,
                y: 80.0,
                ..CELL
            },
            20.0,
        );
        assert!(!s.is_moving());
        assert_eq!(s.corners()[0], Vec2::new(15.0, 80.0));
    }

    #[test]
    fn converges_and_stops() {
        let mut s = CursorSpring::new(SpringParams::default());
        s.set_target(at(0.0, 0.0), 20.0);
        s.set_target(at(5.0, 0.0), 20.0);
        assert!(s.step(1.0 / 120.0));
        run(&mut s, 2.0);
        assert!(!s.is_moving());
        assert_eq!(s.corners(), at(5.0, 0.0).corners());
        assert!(!s.step(1.0 / 120.0));
    }

    #[test]
    fn leading_corners_move_first_and_stretch() {
        let mut s = CursorSpring::new(SpringParams::default());
        s.set_target(at(0.0, 0.0), 20.0);
        s.set_target(at(3.0, 0.0), 20.0); // 往右：右边两个角是前导角
        run(&mut s, 0.05);
        let c = s.corners();
        let right = c[1].x - 30.0 - 10.0; // 右上角离目标还差多少（负数）
        let left = c[0].x - 30.0; // 左上角离目标还差多少
        assert!(
            right > left,
            "前导角应该更接近目标：right={right} left={left}"
        );
        assert!(c[1].x - c[0].x > 10.0, "中途应被拉长");
    }

    #[test]
    fn underdamped_overshoots_a_little() {
        let mut s = CursorSpring::new(SpringParams::default());
        s.set_target(at(0.0, 0.0), 20.0);
        s.set_target(at(2.0, 0.0), 20.0);
        let mut max_x = 0.0f32;
        for _ in 0..240 {
            s.step(1.0 / 120.0);
            max_x = max_x.max(s.corners()[1].x);
        }
        let target = 30.0;
        assert!(max_x > target, "阻尼比 < 1 应该过冲");
        assert!(max_x < target + 3.0, "过冲不应超过 3 像素：{max_x}");
    }

    #[test]
    fn long_jump_teleports_most_of_the_way() {
        let mut s = CursorSpring::new(SpringParams::default());
        s.set_target(at(0.0, 0.0), 20.0);
        s.set_target(at(0.0, 30.0), 20.0); // 往下 600 像素
        let c = s.corners();
        let remaining = 600.0 - c[0].y;
        assert!(
            (remaining - 3.5 * 20.0).abs() < 0.01,
            "只留 3.5 行做动画：{remaining}"
        );
    }

    #[test]
    fn large_dt_is_stable() {
        let mut s = CursorSpring::new(SpringParams::default());
        s.set_target(at(0.0, 0.0), 20.0);
        s.set_target(at(4.0, 1.0), 20.0);
        s.step(0.5); // 卡了半秒
        for p in s.corners() {
            assert!(p.is_finite());
        }
        run(&mut s, 2.0);
        assert!(!s.is_moving());
    }

    #[test]
    fn shape_change_in_place_animates_all_corners_fast() {
        let mut s = CursorSpring::new(SpringParams::default());
        s.set_target(at(1.0, 1.0), 20.0);
        s.set_target(
            Rect {
                w: 2.0,
                ..at(1.0, 1.0)
            },
            20.0,
        ); // 块 → 竖线，中心几乎不动
        run(&mut s, 1.0);
        assert!(!s.is_moving());
    }
}
