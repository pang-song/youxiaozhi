package com.knowcache.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 关键词检索：MariaDB FULLTEXT（自然语言模式）。
 *
 * <p>语料以英文为主，专有名词（配置项、命令）走这一路；中文 query 或纯停用词
 * 通常命中 0 行，此时返回空列表即可，由上层退化为纯向量检索。</p>
 */
@Component
public class KeywordRetriever {

    private static final Logger log = LoggerFactory.getLogger(KeywordRetriever.class);

    private static final String SEARCH_SQL = """
            SELECT id, doc_id, page_title, heading, content, source_url, anchor,
                   MATCH(search_text) AGAINST (?) AS score
            FROM document_chunk
            WHERE published = 1 AND MATCH(search_text) AGAINST (?)
            ORDER BY score DESC
            LIMIT ?
            """;

    private static final String TITLE_SQL_TEMPLATE =
            "SELECT id, title FROM knowledge_document WHERE id IN (%s)";

    private final JdbcTemplate jdbc;

    public KeywordRetriever(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<RetrievedChunk> search(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }

        List<Row> rows = jdbc.query(SEARCH_SQL, (rs, rowNum) -> new Row(
                rs.getLong("id"),
                rs.getLong("doc_id"),
                rs.getString("page_title"),
                rs.getString("heading"),
                rs.getString("content"),
                rs.getString("source_url"),
                rs.getString("anchor"),
                rs.getDouble("score")
        ), query, query, limit);

        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, String> titles = loadTitles(rows);
        log.debug("keyword search hit {} chunks (limit={})", rows.size(), limit);

        List<RetrievedChunk> result = new ArrayList<>(rows.size());
        for (Row row : rows) {
            result.add(new RetrievedChunk(
                    row.id(),
                    row.docId(),
                    row.pageTitle() != null && !row.pageTitle().isBlank()
                            ? row.pageTitle() : titles.getOrDefault(row.docId(), ""),
                    row.heading(),
                    row.content(),
                    row.sourceUrl(),
                    row.anchor(),
                    row.score(),
                    null,
                    "keyword"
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
        String placeholders = String.join(",", Collections.nCopies(docIds.size(), "?"));
        String sql = TITLE_SQL_TEMPLATE.formatted(placeholders);
        Map<Long, String> titles = new HashMap<>();
        jdbc.query(sql, (rs, rowNum) -> Map.entry(rs.getLong("id"), rs.getString("title")),
                docIds.toArray()).forEach(e -> titles.put(e.getKey(), e.getValue()));
        return titles;
    }

    private record Row(long id, long docId, String pageTitle, String heading, String content,
                       String sourceUrl, String anchor, double score) {
    }
}
