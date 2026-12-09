//! 字形光栅化交给 Kotlin 的 `dev.antty.engine.GlyphRasterizer`（Android Paint：系统字体回退链、CJK、彩色 emoji、导入的字体）。
//! 只在渲染线程上用：渲染线程是 Kotlin 的 HandlerThread，调进来时已经挂在 JVM 上。
//!
//! Kotlin 端的约定：
//! - `metrics(): IntArray` → [宽, 高, 基线, 下划线顶, 线宽]
//! - `rasterize(text: String, bold: Boolean, italic: Boolean, cells: Int): ByteArray?`
//!   → 前 16 字节是小端 [宽, 高, left, top]，后面是预乘 RGBA；空白字形返回 null

use antty_render::{CellMetrics, FontStyle, GlyphPixels, RasterGlyph, Rasterizer};
use jni_sys::{jmethodID, jobject, jvalue};

use crate::jni_util::{self, GlobalRef};

pub struct JniRasterizer {
    obj: GlobalRef,
    rasterize: jmethodID,
    metrics: CellMetrics,
}

impl JniRasterizer {
    /// # Safety
    /// 在挂在 JVM 上的线程调用，obj 是 GlyphRasterizer
    pub unsafe fn new(obj: jobject) -> Option<Self> {
        let env = jni_util::current_env()?;
        unsafe {
            let metrics_id = jni_util::method(env, obj, "metrics", "()[I")?;
            let rasterize = jni_util::method(env, obj, "rasterize", "(Ljava/lang/String;ZZI)[B")?;
            let arr = jni_util::call_object(env, obj, metrics_id, &[]);
            if arr.is_null() {
                return None;
            }
            let mut m = [0i32; 5];
            ((**env).v1_1.GetIntArrayRegion)(env, arr, 0, 5, m.as_mut_ptr());
            jni_util::delete_local(env, arr);
            if jni_util::clear_exception(env) {
                return None;
            }
            let metrics = CellMetrics {
                width: m[0].max(1) as u32,
                height: m[1].max(1) as u32,
                baseline: m[2].max(0) as u32,
                underline_top: m[3].max(0) as u32,
                stroke: m[4].max(1) as u32,
            };
            Some(Self {
                obj: GlobalRef::new(env, obj),
                rasterize,
                metrics,
            })
        }
    }
}

impl Rasterizer for JniRasterizer {
    fn metrics(&self) -> CellMetrics {
        self.metrics
    }

    fn rasterize(&mut self, text: &str, style: FontStyle, cells: u8) -> Option<RasterGlyph> {
        let env = jni_util::current_env()?;
        // SAFETY: 渲染线程挂在 JVM 上；参数和签名 (String, boolean, boolean, int) 对得上；局部引用都删掉
        unsafe {
            let s = jni_util::to_jstring(env, text);
            let args = [
                jvalue { l: s },
                jvalue { z: style.bold },
                jvalue { z: style.italic },
                jvalue { i: cells as i32 },
            ];
            let arr = jni_util::call_object(env, self.obj.get(), self.rasterize, &args);
            jni_util::delete_local(env, s);
            if arr.is_null() {
                return None;
            }
            let bytes = jni_util::from_byte_array(env, arr);
            jni_util::delete_local(env, arr);
            decode(&bytes)
        }
    }
}

/// 解开 Kotlin 给的字节：16 字节头 + 预乘 RGBA。白字的灰度字形（每个像素 r=g=b=a）存成灰度，其余当彩色。
fn decode(bytes: &[u8]) -> Option<RasterGlyph> {
    let int = |i: usize| -> Option<i32> {
        Some(i32::from_le_bytes(
            bytes.get(i * 4..i * 4 + 4)?.try_into().ok()?,
        ))
    };
    let (w, h, left, top) = (int(0)?, int(1)?, int(2)?, int(3)?);
    if w < 0 || h < 0 {
        return None;
    }
    let (w, h) = (w as u32, h as u32);
    let rgba = bytes.get(16..)?;
    if w == 0 || h == 0 || rgba.len() != (w * h * 4) as usize {
        return None;
    }
    let gray = rgba
        .as_chunks::<4>()
        .0
        .iter()
        .all(|p| p[0] == p[3] && p[1] == p[3] && p[2] == p[3]);
    let pixels = if gray {
        GlyphPixels::Alpha(rgba.as_chunks::<4>().0.iter().map(|p| p[3]).collect())
    } else {
        GlyphPixels::Rgba(rgba.to_vec())
    };
    Some(RasterGlyph {
        width: w,
        height: h,
        left,
        top,
        pixels,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn header(w: i32, h: i32, l: i32, t: i32) -> Vec<u8> {
        [w, h, l, t].iter().flat_map(|v| v.to_le_bytes()).collect()
    }

    #[test]
    fn gray_glyph_becomes_alpha() {
        let mut b = header(2, 1, -1, 7);
        b.extend_from_slice(&[10, 10, 10, 10, 255, 255, 255, 255]);
        let g = decode(&b).unwrap();
        assert_eq!((g.width, g.height, g.left, g.top), (2, 1, -1, 7));
        assert!(matches!(g.pixels, GlyphPixels::Alpha(ref a) if a == &vec![10, 255]));
    }

    #[test]
    fn colored_glyph_stays_rgba() {
        let mut b = header(1, 1, 0, 0);
        b.extend_from_slice(&[200, 50, 0, 255]);
        assert!(matches!(decode(&b).unwrap().pixels, GlyphPixels::Rgba(_)));
    }

    #[test]
    fn malformed_is_rejected() {
        let mut b = header(2, 2, 0, 0);
        b.extend_from_slice(&[0; 4]);
        assert!(decode(&b).is_none());
        assert!(decode(&[1, 2, 3]).is_none());
    }
}
