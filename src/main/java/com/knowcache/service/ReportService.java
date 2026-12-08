package com.knowcache.service;

import com.knowcache.common.AuthContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 报表（F12）：数字全部来自真实表（chat_message / model_call_log），禁止手填；
 * 每个响应都带 {@code definition} 口径说明（N08）。空表/分母为 0 时返回 0 而不是 NaN。
 *
 * <ul>
 *   <li>{@code knowledge-usage}：数据源 chat_message 的 ASSISTANT 行；</li>
 *   <li>{@code model-usage}：数据源 model_call_log，费用按 {@link ReportPricing} 常量估算。</li>
 * </ul>
 */
@Service
public class ReportService {

    private static final Logger log = LoggerFactory.getLogger(ReportService.class);

    private static final int MAX_DAYS = 365;

    private final JdbcTemplate jdbc;

    public ReportService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------
    // 视图
    // ------------------------------------------------------------------

    public record KnowledgeUsage(int periodDays, long qaTotal, double citationHitRate,
                                 double noAnswerRate, double satisfaction, long avgResponseMs,
                                 Map<String, String> definition) {
    }

    public record ModelUsage(int periodDays, long calls, long p50Ms, long p95Ms,
                             long promptTokens, long completionTokens, double estimatedCost,
                             long failures, Map<String, String> definition) {
    }

    // ------------------------------------------------------------------
    // 知识库使用报表
    // ------------------------------------------------------------------

    /**
     * 口径（随响应返回）：
     * <ul>
     *   <li>qaTotal：窗口内 sender=ASSISTANT 的消息条数；</li>
     *   <li>citationHitRate：citations 非空（JSON_LENGTH&gt;0）的 ASSISTANT 条数 / qaTotal；</li>
     *   <li>noAnswerRate：degraded=1 或 citations 为空的 ASSISTANT 条数 / qaTotal；</li>
     *   <li>satisfaction：rating=UP / (UP+DOWN)，无评价为 0；</li>
     *   <li>avgResponseMs：窗口内 ASSISTANT 消息 latency_ms 非空行的算术平均。</li>
     * </ul>
     */
    public KnowledgeUsage knowledgeUsage(int days) {
        AuthContext.requireRole("SUPERVISOR", "ADMIN");
        int window = validateDays(days);

        Map<String, Object> row = jdbc.queryForMap("""
                SELECT COUNT(*) AS qa_total,
                       COALESCE(SUM(CASE WHEN citations IS NOT NULL AND JSON_LENGTH(citations) > 0
                                         THEN 1 ELSE 0 END), 0) AS cited,
                       COALESCE(SUM(CASE WHEN degraded = 1 OR citations IS NULL
                                              OR JSON_LENGTH(citations) = 0
                                         THEN 1 ELSE 0 END), 0) AS no_answer,
                       COALESCE(SUM(CASE WHEN rating = 'UP' THEN 1 ELSE 0 END), 0) AS up_cnt,
                       COALESCE(SUM(CASE WHEN rating = 'DOWN' THEN 1 ELSE 0 END), 0) AS down_cnt,
                       AVG(CASE WHEN latency_ms IS NOT NULL THEN latency_ms END) AS avg_ms
                FROM chat_message
                WHERE sender = 'ASSISTANT'
                  AND created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                """, window);

        long qaTotal = asLong(row.get("qa_total"));
        long cited = asLong(row.get("cited"));
        long noAnswer = asLong(row.get("no_answer"));
        long up = asLong(row.get("up_cnt"));
        long down = asLong(row.get("down_cnt"));
        double avgMsRaw = row.get("avg_ms") == null ? 0d : ((Number) row.get("avg_ms")).doubleValue();

        Map<String, String> definition = new LinkedHashMap<>();
        definition.put("qaTotal", "窗口内 sender=ASSISTANT 的消息条数");
        definition.put("citationHitRate", "窗口内 ASSISTANT 消息 citations 非空(JSON_LENGTH>0) 条数 / 窗口内 ASSISTANT 消息总数(qaTotal)");
        definition.put("noAnswerRate", "窗口内 degraded=1 或 citations 为空的 ASSISTANT 条数 / qaTotal");
        definition.put("satisfaction", "窗口内 rating=UP 条数 / (UP+DOWN) 条数；无评价记录时为 0");
        definition.put("avgResponseMs", "窗口内 ASSISTANT 消息 latency_ms 非空行的算术平均（毫秒）；无数据为 0");

        KnowledgeUsage result = new KnowledgeUsage(
                window,
                qaTotal,
                qaTotal == 0 ? 0d : round(cited / (double) qaTotal, 4),
                qaTotal == 0 ? 0d : round(noAnswer / (double) qaTotal, 4),
                (up + down) == 0 ? 0d : round(up / (double) (up + down), 4),
                Math.round(avgMsRaw),
                definition);
        log.debug("knowledge-usage days={} qaTotal={}", window, qaTotal);
        return result;
    }

    // ------------------------------------------------------------------
    // 模型调用报表
    // ------------------------------------------------------------------

    /**
     * 口径（随响应返回）：
     * <ul>
     *   <li>calls/failures/promptTokens/completionTokens：窗口内 model_call_log 聚合；</li>
     *   <li>p50Ms/p95Ms：窗口内 duration_ms 非空行升序后取第 ceil(p×n) 位（近似最近秩法）；</li>
     *   <li>estimatedCost：{@link ReportPricing} 常量单价估算，非账单实价。</li>
     * </ul>
     */
    public ModelUsage modelUsage(int days) {
        AuthContext.requireRole("SUPERVISOR", "ADMIN");
        int window = validateDays(days);

        Map<String, Object> agg = jdbc.queryForMap("""
                SELECT COUNT(*) AS calls,
                       COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS failures,
                       COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens,
                       COALESCE(SUM(completion_tokens), 0) AS completion_tokens
                FROM model_call_log
                WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                """, window);

        List<Long> durations = new ArrayList<>(jdbc.queryForList("""
                SELECT duration_ms FROM model_call_log
                WHERE created_at >= DATE_SUB(NOW(), INTERVAL ? DAY)
                  AND duration_ms IS NOT NULL
                ORDER BY duration_ms
                """, Long.class, window));
        Collections.sort(durations);

        long calls = asLong(agg.get("calls"));
        long failures = asLong(agg.get("failures"));
        long promptTokens = asLong(agg.get("prompt_tokens"));
        long completionTokens = asLong(agg.get("completion_tokens"));

        Map<String, String> definition = new LinkedHashMap<>();
        definition.put("calls", "窗口内 model_call_log 行数");
        definition.put("p50Ms", "窗口内 duration_ms 非空行升序后第 ceil(50%×n) 位（近似最近秩法，n=非空行数）");
        definition.put("p95Ms", "窗口内 duration_ms 非空行升序后第 ceil(95%×n) 位（近似最近秩法）");
        definition.put("promptTokens", "窗口内 prompt_tokens 求和（NULL 计 0）");
        definition.put("completionTokens", "窗口内 completion_tokens 求和（NULL 计 0）");
        definition.put("estimatedCost", ReportPricing.ESTIMATE_NOTE);
        definition.put("failures", "窗口内 success=0 的行数");

        ModelUsage result = new ModelUsage(
                window,
                calls,
                percentile(durations, 0.50),
                percentile(durations, 0.95),
                promptTokens,
                completionTokens,
                ReportPricing.estimate(promptTokens, completionTokens),
                failures,
                definition);
        log.debug("model-usage days={} calls={} durations={}", window, calls, durations.size());
        return result;
    }

    // ------------------------------------------------------------------

    private static int validateDays(int days) {
        if (days < 1 || days > MAX_DAYS) {
            throw new com.knowcache.common.BizException(40000, "days 需在 1-" + MAX_DAYS + " 之间: " + days);
        }
        return days;
    }

    /** 近似最近秩法分位数；空集合返回 0。 */
    static long percentile(List<Long> sortedAscending, double p) {
        if (sortedAscending == null || sortedAscending.isEmpty()) {
            return 0L;
        }
        int index = (int) Math.ceil(p * sortedAscending.size()) - 1;
        if (index < 0) {
            index = 0;
        }
        if (index >= sortedAscending.size()) {
            index = sortedAscending.size() - 1;
        }
        return sortedAscending.get(index);
    }

    private static long asLong(Object value) {
        return value == null ? 0L : ((Number) value).longValue();
    }

    private static double round(double value, int scale) {
        double factor = Math.pow(10, scale);
        return Math.round(value * factor) / factor;
    }
}
