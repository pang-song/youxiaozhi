package com.knowcache.controller;

import com.knowcache.common.ApiResponse;
import com.knowcache.security.RequireRoles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 审计日志查询（契约 F13）：ADMIN 分页查询 operation_log。
 *
 * <p>本文件是 PM 授权的例外（W2c 例外清单：仅此一个 controller/Admin* 文件）。</p>
 */
@RestController
@RequestMapping("/api/admin")
public class AdminAuditController {

    private static final String COLUMNS =
            "id, operator_name, action, target_type, target_id, detail, created_at";

    private final JdbcTemplate jdbc;

    public AdminAuditController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record AuditLogItem(Long id, String operator, String action, String targetType,
                               String targetId, String detail, LocalDateTime createdAt) {
    }

    public record PageData(int total, List<AuditLogItem> list) {
    }

    @GetMapping("/audit-logs")
    @RequireRoles({"ADMIN"})
    public ApiResponse<PageData> list(
            @RequestParam(value = "action", required = false) String action,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size) {
        int pageNo = Math.max(1, page);
        int pageSize = size <= 0 ? 20 : Math.min(size, 100);

        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (action != null && !action.isBlank()) {
            where.append(" WHERE action = ?");
            args.add(action.trim().toUpperCase(java.util.Locale.ROOT));
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM operation_log" + where,
                Long.class, args.toArray());
        List<Object> dataArgs = new ArrayList<>(args);
        dataArgs.add(pageSize);
        dataArgs.add((pageNo - 1) * pageSize);
        List<AuditLogItem> list = jdbc.query(
                "SELECT " + COLUMNS + " FROM operation_log" + where
                        + " ORDER BY id DESC LIMIT ? OFFSET ?",
                (rs, rowNum) -> new AuditLogItem(
                        rs.getLong("id"),
                        rs.getString("operator_name"),
                        rs.getString("action"),
                        rs.getString("target_type"),
                        rs.getString("target_id"),
                        rs.getString("detail"),
                        rs.getTimestamp("created_at") == null
                                ? null : rs.getTimestamp("created_at").toLocalDateTime()),
                dataArgs.toArray());
        return ApiResponse.ok(new PageData(total == null ? 0 : total.intValue(), list));
    }
}
