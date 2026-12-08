package com.knowcache.controller;

import com.knowcache.common.ApiResponse;
import com.knowcache.common.AuditLogService;
import com.knowcache.common.BizException;
import com.knowcache.llm.FaultInjectionState;
import com.knowcache.llm.FaultInjectionState.Fault;
import com.knowcache.security.RequireRoles;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Locale;

/**
 * F07 故障注入开关（契约 PM 扩展端点，ADMIN）：
 * <ul>
 *   <li>POST /api/admin/fault-injection —— {fault, enabled}，fault ∈
 *       LLM_TIMEOUT|LLM_ERROR|RETRIEVAL_EMPTY|LLM_SLOW；</li>
 *   <li>GET 同路径 —— 返回当前状态 {fault, enabled}（无故障时 fault=null, enabled=false）。</li>
 * </ul>
 *
 * <p>状态是内存 {@code FaultInjectionState} Bean，重启即关；单故障模型，
 * 开新故障顶掉旧故障。开启后下一条提问即生效（由 AnswerService 消费）。</p>
 */
@RestController
@RequestMapping("/api/admin/fault-injection")
public class FaultInjectionController {

    private final FaultInjectionState state;
    private final AuditLogService auditLog;

    public FaultInjectionController(FaultInjectionState state, AuditLogService auditLog) {
        this.state = state;
        this.auditLog = auditLog;
    }

    public record FaultRequest(String fault, Boolean enabled) {
    }

    public record FaultView(String fault, boolean enabled) {
    }

    @GetMapping
    @RequireRoles({"ADMIN"})
    public ApiResponse<FaultView> current() {
        Fault active = state.active();
        return ApiResponse.ok(new FaultView(active == null ? null : active.name(), active != null));
    }

    @PostMapping
    @RequireRoles({"ADMIN"})
    public ApiResponse<FaultView> update(@RequestBody FaultRequest request) {
        Fault fault = Fault.parse(request == null ? null : request.fault());
        if (fault == null) {
            throw new BizException(40000,
                    "fault 非法，须为 LLM_TIMEOUT|LLM_ERROR|RETRIEVAL_EMPTY|LLM_SLOW");
        }
        boolean enabled = request.enabled() == null || request.enabled();
        if (enabled) {
            state.enable(fault);
            auditLog.log("FAULT_INJECTION_ON", "fault_injection", fault.name(), "开启故障注入");
        } else {
            state.disable(fault);
            auditLog.log("FAULT_INJECTION_OFF", "fault_injection", fault.name(), "关闭故障注入");
        }
        return ApiResponse.ok(new FaultView(fault.name().toUpperCase(Locale.ROOT), enabled));
    }
}
