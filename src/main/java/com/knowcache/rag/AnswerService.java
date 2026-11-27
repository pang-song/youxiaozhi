package com.knowcache.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowcache.config.KnowCacheProperties;
import com.knowcache.llm.DeepSeekClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 问答编排：检索 → Prompt → DeepSeek → 引用校验 → 降级。
 */
@Service
public class AnswerService {

    private static final Logger log = LoggerFactory.getLogger(AnswerService.class);

    private static final String NO_EVIDENCE_ANSWER = "知识库中没有找到依据，建议转人工。";
    private static final String FALLBACK_ANSWER_PREFIX = "AI 暂不可用，以下是检索到的相关片段：";
    private static final int FALLBACK_CHUNK_COUNT = 3;
    private static final int SNIPPET_CHARS = 160;
    private static final int FALLBACK_CHUNK_CHARS = 200;
    private static final int DEFAULT_TOP_K = 6;
    private static final String DEFAULT_MODEL = "deepseek-flash";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Retriever retriever;
    private final DeepSeekClient deepSeekClient;
    private final PromptBuilder promptBuilder;
    private final KnowCacheProperties properties;

    public AnswerService(Retriever retriever,
                         DeepSeekClient deepSeekClient,
                         PromptBuilder promptBuilder,
                         KnowCacheProperties properties) {
        this.retriever = retriever;
        this.deepSeekClient = deepSeekClient;
        this.promptBuilder = promptBuilder;
        this.properties = properties;
    }

    public RagAnswer ask(String question) {
        long start = System.nanoTime();

        List<RetrievedChunk> chunks;
        try {
            chunks = retriever.retrieve(question, topK());
        } catch (RuntimeException e) {
            log.warn("检索失败，返回兜底答案：{}", e.toString());
            return noEvidence(elapsedMillis(start));
        }

        Map<Long, RetrievedChunk> recalled = new LinkedHashMap<>();
        if (chunks != null) {
            for (RetrievedChunk chunk : chunks) {
                if (chunk != null) {
                    recalled.putIfAbsent(chunk.chunkId(), chunk);
                }
            }
        }
        if (recalled.isEmpty()) {
            return noEvidence(elapsedMillis(start));
        }

        try {
            String systemPrompt = promptBuilder.systemPrompt();
            String userPrompt = promptBuilder.userPrompt(question, chunks);
            DeepSeekClient.LlmResult result = deepSeekClient.complete(systemPrompt, userPrompt);
            return parseModelAnswer(result, recalled, start);
        } catch (RuntimeException e) {
            log.warn("模型调用或答案解析失败，使用抽取式兜底：{}", e.toString());
            return extractiveFallback(chunks, elapsedMillis(start));
        }
    }

    private RagAnswer parseModelAnswer(DeepSeekClient.LlmResult result,
                                       Map<Long, RetrievedChunk> recalled,
                                       long startNanos) {
        JsonNode root = parseJsonObject(result.content());

        String answer = root.path("answer").asText("").trim();
        if (answer.isEmpty()) {
            throw new IllegalArgumentException("模型返回的 answer 为空");
        }

        Set<Long> validIds = new LinkedHashSet<>();
        for (Long id : parseCitations(root.path("citations"), recalled.keySet())) {
            if (recalled.containsKey(id)) {
                validIds.add(id);
            }
        }

        String confidence = normalizeConfidence(root.path("confidence").asText(""));
        if (validIds.isEmpty() && "high".equals(confidence)) {
            confidence = "medium";
        }
        boolean needHuman = root.path("need_human").asBoolean(false);

        List<RagAnswer.Citation> citations = new ArrayList<>();
        for (Long id : validIds) {
            citations.add(toCitation(recalled.get(id)));
        }

        return new RagAnswer(answer, List.copyOf(citations), confidence, needHuman,
                currentModel(), result.promptTokens(), result.completionTokens(), elapsedMillis(startNanos));
    }

    private RagAnswer extractiveFallback(List<RetrievedChunk> chunks, long latencyMillis) {
        List<RagAnswer.Citation> citations = new ArrayList<>();
        StringBuilder answer = new StringBuilder(FALLBACK_ANSWER_PREFIX);
        int count = 0;
        for (RetrievedChunk chunk : chunks) {
            if (count >= FALLBACK_CHUNK_COUNT) {
                break;
            }
            if (chunk == null) {
                continue;
            }
            String heading = chunk.heading() == null || chunk.heading().isBlank()
                    ? chunk.title()
                    : chunk.heading();
            answer.append("\n\n[C").append(chunk.chunkId()).append("] ")
                    .append(heading == null ? "" : heading)
                    .append("\n")
                    .append(truncate(chunk.content(), FALLBACK_CHUNK_CHARS));
            citations.add(toCitation(chunk));
            count++;
        }
        return new RagAnswer(answer.toString(), List.copyOf(citations), "low", true,
                currentModel(), 0, 0, latencyMillis);
    }

    private RagAnswer noEvidence(long latencyMillis) {
        return new RagAnswer(NO_EVIDENCE_ANSWER, List.of(), "low", true,
                "none", 0, 0, latencyMillis);
    }

    /**
     * 模型偶尔会把 JSON 包在 ```json / ``` 代码块里，先剥壳，再取首尾大括号之间的对象。
     */
    private static JsonNode parseJsonObject(String content) {
        String text = stripCodeFence(content);
        if (text.isEmpty()) {
            throw new IllegalArgumentException("模型返回内容为空");
        }
        int firstBrace = text.indexOf('{');
        int lastBrace = text.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            text = text.substring(firstBrace, lastBrace + 1);
        }
        try {
            JsonNode node = MAPPER.readTree(text);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("模型返回不是 JSON 对象");
            }
            return node;
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("模型返回不是合法 JSON", e);
        }
    }

    private static String stripCodeFence(String content) {
        String text = content == null ? "" : content.trim();
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNewline = text.indexOf('\n');
        if (firstNewline >= 0) {
            text = text.substring(firstNewline + 1);
        } else {
            text = text.substring(3);
            if (text.regionMatches(true, 0, "json", 0, 4)) {
                text = text.substring(4);
            }
        }
        text = text.trim();
        if (text.endsWith("```")) {
            text = text.substring(0, text.length() - 3);
        }
        return text.trim();
    }

    private static List<Long> parseCitations(JsonNode citationsNode, Set<Long> recalledIds) {
        List<Long> ids = new ArrayList<>();
        if (citationsNode == null || !citationsNode.isArray()) {
            return ids;
        }
        for (JsonNode item : citationsNode) {
            Long id = parseChunkId(item);
            if (id != null && recalledIds.contains(id) && !ids.contains(id)) {
                ids.add(id);
            }
        }
        return ids;
    }

    private static Long parseChunkId(JsonNode item) {
        if (item == null || item.isNull()) {
            return null;
        }
        if (item.isIntegralNumber()) {
            return item.asLong();
        }
        if (!item.isTextual()) {
            return null;
        }
        String text = item.asText().trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.charAt(0) == 'C' || text.charAt(0) == 'c') {
            text = text.substring(1).trim();
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String normalizeConfidence(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase();
        return switch (normalized) {
            case "high", "medium", "low" -> normalized;
            default -> "medium";
        };
    }

    private static RagAnswer.Citation toCitation(RetrievedChunk chunk) {
        return new RagAnswer.Citation(
                chunk.chunkId(),
                chunk.docId(),
                chunk.title(),
                chunk.heading(),
                truncate(chunk.content(), SNIPPET_CHARS),
                chunk.sourceUrl(),
                chunk.anchor());
    }

    private static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    private int topK() {
        int value = properties.rag() == null ? 0 : properties.rag().topK();
        return value > 0 ? value : DEFAULT_TOP_K;
    }

    private String currentModel() {
        String model = properties.llm() == null ? null : properties.llm().model();
        return model == null || model.isBlank() ? DEFAULT_MODEL : model;
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
