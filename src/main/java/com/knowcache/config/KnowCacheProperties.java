package com.knowcache.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "knowcache")
public record KnowCacheProperties(Embedding embedding, Rag rag, Llm llm) {

    public record Embedding(String modelDir, int threads) {
    }

    public record Rag(int topK, int vectorCandidates, int keywordCandidates, double minSimilarity) {
    }

    public record Llm(String baseUrl, String model, String apiKey, int timeoutSeconds, int maxTokens) {

        public boolean configured() {
            return apiKey != null && !apiKey.isBlank();
        }
    }
}
