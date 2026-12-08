package com.knowcache.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 操作审计（F13）：写 operation_log。**其它子代理复用的公共类**。
 *
 * 用法（service 里注入后调用，operator 自动取 AuthContext）：
 * <pre>
 *   auditLog.log("DOCUMENT_PUBLISH", "knowledge_document", String.valueOf(id), "发布文档");
 * </pre>
 * 登录等 AuthContext 尚未建立的场景，用带 operator 的重载：
 * <pre>
 *   auditLog.log(user.id(), user.username(), "LOGIN", "sys_user", String.valueOf(user.id()), "登录成功");
 * </pre>
 * 写失败只告警不打断主流程（审计不能把业务打挂）。
 */
@Component
public class AuditLogService {

    private static final Logger log = LoggerFactory.getLogger(AuditLogService.class);

    private final JdbcTemplate jdbc;

    public AuditLogService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 从 AuthContext 取操作人；未登录时 operator_id=null、operator_name='anonymous'。 */
    public void log(String action, String targetType, String targetId, String detail) {
        AuthContext.User current = AuthContext.user().orElse(null);
        if (current == null) {
            log(null, "anonymous", action, targetType, targetId, detail);
        } else {
            log(current.id(), current.username(), action, targetType, targetId, detail);
        }
    }

    /** 显式指定操作人（登录成功、系统任务等 AuthContext 不可用的场景）。 */
    public void log(Long operatorId, String operatorName, String action,
                    String targetType, String targetId, String detail) {
        try {
            jdbc.update("""
                            INSERT INTO operation_log
                            (operator_id, operator_name, action, target_type, target_id, detail, trace_id)
                            VALUES (?,?,?,?,?,?,?)
                            """,
                    operatorId,
                    operatorName == null || operatorName.isBlank() ? "anonymous" : operatorName,
                    action, targetType, targetId, truncate(detail, 512), currentTraceId());
        } catch (Exception ex) {
            log.warn("operation_log 写入失败 action={} target={}/{}: {}",
                    action, targetType, targetId, ex.getMessage());
        }
    }

    private static String currentTraceId() {
        String traceId = org.slf4j.MDC.get(TraceIdFilter.MDC_KEY);
        return traceId == null ? null : traceId;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
