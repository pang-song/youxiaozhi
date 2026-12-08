package com.knowcache.controller;

import com.knowcache.common.ApiResponse;
import com.knowcache.security.RequireRoles;
import com.knowcache.service.TicketService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工单（契约 F10）：
 *
 * <ul>
 *   <li>POST /api/tickets —— USER 创建，初始 OPEN，写 ticket_history；</li>
 *   <li>GET /api/tickets —— USER 仅本人创建；AGENT/ADMIN/SUPERVISOR 全部；</li>
 *   <li>PATCH /api/tickets/{id}/status —— AGENT/SUPERVISOR，合法流转才放行（非法 40900）。</li>
 * </ul>
 *
 * <p>会话页「一键转工单」= 前端直接 POST /api/tickets 带 sessionId，无独立端点。</p>
 */
@RestController
@RequestMapping("/api/tickets")
public class TicketController {

    private final TicketService ticketService;

    public TicketController(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    /** 创建请求（category ∈ 10 业务域词且可空；priority ∈ LOW/MEDIUM/HIGH/URGENT，缺省 MEDIUM）。 */
    public record CreateTicketRequest(
            @NotBlank String title,
            String content,
            String category,
            String priority,
            Long sessionId) {
    }

    /** 状态流转请求。 */
    public record PatchStatusRequest(@NotBlank String targetStatus, String remark) {
    }

    @PostMapping
    @RequireRoles({"USER"})
    public ApiResponse<TicketService.TicketListItem> create(@Valid @RequestBody CreateTicketRequest request) {
        return ApiResponse.ok(ticketService.create(
                request.sessionId(), request.title(), request.category(),
                request.priority(), request.content()));
    }

    @GetMapping
    @RequireRoles({"ADMIN", "AGENT", "USER", "SUPERVISOR"})
    public ApiResponse<TicketService.PageData<TicketService.TicketListItem>> list(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "priority", required = false) String priority,
            @RequestParam(value = "category", required = false) String category) {
        return ApiResponse.ok(ticketService.list(status, priority, category, page, size));
    }

    @PatchMapping("/{id}/status")
    @RequireRoles({"AGENT", "SUPERVISOR"})
    public ApiResponse<TicketService.StatusChangeResult> changeStatus(
            @PathVariable("id") long id, @Valid @RequestBody PatchStatusRequest request) {
        return ApiResponse.ok(ticketService.changeStatus(id, request.targetStatus(), request.remark()));
    }

    /** 完整状态留痕（契约 v1.1；USER 仅本人创建，越权 40300，由 service 归属校验）。 */
    @GetMapping("/{id}/history")
    @RequireRoles({"ADMIN", "AGENT", "SUPERVISOR", "USER"})
    public ApiResponse<java.util.List<TicketService.HistoryEntry>> history(@PathVariable("id") long id) {
        return ApiResponse.ok(ticketService.history(id));
    }
}
