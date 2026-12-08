package com.knowcache.security;

import com.knowcache.common.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 执行 {@link RequireRoles}：角色不匹配 → BizException(40300)，
 * 由 GlobalExceptionHandler 输出 HTTP 403 + code 40300（F02）。
 */
public class RoleInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        RequireRoles requireRoles = method.getMethodAnnotation(RequireRoles.class);
        if (requireRoles == null) {
            requireRoles = method.getBeanType().getAnnotation(RequireRoles.class);
        }
        if (requireRoles == null || requireRoles.value().length == 0) {
            return true;
        }
        AuthContext.requireRole(requireRoles.value());
        return true;
    }
}
