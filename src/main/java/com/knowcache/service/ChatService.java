package com.knowcache.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowcache.common.ApiResponse;
import com.knowcache.common.AuthContext;
import com.knowcache.common.BizException;
import com.knowcache.rag.AnswerService;
import com.knowcache.rag.PromptBuilder;
import com.knowcache.rag.RagAnswer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * 问答主链路（F06/F07/F11）：
 * <ul>
 *   <li>POST /api/chat/sessions/{id}/messages —— 归属校验 → 近 6 轮上下文 → RAG 生成 →
 *       落 chat_message 两条（用户侧 + ASSISTANT）；契约 v1.1：USER 本人会话、
 *       AGENT 仅 HUMAN_ACTIVE 代回（同样走 RAG，用户侧 sender=AGENT，未接管 → 40900）；</li>
 *   <li>POST /api/chat/messages/{id}/feedback —— 仅本人会话的 ASSISTANT 消息可评分。</li>
 * </ul>
 *
 * <p>引用 publishedAt 从 knowledge_document.published_at 联表补齐（契约 F06）。</p>
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 近 6 轮截断：6 轮 = 最多 12 条 USER/ASSISTANT/AGENT 消息。 */
    private static final int HISTORY_ROUNDS = 6;

    private final JdbcTemplate jdbc;
    private final ChatSessionService sessions;
    private final AnswerService answerService;

    public ChatService(JdbcTemplate jdbc, ChatSessionService sessions, AnswerService answerService) {
        this.jdbc = jdbc;
        this.sessions = sessions;
        this.answerService = answerService;
    }

    // ---------------------------------------------------------------- 视图

    public record UserMsgView(long id, String content) {
    }

    /** 契约 assistantMessage：{id,content,citations,confidence,needHuman,degraded}，另附 noEvidence 便于上层区分。 */
    public record AssistantMsgView(long id, String content, List<RagAnswer.Citation> citations,
                                   String confidence, boolean needHuman, boolean degraded,
                                   boolean noEvidence) {
    }

    public record AskResponse(UserMsgView userMessage, AssistantMsgView assistantMessage) {
    }

    public record FeedbackView(long id, String rating) {
    }

    // ---------------------------------------------------------------- 问答

    /** POST /api/chat/sessions/{id}/messages。 */
    public ApiResponse<AskResponse> ask(long sessionId, String content) {
        AuthContext.User me = AuthContext.requireUser();
        if (content == null || content.isBlank()) {
            throw new BizException(40000, "content 不能为空");
        }
        String question = content.trim();

        // 契约 v1.1：USER（本人会话）+ AGENT（仅 HUMAN_ACTIVE 人工代回）；其余角色 40300。
        String role = me.role() == null ? "" : me.role().trim().toUpperCase(Locale.ROOT);
        boolean agentReply = "AGENT".equals(role);
        if (!agentReply && !"USER".equals(role)) {
            throw new BizException(40300, "越权：仅 USER（本人会话）与 AGENT（HUMAN_ACTIVE 代回）可在会话中发消息");
        }

        ChatSessionService.SessionRow session = sessions.require(sessionId);
        if (agentReply) {
            // 坐席代回：状态机把关，未接管 → 40900（PM 契约 v1.1）。
            if (!"HUMAN_ACTIVE".equals(session.status())) {
                throw new IllegalStateException("会话尚未接管，不能代回（仅 HUMAN_ACTIVE 允许坐席发消息，当前状态 "
                        + session.status() + "）");
            }
        } else {
            if (session.ownerId() != (me.id() == null ? -1 : me.id().longValue())) {
                throw new BizException(40300, "越权：该会话不属于当前用户");
            }
            if ("CLOSED".equals(session.status())) {
                throw new IllegalStateException("会话已关闭，无法继续提问");
            }
        }

        // 契约 v1.1：AGENT 代回同样走完整 RAG 链路，仅用户侧消息 sender 记 AGENT。
        List<PromptBuilder.Turn> history = loadHistory(sessionId);
        RagAnswer answer = answerService.ask(question, history);
        List<RagAnswer.Citation> citations = enrich(answer.citations());

        long userId = sessions.insertMessage(sessionId, agentReply ? "AGENT" : "USER", question,
                null, null, false, false, null);
        long botId = sessions.insertMessage(sessionId, "ASSISTANT", answer.answer(),
                toJson(citations), answer.confidence(), answer.needHuman(), answer.degraded(),
                (int) Math.min(answer.latencyMillis(), Integer.MAX_VALUE));
        sessions.updateTitleIfDefault(sessionId, question);
        sessions.touch(sessionId);

        return ApiResponse.ok(new AskResponse(
                new UserMsgView(userId, question),
                new AssistantMsgView(botId, answer.answer(), citations, answer.confidence(),
                        answer.needHuman(), answer.degraded(), answer.noEvidence())));
    }

    /** POST /api/chat/messages/{id}/feedback：rating ∈ UP|DOWN，仅本人会话的 ASSISTANT 消息。 */
    public ApiResponse<FeedbackView> feedback(long messageId, String rating) {
        AuthContext.User me = AuthContext.requireUser();
        String normalized = rating == null ? "" : rating.trim().toUpperCase(Locale.ROOT);
        if (!"UP".equals(normalized) && !"DOWN".equals(normalized)) {
            throw new BizException(40000, "rating 必须为 UP 或 DOWN");
        }

        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT m.id AS msg_id, m.sender AS sender, s.owner_id AS owner_id
                FROM chat_message m
                JOIN chat_session s ON s.id = m.session_id
                WHERE m.id = ?
                """,
                messageId);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("消息不存在: " + messageId);
        }
        Map<String, Object> row = rows.get(0);
        long ownerId = ((Number) row.get("owner_id")).longValue();
        if (ownerId != (me.id() == null ? -1 : me.id().longValue())) {
            throw new BizException(40300, "越权：该消息不属于当前用户");
        }
        if (!"ASSISTANT".equals(row.get("sender"))) {
            throw new NoSuchElementException("该消息不可反馈（仅助手回复可反馈）: " + messageId);
        }

        jdbc.update("UPDATE chat_message SET rating = ? WHERE id = ?", normalized, messageId);
        return ApiResponse.ok(new FeedbackView(messageId, normalized));
    }

    // ---------------------------------------------------------------- 内部

    /** 近 6 轮上下文：取会话内最近 12 条 USER/ASSISTANT/AGENT 消息，按时间序返回。 */
    private List<PromptBuilder.Turn> loadHistory(long sessionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT sender, content FROM chat_message
                WHERE session_id = ? AND sender IN ('USER','ASSISTANT','AGENT')
                ORDER BY id DESC LIMIT ?
                """,
                sessionId, HISTORY_ROUNDS * 2);
        List<PromptBuilder.Turn> turns = new ArrayList<>(rows.size());
        for (int i = rows.size() - 1; i >= 0; i--) {
            Map<String, Object> row = rows.get(i);
            turns.add(new PromptBuilder.Turn(
                    String.valueOf(row.get("sender")),
                    String.valueOf(row.get("content"))));
        }
        return turns;
    }

    /**
     * 引用补齐（契约 F06：citations 必须带 publishedAt）：
     * 从 knowledge_document 联 published_at / source_url（chunk 缺 URL 时兜底）。
     */
    private List<RagAnswer.Citation> enrich(List<RagAnswer.Citation> citations) {
        if (citations == null || citations.isEmpty()) {
            return List.of();
        }
        Set<Long> docIds = new LinkedHashSet<>();
        for (RagAnswer.Citation c : citations) {
            docIds.add(c.docId());
        }
        Map<Long, DocMeta> docs = loadDocs(docIds);

        List<RagAnswer.Citation> result = new ArrayList<>(citations.size());
        for (RagAnswer.Citation c : citations) {
            DocMeta meta = docs.get(c.docId());
            String publishedAt = meta == null ? null : meta.publishedAt();
            String url = (c.url() == null || c.url().isBlank()) && meta != null
                    ? meta.sourceUrl() : c.url();
            result.add(new RagAnswer.Citation(
                    c.chunkId(), c.docId(), c.title(), c.heading(), c.snippet(),
                    url, c.anchor(), c.score(), publishedAt));
        }
        return result;
    }

    private Map<Long, DocMeta> loadDocs(Set<Long> docIds) {
        if (docIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(docIds.size(), "?"));
        List<Object> params = new ArrayList<>(docIds);
        try {
            List<DocMeta> metas = jdbc.query(
                    "SELECT id, published_at, source_url FROM knowledge_document WHERE id IN ("
                            + placeholders + ")",
                    (rs, i) -> new DocMeta(
                            rs.getLong("id"),
                            formatDate(rs.getDate("published_at")),
                            rs.getString("source_url")),
                    params.toArray());
            Map<Long, DocMeta> map = new java.util.HashMap<>();
            for (DocMeta m : metas) {
                map.put(m.id(), m);
            }
            return map;
        } catch (RuntimeException e) {
            log.warn("knowledge_document 联表失败（引用降级为无发布时间）：{}", e.toString());
            return Map.of();
        }
    }

    private record DocMeta(long id, String publishedAt, String sourceUrl) {
    }

    private static String formatDate(Date date) {
        return date == null ? null : date.toLocalDate().toString();
    }

    private static String toJson(List<RagAnswer.Citation> citations) {
        try {
            return MAPPER.writeValueAsString(citations);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("引用序列化失败", e);
        }
    }
}
