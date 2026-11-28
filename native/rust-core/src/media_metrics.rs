//! Classical CV media metrics: 64-bit dHash perceptual hashing + Laplacian variance blur score.

/// Computes a 64-bit difference hash (`dHash`) from an 8-bit grayscale 9x8 image (72 bytes).
pub fn dhash64_from_9x8(gray_9x8: &[u8]) -> u64 {
    assert!(gray_9x8.len() >= 72);
    let mut hash = 0u64;
    let mut bit = 0u32;
    for y in 0..8 {
        let row = y * 9;
        for x in 0..8 {
            if gray_9x8[row + x] > gray_9x8[row + x + 1] {
                hash |= 1u64 << bit;
            }
            bit += 1;
        }
    }
    hash
}

#[inline]
pub fn hamming64(a: u64, b: u64) -> u32 {
    (a ^ b).count_ones()
}

/// Groups items into burst stacks when timestamp delta <= `max_delta_ms` AND `hamming(hash) <= max_hamming`.
pub fn group_bursts(items: &[(i64, u64, i64)], max_delta_ms: i64, max_hamming: u32) -> Vec<Vec<i64>> {
    let mut sorted = items.to_vec();
    sorted.sort_by_key(|&(_, _, ts)| ts);

    let mut groups: Vec<Vec<(i64, u64, i64)>> = Vec::new();
    for item in sorted {
        let mut placed = false;
        if let Some(last_group) = groups.last_mut() {
            let anchor = last_group[0];
            if (item.2 - anchor.2).abs() <= max_delta_ms && hamming64(item.1, anchor.1) <= max_hamming {
                last_group.push(item);
                placed = true;
            }
        }
        if !placed {
            groups.push(vec![item]);
        }
    }

    groups
        .into_iter()
        .filter(|g| g.len() > 1)
        .map(|g| g.into_iter().map(|x| x.0).collect())
        .collect()
}

/// Computes discrete 4-neighbor Laplacian variance over an 8-bit grayscale image.
/// Higher score = sharper edges; near 0 = blurry / flat.
pub fn laplacian_variance(gray: &[u8], width: usize, height: usize) -> f64 {
    if width < 3 || height < 3 || gray.len() < width * height {
        return 0.0;
    }
    let count = ((width - 2) * (height - 2)) as f64;
    let mut sum = 0.0f64;
    let mut sum_sq = 0.0f64;

    for y in 1..(height - 1) {
        let row = y * width;
        for x in 1..(width - 1) {
            let center = gray[row + x] as f64;
            let lap = gray[row - width + x] as f64
                + gray[row + width + x] as f64
                + gray[row + x - 1] as f64
                + gray[row + x + 1] as f64
                - 4.0 * center;
            sum += lap;
            sum_sq += lap * lap;
        }
    }
    let mean = sum / count;
    (sum_sq / count) - (mean * mean)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sharp_checkerboard_has_higher_laplacian_than_flat_blur() {
        let flat = vec![128u8; 32 * 32];
        let mut sharp = vec![0u8; 32 * 32];
        for y in 0..32 {
            for x in 0..32 {
                sharp[y * 32 + x] = if (x + y) % 2 == 0 { 240 } else { 15 };
            }
        }
        assert!(laplacian_variance(&flat, 32, 32) < 1e-6);
        assert!(laplacian_variance(&sharp, 32, 32) > 50_000.0);
    }

    #[test]
    fn burst_grouping_clusters_near_identical_shots() {
        let h1 = dhash64_from_9x8(&(0..72u8).map(|v| v * 3).collect::<Vec<_>>());
        let h2 = h1 ^ 0b11; // 2 bits apart
        let h3 = !h1; // 64 bits apart
        let stacks = group_bursts(&[(1, h1, 1000), (2, h2, 1800), (3, h3, 2100)], 3000, 6);
        assert_eq!(stacks, vec![vec![1, 2]]);
    }
}
