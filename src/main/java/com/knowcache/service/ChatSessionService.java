package com.knowcache.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowcache.common.ApiResponse;
import com.knowcache.common.AuditLogService;
import com.knowcache.common.AuthContext;
import com.knowcache.common.BizException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * 会话与消息（F06/F09/F11）：
 * 建会话、会话列表（USER 仅本人 / AGENT·ADMIN·SUPERVISOR 全部）、消息分页、
 * 转人工（handoff）、坐席接管（takeover）。归属与状态机校验都在这里。
 *
 * <p>错误码约定：不存在 → 40400（NoSuchElementException）；非本人会话 → 40300（BizException）；
 * 状态机非法流转 → 40900（IllegalStateException），由 GlobalExceptionHandler 统一翻译。</p>
 */
@Service
public class ChatSessionService {

    private static final Logger log = LoggerFactory.getLogger(ChatSessionService.class);

    public static final String DEFAULT_TITLE = "新会话";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 看全部会话的角色（契约：AGENT/ADMIN/SUPERVISOR）。 */
    private static final List<String> STAFF_ROLES = List.of("ADMIN", "AGENT", "SUPERVISOR");
    private static final List<String> VALID_STATUS =
            List.of("ACTIVE", "WAITING_HUMAN", "HUMAN_ACTIVE", "CLOSED");

    private static final String SESSION_SELECT = """
            SELECT s.id, s.title, s.status, s.owner_id, s.agent_id, s.updated_at,
                   u.nickname AS owner_nick, u.username AS owner_user,
                   a.nickname AS agent_nick, a.username AS agent_user,
                   (SELECT COUNT(*) FROM chat_message m WHERE m.session_id = s.id) AS message_count
            FROM chat_session s
            LEFT JOIN sys_user u ON u.id = s.owner_id
            LEFT JOIN sys_user a ON a.id = s.agent_id
            """;

    private static final RowMapper<SessionView> SESSION_VIEW_ROW = (rs, rowNum) -> new SessionView(
            rs.getLong("id"),
            rs.getString("title"),
            rs.getString("status"),
            rs.getLong("owner_id"),
            firstNonBlank(rs.getString("owner_nick"), rs.getString("owner_user"), "用户" + rs.getLong("owner_id")),
            (Long) rs.getObject("agent_id"),
            rs.getObject("agent_id") == null ? null
                    : firstNonBlank(rs.getString("agent_nick"), rs.getString("agent_user"),
                    "客服" + rs.getLong("agent_id")),
            toIso(rs.getTimestamp("updated_at")),
            rs.getLong("message_count"));

    private final JdbcTemplate jdbc;
    private final AuditLogService auditLog;

    public ChatSessionService(JdbcTemplate jdbc, AuditLogService auditLog) {
        this.jdbc = jdbc;
        this.auditLog = auditLog;
    }

    // ---------------------------------------------------------------- 视图

    /** 会话行（服务内部传递）。 */
    public record SessionRow(long id, String title, long ownerId, Long agentId, String status) {
    }

    /** 建会话响应（契约：{id,title,status,createdAt}）。 */
    public record CreateView(long id, String title, String status, String createdAt) {
    }

    /** 会话列表项（契约：id/title/status/ownerId/ownerName/agentId/agentName/updatedAt/messageCount）。 */
    public record SessionView(long id, String title, String status, long ownerId, String ownerName,
                              Long agentId, String agentName, String updatedAt, long messageCount) {
    }

    /** 消息列表项（契约：id/role/content/citations/confidence/needHuman/rating/createdAt）。 */
    public record MessageView(long id, String role, String content, List<Map<String, Object>> citations,
                              String confidence, boolean needHuman, boolean degraded,
                              String rating, String createdAt) {
    }

    /** 分页信封（契约：{total, list}）。 */
    public record PageView<T>(long total, List<T> list) {
    }

    public record StatusView(long id, String status) {
    }

    public record TakeoverView(long id, String status, long agentId, String agentName) {
    }

    // ---------------------------------------------------------------- 会话

    public SessionRow require(long sessionId) {
        List<SessionRow> rows = jdbc.query(
                "SELECT id, title, owner_id, agent_id, status FROM chat_session WHERE id = ?",
                (rs, i) -> toSessionRow(rs.getLong("id"), rs.getString("title"),
                        rs.getLong("owner_id"), (Long) rs.getObject("agent_id"), rs.getString("status")),
                sessionId);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("会话不存在: " + sessionId);
        }
        return rows.get(0);
    }

    /** 归属校验：非本人 → 40300。 */
    public SessionRow requireOwned(long sessionId, long userId) {
        SessionRow s = require(sessionId);
        if (s.ownerId() != userId) {
            throw new BizException(40300, "越权：该会话不属于当前用户");
        }
        return s;
    }

    /** 可见性：本人或 AGENT/ADMIN/SUPERVISOR，否则 40300。 */
    public void checkViewable(SessionRow s, AuthContext.User user) {
        if (user.id() != null && s.ownerId() == user.id().longValue()) {
            return;
        }
        if (isStaff(user.role())) {
            return;
        }
        throw new BizException(40300, "越权：该会话不属于当前用户");
    }

    public static boolean isStaff(String role) {
        if (role == null) {
            return false;
        }
        for (String r : STAFF_ROLES) {
            if (r.equalsIgnoreCase(role)) {
                return true;
            }
        }
        return false;
    }

    /** POST /api/chat/sessions（USER）：owner=当前用户，status=ACTIVE。 */
    public ApiResponse<CreateView> create(String title) {
        AuthContext.User me = AuthContext.requireUser();
        String t = title == null || title.isBlank() ? DEFAULT_TITLE : title.trim();
        if (t.length() > 255) {
            t = t.substring(0, 255);
        }
        long id = insert(
                "INSERT INTO chat_session (title, owner_id, status) VALUES (?,?,?)",
                t, me.id(), "ACTIVE");
        String createdAt = nowIso();
        return ApiResponse.ok(new CreateView(id, t, "ACTIVE", createdAt));
    }

    /** GET /api/chat/sessions：status 筛选 + 分页；USER/KB_EDITOR 仅本人，其余看全部。 */
    public ApiResponse<PageView<SessionView>> list(String status, int page, int size) {
        AuthContext.User me = AuthContext.requireUser();
        String statusFilter = null;
        if (status != null && !status.isBlank()) {
            statusFilter = status.trim().toUpperCase(Locale.ROOT);
            if (!VALID_STATUS.contains(statusFilter)) {
                throw new BizException(40000, "status 非法，须为 ACTIVE|WAITING_HUMAN|HUMAN_ACTIVE|CLOSED");
            }
        }
        int p = Math.max(1, page);
        int sz = Math.min(100, Math.max(1, size));

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (statusFilter != null) {
            where.append(" AND s.status = ?");
            params.add(statusFilter);
        }
        if (!isStaff(me.role())) {
            where.append(" AND s.owner_id = ?");
            params.add(me.id());
        }

        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_session s" + where, Long.class, params.toArray());
        List<Object> queryParams = new ArrayList<>(params);
        queryParams.add(sz);
        queryParams.add((p - 1) * sz);
        List<SessionView> list = jdbc.query(
                SESSION_SELECT + where + " ORDER BY s.updated_at DESC, s.id DESC LIMIT ? OFFSET ?",
                SESSION_VIEW_ROW, queryParams.toArray());
        return ApiResponse.ok(new PageView<>(total == null ? 0 : total, list));
    }

    // ---------------------------------------------------------------- 消息

    /** GET /api/chat/sessions/{id}/messages：按 id 升序分页，含 citations。 */
    public ApiResponse<PageView<MessageView>> messages(long sessionId, int page, int size) {
        AuthContext.User me = AuthContext.requireUser();
        SessionRow s = require(sessionId);
        checkViewable(s, me);

        int p = Math.max(1, page);
        int sz = Math.min(100, Math.max(1, size));
        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE session_id = ?", Long.class, sessionId);
        List<MessageView> list = jdbc.query(
                """
                SELECT id, sender, content, citations, confidence, need_human, degraded, rating, created_at
                FROM chat_message WHERE session_id = ? ORDER BY id ASC LIMIT ? OFFSET ?
                """,
                (rs, i) -> new MessageView(
                        rs.getLong("id"),
                        rs.getString("sender"),
                        rs.getString("content"),
                        parseCitations(rs.getString("citations")),
                        rs.getString("confidence"),
                        rs.getBoolean("need_human"),
                        rs.getBoolean("degraded"),
                        rs.getString("rating"),
                        toIso(rs.getTimestamp("created_at"))),
                sessionId, sz, (p - 1) * sz);
        return ApiResponse.ok(new PageView<>(total == null ? 0 : total, list));
    }

    /** 写一条消息（USER/ASSISTANT/SYSTEM/AGENT 共用），返回自增 id。 */
    public long insertMessage(long sessionId, String sender, String content, String citationsJson,
                              String confidence, boolean needHuman, boolean degraded, Integer latencyMs) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    """
                    INSERT INTO chat_message
                    (session_id, sender, content, citations, confidence, need_human, degraded, latency_ms)
                    VALUES (?,?,?,?,?,?,?,?)
                    """,
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, sessionId);
            ps.setString(2, sender);
            ps.setString(3, content);
            ps.setString(4, citationsJson);
            ps.setString(5, confidence);
            ps.setBoolean(6, needHuman);
            ps.setBoolean(7, degraded);
            if (latencyMs == null) {
                ps.setNull(8, Types.INTEGER);
            } else {
                ps.setInt(8, latencyMs);
            }
            return ps;
        }, keyHolder);
        return generatedKey(keyHolder);
    }

    /** 会话留痕：插一条 SYSTEM 消息（转人工 / 接管状态变更可查）。 */
    public void insertSystemMessage(long sessionId, String content) {
        insertMessage(sessionId, "SYSTEM", content, null, null, false, false, null);
    }

    /** 首问后把默认标题换成「首问前 20 字」。 */
    public void updateTitleIfDefault(long sessionId, String question) {
        String title = question == null ? "" : question.trim();
        if (title.length() > 20) {
            title = title.substring(0, 20);
        }
        if (title.isBlank()) {
            return;
        }
        jdbc.update(
                "UPDATE chat_session SET title = ? WHERE id = ? AND (title IS NULL OR title = '' OR title = ?)",
                title, sessionId, DEFAULT_TITLE);
    }

    /** 新消息后把 updated_at 顶到当前（列表按 updated_at 排序依赖它）。 */
    public void touch(long sessionId) {
        jdbc.update("UPDATE chat_session SET updated_at = NOW() WHERE id = ?", sessionId);
    }

    // ---------------------------------------------------------------- 状态机

    /** POST /api/chat/sessions/{id}/handoff：ACTIVE→WAITING_HUMAN，否则 40900。 */
    public ApiResponse<StatusView> handoff(long sessionId) {
        AuthContext.User me = AuthContext.requireUser();
        SessionRow s = requireOwned(sessionId, me.id());
        if (!"ACTIVE".equals(s.status())) {
            throw new IllegalStateException("当前状态 " + s.status() + " 不允许转人工（仅 ACTIVE 可转）");
        }
        int updated = jdbc.update(
                "UPDATE chat_session SET status = 'WAITING_HUMAN' WHERE id = ? AND status = 'ACTIVE'",
                sessionId);
        if (updated == 0) {
            throw new IllegalStateException("会话状态已变化，转人工失败");
        }
        insertSystemMessage(sessionId, "[系统] 用户发起转人工，会话转入等待人工接待");
        auditLog.log("SESSION_HANDOFF", "chat_session", String.valueOf(sessionId), "用户转人工");
        return ApiResponse.ok(new StatusView(sessionId, "WAITING_HUMAN"));
    }

    /** POST /api/chat/sessions/{id}/takeover：WAITING_HUMAN→HUMAN_ACTIVE，被抢先 → 40900。 */
    public ApiResponse<TakeoverView> takeover(long sessionId) {
        AuthContext.User me = AuthContext.requireRole("AGENT");
        SessionRow s = require(sessionId);
        if (!"WAITING_HUMAN".equals(s.status())) {
            if ("HUMAN_ACTIVE".equals(s.status())) {
                throw new IllegalStateException("会话已被接管，无法重复接管");
            }
            throw new IllegalStateException("会话不在等待人工状态（当前 " + s.status() + "）");
        }
        int updated = jdbc.update(
                "UPDATE chat_session SET status = 'HUMAN_ACTIVE', agent_id = ? WHERE id = ? AND status = 'WAITING_HUMAN'",
                me.id(), sessionId);
        if (updated == 0) {
            throw new IllegalStateException("会话已被其他客服抢先接管");
        }
        String agentName = displayName(me);
        insertSystemMessage(sessionId, "[系统] 客服 " + agentName + " 接管会话");
        auditLog.log("SESSION_TAKEOVER", "chat_session", String.valueOf(sessionId),
                "接管会话，状态 WAITING_HUMAN→HUMAN_ACTIVE");
        return ApiResponse.ok(new TakeoverView(sessionId, "HUMAN_ACTIVE", me.id(), agentName));
    }

    // ---------------------------------------------------------------- 工具

    static String displayName(AuthContext.User user) {
        if (user.nickname() != null && !user.nickname().isBlank()) {
            return user.nickname();
        }
        return user.username();
    }

    static List<Map<String, Object>> parseCitations(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> list = MAPPER.readValue(json,
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            return list == null ? List.of() : list;
        } catch (JsonProcessingException e) {
            log.warn("chat_message.citations 解析失败：{}", e.getMessage());
            return List.of();
        }
    }

    static String toIso(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().toString();
    }

    private static String nowIso() {
        return java.time.LocalDateTime.now().toString();
    }

    private static String firstNonBlank(String a, String b, String fallback) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return fallback;
    }

    private static SessionRow toSessionRow(long id, String title, long ownerId, Long agentId, String status) {
        return new SessionRow(id, title, ownerId, agentId, status);
    }

    private static long generatedKey(KeyHolder keyHolder) {
        Number key = null;
        try {
            key = keyHolder.getKey();
        } catch (Exception e) {
            Map<String, Object> keys = keyHolder.getKeys();
            if (keys != null) {
                for (Object value : keys.values()) {
                    if (value instanceof Number n) {
                        key = n;
                        break;
                    }
                }
            }
        }
        if (key == null) {
            throw new IllegalStateException("消息写入失败：未取到自增 id");
        }
        return key.longValue();
    }

    private long insert(String sql, Object... args) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, keyHolder);
        return generatedKey(keyHolder);
    }
}
