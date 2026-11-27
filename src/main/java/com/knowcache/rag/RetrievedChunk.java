package com.knowcache.rag;

/**
 * 一次检索命中的知识片段。
 *
 * @param score       RRF 融合分（关键词/向量单路时为该路排名分）
 * @param similarity  向量余弦相似度；关键词命中时为 null
 * @param matchedBy   "vector" | "keyword" | "hybrid"
 */
public record RetrievedChunk(
        long chunkId,
        long docId,
        String title,
        String heading,
        String content,
        String sourceUrl,
        String anchor,
        double score,
        Double similarity,
        String matchedBy
) {
}
