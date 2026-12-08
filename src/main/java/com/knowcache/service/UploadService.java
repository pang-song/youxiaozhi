package com.knowcache.service;

import com.knowcache.common.AuthContext;
import com.knowcache.common.BizException;
import com.knowcache.parser.DocumentParseException;
import com.knowcache.parser.DocumentParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Locale;
import java.util.UUID;

/**
 * 文档上传（F04 / D5）：
 *
 * <ul>
 *   <li>类型白名单 <b>.txt / .md / .pdf</b>，<b>DOCX 明确不支持 → 41300</b>；
 *       &gt;20MB → 41300；</li>
 *   <li>TXT/MD 直读 UTF-8，PDF 用 PDFBox 3.0.4 逐页提取；</li>
 *   <li>解析成功 → 建 <b>OFFLINE</b>（待发布）文档 + 分块 + 向量化，
 *       chunk published=0（发布时才置 1）；</li>
 *   <li>解析失败 → 写 parse_error 并<b>仍返回 200 + 记录</b>，不打成 500；</li>
 *   <li>向量化失败 → 分块/向量化在事务外完成，失败则整个入库事务不启动，
 *       降级为「parse_error 记录 + 0 chunk」，保证 doc 行与 chunk 行一致、无半截数据。</li>
 * </ul>
 *
 * <p>原始文件另存一份到系统临时目录（仓库外），供 {@code reparse} 重新解析原文；
 * 该副本丢失时重解析回退为「按现有 chunk 拼回正文」。</p>
 */
@Service
public class UploadService {

    private static final Logger log = LoggerFactory.getLogger(UploadService.class);

    /** 契约上限：20MB。 */
    public static final long MAX_FILE_BYTES = 20L * 1024 * 1024;

    private static final String SOURCE_DIR_NAME = "knowcache-upload-src";

    private static final String INSERT_DOC_SQL = """
            INSERT INTO knowledge_document
              (title, source_type, source_key, status, chunk_count, parse_error, uploader_id, source_url)
            VALUES (?,?,?,'OFFLINE',0,?,?,NULL)""";

    private final JdbcTemplate jdbc;
    private final DocChunkService docChunkService;
    private final TransactionTemplate txTemplate;

    public UploadService(JdbcTemplate jdbc, DocChunkService docChunkService,
                         PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.docChunkService = docChunkService;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    /** 上传结果（契约 POST /api/knowledge/documents 的 data）。 */
    public record UploadResult(Long id, String title, String sourceType, String status,
                               int chunkCount, String parseError) {
    }

    public UploadResult upload(MultipartFile file, String titleOverride) {
        AuthContext.requireUser();

        if (file == null || file.isEmpty()) {
            throw new BizException(40000, "file 不能为空");
        }
        String originalName = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String extension = DocumentParser.extensionOf(originalName);
        if (extension.isEmpty()) {
            throw new BizException(41300, "文件类型不允许：缺少扩展名，仅支持 .txt / .md / .pdf");
        }
        if ("docx".equals(extension)) {
            throw new BizException(41300,
                    "DOCX 不支持（F04 范围边界），请先转换为 .md / .txt 或 .pdf 后上传");
        }
        if (!DocumentParser.SUPPORTED_EXTENSIONS.contains(extension)) {
            throw new BizException(41300,
                    "文件类型不允许 ." + extension + "，仅支持 .txt / .md / .pdf");
        }
        long size = file.getSize();
        if (size > MAX_FILE_BYTES) {
            throw new BizException(41300, "文件超过 20MB 上限（当前 "
                    + (size / (1024 * 1024)) + "MB）");
        }
        if (size == 0) {
            throw new BizException(40000, "文件内容为空");
        }

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BizException(40000, "读取上传文件失败: " + e.getMessage());
        }

        String sourceType = extension.toUpperCase(Locale.ROOT);
        String sourceKey = "upload:" + UUID.randomUUID();
        String resolvedTitle = titleOverride != null && !titleOverride.isBlank()
                ? titleOverride.trim()
                : DocumentParser.stripExtension(originalName);
        final String title = resolvedTitle.isBlank() ? "未命名文档" : resolvedTitle;
        Long uploaderId = AuthContext.requireUser().id();
        storeSource(sourceKey, bytes);

        // 1) 解析
        String text;
        try {
            text = DocumentParser.parse(extension, bytes);
        } catch (DocumentParseException e) {
            log.warn("文档解析失败 title={}: {}", title, e.getMessage());
            return failureRecord(title, sourceType, sourceKey, uploaderId, e.getMessage());
        }

        // 2) 分块 + 向量化（事务外：失败不落任何 doc/chunk 行）
        DocChunkService.Prepared prepared;
        try {
            prepared = docChunkService.prepare(title, sourceKey, null, text);
        } catch (Exception e) {
            log.warn("文档向量化失败 title={}: {}", title, e.getMessage());
            return failureRecord(title, sourceType, sourceKey, uploaderId,
                    "向量化失败: " + e.getMessage());
        }
        if (prepared.drafts().isEmpty()) {
            return failureRecord(title, sourceType, sourceKey, uploaderId, "解析结果为空，未生成任何知识块");
        }

        // 3) 事务内建 doc 行 + chunk 行（published=0，待发布）
        try {
            Long docId = txTemplate.execute(status -> {
                long id = insertDocument(title, sourceType, sourceKey, uploaderId, null);
                docChunkService.insertChunks(id, prepared, false);
                jdbc.update("UPDATE knowledge_document SET chunk_count = ? WHERE id = ?",
                        prepared.drafts().size(), id);
                return id;
            });
            log.info("文档上传成功 id={} title={} chunks={}", docId, title, prepared.drafts().size());
            return new UploadResult(docId, title, sourceType, "OFFLINE",
                    prepared.drafts().size(), null);
        } catch (Exception e) {
            log.error("文档入库失败 title={}", title, e);
            return failureRecord(title, sourceType, sourceKey, uploaderId,
                    "入库失败: " + e.getMessage());
        }
    }

    /** 解析/向量化失败：仍建 200 + 记录（chunkCount=0，无 chunk 行）。 */
    private UploadResult failureRecord(String title, String sourceType, String sourceKey,
                                       Long uploaderId, String reason) {
        String parseError = cut(reason, 512);
        Long id = insertDocument(title, sourceType, sourceKey, uploaderId, parseError);
        return new UploadResult(id, title, sourceType, "OFFLINE", 0, parseError);
    }

    private Long insertDocument(String title, String sourceType, String sourceKey,
                                Long uploaderId, String parseError) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(INSERT_DOC_SQL, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, title);
            ps.setString(2, sourceType);
            ps.setString(3, sourceKey);
            ps.setString(4, parseError);
            if (uploaderId == null) {
                ps.setNull(5, java.sql.Types.BIGINT);
            } else {
                ps.setLong(5, uploaderId);
            }
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("插入 knowledge_document 后未取回自增 id");
        }
        return key.longValue();
    }

    // ------------------------------------------------------------------
    // 原始文件副本（仓库外，供 reparse 用）
    // ------------------------------------------------------------------

    /** 原始文件副本路径（不存在表示副本已丢失，重解析回退到 chunk 拼接）。 */
    public static Path sourcePath(String sourceKey) {
        if (sourceKey == null || sourceKey.isBlank()) {
            return null;
        }
        return Paths.get(System.getProperty("java.io.tmpdir"), SOURCE_DIR_NAME,
                sourceKey.replace(':', '_'));
    }

    private static void storeSource(String sourceKey, byte[] bytes) {
        Path path = sourcePath(sourceKey);
        if (path == null) {
            return;
        }
        try {
            Files.createDirectories(path.getParent());
            Files.write(path, bytes);
        } catch (IOException e) {
            // 副本只是重解析的加分项，失败不阻断上传
            log.warn("保存原始文件副本失败 {}: {}", path, e.getMessage());
        }
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
