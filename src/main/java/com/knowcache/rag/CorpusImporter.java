package com.knowcache.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 学校语料入库（W1b）：cleaning_manifest.jsonl → knowledge_document + document_chunk。
 *
 * <p>入库唯一依据是 W1a 产出的 cleaning_manifest.jsonl（任务书 §0.4 / D4）：
 * <ul>
 *   <li>{@code status=active} → knowledge_document.status=PUBLISHED，chunk published=1；</li>
 *   <li>{@code status=superseded|duplicate} → OFFLINE，chunk published=0（不参与检索）；</li>
 *   <li>business_domain/point/effective_period → business_category/business_point/effective_period。</li>
 * </ul>
 *
 * <p>幂等：文档行按 {@code source_key='corpus:<slug>'} upsert，重跑先删该文档的旧 chunk 再插。
 * 刻意不开整体事务，每 100 行一次批提交（沿用 ChunkImporter 的做法），半截数据可重跑修复。
 */
@Component
public class CorpusImporter {

    private static final Logger log = LoggerFactory.getLogger(CorpusImporter.class);

    /** 旧 Redis 语料的 source_key，--reset 只清这一份，绝不误删别的。 */
    private static final String REDIS_SOURCE_KEY = "redis-docs";
    private static final String DOC_SOURCE_TYPE = "MD";
    private static final String DOC_KEY_PREFIX = "corpus:";

    /** 向量化批量：与 OnnxEmbeddingClient 内部 BATCH_SIZE 对齐。 */
    private static final int EMBED_BATCH = 8;
    /** 每多少行执行一次 jdbc.batchUpdate。 */
    private static final int INSERT_BATCH = 100;
    /** 每入库多少 chunk 打一次进度日志。 */
    private static final int PROGRESS_EVERY = 500;

    private static final String RESET_CHUNKS_SQL =
            "DELETE FROM document_chunk WHERE doc_id IN "
                    + "(SELECT id FROM knowledge_document WHERE source_key = ?)";
    private static final String RESET_DOC_SQL =
            "DELETE FROM knowledge_document WHERE source_key = ?";
    private static final String SELECT_DOC_SQL =
            "SELECT id FROM knowledge_document WHERE source_key = ? LIMIT 1";
    private static final String INSERT_DOC_SQL =
            "INSERT INTO knowledge_document(title, source_type, source_key, status, chunk_count, "
                    + "source_url, published_at, business_category, business_point, effective_period) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String UPDATE_DOC_SQL =
            "UPDATE knowledge_document SET title = ?, source_type = ?, status = ?, chunk_count = ?, "
                    + "source_url = ?, published_at = ?, business_category = ?, business_point = ?, "
                    + "effective_period = ? WHERE id = ?";
    private static final String DELETE_DOC_CHUNKS_SQL =
            "DELETE FROM document_chunk WHERE doc_id = ?";
    /** D8：search_text = page_title + ' ' + heading + ' ' + content。 */
    private static final String INSERT_CHUNK_SQL =
            "INSERT INTO document_chunk(doc_id, seq, source_key, page_title, heading, content, "
                    + "search_text, source_url, anchor, published, embedding) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, VEC_FromText(?))";

    private final JdbcTemplate jdbc;
    private final EmbeddingClient embedder;
    private final ObjectMapper mapper = new ObjectMapper();

    public CorpusImporter(JdbcTemplate jdbc, EmbeddingClient embedder) {
        this.jdbc = jdbc;
        this.embedder = embedder;
    }

    /**
     * 导入语料。
     *
     * @param manifestPath cleaning_manifest.jsonl（每行一个 slug 的清洗结论）
     * @param corpusRoot   语料根目录，按 {@code <根>/<栏目>/<slug>.md} 反查 md 文件
     * @param limit        最多导入的文档数，&lt;= 0 表示全量
     * @param only         "all"（默认）或 "active"（只导 active）
     * @param reset        先清掉旧 Redis 语料（只删 source_key='redis-docs'）
     */
    public CorpusImportResult importManifest(Path manifestPath, Path corpusRoot, int limit,
                                             String only, boolean reset) {
        long start = System.currentTimeMillis();
        if (!"all".equals(only) && !"active".equals(only)) {
            throw new IllegalArgumentException("--only 只支持 active|all，收到: " + only);
        }
        if (!Files.isRegularFile(manifestPath)) {
            throw new IllegalStateException("manifest 不存在（W1a 清洗未完成或路径错误）: " + manifestPath);
        }

        if (reset) {
            resetRedisCorpus();
        }

        Map<String, Path> slugIndex = indexCorpus(corpusRoot);
        log.info("语料索引就绪：root={}，md 文件 {} 个", corpusRoot, slugIndex.size());

        Batch batch = new Batch();
        int docs = 0;
        int publishedDocs = 0;
        int offlineDocs = 0;
        int skippedByOnly = 0;

        try (BufferedReader reader = Files.newBufferedReader(manifestPath, StandardCharsets.UTF_8)) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                JsonNode row;
                try {
                    row = mapper.readTree(line);
                } catch (Exception e) {
                    throw new IllegalStateException("manifest 第 " + lineNo + " 行不是合法 JSON: " + e.getMessage(), e);
                }
                String slug = requiredText(row, "slug", lineNo);
                String status = requiredText(row, "status", lineNo);
                if (!isActive(status) && !"superseded".equals(status) && !"duplicate".equals(status)) {
                    throw new IllegalStateException("manifest 第 " + lineNo + " 行 status 非法（active|superseded|duplicate）: " + status);
                }
                if ("active".equals(only) && !isActive(status)) {
                    skippedByOnly++;
                    continue;
                }
                if (limit > 0 && docs >= limit) {
                    break;
                }

                Path mdPath = slugIndex.get(slug);
                if (mdPath == null) {
                    throw new IllegalStateException("manifest 第 " + lineNo + " 行 slug 在语料目录下找不到 md: " + slug);
                }
                MarkdownChunker.Parsed parsed;
                List<MarkdownChunker.Chunk> chunks;
                try {
                    parsed = MarkdownChunker.parse(Files.readString(mdPath, StandardCharsets.UTF_8));
                } catch (IOException e) {
                    throw new IllegalStateException("读取语料 md 失败: " + mdPath, e);
                }
                chunks = MarkdownChunker.chunk(parsed.body());
                if (chunks.isEmpty()) {
                    // 空正文也要落一条（用标题兜底），保证 manifest 493/493 覆盖。
                    String fallback = parsed.title() != null ? parsed.title() : slug;
                    chunks = List.of(new MarkdownChunker.Chunk("", fallback));
                }

                String docStatus = isActive(status) ? "PUBLISHED" : "OFFLINE";
                String sourceKey = DOC_KEY_PREFIX + slug;
                String title = firstNonBlank(parsed.title(), text(row, "title"), slug);
                String sourceUrl = firstNonBlank(parsed.url(), text(row, "url"));
                Date publishedAt = parseDate(firstNonBlank(parsed.published(), text(row, "published")),
                        slug, lineNo);
                String category = cut(text(row, "business_domain"), 64);
                String point = cut(text(row, "business_point"), 64);
                String period = cut(text(row, "effective_period"), 32);

                long docId = upsertDocument(sourceKey, title, docStatus, chunks.size(),
                        cut(sourceUrl, 1024), publishedAt, category, point, period);
                // 幂等：删掉该文档旧 chunk（uk(doc_id,seq)/uk(source_key) 才不冲突）。
                jdbc.update(DELETE_DOC_CHUNKS_SQL, docId);

                for (int seq = 0; seq < chunks.size(); seq++) {
                    MarkdownChunker.Chunk chunk = chunks.get(seq);
                    String heading = cut(chunk.heading(), 512);
                    String pageTitle = cut(title, 512);
                    String searchText = searchText(pageTitle, heading, chunk.content());
                    String embedText = pageTitle == null || pageTitle.isBlank()
                            ? chunk.content()
                            : pageTitle + "\n" + chunk.content();
                    batch.queue(new Draft(docId, seq, cut(sourceKey + "#" + seq, 512), pageTitle,
                            heading, chunk.content(), searchText, cut(sourceUrl, 1024),
                            "PUBLISHED".equals(docStatus) ? 1 : 0, embedText));
                }

                docs++;
                if (isActive(status)) {
                    publishedDocs++;
                } else {
                    offlineDocs++;
                }
                log.debug("已排队文档 {}/{}：{}（{}，{} chunk）", docs, slug, title, docStatus, chunks.size());
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取 manifest 失败: " + manifestPath, e);
        }

        batch.finish();

        long millis = System.currentTimeMillis() - start;
        double rate = millis == 0 ? 0 : batch.inserted * 1000.0 / millis;
        log.info("语料入库完成：docs={}（PUBLISHED={}, OFFLINE={}），chunks={}，跳过（--only）={}，"
                        + "耗时={}ms（{}/s）",
                docs, publishedDocs, offlineDocs, batch.inserted, skippedByOnly, millis,
                String.format("%.1f", rate));
        return new CorpusImportResult(docs, publishedDocs, offlineDocs, batch.inserted, millis);
    }

    /**
     * 只分块不入库：遍历语料目录统计 chunk 数，给全量预估用（只读，不碰 DB）。
     *
     * @return [文件数, chunk 数]
     */
    public long[] previewChunkCount(Path corpusRoot) {
        Map<String, Path> slugIndex = indexCorpus(corpusRoot);
        long files = 0;
        long chunks = 0;
        for (Path md : slugIndex.values()) {
            try {
                files++;
                List<MarkdownChunker.Chunk> list =
                        MarkdownChunker.chunk(MarkdownChunker.parse(Files.readString(md, StandardCharsets.UTF_8)).body());
                chunks += list.isEmpty() ? 1 : list.size();
            } catch (IOException e) {
                log.warn("预统计读取失败: {}", md);
            }
        }
        return new long[]{files, chunks};
    }

    /** --reset：只清旧 Redis 语料（chunk + document 行），其它数据一律不碰。 */
    private void resetRedisCorpus() {
        int chunkRows = jdbc.update(RESET_CHUNKS_SQL, REDIS_SOURCE_KEY);
        int docRows = jdbc.update(RESET_DOC_SQL, REDIS_SOURCE_KEY);
        log.info("--reset：已清理旧 Redis 语料（source_key={}）：chunk {} 行，document {} 行",
                REDIS_SOURCE_KEY, chunkRows, docRows);
    }

    /** slug → md 文件路径索引（遍历语料根目录下的栏目子目录）。 */
    private Map<String, Path> indexCorpus(Path corpusRoot) {
        if (!Files.isDirectory(corpusRoot)) {
            throw new IllegalStateException("语料目录不存在: " + corpusRoot);
        }
        Map<String, Path> index = new HashMap<>();
        try (Stream<Path> walk = Files.walk(corpusRoot)) {
            walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".md"))
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        String slug = name.substring(0, name.length() - 3);
                        Path existing = index.putIfAbsent(slug, p);
                        if (existing != null && !existing.equals(p)) {
                            log.warn("slug 冲突，保留先发现的文件：{} -> {}（忽略 {}）", slug, existing, p);
                        }
                    });
        } catch (IOException e) {
            throw new IllegalStateException("遍历语料目录失败: " + corpusRoot, e);
        }
        return index;
    }

    private long upsertDocument(String sourceKey, String title, String status, int chunkCount,
                                String sourceUrl, Date publishedAt, String category, String point,
                                String period) {
        List<Long> ids = jdbc.queryForList(SELECT_DOC_SQL, Long.class, sourceKey);
        if (!ids.isEmpty()) {
            long id = ids.get(0);
            jdbc.update(UPDATE_DOC_SQL, cut(title, 512), DOC_SOURCE_TYPE, status, chunkCount,
                    sourceUrl, publishedAt, category, point, period, id);
            return id;
        }
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(INSERT_DOC_SQL, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, cut(title, 512));
            ps.setString(2, DOC_SOURCE_TYPE);
            ps.setString(3, sourceKey);
            ps.setString(4, status);
            ps.setInt(5, chunkCount);
            ps.setString(6, sourceUrl);
            ps.setDate(7, publishedAt);
            ps.setString(8, category);
            ps.setString(9, point);
            ps.setString(10, period);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("插入 knowledge_document 后未取回自增 id: " + sourceKey);
        }
        return key.longValue();
    }

    /** D8：search_text = page_title + ' ' + heading + ' ' + content（空段跳过）。 */
    private static String searchText(String pageTitle, String heading, String content) {
        StringBuilder sb = new StringBuilder();
        for (String part : new String[]{pageTitle, heading, content}) {
            if (part == null || part.isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(part.strip());
        }
        return sb.toString();
    }

    private static boolean isActive(String status) {
        return "active".equals(status);
    }

    private static String requiredText(JsonNode row, String field, int lineNo) {
        String value = text(row, field);
        if (value == null) {
            throw new IllegalStateException("manifest 第 " + lineNo + " 行缺字段 " + field);
        }
        return value;
    }

    private static String text(JsonNode row, String field) {
        JsonNode node = row.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        String value = node.asText("").strip();
        return value.isEmpty() ? null : value;
    }

    /** published 只认 yyyy-MM-dd；空 → NULL，非法 → 记警告后置 NULL（不拦整轮导入）。 */
    private static Date parseDate(String value, String slug, int lineNo) {
        if (value == null) {
            return null;
        }
        if (value.matches("\\d{4}-\\d{2}-\\d{2}")) {
            return Date.valueOf(value);
        }
        log.warn("published 格式非法（期望 yyyy-MM-dd），置 NULL：slug={}，line={}，值={}",
                slug, lineNo, value);
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String cut(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    /** 待向量化的 chunk 草稿。 */
    private record Draft(long docId, int seq, String sourceKey, String pageTitle, String heading,
                         String content, String searchText, String url, int published,
                         String embedText) {
    }

    /** 分批缓冲：向量 8 条/批，插入 100 行/批，进度每 500 chunk 一条日志。 */
    private final class Batch {
        private final List<Draft> pendingEmbed = new ArrayList<>();
        private final List<Object[]> rows = new ArrayList<>();
        private final long startedAt = System.currentTimeMillis();
        private int inserted = 0;
        private int nextProgressAt = PROGRESS_EVERY;

        void queue(Draft draft) {
            pendingEmbed.add(draft);
            if (pendingEmbed.size() >= EMBED_BATCH) {
                flushEmbed();
            }
        }

        private void flushEmbed() {
            if (pendingEmbed.isEmpty()) {
                return;
            }
            List<String> texts = new ArrayList<>(pendingEmbed.size());
            for (Draft draft : pendingEmbed) {
                texts.add(draft.embedText());
            }
            List<float[]> vectors = embedder.embedDocuments(texts);
            if (vectors == null || vectors.size() != pendingEmbed.size()) {
                throw new IllegalStateException("embedDocuments 返回条数不匹配: 期望 "
                        + pendingEmbed.size() + "，实际 "
                        + (vectors == null ? "null" : vectors.size()));
            }
            int dimension = embedder.dimension();
            for (int i = 0; i < pendingEmbed.size(); i++) {
                Draft draft = pendingEmbed.get(i);
                float[] vector = vectors.get(i);
                if (vector == null || vector.length != dimension) {
                    throw new IllegalStateException("向量维度异常: 期望 " + dimension + "，实际 "
                            + (vector == null ? "null" : vector.length)
                            + "，sourceKey=" + draft.sourceKey());
                }
                rows.add(new Object[]{
                        draft.docId(),
                        draft.seq(),
                        draft.sourceKey(),
                        draft.pageTitle(),
                        draft.heading(),
                        draft.content(),
                        draft.searchText(),
                        draft.url(),
                        draft.published(),
                        toVectorLiteral(vector)
                });
            }
            pendingEmbed.clear();
            if (rows.size() >= INSERT_BATCH) {
                flushRows();
            }
        }

        private void flushRows() {
            if (rows.isEmpty()) {
                return;
            }
            jdbc.batchUpdate(INSERT_CHUNK_SQL, rows);
            inserted += rows.size();
            rows.clear();
            if (inserted >= nextProgressAt) {
                long elapsed = System.currentTimeMillis() - startedAt;
                log.info("导入进度：已入库 {} chunk，用时 {}s，均 {}ms/chunk",
                        inserted, elapsed / 1000, inserted == 0 ? 0 : elapsed / inserted);
                nextProgressAt += PROGRESS_EVERY;
            }
        }

        void finish() {
            flushEmbed();
            flushRows();
        }
    }

    /** 把 float 向量转成 VEC_FromText 可解析的 "[f1,f2,...]"（与 ChunkImporter 一致）。 */
    private static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 12);
        sb.append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Float.toString(vector[i]));
        }
        sb.append(']');
        return sb.toString();
    }
}
