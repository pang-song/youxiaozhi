package com.knowcache.rag;

import java.util.List;

/**
 * 一次问答的完整结果（含降级语义，契约 POST /api/chat/sessions/{id}/messages）。
 *
 * @param degraded        是否走了降级路径（无证据兜底 / 模型失败后抽取式）；正常生成 = false
 * @param noEvidence      两路检索皆空（或故障注入 RETRIEVAL_EMPTY）→ 兜底话术 + 转人工，
 *                        此时 citations 必为空、needHuman = true
 */
public record RagAnswer(
        String answer,
        List<Citation> citations,
        String confidence,
        boolean needHuman,
        String model,
        int promptTokens,
        int completionTokens,
        long latencyMillis,
        boolean degraded,
        boolean noEvidence
) {

    /**
     * 引用（F06：chunkId/标题/URL/片段/发布时间）。
     *
     * @param publishedAt 发布时间 yyyy-MM-dd，取自 knowledge_document.published_at（联表补齐）；
     *                    旧数据可能为 null
     * @param score       检索得分（向量余弦 / RRF 融合分）
     */
    public record Citation(long chunkId, long docId, String title, String heading,
                           String snippet, String url, String anchor,
                           double score, String publishedAt) {
    }
}
