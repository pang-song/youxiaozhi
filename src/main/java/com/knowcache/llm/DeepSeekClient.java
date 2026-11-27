package com.knowcache.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowcache.config.KnowCacheProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * DeepSeek Chat Completions 客户端（非流式、JSON 输出、关闭思考模式）。
 *
 * <p>只负责一次 HTTP 往返，不做重试；重试与降级由上层 {@code AnswerService} 决定。</p>
 */
@Component
public class DeepSeekClient {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekClient.class);

    private static final String DEFAULT_BASE_URL = "https://api.deepseek.com";
    private static final String DEFAULT_MODEL = "deepseek-flash";
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    private static final int DEFAULT_MAX_TOKENS = 800;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KnowCacheProperties properties;
    private final HttpClient httpClient;

    public DeepSeekClient(KnowCacheProperties properties) {
        this.properties = properties;
        int timeoutSeconds = timeoutSeconds();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                .build();
    }

    public LlmResult complete(String systemPrompt, String userPrompt) {
        String apiKey = properties.llm() == null ? null : properties.llm().apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未配置 DEEPSEEK_API_KEY");
        }

        int timeoutSeconds = timeoutSeconds();
        int maxTokens = maxTokens();
        String requestBody = buildRequestBody(systemPrompt, userPrompt, maxTokens);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(chatCompletionsUrl()))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        long start = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            throw new RuntimeException("DeepSeek 调用超时（" + timeoutSeconds + "s）", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("DeepSeek 调用被中断", e);
        } catch (IOException e) {
            throw new RuntimeException("DeepSeek 网络错误：" + e.getClass().getSimpleName(), e);
        }
        long latencyMillis = (System.nanoTime() - start) / 1_000_000L;

        int status = response.statusCode();
        if (status != 200) {
            throw new RuntimeException("DeepSeek 调用失败：HTTP " + status);
        }

        try {
            JsonNode root = MAPPER.readTree(response.body());
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new IllegalStateException("响应缺少 choices");
            }
            JsonNode contentNode = choices.get(0).path("message").path("content");
            if (contentNode.isMissingNode() || contentNode.isNull()) {
                throw new IllegalStateException("响应缺少 message.content");
            }
            String content = contentNode.asText();
            JsonNode usage = root.path("usage");
            int promptTokens = usage.path("prompt_tokens").asInt(0);
            int completionTokens = usage.path("completion_tokens").asInt(0);
            log.debug("DeepSeek 调用完成：{} ms, tokens {} + {}", latencyMillis, promptTokens, completionTokens);
            return new LlmResult(content, promptTokens, completionTokens, latencyMillis);
        } catch (IOException e) {
            throw new RuntimeException("DeepSeek 响应解析失败");
        } catch (IllegalStateException e) {
            throw new RuntimeException("DeepSeek 响应解析失败：" + e.getMessage());
        }
    }

    private String buildRequestBody(String systemPrompt, String userPrompt, int maxTokens) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("model", model());

        ArrayNode messages = root.putArray("messages");
        ObjectNode system = messages.addObject();
        system.put("role", "system");
        system.put("content", systemPrompt == null ? "" : systemPrompt);
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        user.put("content", userPrompt == null ? "" : userPrompt);

        ObjectNode thinking = root.putObject("thinking");
        thinking.put("type", "disabled");

        ObjectNode responseFormat = root.putObject("response_format");
        responseFormat.put("type", "json_object");

        root.put("temperature", 0.2);
        root.put("max_tokens", maxTokens);
        root.put("stream", false);

        try {
            return MAPPER.writeValueAsString(root);
        } catch (IOException e) {
            throw new RuntimeException("DeepSeek 请求构造失败");
        }
    }

    private String chatCompletionsUrl() {
        String baseUrl = properties.llm() == null ? null : properties.llm().baseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = DEFAULT_BASE_URL;
        }
        while (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        return baseUrl + "/chat/completions";
    }

    private String model() {
        String model = properties.llm() == null ? null : properties.llm().model();
        return model == null || model.isBlank() ? DEFAULT_MODEL : model;
    }

    private int timeoutSeconds() {
        int value = properties.llm() == null ? 0 : properties.llm().timeoutSeconds();
        return value > 0 ? value : DEFAULT_TIMEOUT_SECONDS;
    }

    private int maxTokens() {
        int value = properties.llm() == null ? 0 : properties.llm().maxTokens();
        return value > 0 ? value : DEFAULT_MAX_TOKENS;
    }

    public record LlmResult(String content, int promptTokens, int completionTokens, long latencyMillis) {
    }
}
