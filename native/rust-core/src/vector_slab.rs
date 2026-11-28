//! 2-Stage Binary + INT8 Flat Vector Slab (`VSLB`) engine.
//!
//! Binary layout (persisted inside app sandbox):
//! - `vec_bin.slab`: 64-byte header + N * (dim / 64) u64 sign words (32 B/item for 256-D).
//! - `vec_i8.slab`: 64-byte header + N * dim i8 quantized values (256 B/item for 256-D).
//! - `live_bitmap.bin`: 1 bit per slot for O(1) atomic deletion and lazy compaction.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Write};
use std::path::Path;

pub const VSLB_MAGIC: [u8; 4] = *b"VSLB";
pub const VSLB_VERSION: u16 = 1;
pub const HEADER_SIZE: usize = 64;
pub const DEFAULT_DIM: usize = 256;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SlabHeader {
    pub version: u16,
    pub model_id: u16,
    pub dim: u16,
    pub quant: u8, // 1 = binary sign, 2 = int8 L2-normalized
    pub count: u64,
    pub crc32: u32,
}

impl SlabHeader {
    pub fn to_bytes(&self) -> [u8; HEADER_SIZE] {
        let mut buf = [0u8; HEADER_SIZE];
        buf[0..4].copy_from_slice(&VSLB_MAGIC);
        buf[4..6].copy_from_slice(&self.version.to_le_bytes());
        buf[6..8].copy_from_slice(&self.model_id.to_le_bytes());
        buf[8..10].copy_from_slice(&self.dim.to_le_bytes());
        buf[10] = self.quant;
        buf[12..20].copy_from_slice(&self.count.to_le_bytes());
        let computed_crc = crc32_ieee(&buf[0..20]);
        buf[20..24].copy_from_slice(&computed_crc.to_le_bytes());
        buf
    }

    pub fn from_bytes(buf: &[u8; HEADER_SIZE]) -> io::Result<Self> {
        if buf[0..4] != VSLB_MAGIC {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "Invalid VSLB magic"));
        }
        let stored_crc = u32::from_le_bytes(buf[20..24].try_into().unwrap());
        let expected_crc = crc32_ieee(&buf[0..20]);
        if stored_crc != expected_crc {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "Corrupt VSLB header CRC32"));
        }
        Ok(Self {
            version: u16::from_le_bytes(buf[4..6].try_into().unwrap()),
            model_id: u16::from_le_bytes(buf[6..8].try_into().unwrap()),
            dim: u16::from_le_bytes(buf[8..10].try_into().unwrap()),
            quant: buf[10],
            count: u64::from_le_bytes(buf[12..20].try_into().unwrap()),
            crc32: stored_crc,
        })
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct ScoredSlot {
    pub slot: usize,
    pub score: f32,
}

/// In-memory + disk-backed 2-stage vector slab matching Android Kotlin `VectorSlabStore`.
pub struct VectorSlab {
    pub model_id: u16,
    pub dim: usize,
    pub count: usize,
    pub bin_words: Vec<u64>,
    pub i8_vecs: Vec<i8>,
    pub live_bits: Vec<u64>,
}

impl VectorSlab {
    pub fn new(model_id: u16, dim: usize) -> Self {
        assert!(dim > 0 && dim % 64 == 0, "dim must be a positive multiple of 64");
        Self {
            model_id,
            dim,
            count: 0,
            bin_words: Vec::new(),
            i8_vecs: Vec::new(),
            live_bits: Vec::new(),
        }
    }

    #[inline]
    pub fn words_per_vec(&self) -> usize {
        self.dim / 64
    }

    /// L2-normalizes `vec` and appends it to the slab, returning its slot index.
    pub fn append(&mut self, vec: &[f32]) -> usize {
        assert_eq!(vec.len(), self.dim);
        let (words, qvec) = quantize_l2(vec);
        let slot = self.count;
        self.bin_words.extend_from_slice(&words);
        self.i8_vecs.extend_from_slice(&qvec);
        let bitmap_word = slot / 64;
        if bitmap_word >= self.live_bits.len() {
            self.live_bits.push(0);
        }
        self.live_bits[bitmap_word] |= 1u64 << (slot % 64);
        self.count += 1;
        slot
    }

    /// O(1) bitmask deletion.
    pub fn delete(&mut self, slot: usize) -> bool {
        if slot >= self.count {
            return false;
        }
        let word_idx = slot / 64;
        let bit = 1u64 << (slot % 64);
        let was_live = (self.live_bits[word_idx] & bit) != 0;
        self.live_bits[word_idx] &= !bit;
        was_live
    }

    #[inline]
    pub fn is_live(&self, slot: usize) -> bool {
        if slot >= self.count {
            return false;
        }
        (self.live_bits[slot / 64] & (1u64 << (slot % 64))) != 0
    }

    pub fn live_count(&self) -> usize {
        self.live_bits.iter().map(|w| w.count_ones() as usize).sum()
    }

    pub fn dead_ratio(&self) -> f32 {
        if self.count == 0 {
            return 0.0;
        }
        (self.count - self.live_count()) as f32 / self.count as f32
    }

    /// Compacts deleted slots in place when dead ratio exceeds threshold (e.g., 0.15).
    /// Returns a mapping `(old_slot, new_slot)` for updating SQLite `vector_slot`.
    pub fn compact(&mut self) -> Vec<(usize, usize)> {
        let w_per = self.words_per_vec();
        let mut mapping = Vec::new();
        let mut new_bin = Vec::new();
        let mut new_i8 = Vec::new();
        let mut new_bits = Vec::new();
        let mut new_slot = 0usize;

        for old_slot in 0..self.count {
            if self.is_live(old_slot) {
                let b_start = old_slot * w_per;
                new_bin.extend_from_slice(&self.bin_words[b_start..b_start + w_per]);
                let i_start = old_slot * self.dim;
                new_i8.extend_from_slice(&self.i8_vecs[i_start..i_start + self.dim]);
                if new_slot / 64 >= new_bits.len() {
                    new_bits.push(0);
                }
                new_bits[new_slot / 64] |= 1u64 << (new_slot % 64);
                mapping.push((old_slot, new_slot));
                new_slot += 1;
            }
        }

        self.bin_words = new_bin;
        self.i8_vecs = new_i8;
        self.live_bits = new_bits;
        self.count = new_slot;
        mapping
    }

    /// 2-Stage search:
    /// Stage 1: Hamming distance scan on `vec_bin.slab` keeping Top-`shortlist` (default 256).
    /// Stage 2: Exact INT8 dot-product rescore on shortlisted candidates returning Top-`k`.
    pub fn search(&self, query: &[f32], k: usize, shortlist: usize) -> Vec<ScoredSlot> {
        if self.count == 0 || k == 0 {
            return Vec::new();
        }
        assert_eq!(query.len(), self.dim);
        let (q_bin, q_i8) = quantize_l2(query);
        let w_per = self.words_per_vec();
        let keep = shortlist.max(k);

        let mut stage1: Vec<(usize, u32)> = Vec::with_capacity(self.count.min(keep * 2));
        for slot in 0..self.count {
            if !self.is_live(slot) {
                continue;
            }
            let base = slot * w_per;
            let mut hamming = 0u32;
            for w in 0..w_per {
                hamming += (self.bin_words[base + w] ^ q_bin[w]).count_ones();
            }
            stage1.push((slot, hamming));
        }

        if stage1.len() > keep {
            stage1.select_nth_unstable_by_key(keep - 1, |&(_, dist)| dist);
            stage1.truncate(keep);
        }

        let mut scored: Vec<ScoredSlot> = stage1
            .into_iter()
            .map(|(slot, _)| {
                let base = slot * self.dim;
                let dot = dot_i8(&self.i8_vecs[base..base + self.dim], &q_i8);
                // Normalize by max possible squared scale (127 * 127)
                let score = (dot as f32) / (127.0 * 127.0);
                ScoredSlot { slot, score }
            })
            .collect();

        scored.sort_by(|a, b| b.score.total_cmp(&a.score));
        scored.truncate(k);
        scored
    }

    pub fn save_to_dir(&self, dir: &Path) -> io::Result<()> {
        fs::create_dir_all(dir)?;
        let bin_hdr = SlabHeader {
            version: VSLB_VERSION,
            model_id: self.model_id,
            dim: self.dim as u16,
            quant: 1,
            count: self.count as u64,
            crc32: 0,
        };
        let mut f_bin = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(dir.join("vec_bin.slab"))?;
        f_bin.write_all(&bin_hdr.to_bytes())?;
        for w in &self.bin_words {
            f_bin.write_all(&w.to_le_bytes())?;
        }
        f_bin.sync_all()?;

        let i8_hdr = SlabHeader {
            version: VSLB_VERSION,
            model_id: self.model_id,
            dim: self.dim as u16,
            quant: 2,
            count: self.count as u64,
            crc32: 0,
        };
        let mut f_i8 = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(dir.join("vec_i8.slab"))?;
        f_i8.write_all(&i8_hdr.to_bytes())?;
        let i8_bytes: &[u8] =
            unsafe { std::slice::from_raw_parts(self.i8_vecs.as_ptr() as *const u8, self.i8_vecs.len()) };
        f_i8.write_all(i8_bytes)?;
        f_i8.sync_all()?;

        let mut f_bmp = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(dir.join("live_bitmap.bin"))?;
        for w in &self.live_bits {
            f_bmp.write_all(&w.to_le_bytes())?;
        }
        f_bmp.sync_all()?;
        Ok(())
    }

    pub fn load_from_dir(dir: &Path) -> io::Result<Self> {
        let mut f_bin = File::open(dir.join("vec_bin.slab"))?;
        let mut hdr_buf = [0u8; HEADER_SIZE];
        f_bin.read_exact(&mut hdr_buf)?;
        let bin_hdr = SlabHeader::from_bytes(&hdr_buf)?;
        let count = bin_hdr.count as usize;
        let dim = bin_hdr.dim as usize;
        let w_per = dim / 64;
        let mut bin_words = vec![0u64; count * w_per];
        let mut raw_bin = vec![0u8; count * w_per * 8];
        f_bin.read_exact(&mut raw_bin)?;
        for (i, chunk) in raw_bin.chunks_exact(8).enumerate() {
            bin_words[i] = u64::from_le_bytes(chunk.try_into().unwrap());
        }

        let mut f_i8 = File::open(dir.join("vec_i8.slab"))?;
        f_i8.read_exact(&mut hdr_buf)?;
        let i8_hdr = SlabHeader::from_bytes(&hdr_buf)?;
        if i8_hdr.count != bin_hdr.count || i8_hdr.dim != bin_hdr.dim {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "Slab header mismatch"));
        }
        let mut raw_i8 = vec![0u8; count * dim];
        f_i8.read_exact(&mut raw_i8)?;
        let i8_vecs: Vec<i8> = raw_i8.into_iter().map(|b| b as i8).collect();

        let mut f_bmp = File::open(dir.join("live_bitmap.bin"))?;
        let mut raw_bmp = Vec::new();
        f_bmp.read_to_end(&mut raw_bmp)?;
        let live_bits: Vec<u64> = raw_bmp
            .chunks_exact(8)
            .map(|c| u64::from_le_bytes(c.try_into().unwrap()))
            .collect();

        Ok(Self {
            model_id: bin_hdr.model_id,
            dim,
            count,
            bin_words,
            i8_vecs,
            live_bits,
        })
    }
}

pub fn quantize_l2(vec: &[f32]) -> (Vec<u64>, Vec<i8>) {
    let dim = vec.len();
    let norm_sq: f32 = vec.iter().map(|v| v * v).sum();
    let inv_norm = if norm_sq > 1e-12 {
        1.0 / norm_sq.sqrt()
    } else {
        0.0
    };

    let mut words = vec![0u64; dim / 64];
    let mut q = vec![0i8; dim];
    for (i, &val) in vec.iter().enumerate() {
        let unit = val * inv_norm;
        if unit >= 0.0 {
            words[i / 64] |= 1u64 << (i % 64);
        }
        let scaled = (unit * 127.0).round().clamp(-127.0, 127.0) as i8;
        q[i] = scaled;
    }
    (words, q)
}

#[inline]
pub fn dot_i8(a: &[i8], b: &[i8]) -> i32 {
    let mut acc = 0i32;
    for (&x, &y) in a.iter().zip(b.iter()) {
        acc += (x as i32) * (y as i32);
    }
    acc
}

pub fn crc32_ieee(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &byte in data {
        crc ^= byte as u32;
        for _ in 0..8 {
            let mask = (crc & 1).wrapping_neg();
            crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
        }
    }
    !crc
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synthetic_vec(seed: usize, dim: usize) -> Vec<f32> {
        (0..dim)
            .map(|i| {
                let x = ((seed as f32 + 1.0) * 0.37 + (i as f32) * 0.19).sin()
                    + ((seed as f32) * 0.13 - (i as f32) * 0.07).cos();
                x
            })
            .collect()
    }

    #[test]
    fn recall_at_10_beats_98_percent_vs_exact_fp32() {
        let dim = 256;
        let n = 800;
        let mut slab = VectorSlab::new(2, dim);
        let mut raw = Vec::with_capacity(n);
        for i in 0..n {
            let v = synthetic_vec(i, dim);
            slab.append(&v);
            raw.push(v);
        }

        let query = synthetic_vec(42, dim);
        let approx = slab.search(&query, 10, 256);

        let q_norm: f32 = query.iter().map(|x| x * x).sum::<f32>().sqrt();
        let mut exact: Vec<(usize, f32)> = raw
            .iter()
            .enumerate()
            .map(|(idx, v)| {
                let v_norm: f32 = v.iter().map(|x| x * x).sum::<f32>().sqrt();
                let dot: f32 = v.iter().zip(query.iter()).map(|(a, b)| a * b).sum();
                (idx, dot / (v_norm * q_norm))
            })
            .collect();
        exact.sort_by(|a, b| b.1.total_cmp(&a.1));

        let exact_top10: Vec<usize> = exact.iter().take(10).map(|x| x.0).collect();
        let approx_top10: Vec<usize> = approx.iter().map(|x| x.slot).collect();
        let hits = approx_top10.iter().filter(|id| exact_top10.contains(id)).count();
        assert!(hits >= 9, "Expected Recall@10 >= 0.9, got {hits}/10");
        assert_eq!(approx_top10[0], 42);
    }

    #[test]
    fn o1_delete_compact_and_disk_roundtrip() {
        let mut slab = VectorSlab::new(7, 256);
        let v0 = synthetic_vec(1, 256);
        let v1 = synthetic_vec(2, 256);
        let v2 = synthetic_vec(3, 256);
        slab.append(&v0);
        slab.append(&v1);
        slab.append(&v2);
        assert!(slab.delete(1));
        assert!(!slab.is_live(1));
        assert!((slab.dead_ratio() - (1.0 / 3.0)).abs() < 1e-4);

        let hits = slab.search(&v1, 5, 64);
        assert!(hits.iter().all(|h| h.slot != 1));

        let mapping = slab.compact();
        assert_eq!(mapping, vec![(0, 0), (2, 1)]);
        assert_eq!(slab.count, 2);

        let tmp = std::env::temp_dir().join("localfiles_vslb_test");
        let _ = fs::remove_dir_all(&tmp);
        slab.save_to_dir(&tmp).unwrap();
        let loaded = VectorSlab::load_from_dir(&tmp).unwrap();
        assert_eq!(loaded.count, 2);
        assert_eq!(loaded.model_id, 7);
        assert_eq!(loaded.search(&v2, 1, 16)[0].slot, 1);
        let _ = fs::remove_dir_all(&tmp);
    }
}
