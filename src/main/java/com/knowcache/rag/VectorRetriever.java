package com.knowcache.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 向量检索：MariaDB VEC_DISTANCE_COSINE + HNSW 索引。
 *
 * <p>SQL 必须保持「裸 ORDER BY ... LIMIT」形式，外面不要再包子查询，
 * 否则 MariaDB 会放弃向量索引。标题单独补查，避免 join 改变执行计划。</p>
 */
@Component
public class VectorRetriever {

    private static final Logger log = LoggerFactory.getLogger(VectorRetriever.class);

    private static final String SEARCH_SQL = """
            SELECT id, doc_id, page_title, heading, content, source_url, anchor,
                   1 - VEC_DISTANCE_COSINE(embedding, VEC_FromText(?)) AS sim
            FROM document_chunk
            WHERE published = 1
            ORDER BY VEC_DISTANCE_COSINE(embedding, VEC_FromText(?)) ASC
            LIMIT ?
            """;

    private static final String TITLE_SQL_TEMPLATE =
            "SELECT id, title FROM knowledge_document WHERE id IN (%s)";

    private final JdbcTemplate jdbc;
    private final EmbeddingClient embeddingClient;

    public VectorRetriever(JdbcTemplate jdbc, EmbeddingClient embeddingClient) {
        this.jdbc = jdbc;
        this.embeddingClient = embeddingClient;
    }

    public List<RetrievedChunk> search(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        String queryVector = toVectorLiteral(embeddingClient.embedQuery(query));

        List<Row> rows = jdbc.query(SEARCH_SQL, (rs, rowNum) -> new Row(
                rs.getLong("id"),
                rs.getLong("doc_id"),
                rs.getString("page_title"),
                rs.getString("heading"),
                rs.getString("content"),
                rs.getString("source_url"),
                rs.getString("anchor"),
                rs.getDouble("sim")
        ), queryVector, queryVector, limit);

        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, String> titles = loadTitles(rows);
        log.debug("vector search hit {} chunks (limit={})", rows.size(), limit);

        List<RetrievedChunk> result = new ArrayList<>(rows.size());
        for (Row row : rows) {
            double sim = row.similarity();
            result.add(new RetrievedChunk(
                    row.id(),
                    row.docId(),
                    row.pageTitle() != null && !row.pageTitle().isBlank()
                            ? row.pageTitle() : titles.getOrDefault(row.docId(), ""),
                    row.heading(),
                    row.content(),
                    row.sourceUrl(),
                    row.anchor(),
                    sim,
                    sim,
                    "vector"
            ));
        }
        return result;
    }

    private Map<Long, String> loadTitles(List<Row> rows) {
        Set<Long> docIds = new LinkedHashSet<>();
        for (Row row : rows) {
            docIds.add(row.docId());
        }
        if (docIds.isEmpty()) {
            return Map.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(docIds.size(), "?"));
        String sql = TITLE_SQL_TEMPLATE.formatted(placeholders);
        Map<Long, String> titles = new HashMap<>();
        jdbc.query(sql, (rs, rowNum) -> Map.entry(rs.getLong("id"), rs.getString("title")),
                docIds.toArray()).forEach(e -> titles.put(e.getKey(), e.getValue()));
        return titles;
    }

    /** float[] → "[0.01,0.02,...]"，供 VEC_FromText() 使用。 */
    private static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 12).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append(']').toString();
    }

    private record Row(long id, long docId, String pageTitle, String heading, String content,
                       String sourceUrl, String anchor, double similarity) {
    }
}
