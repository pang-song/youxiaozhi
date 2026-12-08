package com.knowcache.llm;

import com.knowcache.common.TraceIdFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * model_call_log 落库（D1 费用监控 / F12 报表数据源）。
 *
 * <p>每次 LLM 调用写一行——成功、失败、重试的每一次都写；
 * 报表（W2c：calls / p50 / p95 / tokens / failures）依赖这里的真实数据。</p>
 *
 * <p>写库失败只 warn，绝不打断问答主流程。</p>
 */
@Component
public class ModelCallLogger {

    public static final String SCENE_CHAT = "chat";

    private static final Logger log = LoggerFactory.getLogger(ModelCallLogger.class);
    private static final int MAX_ERROR_CHARS = 500;

    private final JdbcTemplate jdbc;

    public ModelCallLogger(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void logCall(String scene, String model, int promptTokens, int completionTokens,
                        long durationMillis, boolean success, String error) {
        try {
            jdbc.update("""
                            INSERT INTO model_call_log
                            (scene, model, prompt_tokens, completion_tokens, duration_ms, success, error, trace_id)
                            VALUES (?,?,?,?,?,?,?,?)
                            """,
                    scene,
                    model,
                    promptTokens,
                    completionTokens,
                    durationMillis,
                    success ? 1 : 0,
                    truncate(error, MAX_ERROR_CHARS),
                    currentTraceId());
        } catch (Exception e) {
            log.warn("model_call_log 写入失败 scene={} success={}: {}", scene, success, e.getMessage());
        }
    }

    private static String currentTraceId() {
        String traceId = MDC.get(TraceIdFilter.MDC_KEY);
        return traceId == null ? null : traceId;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
