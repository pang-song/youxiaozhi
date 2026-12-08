package com.knowcache.security;

import com.knowcache.common.AuthContext;
import com.knowcache.common.ErrorResponseWriter;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.io.IOException;
import java.util.List;

/**
 * 认证 + 角色校验 filter（手写，不引入 spring-security 全家桶）。
 *
 * <ul>
 *   <li>{@code OPTIONS} 预检、{@code /api/auth/login}、{@code /error} 放行；</li>
 *   <li>其余请求必须带 {@code Authorization: Bearer <JWT>}，否则 40100；</li>
 *   <li>按契约（docs/api-contract.json roles.matrix）路径表校验角色，
 *       不匹配 → HTTP 403 + code 40300（F02 硬指标）。</li>
 * </ul>
 *
 * 路径表是角色校验的第一道防线（controller 还没写也生效）；
 * controller 可再叠加 {@link RequireRoles} 注解（第二道防线，两处集合必须一致）。
 * 表里没有的 /api 路径：只要求已登录（5 角色任一），资源归属校验由 service 负责。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthFilter extends OncePerRequestFilter {

    private static final String[] ALL_ROLES = {"ADMIN", "KB_EDITOR", "AGENT", "USER", "SUPERVISOR"};
    private static final String[] EDITOR = {"KB_EDITOR"};
    private static final String[] USER_ONLY = {"USER"};
    private static final String[] AGENT_ONLY = {"AGENT"};
    /** 契约 v1.1：USER 本人会话 + AGENT 对已接管（HUMAN_ACTIVE）会话人工代回；归属/状态校验在 service 层。 */
    private static final String[] USER_AND_AGENT = {"USER", "AGENT"};
    private static final String[] AGENT_SUPERVISOR = {"AGENT", "SUPERVISOR"};
    private static final String[] SUPERVISOR_ADMIN = {"SUPERVISOR", "ADMIN"};
    private static final String[] TICKET_VIEWERS = {"ADMIN", "AGENT", "USER", "SUPERVISOR"};

    /** 放行（不要求登录）的路径。 */
    private static final List<String> PUBLIC_PATHS = List.of("/api/auth/login", "/error");

    /** 方法 + 路径模式 → 允许角色；顺序=契约 24 端点（GET /api/admin/fault-injection 为第 25 条查询口，与 POST 同路径）。 */
    private static final List<Rule> RULES = List.of(
            new Rule(HttpMethod.GET, "/api/auth/me", ALL_ROLES),
            new Rule(HttpMethod.POST, "/api/knowledge/documents", EDITOR),
            new Rule(HttpMethod.GET, "/api/knowledge/documents", ALL_ROLES),
            new Rule(HttpMethod.GET, "/api/knowledge/documents/{id}", ALL_ROLES),
            new Rule(HttpMethod.POST, "/api/knowledge/documents/{id}/publish", EDITOR),
            new Rule(HttpMethod.POST, "/api/knowledge/documents/{id}/offline", EDITOR),
            new Rule(HttpMethod.POST, "/api/knowledge/documents/{id}/reparse", EDITOR),
            new Rule(HttpMethod.POST, "/api/chat/sessions", USER_ONLY),
            new Rule(HttpMethod.GET, "/api/chat/sessions", ALL_ROLES),
            new Rule(HttpMethod.GET, "/api/chat/sessions/{id}/messages", ALL_ROLES),
            new Rule(HttpMethod.POST, "/api/chat/sessions/{id}/messages", USER_AND_AGENT),
            new Rule(HttpMethod.POST, "/api/chat/sessions/{id}/handoff", USER_ONLY),
            new Rule(HttpMethod.POST, "/api/chat/sessions/{id}/takeover", AGENT_ONLY),
            new Rule(HttpMethod.POST, "/api/chat/messages/{id}/feedback", USER_ONLY),
            new Rule(HttpMethod.POST, "/api/tickets", USER_ONLY),
            new Rule(HttpMethod.GET, "/api/tickets", TICKET_VIEWERS),
            new Rule(HttpMethod.PATCH, "/api/tickets/{id}/status", AGENT_SUPERVISOR),
            new Rule(HttpMethod.GET, "/api/reports/knowledge-usage", SUPERVISOR_ADMIN),
            new Rule(HttpMethod.GET, "/api/reports/model-usage", SUPERVISOR_ADMIN),
            new Rule(HttpMethod.GET, "/api/admin/audit-logs", new String[]{"ADMIN"}),
            new Rule(HttpMethod.GET, "/api/admin/users", new String[]{"ADMIN"}),
            new Rule(HttpMethod.POST, "/api/admin/fault-injection", new String[]{"ADMIN"}),
            new Rule(HttpMethod.GET, "/api/admin/fault-injection", new String[]{"ADMIN"}),
            new Rule(HttpMethod.GET, "/api/tickets/{id}/history", TICKET_VIEWERS)
    );

    private final JwtService jwtService;
    private final PathPatternParser parser = PathPatternParser.defaultInstance;

    public AuthFilter(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true;
        }
        String path = request.getRequestURI();
        return PUBLIC_PATHS.contains(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            ErrorResponseWriter.write(response, 40100, "未登录或凭证过期");
            return;
        }
        Claims claims;
        try {
            claims = jwtService.parse(header.substring(7).trim());
        } catch (JwtException | IllegalArgumentException ex) {
            ErrorResponseWriter.write(response, 40100, "token 无效或已过期");
            return;
        }

        AuthContext.User user = new AuthContext.User(
                asLong(claims.get(JwtService.CLAIM_UID)),
                claims.get(JwtService.CLAIM_USERNAME, String.class),
                claims.get(JwtService.CLAIM_NICKNAME, String.class),
                claims.get(JwtService.CLAIM_ROLE, String.class));
        AuthContext.set(user);
        try {
            String denied = deniedReason(request);
            if (denied != null) {
                ErrorResponseWriter.write(response, 40300, denied);
                return;
            }
            filterChain.doFilter(request, response);
        } finally {
            AuthContext.clear();
        }
    }

    /** 契约路径表角色校验；通过返回 null，否则返回越权提示。 */
    private String deniedReason(HttpServletRequest request) {
        String path = request.getRequestURI();
        HttpMethod method;
        try {
            method = HttpMethod.valueOf(request.getMethod().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
        if (!path.startsWith("/api/")) {
            return null;
        }
        PathContainer pathContainer = PathContainer.parsePath(path);
        String role = AuthContext.user().map(AuthContext.User::role).orElse(null);
        boolean matchedPath = false;
        for (Rule rule : RULES) {
            if (!rule.method.equals(method)) {
                continue;
            }
            PathPattern pattern = parser.parse(rule.pattern);
            if (!pattern.matches(pathContainer)) {
                continue;
            }
            matchedPath = true;
            for (String allowed : rule.roles) {
                if (allowed.equalsIgnoreCase(role)) {
                    return null;
                }
            }
        }
        if (matchedPath) {
            return "越权：当前角色 " + role + " 无权访问该资源";
        }
        // 契约外的 /api 路径：仅要求已登录，资源归属校验交给 service（40300）。
        return null;
    }

    private static Long asLong(Object value) {
        return value instanceof Number n ? n.longValue() : null;
    }

    private record Rule(HttpMethod method, String pattern, String[] roles) {
    }
}
