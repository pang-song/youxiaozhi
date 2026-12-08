package com.knowcache.controller;

import com.knowcache.common.ApiResponse;
import com.knowcache.security.RequireRoles;
import com.knowcache.service.ReportService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 报表（契约 F12）：数字来自真实表，响应必带 definition 口径说明（N08）。
 * 角色：SUPERVISOR / ADMIN（双层校验）。
 */
@RestController
@RequestMapping("/api/reports")
public class ReportController {

    private final ReportService reportService;

    public ReportController(ReportService reportService) {
        this.reportService = reportService;
    }

    /** 知识库使用：问答量 / 引用命中率 / 无答案率 / 满意度 / 平均响应时间。 */
    @GetMapping("/knowledge-usage")
    @RequireRoles({"SUPERVISOR", "ADMIN"})
    public ApiResponse<ReportService.KnowledgeUsage> knowledgeUsage(
            @RequestParam(value = "days", defaultValue = "7") int days) {
        return ApiResponse.ok(reportService.knowledgeUsage(days));
    }

    /** 模型调用：次数 / p50 / p95 / token / 估算费用 / 失败数。 */
    @GetMapping("/model-usage")
    @RequireRoles({"SUPERVISOR", "ADMIN"})
    public ApiResponse<ReportService.ModelUsage> modelUsage(
            @RequestParam(value = "days", defaultValue = "7") int days) {
        return ApiResponse.ok(reportService.modelUsage(days));
    }
}
