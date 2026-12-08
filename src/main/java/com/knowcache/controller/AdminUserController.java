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
import java.util.Locale;
import java.util.Set;

/**
 * 用户列表（契约 v1.1 新增端点，PM 授权文件；F15 管理页「用户+审计」）。
 *
 * <ul>
 *   <li>GET /api/admin/users —— ADMIN 只读查询，分页 + role 筛选；</li>
 *   <li><b>绝不返回密码哈希</b>（SELECT 列白名单，不含 password）；</li>
 *   <li>只读，不提供增删改（范围边界）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/admin")
public class AdminUserController {

    /** 角色枚举（契约 roles.enumeration）。 */
    private static final Set<String> ROLES = Set.of("ADMIN", "KB_EDITOR", "AGENT", "USER", "SUPERVISOR");

    /** 列白名单：绝不 SELECT password。 */
    private static final String COLUMNS = "id, username, nickname, role, enabled, created_at";

    private final JdbcTemplate jdbc;

    public AdminUserController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record UserItem(Long id, String username, String nickname, String role,
                           Boolean enabled, LocalDateTime createdAt) {
    }

    public record PageData(int total, List<UserItem> list) {
    }

    @GetMapping("/users")
    @RequireRoles({"ADMIN"})
    public ApiResponse<PageData> list(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "role", required = false) String role) {
        int pageNo = Math.max(1, page);
        int pageSize = size <= 0 ? 20 : Math.min(size, 100);

        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (role != null && !role.isBlank()) {
            String normalized = role.trim().toUpperCase(Locale.ROOT);
            if (!ROLES.contains(normalized)) {
                throw new com.knowcache.common.BizException(40000, "role 非法: " + role);
            }
            where.append(" WHERE role = ?");
            args.add(normalized);
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user" + where,
                Long.class, args.toArray());
        List<Object> dataArgs = new ArrayList<>(args);
        dataArgs.add(pageSize);
        dataArgs.add((pageNo - 1) * pageSize);
        List<UserItem> list = jdbc.query(
                "SELECT " + COLUMNS + " FROM sys_user" + where + " ORDER BY id ASC LIMIT ? OFFSET ?",
                (rs, rowNum) -> new UserItem(
                        rs.getLong("id"),
                        rs.getString("username"),
                        rs.getString("nickname"),
                        rs.getString("role"),
                        rs.getBoolean("enabled"),
                        rs.getTimestamp("created_at") == null
                                ? null : rs.getTimestamp("created_at").toLocalDateTime()),
                dataArgs.toArray());
        return ApiResponse.ok(new PageData(total == null ? 0 : total.intValue(), list));
    }
}
