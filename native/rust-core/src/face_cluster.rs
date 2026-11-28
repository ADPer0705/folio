//! Quality-Gated Two-Tier Chinese Whispers Face Clustering.
//!
//! Prevents blurry profile shots from bridging two distinct people ("chaining"),
//! enforces medoid cohesion, and respects persistent user `MUST_LINK` / `CANNOT_LINK` rules.

use std::collections::{HashMap, HashSet};

#[derive(Debug, Clone)]
pub struct FaceObservation {
    pub face_id: i64,
    pub quality: f32,
    pub width_px: u32,
    pub embedding: Vec<f32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConstraintKind {
    MustLink,
    CannotLink,
}

#[derive(Debug, Clone, Copy)]
pub struct FaceConstraint {
    pub face_a: i64,
    pub face_b: i64,
    pub kind: ConstraintKind,
}

#[derive(Debug, Clone)]
pub struct ClusterParams {
    pub min_face_px: u32,
    pub tier_a_quality: f32,
    pub tier_b_quality: f32,
    pub tier_a_edge_cos: f32,
    pub medoid_cohesion_cos: f32,
    pub tier_b_attach_cos: f32,
    pub iterations: usize,
}

impl Default for ClusterParams {
    fn default() -> Self {
        Self {
            min_face_px: 48,
            tier_a_quality: 0.60,
            tier_b_quality: 0.30,
            tier_a_edge_cos: 0.48,
            medoid_cohesion_cos: 0.42,
            tier_b_attach_cos: 0.38,
            iterations: 12,
        }
    }
}

/// Returns `face_id -> cluster_id` (only for faces meeting quality and size gates).
pub fn cluster_faces(
    faces: &[FaceObservation],
    constraints: &[FaceConstraint],
    params: &ClusterParams,
) -> HashMap<i64, i64> {
    let mut must_pairs: HashSet<(i64, i64)> = HashSet::new();
    let mut cannot_pairs: HashSet<(i64, i64)> = HashSet::new();
    for c in constraints {
        let key = if c.face_a <= c.face_b {
            (c.face_a, c.face_b)
        } else {
            (c.face_b, c.face_a)
        };
        match c.kind {
            ConstraintKind::MustLink => {
                must_pairs.insert(key);
            }
            ConstraintKind::CannotLink => {
                cannot_pairs.insert(key);
            }
        }
    }

    let tier_a: Vec<&FaceObservation> = faces
        .iter()
        .filter(|f| f.width_px >= params.min_face_px && f.quality >= params.tier_a_quality)
        .collect();
    let tier_b: Vec<&FaceObservation> = faces
        .iter()
        .filter(|f| {
            f.width_px >= params.min_face_px
                && f.quality >= params.tier_b_quality
                && f.quality < params.tier_a_quality
        })
        .collect();

    let n = tier_a.len();
    if n == 0 {
        return HashMap::new();
    }

    // Build adjacency list for Tier-A core graph.
    let mut adj: Vec<Vec<(usize, f32)>> = vec![Vec::new(); n];
    for i in 0..n {
        for j in (i + 1)..n {
            let pair = ordered_pair(tier_a[i].face_id, tier_a[j].face_id);
            if cannot_pairs.contains(&pair) {
                continue;
            }
            if must_pairs.contains(&pair) {
                adj[i].push((j, 10.0));
                adj[j].push((i, 10.0));
                continue;
            }
            let cos = cosine(&tier_a[i].embedding, &tier_a[j].embedding);
            if cos >= params.tier_a_edge_cos {
                adj[i].push((j, cos));
                adj[j].push((i, cos));
            }
        }
    }

    // Deterministic Chinese Whispers label propagation.
    let mut labels: Vec<usize> = (0..n).collect();
    for iter in 0..params.iterations {
        let mut changed = false;
        let order: Vec<usize> = if iter % 2 == 0 {
            (0..n).collect()
        } else {
            (0..n).rev().collect()
        };
        for u in order {
            if adj[u].is_empty() {
                continue;
            }
            let mut weights: HashMap<usize, f32> = HashMap::new();
            for &(v, w) in &adj[u] {
                *weights.entry(labels[v]).or_insert(0.0) += w;
            }
            if let Some((&best_label, _)) = weights.iter().max_by(|a, b| {
                a.1.total_cmp(b.1).then_with(|| b.0.cmp(a.0))
            }) {
                if labels[u] != best_label {
                    labels[u] = best_label;
                    changed = true;
                }
            }
        }
        if !changed {
            break;
        }
    }

    // Group Tier-A members and enforce Medoid Cohesion Guard to break any transitive chaining.
    let mut next_cluster_id = 1i64;
    let mut groups: HashMap<usize, Vec<usize>> = HashMap::new();
    for (idx, &lbl) in labels.iter().enumerate() {
        groups.entry(lbl).or_default().push(idx);
    }

    let mut result: HashMap<i64, i64> = HashMap::new();
    let mut cluster_medoids: Vec<(i64, Vec<f32>, Vec<i64>)> = Vec::new();

    let mut sorted_keys: Vec<usize> = groups.keys().copied().collect();
    sorted_keys.sort_unstable();

    for key in sorted_keys {
        let members = &groups[&key];
        let medoid_idx = find_medoid(members, &tier_a);
        let medoid_vec = &tier_a[medoid_idx].embedding;

        let cid = next_cluster_id;
        next_cluster_id += 1;

        let mut kept_ids = Vec::new();
        for &m_idx in members {
            let f = tier_a[m_idx];
            let pair = ordered_pair(f.face_id, tier_a[medoid_idx].face_id);
            let forced = must_pairs.contains(&pair);
            let forbidden = cannot_pairs.contains(&pair);
            let sim = cosine(&f.embedding, medoid_vec);

            if !forbidden && (forced || m_idx == medoid_idx || sim >= params.medoid_cohesion_cos) {
                result.insert(f.face_id, cid);
                kept_ids.push(f.face_id);
            } else {
                // Split outlier into its own singleton cluster.
                let split_cid = next_cluster_id;
                next_cluster_id += 1;
                result.insert(f.face_id, split_cid);
                cluster_medoids.push((split_cid, f.embedding.clone(), vec![f.face_id]));
            }
        }
        cluster_medoids.push((cid, medoid_vec.clone(), kept_ids));
    }

    // Tier-B attachment: attach soft/profile faces only to best qualifying Tier-A medoid.
    for fb in tier_b {
        let mut best: Option<(i64, f32)> = None;
        for (cid, medoid_vec, member_ids) in &cluster_medoids {
            let blocked = member_ids
                .iter()
                .any(|&mid| cannot_pairs.contains(&ordered_pair(fb.face_id, mid)));
            if blocked {
                continue;
            }
            let forced = member_ids
                .iter()
                .any(|&mid| must_pairs.contains(&ordered_pair(fb.face_id, mid)));
            let sim = cosine(&fb.embedding, medoid_vec);
            if forced || sim >= params.tier_b_attach_cos {
                let score = if forced { 2.0 } else { sim };
                if best.map_or(true, |b| score > b.1) {
                    best = Some((*cid, score));
                }
            }
        }
        if let Some((cid, _)) = best {
            result.insert(fb.face_id, cid);
        }
    }

    result
}

fn find_medoid(members: &[usize], tier_a: &[&FaceObservation]) -> usize {
    if members.len() == 1 {
        return members[0];
    }
    let mut best_idx = members[0];
    let mut best_sum = f32::NEG_INFINITY;
    for &i in members {
        let sum: f32 = members
            .iter()
            .map(|&j| cosine(&tier_a[i].embedding, &tier_a[j].embedding))
            .sum();
        if sum > best_sum {
            best_sum = sum;
            best_idx = i;
        }
    }
    best_idx
}

#[inline]
fn ordered_pair(a: i64, b: i64) -> (i64, i64) {
    if a <= b { (a, b) } else { (b, a) }
}

pub fn cosine(a: &[f32], b: &[f32]) -> f32 {
    let mut dot = 0.0f32;
    let mut na = 0.0f32;
    let mut nb = 0.0f32;
    for (&x, &y) in a.iter().zip(b.iter()) {
        dot += x * y;
        na += x * x;
        nb += y * y;
    }
    let denom = na.sqrt() * nb.sqrt();
    if denom > 1e-12 { dot / denom } else { 0.0 }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tier_b_profile_does_not_chain_two_people_and_respects_constraints() {
        // Person A around [1, 0, 0], Person B around [0, 1, 0].
        // Blurry Tier-B bridge at [0.7, 0.7, 0] would chain them in naive clustering.
        let faces = vec![
            FaceObservation { face_id: 1, quality: 0.90, width_px: 120, embedding: vec![1.0, 0.0, 0.0] },
            FaceObservation { face_id: 2, quality: 0.85, width_px: 110, embedding: vec![0.96, 0.25, 0.0] },
            FaceObservation { face_id: 3, quality: 0.92, width_px: 128, embedding: vec![0.0, 1.0, 0.0] },
            FaceObservation { face_id: 4, quality: 0.88, width_px: 115, embedding: vec![0.20, 0.98, 0.0] },
            FaceObservation { face_id: 5, quality: 0.45, width_px: 80, embedding: vec![0.707, 0.707, 0.0] },
            FaceObservation { face_id: 6, quality: 0.90, width_px: 24, embedding: vec![1.0, 0.0, 0.0] }, // too small
        ];

        let clusters = cluster_faces(&faces, &[], &ClusterParams::default());
        assert_eq!(clusters[&1], clusters[&2]);
        assert_eq!(clusters[&3], clusters[&4]);
        assert_ne!(clusters[&1], clusters[&3]);
        assert!(clusters.contains_key(&5));
        assert!(!clusters.contains_key(&6));

        // Enforce CANNOT_LINK between 1 and 2 -> must stay split!
        let split_clusters = cluster_faces(
            &faces,
            &[FaceConstraint { face_a: 1, face_b: 2, kind: ConstraintKind::CannotLink }],
            &ClusterParams::default(),
        );
        assert_ne!(split_clusters[&1], split_clusters[&2]);
    }
}
