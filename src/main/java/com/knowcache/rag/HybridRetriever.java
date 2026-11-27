package com.knowcache.rag;

import com.knowcache.config.KnowCacheProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 混合检索：向量 + 关键词，Java 侧 RRF 融合。
 *
 * <p>单路失败（例如 FULLTEXT 语法错误、embedding 不可用）只记 warn 并退化为另一路，
 * 不让整个问答链路挂掉。</p>
 */
@Primary
@Component
public class HybridRetriever implements Retriever {

    private static final Logger log = LoggerFactory.getLogger(HybridRetriever.class);

    /** RRF 常数，取常用值 60。 */
    private static final int RRF_K = 60;

    private final VectorRetriever vectorRetriever;
    private final KeywordRetriever keywordRetriever;
    private final KnowCacheProperties properties;

    public HybridRetriever(VectorRetriever vectorRetriever,
                           KeywordRetriever keywordRetriever,
                           KnowCacheProperties properties) {
        this.vectorRetriever = vectorRetriever;
        this.keywordRetriever = keywordRetriever;
        this.properties = properties;
    }

    @Override
    public List<RetrievedChunk> retrieve(String question, int topK) {
        if (question == null || question.isBlank() || topK <= 0) {
            return List.of();
        }

        KnowCacheProperties.Rag rag = properties.rag();
        List<RetrievedChunk> vectorHits;
        try {
            vectorHits = vectorRetriever.search(question, rag.vectorCandidates());
        } catch (RuntimeException e) {
            log.warn("vector retrieval failed, falling back to keyword only: {}", e.toString());
            vectorHits = List.of();
        }

        List<RetrievedChunk> keywordHits;
        try {
            keywordHits = keywordRetriever.search(question, rag.keywordCandidates());
        } catch (RuntimeException e) {
            log.warn("keyword retrieval failed, falling back to vector only: {}", e.toString());
            keywordHits = List.of();
        }

        if (vectorHits.isEmpty() && keywordHits.isEmpty()) {
            return List.of();
        }

        Map<Long, Merged> merged = new LinkedHashMap<>();
        merge(merged, vectorHits, true);
        merge(merged, keywordHits, false);

        double minSimilarity = rag.minSimilarity();
        List<RetrievedChunk> result = new ArrayList<>();
        merged.values().stream()
                .sorted(Comparator.comparingDouble((Merged m) -> m.rrf).reversed())
                // 只对带 similarity 的（向量命中）做阈值过滤；纯关键词命中保留
                .filter(m -> m.similarity == null || m.similarity >= minSimilarity)
                .limit(topK)
                .forEach(m -> result.add(m.toChunk()));

        log.debug("hybrid retrieve: vector={}, keyword={}, merged={}, returned={}",
                vectorHits.size(), keywordHits.size(), merged.size(), result.size());
        return result;
    }

    private static void merge(Map<Long, Merged> merged, List<RetrievedChunk> hits, boolean vectorPath) {
        int rank = 1;
        for (RetrievedChunk hit : hits) {
            Merged m = merged.computeIfAbsent(hit.chunkId(), id -> new Merged(hit));
            m.rrf += 1.0 / (RRF_K + rank);
            if (vectorPath) {
                m.vector = true;
                // 同 id 保留向量命中：similarity 与元数据都以向量路为准
                m.chunk = hit;
                m.similarity = hit.similarity();
            } else {
                m.keyword = true;
            }
            rank++;
        }
    }

    private static final class Merged {

        private RetrievedChunk chunk;
        private double rrf;
        private Double similarity;
        private boolean vector;
        private boolean keyword;

        private Merged(RetrievedChunk chunk) {
            this.chunk = chunk;
            this.similarity = chunk.similarity();
        }

        private RetrievedChunk toChunk() {
            String matchedBy = vector && keyword ? "hybrid" : (vector ? "vector" : "keyword");
            return new RetrievedChunk(
                    chunk.chunkId(),
                    chunk.docId(),
                    chunk.title(),
                    chunk.heading(),
                    chunk.content(),
                    chunk.sourceUrl(),
                    chunk.anchor(),
                    rrf,
                    similarity,
                    matchedBy
            );
        }
    }
}
