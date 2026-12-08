package com.knowcache.controller;

import com.knowcache.common.ApiResponse;
import com.knowcache.security.RequireRoles;
import com.knowcache.service.ChatService;
import com.knowcache.service.ChatSessionService;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.Valid;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会话 / 消息 / 反馈端点（契约 F06/F09/F11）。
 *
 * <p>角色双层校验：security.AuthFilter 路径表是第一道防线，
 * 本类 {@code @RequireRoles} 是第二道，允许集合与契约 roles.matrix 一致。</p>
 *
 * <p>controller 只做参数绑定，业务与归属/状态机校验在 service，
 * 异常一律交给 GlobalExceptionHandler，不自行 try/catch 转 HTTP 状态。</p>
 */
@RestController
@RequestMapping("/api/chat")
@Validated
public class ChatController {

    private final ChatSessionService sessions;
    private final ChatService chat;

    public ChatController(ChatSessionService sessions, ChatService chat) {
        this.sessions = sessions;
        this.chat = chat;
    }

    public record CreateSessionRequest(String title) {
    }

    public record PostMessageRequest(@NotBlank(message = "不能为空") String content) {
    }

    public record FeedbackRequest(
            @NotBlank(message = "不能为空")
            @Pattern(regexp = "UP|DOWN", message = "须为 UP 或 DOWN") String rating) {
    }

    /** 建会话（USER）：owner=当前用户，status=ACTIVE，title 缺省「新会话」。 */
    @PostMapping("/sessions")
    @RequireRoles({"USER"})
    public ApiResponse<ChatSessionService.CreateView> createSession(
            @RequestBody(required = false) CreateSessionRequest request) {
        return sessions.create(request == null ? null : request.title());
    }

    /** 会话列表：USER 仅本人，AGENT/ADMIN/SUPERVISOR 全部；status 筛选 + 分页。 */
    @GetMapping("/sessions")
    public ApiResponse<ChatSessionService.PageView<ChatSessionService.SessionView>> listSessions(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return sessions.list(status, page, size);
    }

    /** 消息分页（id 升序）：归属本人或 AGENT/ADMIN/SUPERVISOR，否则 40300。 */
    @GetMapping("/sessions/{id}/messages")
    public ApiResponse<ChatSessionService.PageView<ChatSessionService.MessageView>> sessionMessages(
            @PathVariable("id") long id,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return sessions.messages(id, page, size);
    }

    /**
     * 发问（契约 v1.1）：USER 必须本人会话（否则 40300）；
     * AGENT 仅 HUMAN_ACTIVE 会话可代回（未接管 → 40900），同样走 RAG，用户侧 sender=AGENT。
     * 允许集合与 AuthFilter 路径表一致（USER + AGENT）。
     */
    @PostMapping("/sessions/{id}/messages")
    @RequireRoles({"USER", "AGENT"})
    public ApiResponse<ChatService.AskResponse> postMessage(
            @PathVariable("id") long id,
            @Valid @RequestBody PostMessageRequest request) {
        return chat.ask(id, request.content());
    }

    /** 转人工（USER，归属校验）：ACTIVE→WAITING_HUMAN，否则 40900；状态留 SYSTEM 消息。 */
    @PostMapping("/sessions/{id}/handoff")
    @RequireRoles({"USER"})
    public ApiResponse<ChatSessionService.StatusView> handoff(@PathVariable("id") long id) {
        return sessions.handoff(id);
    }

    /** 坐席接管（AGENT）：WAITING_HUMAN→HUMAN_ACTIVE，被抢先 → 40900；写审计。 */
    @PostMapping("/sessions/{id}/takeover")
    @RequireRoles({"AGENT"})
    public ApiResponse<ChatSessionService.TakeoverView> takeover(@PathVariable("id") long id) {
        return sessions.takeover(id);
    }

    /** 反馈（USER）：rating ∈ UP|DOWN，仅本人会话的 ASSISTANT 消息。 */
    @PostMapping("/messages/{id}/feedback")
    @RequireRoles({"USER"})
    public ApiResponse<ChatService.FeedbackView> feedback(
            @PathVariable("id") long id,
            @Valid @RequestBody FeedbackRequest request) {
        return chat.feedback(id, request.rating());
    }
}
