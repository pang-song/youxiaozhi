package com.knowcache.service;

import com.knowcache.common.AuditLogService;
import com.knowcache.common.AuthContext;
import com.knowcache.parser.DocumentParseException;
import com.knowcache.parser.DocumentParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * 知识文档管理（F03）：
 *
 * <ul>
 *   <li>列表：分页 + status 筛选 + 标题 keyword 模糊 + sort（updatedAtDesc 默认 / createdAtDesc）；</li>
 *   <li>详情：含 chunkCount、业务分类、uploader、parseError，不存在 → 40400；</li>
 *   <li>发布 OFFLINE→PUBLISHED（重复发布 → 40900）+ chunk.published=1 + 审计 DOCUMENT_PUBLISH；</li>
 *   <li>下线 PUBLISHED→OFFLINE（重复下线 → 40900）+ chunk.published=0（向量保留）+ 审计 DOCUMENT_OFFLINE；</li>
 *   <li>重解析：重新分块 + 向量化，(doc_id,seq) 幂等重建，<b>status 不变</b> + 审计 DOCUMENT_REPARSE。</li>
 * </ul>
 *
 * <p>非法状态流转统一抛 {@link IllegalStateException} → 全局处理器映射 40900。</p>
 */
@Service
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    private static final String STATUS_PUBLISHED = "PUBLISHED";
    private static final String STATUS_OFFLINE = "OFFLINE";

    private static final String LIST_COUNT_SQL =
            "SELECT COUNT(*) FROM knowledge_document";
    private static final String LIST_SQL = """
            SELECT id, title, source_type, status, chunk_count, business_category, business_point,
                   effective_period, source_url, published_at, created_at, updated_at
            FROM knowledge_document
            """;
    private static final String DETAIL_SQL = """
            SELECT d.id, d.title, d.source_type, d.source_key, d.status, d.chunk_count,
                   d.business_category, d.business_point, d.effective_period, d.source_url,
                   d.published_at, d.parse_error, d.created_at, d.updated_at,
                   u.username AS uploader
            FROM knowledge_document d
            LEFT JOIN sys_user u ON u.id = d.uploader_id
            WHERE d.id = ?
            """;

    private final JdbcTemplate jdbc;
    private final AuditLogService auditLog;
    private final DocChunkService docChunkService;

    public DocumentService(JdbcTemplate jdbc, AuditLogService auditLog, DocChunkService docChunkService) {
        this.jdbc = jdbc;
        this.auditLog = auditLog;
        this.docChunkService = docChunkService;
    }

    // ------------------------------------------------------------------
    // 视图
    // ------------------------------------------------------------------

    public record DocumentListItem(Long id, String title, String sourceType, String status,
                                   int chunkCount, String businessCategory, String businessPoint,
                                   String effectivePeriod, String sourceUrl, LocalDate publishedAt,
                                   LocalDateTime updatedAt) {
    }

    public record DocumentDetail(Long id, String title, String sourceType, String status,
                                 int chunkCount, String businessCategory, String businessPoint,
                                 String effectivePeriod, String sourceUrl, LocalDate publishedAt,
                                 String uploader, String parseError,
                                 LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record PageData<T>(int total, List<T> list) {
    }

    public record StatusResult(Long id, String status) {
    }

    public record ReparseResult(Long id, int chunkCount, String status) {
    }

    // ------------------------------------------------------------------
    // 列表 / 详情
    // ------------------------------------------------------------------

    public PageData<DocumentListItem> list(String status, String keyword, String sort, int page, int size) {
        AuthContext.requireUser();
        int pageNo = Math.max(1, page);
        int pageSize = size <= 0 ? 20 : Math.min(size, 100);

        StringBuilder where = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            String normalized = status.trim().toUpperCase(Locale.ROOT);
            if (!STATUS_PUBLISHED.equals(normalized) && !STATUS_OFFLINE.equals(normalized)) {
                throw new com.knowcache.common.BizException(40000,
                        "status 仅支持 PUBLISHED / OFFLINE");
            }
            where.append(" WHERE status = ?");
            args.add(normalized);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(where.length() == 0 ? " WHERE " : " AND ");
            where.append("title LIKE ?");
            args.add("%" + keyword.trim() + "%");
        }
        String orderBy = switch (sort == null || sort.isBlank() ? "updatedAtDesc" : sort.trim()) {
            case "updatedAtDesc" -> " ORDER BY updated_at DESC, id DESC";
            case "createdAtDesc" -> " ORDER BY created_at DESC, id DESC";
            default -> throw new com.knowcache.common.BizException(40000,
                    "sort 仅支持 updatedAtDesc / createdAtDesc");
        };

        Long total = jdbc.queryForObject(LIST_COUNT_SQL + where, Long.class, args.toArray());
        List<Object> dataArgs = new ArrayList<>(args);
        String dataSql = LIST_SQL + where + orderBy + " LIMIT ? OFFSET ?";
        dataArgs.add(pageSize);
        dataArgs.add((pageNo - 1) * pageSize);
        List<DocumentListItem> list = jdbc.query(dataSql, DocumentService::mapListItem, dataArgs.toArray());
        return new PageData<>(total == null ? 0 : total.intValue(), list);
    }

    public DocumentDetail detail(long id) {
        AuthContext.requireUser();
        List<DocumentDetail> rows = jdbc.query(DETAIL_SQL, DocumentService::mapDetail, id);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("知识文档不存在: " + id);
        }
        return rows.get(0);
    }

    // ------------------------------------------------------------------
    // 发布 / 下线 / 重解析
    // ------------------------------------------------------------------

    public StatusResult publish(long id) {
        AuthContext.requireRole("KB_EDITOR");
        DocumentRow row = requireRow(id);
        if (STATUS_PUBLISHED.equals(row.status())) {
            throw new IllegalStateException("文档已是 PUBLISHED 状态，禁止重复发布 (id=" + id + ")");
        }
        if (!STATUS_OFFLINE.equals(row.status())) {
            throw new IllegalStateException("文档状态 " + row.status() + " 不允许发布 (id=" + id + ")");
        }
        int updated = jdbc.update(
                "UPDATE knowledge_document SET status = ? WHERE id = ? AND status = ?",
                STATUS_PUBLISHED, id, STATUS_OFFLINE);
        if (updated == 0) {
            throw new IllegalStateException("文档状态已变化，请刷新后重试 (id=" + id + ")");
        }
        jdbc.update("UPDATE document_chunk SET published = 1 WHERE doc_id = ?", id);
        auditLog.log("DOCUMENT_PUBLISH", "knowledge_document", String.valueOf(id),
                "发布文档：" + row.title());
        log.info("文档发布 id={} title={}", id, row.title());
        return new StatusResult(id, STATUS_PUBLISHED);
    }

    public StatusResult offline(long id) {
        AuthContext.requireRole("KB_EDITOR");
        DocumentRow row = requireRow(id);
        if (STATUS_OFFLINE.equals(row.status())) {
            throw new IllegalStateException("文档已是 OFFLINE 状态，禁止重复下线 (id=" + id + ")");
        }
        if (!STATUS_PUBLISHED.equals(row.status())) {
            throw new IllegalStateException("文档状态 " + row.status() + " 不允许下线 (id=" + id + ")");
        }
        int updated = jdbc.update(
                "UPDATE knowledge_document SET status = ? WHERE id = ? AND status = ?",
                STATUS_OFFLINE, id, STATUS_PUBLISHED);
        if (updated == 0) {
            throw new IllegalStateException("文档状态已变化，请刷新后重试 (id=" + id + ")");
        }
        // 向量保留，仅置 published=0 使其不参与检索
        jdbc.update("UPDATE document_chunk SET published = 0 WHERE doc_id = ?", id);
        auditLog.log("DOCUMENT_OFFLINE", "knowledge_document", String.valueOf(id),
                "下线文档：" + row.title());
        log.info("文档下线 id={} title={}", id, row.title());
        return new StatusResult(id, STATUS_OFFLINE);
    }

    /**
     * 重新分块 + 向量化：(doc_id, seq) 幂等重建，chunk_count 更新，<b>status 不变</b>。
     *
     * <p>源文本优先取上传时保存的原始文件副本；副本缺失时按现有 chunk 拼回正文。</p>
     *
     * <p>失败语义：不动旧 chunk（事务回滚），把原因写进 parse_error，
     * 仍返回 200 + 当前 chunkCount/status。</p>
     */
    public ReparseResult reparse(long id) {
        AuthContext.requireRole("KB_EDITOR");
        DocumentRow row = requireRow(id);

        String text = resolveSourceText(row);
        if (text == null || text.isBlank()) {
            setParseError(id, "无法获取源文本：原始文件副本缺失且无可重建的 chunk");
            auditLog.log("DOCUMENT_REPARSE", "knowledge_document", String.valueOf(id),
                    "重解析失败：无可重建的源文本（" + row.title() + "）");
            return new ReparseResult(id, row.chunkCount(), row.status());
        }

        DocChunkService.Prepared prepared;
        try {
            prepared = docChunkService.prepare(row.title(), row.sourceKey(), row.sourceUrl(), text);
        } catch (Exception e) {
            setParseError(id, "重新解析失败: " + e.getMessage());
            auditLog.log("DOCUMENT_REPARSE", "knowledge_document", String.valueOf(id),
                    "重解析失败：" + e.getMessage() + "（" + row.title() + "）");
            log.warn("重解析失败 id={}: {}", id, e.getMessage());
            return new ReparseResult(id, row.chunkCount(), row.status());
        }
        if (prepared.drafts().isEmpty()) {
            setParseError(id, "重新解析结果为空，未生成任何知识块");
            auditLog.log("DOCUMENT_REPARSE", "knowledge_document", String.valueOf(id),
                    "重解析失败：结果为空（" + row.title() + "）");
            return new ReparseResult(id, row.chunkCount(), row.status());
        }

        try {
            boolean published = STATUS_PUBLISHED.equals(row.status());
            int chunkCount = docChunkService.rebuild(id, prepared, published);
            clearParseError(id);
            auditLog.log("DOCUMENT_REPARSE", "knowledge_document", String.valueOf(id),
                    "重新分块+向量化完成，chunkCount=" + chunkCount + "，status=" + row.status());
            log.info("重解析完成 id={} chunks={} status 不变={}", id, chunkCount, row.status());
            return new ReparseResult(id, chunkCount, row.status());
        } catch (Exception e) {
            setParseError(id, "重新解析失败: " + e.getMessage());
            auditLog.log("DOCUMENT_REPARSE", "knowledge_document", String.valueOf(id),
                    "重解析失败：" + e.getMessage() + "（" + row.title() + "）");
            log.error("重解析入库失败 id={}", id, e);
            return new ReparseResult(id, row.chunkCount(), row.status());
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private record DocumentRow(long id, String title, String sourceKey, String sourceType,
                               String sourceUrl, String status, int chunkCount) {
    }

    private DocumentRow requireRow(long id) {
        List<DocumentRow> rows = jdbc.query(
                "SELECT id, title, source_key, source_type, source_url, status, chunk_count "
                        + "FROM knowledge_document WHERE id = ?",
                (rs, rowNum) -> new DocumentRow(
                        rs.getLong("id"),
                        rs.getString("title"),
                        rs.getString("source_key"),
                        rs.getString("source_type"),
                        rs.getString("source_url"),
                        rs.getString("status"),
                        rs.getInt("chunk_count")),
                id);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("知识文档不存在: " + id);
        }
        return rows.get(0);
    }

    /** 上传副本 → 否则按 chunk 拼回正文。 */
    private String resolveSourceText(DocumentRow row) {
        Path stored = UploadService.sourcePath(row.sourceKey());
        if (stored != null && Files.isRegularFile(stored)) {
            String ext = row.sourceType() == null ? "" : row.sourceType().trim().toLowerCase(Locale.ROOT);
            if (DocumentParser.SUPPORTED_EXTENSIONS.contains(ext)) {
                try {
                    return DocumentParser.parse(ext, Files.readAllBytes(stored));
                } catch (DocumentParseException | java.io.IOException e) {
                    log.warn("原始文件副本解析失败，回退到 chunk 拼接 docId={}: {}", row.id(), e.getMessage());
                }
            }
        }
        List<String> contents = jdbc.queryForList(
                "SELECT content FROM document_chunk WHERE doc_id = ? ORDER BY seq",
                String.class, row.id());
        return String.join("\n\n", contents);
    }

    private void setParseError(long id, String reason) {
        String value = reason == null ? null
                : (reason.length() <= 512 ? reason : reason.substring(0, 512));
        jdbc.update("UPDATE knowledge_document SET parse_error = ? WHERE id = ?", value, id);
    }

    private void clearParseError(long id) {
        jdbc.update("UPDATE knowledge_document SET parse_error = NULL WHERE id = ?", id);
    }

    private static DocumentListItem mapListItem(ResultSet rs, int rowNum) throws SQLException {
        return new DocumentListItem(
                rs.getLong("id"),
                rs.getString("title"),
                rs.getString("source_type"),
                rs.getString("status"),
                rs.getInt("chunk_count"),
                rs.getString("business_category"),
                rs.getString("business_point"),
                rs.getString("effective_period"),
                rs.getString("source_url"),
                rs.getDate("published_at") == null ? null : rs.getDate("published_at").toLocalDate(),
                rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime());
    }

    private static DocumentDetail mapDetail(ResultSet rs, int rowNum) throws SQLException {
        return new DocumentDetail(
                rs.getLong("id"),
                rs.getString("title"),
                rs.getString("source_type"),
                rs.getString("status"),
                rs.getInt("chunk_count"),
                rs.getString("business_category"),
                rs.getString("business_point"),
                rs.getString("effective_period"),
                rs.getString("source_url"),
                rs.getDate("published_at") == null ? null : rs.getDate("published_at").toLocalDate(),
                rs.getString("uploader"),
                rs.getString("parse_error"),
                rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime());
    }
}
