package com.knowcache.rag;

import java.util.List;

public record RagAnswer(
        String answer,
        List<Citation> citations,
        String confidence,
        boolean needHuman,
        String model,
        int promptTokens,
        int completionTokens,
        long latencyMillis
) {

    public record Citation(long chunkId, long docId, String title, String heading,
                           String snippet, String url, String anchor) {
    }
}
