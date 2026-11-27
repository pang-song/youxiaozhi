package com.knowcache.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Redis 官方文档 NDJSON 快照导入器。
 *
 * 每一行是一个页面，页面内的每个 section 生成一个 chunk；过短的 section 合并到
 * 同页上一个 chunk，section 对应的 examples 以代码块形式追加到 chunk 尾部。
 */
@Component
public class ChunkImporter {

    private static final Logger log = LoggerFactory.getLogger(ChunkImporter.class);

    private static final String DOC_SOURCE_KEY = "redis-docs";
    private static final String DOC_TITLE = "Redis 官方文档（NDJSON 快照）";
    private static final String DOC_SOURCE_TYPE = "NDJSON";
    private static final String DOC_STATUS = "PUBLISHED";

    /** 短于此长度的 section 合并到上一个 chunk，避免碎片。 */
    private static final int MIN_MERGE_CHARS = 120;
    /** 单个 chunk 的内容上限。 */
    private static final int MAX_CONTENT_CHARS = 1200;
    /** 每次调用 embedding 的最大条数。 */
    private static final int EMBED_BATCH = 16;
    /** 每多少条 chunk 执行一次 jdbc.batchUpdate。 */
    private static final int INSERT_BATCH = 100;

    private static final String SELECT_DOC_SQL =
            "SELECT id FROM knowledge_document WHERE source_key = ? LIMIT 1";
    private static final String INSERT_DOC_SQL =
            "INSERT INTO knowledge_document(title, source_type, source_key, status, chunk_count) "
                    + "VALUES (?, ?, ?, ?, 0)";
    private static final String UPDATE_DOC_SQL =
            "UPDATE knowledge_document SET title = ?, source_type = ?, status = ?, chunk_count = ? WHERE id = ?";
    private static final String DELETE_DOC_CHUNKS_SQL =
            "DELETE FROM document_chunk WHERE doc_id = ?";
    private static final String DELETE_DOC_SQL =
            "DELETE FROM knowledge_document WHERE id = ?";
    private static final String INSERT_CHUNK_SQL =
            "INSERT INTO document_chunk(doc_id, seq, source_key, page_title, heading, content, source_url, anchor, published, embedding) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, VEC_FromText(?))";

    private final JdbcTemplate jdbc;
    private final EmbeddingClient embedder;
    private final ObjectMapper mapper = new ObjectMapper();

    public ChunkImporter(JdbcTemplate jdbc, EmbeddingClient embedder) {
        this.jdbc = jdbc;
        this.embedder = embedder;
    }

    /**
     * 导入 NDJSON（可 gzip）语料。
     *
     * @param limit 最多导入的 chunk 数，<= 0 表示全量
     * @param reset 先清空该语料的 chunk 与 document 行
     */
    @Transactional
    public ImportResult importFile(Path path, int limit, boolean reset) {
        long start = System.currentTimeMillis();

        Long existingDocId = findDocId();
        if (existingDocId != null) {
            // 重导入幂等：先清掉旧 chunk（uk_chunk_source 会与旧数据冲突）。
            jdbc.update(DELETE_DOC_CHUNKS_SQL, existingDocId);
            if (reset) {
                jdbc.update(DELETE_DOC_SQL, existingDocId);
                existingDocId = null;
            }
        }
        long docId = existingDocId != null ? existingDocId : insertDocument();

        Session session = new Session(docId);

        try (InputStream in = openMaybeGzip(path);
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            boolean stop = false;
            while (!stop && (line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                JsonNode page;
                try {
                    page = mapper.readTree(line);
                } catch (Exception e) {
                    session.parseFailures++;
                    continue;
                }
                if (page == null || !page.isObject()) {
                    session.parseFailures++;
                    continue;
                }
                if (!"content".equals(page.path("page_type").asText())) {
                    session.skippedNonContentPages++;
                    continue;
                }

                String pageId = page.path("id").asText("");
                if (pageId.isBlank()) {
                    session.skippedNonContentPages++;
                    continue;
                }
                String pageTitle = page.path("title").asText("");
                String pageUrl = blankToNull(page.path("url").asText(""));

                Map<String, List<JsonNode>> examplesBySection = new HashMap<>();
                for (JsonNode example : page.path("examples")) {
                    String sectionId = example.path("section_id").asText("");
                    if (!sectionId.isBlank()) {
                        examplesBySection.computeIfAbsent(sectionId, k -> new ArrayList<>()).add(example);
                    }
                }

                List<Draft> pageDrafts = new ArrayList<>();
                int position = 0;
                for (JsonNode section : page.path("sections")) {
                    position++;
                    if (limit > 0 && session.reserved >= limit) {
                        stop = true;
                        break;
                    }

                    String sectionId = section.path("id").asText("");
                    String anchor = sectionId.isBlank() ? "section-" + position : sectionId;
                    String heading = section.path("title").asText("");
                    String text = section.path("text").asText("");
                    String stripped = text.strip();
                    List<JsonNode> examples =
                            examplesBySection.getOrDefault(sectionId, List.of());

                    if (stripped.isEmpty()) {
                        session.skippedEmptySections++;
                        continue;
                    }
                    if ("[code example]".equals(stripped) && examples.isEmpty()) {
                        session.skippedEmptySections++;
                        continue;
                    }

                    if (stripped.length() < MIN_MERGE_CHARS && !pageDrafts.isEmpty()) {
                        pageDrafts.get(pageDrafts.size() - 1).merge(heading, stripped, examples);
                    } else {
                        Draft draft = new Draft(
                                pageId + "#" + anchor,
                                cut(heading, 512),
                                cut(anchor, 255),
                                pageUrl,
                                pageTitle);
                        draft.merge(heading, stripped, examples);
                        pageDrafts.add(draft);
                        session.reserved++;
                    }
                }

                session.addDrafts(pageDrafts);
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取语料失败: " + path, e);
        }

        session.finish();
        jdbc.update(UPDATE_DOC_SQL, DOC_TITLE, DOC_SOURCE_TYPE, DOC_STATUS, session.seq, docId);

        long millis = System.currentTimeMillis() - start;
        log.info("语料导入完成：docId={}, chunks={}, 解析失败={}, 跳过非内容页={}, 跳过空 section={}, 耗时={}ms",
                docId, session.seq, session.parseFailures, session.skippedNonContentPages,
                session.skippedEmptySections, millis);
        return new ImportResult(1, session.seq, millis);
    }

    private Long findDocId() {
        List<Long> ids = jdbc.queryForList(SELECT_DOC_SQL, Long.class, DOC_SOURCE_KEY);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private long insertDocument() {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(INSERT_DOC_SQL, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, DOC_TITLE);
            ps.setString(2, DOC_SOURCE_TYPE);
            ps.setString(3, DOC_SOURCE_KEY);
            ps.setString(4, DOC_STATUS);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("插入 knowledge_document 后未取回自增 id");
        }
        return key.longValue();
    }

    private static InputStream openMaybeGzip(Path path) throws IOException {
        InputStream raw = Files.newInputStream(path);
        PushbackInputStream in = new PushbackInputStream(new BufferedInputStream(raw), 2);
        try {
            int b1 = in.read();
            int b2 = in.read();
            if (b1 == 0x1f && b2 == 0x8b) {
                in.unread(b2);
                in.unread(b1);
                return new GZIPInputStream(in);
            }
            if (b2 != -1) {
                in.unread(b2);
            }
            if (b1 != -1) {
                in.unread(b1);
            }
            return in;
        } catch (IOException e) {
            in.close();
            throw e;
        }
    }

    /** 把 float 向量转成 VEC_FromText 可解析的 "[f1,f2,...]"。 */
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

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** 页面内单个 chunk 的草稿（可能已合并多个 section）。 */
    private static final class Draft {
        final String sourceKey;
        final String heading;
        final String anchor;
        final String url;
        final String pageTitle;
        final StringBuilder body = new StringBuilder();
        final List<String> exampleBlocks = new ArrayList<>();

        Draft(String sourceKey, String heading, String anchor, String url, String pageTitle) {
            this.sourceKey = sourceKey;
            this.heading = heading;
            this.anchor = anchor;
            this.url = url;
            this.pageTitle = pageTitle;
        }

        void merge(String sectionHeading, String sectionText, List<JsonNode> examples) {
            if (body.length() > 0) {
                body.append("\n\n");
            }
            body.append(sectionHeading).append('\n').append(sectionText);
            for (JsonNode example : examples) {
                String code = example.path("code").asText("");
                if (code.isEmpty()) {
                    continue;
                }
                String language = example.path("language").asText("text");
                exampleBlocks.add("```" + language + "\n" + code + "\n```");
            }
        }

        String render() {
            StringBuilder sb = new StringBuilder(body);
            for (String block : exampleBlocks) {
                if (sb.length() >= MAX_CONTENT_CHARS) {
                    break;
                }
                if (sb.length() > 0) {
                    sb.append("\n\n");
                }
                int room = MAX_CONTENT_CHARS - sb.length();
                if (room <= 0) {
                    break;
                }
                if (block.length() <= room) {
                    sb.append(block);
                } else {
                    sb.append(block, 0, room);
                }
            }
            if (sb.length() > MAX_CONTENT_CHARS) {
                sb.setLength(MAX_CONTENT_CHARS);
            }
            return sb.toString();
        }

        String embedText() {
            return pageTitle + "\n" + heading + "\n" + render();
        }
    }

    /** 一次导入的可变状态：嵌入批、插入批、计数。 */
    private final class Session {
        final long docId;
        int seq = 0;
        /** 已确定要导入的 chunk 数（含尚未嵌入/插入的），用于 limit。 */
        int reserved = 0;
        final List<Draft> pendingDrafts = new ArrayList<>();
        final List<Object[]> rowBuffer = new ArrayList<>();
        int parseFailures = 0;
        int skippedNonContentPages = 0;
        int skippedEmptySections = 0;

        Session(long docId) {
            this.docId = docId;
        }

        void addDrafts(List<Draft> drafts) {
            if (drafts.isEmpty()) {
                return;
            }
            pendingDrafts.addAll(drafts);
            while (pendingDrafts.size() >= EMBED_BATCH) {
                flushEmbeddings();
            }
        }

        void flushEmbeddings() {
            if (pendingDrafts.isEmpty()) {
                return;
            }
            List<String> texts = new ArrayList<>(pendingDrafts.size());
            for (Draft draft : pendingDrafts) {
                texts.add(draft.embedText());
            }
            List<float[]> vectors = embedder.embedDocuments(texts);
            if (vectors == null || vectors.size() != pendingDrafts.size()) {
                throw new IllegalStateException("embedDocuments 返回条数不匹配: 期望 "
                        + pendingDrafts.size() + "，实际 " + (vectors == null ? "null" : vectors.size()));
            }
            int dimension = embedder.dimension();
            for (int i = 0; i < pendingDrafts.size(); i++) {
                Draft draft = pendingDrafts.get(i);
                float[] vector = vectors.get(i);
                if (vector == null || vector.length != dimension) {
                    throw new IllegalStateException("向量维度异常: 期望 " + dimension
                            + "，实际 " + (vector == null ? "null" : vector.length)
                            + "，sourceKey=" + draft.sourceKey);
                }
                rowBuffer.add(new Object[]{
                        docId,
                        seq++,
                        cut(draft.sourceKey, 512),
                        cut(draft.pageTitle, 512),
                        draft.heading,
                        draft.render(),
                        cut(draft.url, 1024),
                        draft.anchor,
                        toVectorLiteral(vector)
                });
            }
            pendingDrafts.clear();
            if (rowBuffer.size() >= INSERT_BATCH) {
                flushRows();
            }
        }

        void flushRows() {
            if (rowBuffer.isEmpty()) {
                return;
            }
            jdbc.batchUpdate(INSERT_CHUNK_SQL, rowBuffer);
            rowBuffer.clear();
        }

        void finish() {
            flushEmbeddings();
            flushRows();
        }
    }
}
