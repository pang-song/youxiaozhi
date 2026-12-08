package com.knowcache.controller;

import com.knowcache.common.ApiResponse;
import com.knowcache.security.RequireRoles;
import com.knowcache.service.DocumentService;
import com.knowcache.service.UploadService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 知识文档管理 + 上传（契约 F03/F04）。
 *
 * <p>角色为双层校验：security.AuthFilter 路径表（第一道）+ {@link RequireRoles} 注解（第二道），
 * 两处允许集合一致——GET 列表/详情 5 角色全放行，写操作仅 KB_EDITOR。</p>
 */
@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {

    private final DocumentService documentService;
    private final UploadService uploadService;

    public KnowledgeController(DocumentService documentService, UploadService uploadService) {
        this.documentService = documentService;
        this.uploadService = uploadService;
    }

    /** 列表（N06 必分页）：page/size/status/keyword/sort。 */
    @GetMapping("/documents")
    @RequireRoles({"ADMIN", "KB_EDITOR", "AGENT", "USER", "SUPERVISOR"})
    public ApiResponse<DocumentService.PageData<DocumentService.DocumentListItem>> list(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "sort", required = false) String sort) {
        return ApiResponse.ok(documentService.list(status, keyword, sort, page, size));
    }

    /** 详情：含 chunkCount、业务分类、uploader、parseError（F03）。 */
    @GetMapping("/documents/{id}")
    @RequireRoles({"ADMIN", "KB_EDITOR", "AGENT", "USER", "SUPERVISOR"})
    public ApiResponse<DocumentService.DocumentDetail> detail(@PathVariable("id") long id) {
        return ApiResponse.ok(documentService.detail(id));
    }

    /** 上传（F04/D5）：.txt/.md/.pdf，≤20MB，DOCX → 41300。 */
    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequireRoles({"KB_EDITOR"})
    public ApiResponse<UploadService.UploadResult> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "title", required = false) String title) {
        return ApiResponse.ok(uploadService.upload(file, title));
    }

    /** 发布 OFFLINE→PUBLISHED；已发布 → 40900。 */
    @PostMapping("/documents/{id}/publish")
    @RequireRoles({"KB_EDITOR"})
    public ApiResponse<DocumentService.StatusResult> publish(@PathVariable("id") long id) {
        return ApiResponse.ok(documentService.publish(id));
    }

    /** 下线 PUBLISHED→OFFLINE；已下线 → 40900。 */
    @PostMapping("/documents/{id}/offline")
    @RequireRoles({"KB_EDITOR"})
    public ApiResponse<DocumentService.StatusResult> offline(@PathVariable("id") long id) {
        return ApiResponse.ok(documentService.offline(id));
    }

    /** 重新分块 + 向量化（(doc_id,seq) 幂等，status 不变）。 */
    @PostMapping("/documents/{id}/reparse")
    @RequireRoles({"KB_EDITOR"})
    public ApiResponse<DocumentService.ReparseResult> reparse(@PathVariable("id") long id) {
        return ApiResponse.ok(documentService.reparse(id));
    }
}
