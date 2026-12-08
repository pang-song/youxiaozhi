package com.knowcache.service;

import com.knowcache.common.AuditLogService;
import com.knowcache.common.AuthContext;
import com.knowcache.common.BizException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * 工单状态机（F10）。
 *
 * <p>合法流转：{@code OPEN→ASSIGNED→RESOLVED→CLOSED}，{@code OPEN|ASSIGNED→REJECTED}；
 * 其余（含 CLOSED/REJECTED 出发、跳级）一律 {@link IllegalStateException} → 40900。</p>
 *
 * <p>每次变更写 {@code ticket_history}（from/to/operator/remark）+
 * {@code operation_log}（TICKET_STATUS_CHANGE）；{@code ASSIGNED} 时记
 * {@code assignee_id=当前用户}。</p>
 */
@Service
public class TicketService {

    private static final Logger log = LoggerFactory.getLogger(TicketService.class);

    /** D4 / 契约：10 个业务域词（可为空）。 */
    public static final Set<String> CATEGORIES = Set.of(
            "学籍异动", "毕业与学位", "选课与课程", "考试与等级考", "成绩与认定",
            "教室与教材", "实践教学", "规章制度", "综合通知", "学校服务");

    public static final Set<String> PRIORITIES = Set.of("LOW", "MEDIUM", "HIGH", "URGENT");

    public static final Set<String> STATUSES = Set.of("OPEN", "ASSIGNED", "RESOLVED", "CLOSED", "REJECTED");

    /** 状态机转移表：from → 允许的 to。 */
    private static final Map<String, List<String>> TRANSITIONS = Map.of(
            "OPEN", List.of("ASSIGNED", "REJECTED"),
            "ASSIGNED", List.of("RESOLVED", "REJECTED"),
            "RESOLVED", List.of("CLOSED"),
            "CLOSED", List.of(),
            "REJECTED", List.of());

    private static final String INSERT_TICKET_SQL = """
            INSERT INTO service_ticket (session_id, title, content, category, priority, status, creator_id, assignee_id)
            VALUES (?,?,?,?,?,'OPEN',?,NULL)""";

    private static final String INSERT_HISTORY_SQL = """
            INSERT INTO ticket_history (ticket_id, from_status, to_status, operator_id, remark)
            VALUES (?,?,?,?,?)""";

    private static final String TICKET_COLUMNS = """
            id, title, content, category, priority, status, assignee_id, creator_id, session_id,
            created_at, updated_at""";

    private final JdbcTemplate jdbc;
    private final AuditLogService auditLog;

    public TicketService(JdbcTemplate jdbc, AuditLogService auditLog) {
        this.jdbc = jdbc;
        this.auditLog = auditLog;
    }

    // ------------------------------------------------------------------
    // 视图
    // ------------------------------------------------------------------

    public record TicketListItem(Long id, String title, String content, String category,
                                 String priority, String status, Long assigneeId, Long creatorId,
                                 Long sessionId, LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record HistoryItem(String from, String to, String operator, String remark,
                              LocalDateTime at) {
    }

    /** 变更结果：契约字段 id/status/history 在顶层，另附完整 ticket。 */
    public record StatusChangeResult(Long id, String status, TicketListItem ticket,
                                     List<HistoryItem> history) {
    }

    public record PageData<T>(int total, List<T> list) {
    }

    // ------------------------------------------------------------------
    // 创建（USER）
    // ------------------------------------------------------------------

    public TicketListItem create(Long sessionId, String title, String category,
                                 String priority, String content) {
        AuthContext.requireRole("USER");
        AuthContext.User me = AuthContext.requireUser();

        if (title == null || title.isBlank()) {
            throw new BizException(40000, "title 不能为空");
        }
        String normalizedCategory = category == null || category.isBlank() ? null : category.trim();
        if (normalizedCategory != null && !CATEGORIES.contains(normalizedCategory)) {
            throw new BizException(40000, "category 不在业务域词表内: " + normalizedCategory);
        }
        String normalizedPriority = priority == null || priority.isBlank() ? "MEDIUM" : priority.trim().toUpperCase(Locale.ROOT);
        if (!PRIORITIES.contains(normalizedPriority)) {
            throw new BizException(40000, "priority 仅支持 LOW/MEDIUM/HIGH/URGENT: " + priority);
        }

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(INSERT_TICKET_SQL, Statement.RETURN_GENERATED_KEYS);
            if (sessionId == null) {
                ps.setNull(1, Types.BIGINT);
            } else {
                ps.setLong(1, sessionId);
            }
            ps.setString(2, title.trim());
            ps.setString(3, content);
            ps.setString(4, normalizedCategory);
            ps.setString(5, normalizedPriority);
            ps.setLong(6, me.id());
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("插入 service_ticket 后未取回自增 id");
        }
        long ticketId = key.longValue();

        // 初始留痕：from=null → OPEN
        jdbc.update(INSERT_HISTORY_SQL, ticketId, null, "OPEN", me.id(), "创建工单");
        auditLog.log("TICKET_CREATE", "service_ticket", String.valueOf(ticketId),
                "创建工单：" + title.trim());

        log.info("工单创建 id={} creator={} priority={}", ticketId, me.username(), normalizedPriority);
        return requireItem(ticketId);
    }

    // ------------------------------------------------------------------
    // 列表（USER 仅本人创建；AGENT/ADMIN/SUPERVISOR 全部）
    // ------------------------------------------------------------------

    public PageData<TicketListItem> list(String status, String priority, String category,
                                         int page, int size) {
        AuthContext.User me = AuthContext.requireUser();
        int pageNo = Math.max(1, page);
        int pageSize = size <= 0 ? 20 : Math.min(size, 100);

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if ("USER".equalsIgnoreCase(me.role())) {
            where.append(" AND creator_id = ?");
            args.add(me.id());
        } else if (!Set.of("ADMIN", "AGENT", "SUPERVISOR").contains(
                me.role() == null ? "" : me.role().toUpperCase(Locale.ROOT))) {
            throw new BizException(40300, "越权：当前角色 " + me.role() + " 无权查看全部工单");
        }
        if (status != null && !status.isBlank()) {
            String value = status.trim().toUpperCase(Locale.ROOT);
            if (!STATUSES.contains(value)) {
                throw new BizException(40000, "status 非法: " + status);
            }
            where.append(" AND status = ?");
            args.add(value);
        }
        if (priority != null && !priority.isBlank()) {
            String value = priority.trim().toUpperCase(Locale.ROOT);
            if (!PRIORITIES.contains(value)) {
                throw new BizException(40000, "priority 非法: " + priority);
            }
            where.append(" AND priority = ?");
            args.add(value);
        }
        if (category != null && !category.isBlank()) {
            where.append(" AND category = ?");
            args.add(category.trim());
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM service_ticket" + where,
                Long.class, args.toArray());
        List<Object> dataArgs = new ArrayList<>(args);
        dataArgs.add(pageSize);
        dataArgs.add((pageNo - 1) * pageSize);
        List<TicketListItem> list = jdbc.query(
                "SELECT " + TICKET_COLUMNS + " FROM service_ticket" + where
                        + " ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?",
                TicketService::mapItem, dataArgs.toArray());
        return new PageData<>(total == null ? 0 : total.intValue(), list);
    }

    // ------------------------------------------------------------------
    // 状态流转（AGENT / SUPERVISOR）
    // ------------------------------------------------------------------

    public StatusChangeResult changeStatus(long id, String targetStatus, String remark) {
        AuthContext.requireRole("AGENT", "SUPERVISOR");
        AuthContext.User me = AuthContext.requireUser();

        if (targetStatus == null || targetStatus.isBlank()) {
            throw new BizException(40000, "targetStatus 不能为空");
        }
        String target = targetStatus.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(target)) {
            throw new BizException(40000, "targetStatus 非法: " + targetStatus);
        }

        Map<String, Object> row = requireTicket(id);
        String current = asString(row.get("status"));
        List<String> allowed = TRANSITIONS.get(current);
        if (allowed == null) {
            throw new IllegalStateException("工单状态非法流转: " + current + " → " + target + " (id=" + id + ")");
        }
        if (!allowed.contains(target)) {
            throw new IllegalStateException("工单状态非法流转: " + current + " → " + target + " (id=" + id + ")");
        }

        int updated;
        if ("ASSIGNED".equals(target)) {
            updated = jdbc.update(
                    "UPDATE service_ticket SET status = ?, assignee_id = ?, updated_at = CURRENT_TIMESTAMP "
                            + "WHERE id = ? AND status = ?",
                    target, me.id(), id, current);
        } else {
            updated = jdbc.update(
                    "UPDATE service_ticket SET status = ?, updated_at = CURRENT_TIMESTAMP "
                            + "WHERE id = ? AND status = ?",
                    target, id, current);
        }
        if (updated == 0) {
            throw new IllegalStateException("工单状态已被他人变更，请刷新后重试 (id=" + id + ")");
        }

        jdbc.update(INSERT_HISTORY_SQL, id, current, target, me.id(),
                remark == null || remark.isBlank() ? null : remark.trim());
        auditLog.log("TICKET_STATUS_CHANGE", "service_ticket", String.valueOf(id),
                current + " → " + target + "（操作人 " + me.username() + "）");
        log.info("工单状态变更 id={} {} → {} operator={}", id, current, target, me.username());

        TicketListItem ticket = requireItem(id);
        List<HistoryItem> history = recentHistory(id);
        return new StatusChangeResult(id, target, ticket, history);
    }

    // ------------------------------------------------------------------
    // 留痕查询（契约 v1.1：GET /api/tickets/{id}/history）
    // ------------------------------------------------------------------

    /** 完整留痕条目（含 id / createdAt，按 created_at 升序）。 */
    public record HistoryEntry(Long id, String from, String to, String operator,
                               String remark, LocalDateTime createdAt) {
    }

    /**
     * 查询单个工单的全部状态留痕。
     *
     * <p>权限：ADMIN / AGENT / SUPERVISOR 可查全部；USER 仅本人创建的工单，
     * 否则 40300（归属校验在 service 层，注解是第一道防线）。</p>
     */
    public List<HistoryEntry> history(long ticketId) {
        AuthContext.User me = AuthContext.requireUser();
        Map<String, Object> row = requireTicket(ticketId);

        String role = me.role() == null ? "" : me.role().toUpperCase(Locale.ROOT);
        if ("USER".equals(role)) {
            Object creatorId = row.get("creator_id");
            long creator = creatorId == null ? -1L : ((Number) creatorId).longValue();
            if (creator != me.id()) {
                throw new BizException(40300, "越权：仅工单创建人可查看该工单留痕");
            }
        } else if (!Set.of("ADMIN", "AGENT", "SUPERVISOR").contains(role)) {
            throw new BizException(40300, "越权：当前角色 " + me.role() + " 无权查看工单留痕");
        }

        return jdbc.query(
                "SELECT h.id, h.from_status, h.to_status, h.remark, h.created_at, "
                        + "COALESCE(NULLIF(u.nickname, ''), u.username, CAST(h.operator_id AS CHAR)) AS operator_name "
                        + "FROM ticket_history h "
                        + "LEFT JOIN sys_user u ON u.id = h.operator_id "
                        + "WHERE h.ticket_id = ? ORDER BY h.created_at ASC, h.id ASC",
                (rs, rowNum) -> new HistoryEntry(
                        rs.getLong("id"),
                        rs.getString("from_status"),
                        rs.getString("to_status"),
                        rs.getString("operator_name"),
                        rs.getString("remark"),
                        rs.getTimestamp("created_at") == null
                                ? null : rs.getTimestamp("created_at").toLocalDateTime()),
                ticketId);
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** 最近 10 条留痕（按时间正序返回）。 */
    public List<HistoryItem> recentHistory(long ticketId) {
        List<HistoryItem> rows = jdbc.query(
                "SELECT h.from_status, h.to_status, h.remark, h.created_at, "
                        + "COALESCE(u.nickname, u.username, CAST(h.operator_id AS CHAR)) AS operator_name "
                        + "FROM ticket_history h "
                        + "LEFT JOIN sys_user u ON u.id = h.operator_id "
                        + "WHERE h.ticket_id = ? ORDER BY h.id DESC LIMIT 10",
                (rs, rowNum) -> new HistoryItem(
                        rs.getString("from_status"),
                        rs.getString("to_status"),
                        rs.getString("operator_name"),
                        rs.getString("remark"),
                        rs.getTimestamp("created_at") == null ? null
                                : rs.getTimestamp("created_at").toLocalDateTime()),
                ticketId);
        java.util.Collections.reverse(rows);
        return rows;
    }

    private Map<String, Object> requireTicket(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, status, creator_id FROM service_ticket WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("工单不存在: " + id);
        }
        return rows.get(0);
    }

    private TicketListItem requireItem(long id) {
        List<TicketListItem> rows = jdbc.query(
                "SELECT " + TICKET_COLUMNS + " FROM service_ticket WHERE id = ?",
                TicketService::mapItem, id);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("工单不存在: " + id);
        }
        return rows.get(0);
    }

    private static TicketListItem mapItem(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        long creatorId = rs.getLong("creator_id");
        long assigneeId = rs.getLong("assignee_id");
        boolean assigneeNull = rs.wasNull();
        long sessionId = rs.getLong("session_id");
        boolean sessionNull = rs.wasNull();
        return new TicketListItem(
                rs.getLong("id"),
                rs.getString("title"),
                rs.getString("content"),
                rs.getString("category"),
                rs.getString("priority"),
                rs.getString("status"),
                assigneeNull ? null : assigneeId,
                creatorId,
                sessionNull ? null : sessionId,
                rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime());
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
