//! Weighted Reciprocal Rank Fusion (RRF) for combining BM25, Vector, and Structured rankings.

use std::collections::HashMap;

#[derive(Debug, Clone)]
pub struct RankedList {
    pub weight: f32,
    pub doc_ids: Vec<i64>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct FusedHit {
    pub doc_id: i64,
    pub rrf_score: f32,
}

/// Fuses multiple ordered document lists using `score(d) = sum(weight / (k + rank))` (1-based rank).
pub fn reciprocal_rank_fusion(lists: &[RankedList], k: f32, limit: usize) -> Vec<FusedHit> {
    let mut scores: HashMap<i64, f32> = HashMap::new();
    for list in lists {
        for (idx, &doc_id) in list.doc_ids.iter().enumerate() {
            let rank = (idx + 1) as f32;
            *scores.entry(doc_id).or_insert(0.0) += list.weight / (k + rank);
        }
    }
    let mut hits: Vec<FusedHit> = scores
        .into_iter()
        .map(|(doc_id, rrf_score)| FusedHit { doc_id, rrf_score })
        .collect();
    hits.sort_by(|a, b| {
        b.rrf_score
            .total_cmp(&a.rrf_score)
            .then_with(|| a.doc_id.cmp(&b.doc_id))
    });
    hits.truncate(limit);
    hits
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rrf_promotes_documents_appearing_in_both_lexical_and_semantic_lists() {
        let bm25 = RankedList { weight: 1.0, doc_ids: vec![10, 20, 30] };
        let vec = RankedList { weight: 1.0, doc_ids: vec![40, 20, 10] };
        let fused = reciprocal_rank_fusion(&[bm25, vec], 60.0, 4);
        // Doc 10 is rank 1 + rank 3 -> 1/61 + 1/63
        // Doc 20 is rank 2 + rank 2 -> 1/62 + 1/62
        assert!(fused[0].doc_id == 10 || fused[0].doc_id == 20);
        assert!(fused[2].doc_id == 40);
        assert_eq!(fused[3].doc_id, 30);
    }
}
