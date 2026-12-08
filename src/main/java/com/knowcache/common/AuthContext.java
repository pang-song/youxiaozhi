package com.knowcache.common;

import java.util.Optional;

/**
 * 当前登录用户（ThreadLocal，由 security.AuthFilter 写入、请求结束清理）。
 *
 * 其它子代理的 service 用法：
 * <pre>
 *   AuthContext.User me = AuthContext.requireUser();          // 未登录 → BizException(40100)
 *   AuthContext.User agent = AuthContext.requireRole("AGENT"); // 角色不匹配 → BizException(40300)
 *   AuthContext.User any = AuthContext.requireRole("AGENT", "ADMIN", "SUPERVISOR");
 *   Optional&lt;AuthContext.User&gt; maybe = AuthContext.user();     // 不抛异常的读法
 * </pre>
 */
public final class AuthContext {

    /** id/username/nickname/role 均来自已校验的 JWT。 */
    public record User(Long id, String username, String nickname, String role) {
    }

    private static final ThreadLocal<User> HOLDER = new ThreadLocal<>();

    private AuthContext() {
    }

    public static void set(User user) {
        HOLDER.set(user);
    }

    public static void clear() {
        HOLDER.remove();
    }

    /** 未登录返回 empty。 */
    public static Optional<User> user() {
        return Optional.ofNullable(HOLDER.get());
    }

    /** 未登录 → BizException(40100)。 */
    public static User requireUser() {
        User user = HOLDER.get();
        if (user == null) {
            throw new BizException(40100, "未登录或凭证过期");
        }
        return user;
    }

    /**
     * 角色校验：未登录 → 40100；角色不在允许集合 → 40300（F02 越权硬指标）。
     * 例：AuthContext.requireRole("AGENT")。
     */
    public static User requireRole(String... allowedRoles) {
        User user = requireUser();
        for (String role : allowedRoles) {
            if (user.role().equalsIgnoreCase(role)) {
                return user;
            }
        }
        throw new BizException(40300, "越权：当前角色 " + user.role() + " 无权执行该操作");
    }
}
