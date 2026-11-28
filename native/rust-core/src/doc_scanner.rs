//! Native Document Scanner algorithms: 4-point planar homography,
//! bilinear perspective dewarp, and integral-image Sauvola shadow removal.

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Point2D {
    pub x: f64,
    pub y: f64,
}

/// Computes the 3x3 planar homography matrix H mapping `dst` -> `src`
/// (inverse mapping for artifact-free bilinear destination sampling).
/// Returns row-major `[h00, h01, h02, h10, h11, h12, h20, h21, 1.0]`.
pub fn compute_homography(src: [Point2D; 4], dst: [Point2D; 4]) -> Option<[f64; 9]> {
    // Solve A * h = b where (x, y) = dst[i] and (u, v) = src[i]:
    // u = (h0*x + h1*y + h2) / (h6*x + h7*y + 1)
    // v = (h3*x + h4*y + h5) / (h6*x + h7*y + 1)
    let mut a = [[0.0f64; 9]; 8];
    for i in 0..4 {
        let x = dst[i].x;
        let y = dst[i].y;
        let u = src[i].x;
        let v = src[i].y;

        let r0 = i * 2;
        a[r0] = [x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u];
        let r1 = r0 + 1;
        a[r1] = [0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v];
    }

    // Gaussian elimination with partial pivoting
    for col in 0..8 {
        let mut pivot_row = col;
        let mut max_val = a[col][col].abs();
        for row in (col + 1)..8 {
            let val = a[row][col].abs();
            if val > max_val {
                max_val = val;
                pivot_row = row;
            }
        }
        if max_val < 1e-12 {
            return None;
        }
        if pivot_row != col {
            a.swap(col, pivot_row);
        }
        let diag = a[col][col];
        for c in col..9 {
            a[col][c] /= diag;
        }
        for row in 0..8 {
            if row == col {
                continue;
            }
            let factor = a[row][col];
            if factor.abs() < 1e-15 {
                continue;
            }
            for c in col..9 {
                a[row][c] -= factor * a[col][c];
            }
        }
    }

    Some([
        a[0][8], a[1][8], a[2][8],
        a[3][8], a[4][8], a[5][8],
        a[6][8], a[7][8], 1.0,
    ])
}

#[inline]
pub fn project_point(h: &[f64; 9], x: f64, y: f64) -> Option<Point2D> {
    let denom = h[6] * x + h[7] * y + h[8];
    if denom.abs() < 1e-12 {
        return None;
    }
    Some(Point2D {
        x: (h[0] * x + h[1] * y + h[2]) / denom,
        y: (h[3] * x + h[4] * y + h[5]) / denom,
    })
}

/// Perspective-warps an 8-bit grayscale source image inside `quad` (TL, TR, BR, BL)
/// into a `dst_w x dst_h` top-down grayscale image via bilinear interpolation.
pub fn warp_perspective_gray(
    src: &[u8],
    src_w: usize,
    src_h: usize,
    quad: [Point2D; 4],
    dst_w: usize,
    dst_h: usize,
) -> Vec<u8> {
    if src_w == 0 || src_h == 0 || dst_w == 0 || dst_h == 0 || src.len() < src_w * src_h {
        return Vec::new();
    }
    let dst_corners = [
        Point2D { x: 0.0, y: 0.0 },
        Point2D { x: (dst_w - 1) as f64, y: 0.0 },
        Point2D { x: (dst_w - 1) as f64, y: (dst_h - 1) as f64 },
        Point2D { x: 0.0, y: (dst_h - 1) as f64 },
    ];
    let Some(h) = compute_homography(quad, dst_corners) else {
        return Vec::new();
    };

    let mut out = vec![255u8; dst_w * dst_h];
    for dy in 0..dst_h {
        for dx in 0..dst_w {
            if let Some(p) = project_point(&h, dx as f64, dy as f64) {
                if p.x >= 0.0 && p.y >= 0.0 && p.x <= (src_w - 1) as f64 && p.y <= (src_h - 1) as f64 {
                    let x0 = p.x.floor() as usize;
                    let y0 = p.y.floor() as usize;
                    let x1 = (x0 + 1).min(src_w - 1);
                    let y1 = (y0 + 1).min(src_h - 1);
                    let fx = p.x - x0 as f64;
                    let fy = p.y - y0 as f64;

                    let v00 = src[y0 * src_w + x0] as f64;
                    let v10 = src[y0 * src_w + x1] as f64;
                    let v01 = src[y1 * src_w + x0] as f64;
                    let v11 = src[y1 * src_w + x1] as f64;

                    let top = v00 + fx * (v10 - v00);
                    let bot = v01 + fx * (v11 - v01);
                    let val = (top + fy * (bot - top)).round().clamp(0.0, 255.0) as u8;
                    out[dy * dst_w + dx] = val;
                }
            }
        }
    }
    out
}

/// O(W*H) integral-image Sauvola adaptive thresholding for shadow-free receipt/doc scans.
pub fn adaptive_shadow_clean(gray: &[u8], w: usize, h: usize, radius: usize, k: f32) -> Vec<u8> {
    if w == 0 || h == 0 || gray.len() < w * h {
        return Vec::new();
    }
    let stride = w + 1;
    let mut sum = vec![0u64; (w + 1) * (h + 1)];
    let mut sum_sq = vec![0u64; (w + 1) * (h + 1)];

    for y in 0..h {
        let mut row_s = 0u64;
        let mut row_sq = 0u64;
        for x in 0..w {
            let v = gray[y * w + x] as u64;
            row_s += v;
            row_sq += v * v;
            let idx = (y + 1) * stride + (x + 1);
            sum[idx] = sum[y * stride + (x + 1)] + row_s;
            sum_sq[idx] = sum_sq[y * stride + (x + 1)] + row_sq;
        }
    }

    let mut out = vec![255u8; w * h];
    for y in 0..h {
        let y0 = y.saturating_sub(radius);
        let y1 = (y + radius).min(h - 1);
        for x in 0..w {
            let x0 = x.saturating_sub(radius);
            let x1 = (x + radius).min(w - 1);
            let area = ((x1 - x0 + 1) * (y1 - y0 + 1)) as f64;

            let br = (y1 + 1) * stride + (x1 + 1);
            let bl = (y1 + 1) * stride + x0;
            let tr = y0 * stride + (x1 + 1);
            let tl = y0 * stride + x0;

            let s = (sum[br] + sum[tl] - sum[bl] - sum[tr]) as f64;
            let sq = (sum_sq[br] + sum_sq[tl] - sum_sq[bl] - sum_sq[tr]) as f64;
            let mean = s / area;
            let var = ((sq / area) - mean * mean).max(0.0);
            let std_dev = var.sqrt();
            let thresh = mean * (1.0 + (k as f64) * ((std_dev / 128.0) - 1.0));

            out[y * w + x] = if (gray[y * w + x] as f64) < thresh { 0 } else { 255 };
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn homography_maps_corners_within_subpixel_tolerance() {
        let quad = [
            Point2D { x: 14.0, y: 18.0 },
            Point2D { x: 186.0, y: 26.0 },
            Point2D { x: 194.0, y: 174.0 },
            Point2D { x: 8.0, y: 162.0 },
        ];
        let dst = [
            Point2D { x: 0.0, y: 0.0 },
            Point2D { x: 99.0, y: 0.0 },
            Point2D { x: 99.0, y: 79.0 },
            Point2D { x: 0.0, y: 79.0 },
        ];
        let h = compute_homography(quad, dst).expect("valid homography");
        for i in 0..4 {
            let p = project_point(&h, dst[i].x, dst[i].y).unwrap();
            assert!((p.x - quad[i].x).abs() < 1e-4);
            assert!((p.y - quad[i].y).abs() < 1e-4);
        }
    }

    #[test]
    fn perspective_warp_and_shadow_clean_preserve_dark_text_on_shaded_background() {
        let w = 64usize;
        let h = 64usize;
        let mut img = vec![0u8; w * h];
        for y in 0..h {
            for x in 0..w {
                // Smooth shadow gradient from 110 (left) to 230 (right), dark ink stripe in middle
                let bg = 110 + ((x * 120) / w) as u8;
                img[y * w + x] = if (26..=36).contains(&x) && (16..=48).contains(&y) { 30 } else { bg };
            }
        }
        let warped = warp_perspective_gray(
            &img,
            w,
            h,
            [
                Point2D { x: 0.0, y: 0.0 },
                Point2D { x: 63.0, y: 0.0 },
                Point2D { x: 63.0, y: 63.0 },
                Point2D { x: 0.0, y: 63.0 },
            ],
            64,
            64,
        );
        let cleaned = adaptive_shadow_clean(&warped, 64, 64, 8, 0.25);
        assert_eq!(cleaned[32 * 64 + 31], 0);
        assert_eq!(cleaned[32 * 64 + 5], 255);
        assert_eq!(cleaned[32 * 64 + 58], 255);
    }
}
