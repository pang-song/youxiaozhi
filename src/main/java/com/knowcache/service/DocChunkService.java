package com.knowcache.service;

import com.knowcache.parser.ChunkDraft;
import com.knowcache.parser.TextChunker;
import com.knowcache.rag.EmbeddingClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * 文档分块 + 向量化 + 入库（F03 重解析 / F04 上传共用）。
 *
 * <p>复用 {@link rag.EmbeddingClient}（只读注入，不改 rag 包）；分块规则在
 * {@link TextChunker}（parser 包）实现。</p>
 *
 * <p><b>一致性策略</b>：先在事务外完成分块与向量化（向量化失败时数据库无任何写入），
 * 再进入事务做「删旧 chunk + 插新 chunk + 更新 chunk_count」——
 * (doc_id, seq) 唯一键保证重建幂等，事务保证 doc 行与 chunk 行始终一致、不产生半截数据。</p>
 */
@Component
public class DocChunkService {

    private static final Logger log = LoggerFactory.getLogger(DocChunkService.class);

    /** 每批送入 embedding 的块数（与 ChunkImporter 一致，CPU 批推理友好）。 */
    private static final int EMBED_BATCH = 16;

    private static final String INSERT_CHUNK_SQL = """
            INSERT INTO document_chunk
              (doc_id, seq, source_key, page_title, heading, content, search_text, source_url, anchor, published, embedding)
            VALUES (?,?,?,?,?,?,?,?,?,?,VEC_FromText(?))""";

    private static final String DELETE_DOC_CHUNKS_SQL = "DELETE FROM document_chunk WHERE doc_id = ?";

    private static final String UPDATE_CHUNK_COUNT_SQL =
            "UPDATE knowledge_document SET chunk_count = ? WHERE id = ?";

    private final JdbcTemplate jdbc;
    private final EmbeddingClient embedder;
    private final TransactionTemplate txTemplate;

    public DocChunkService(JdbcTemplate jdbc, EmbeddingClient embedder,
                           org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.embedder = embedder;
        this.txTemplate = new TransactionTemplate(transactionManager);
    }

    /** 分块 + 向量化结果（尚未落库）。 */
    public record Prepared(List<ChunkDraft> drafts, List<float[]> vectors) {
    }

    /**
     * 分块并向量化。向量化失败直接抛异常（调用方负责降级为 parse_error 记录），
     * 此阶段不碰数据库。
     */
    public Prepared prepare(String pageTitle, String sourceKeyBase, String sourceUrl, String text) {
        List<ChunkDraft> drafts = TextChunker.chunk(pageTitle, sourceKeyBase, sourceUrl, text);
        List<float[]> vectors = new ArrayList<>(drafts.size());
        for (int i = 0; i < drafts.size(); i += EMBED_BATCH) {
            List<String> texts = new ArrayList<>(EMBED_BATCH);
            for (int j = i; j < Math.min(i + EMBED_BATCH, drafts.size()); j++) {
                texts.add(drafts.get(j).content());
            }
            List<float[]> embedded = embedder.embedDocuments(texts);
            if (embedded == null || embedded.size() != texts.size()) {
                throw new IllegalStateException("向量化返回条数不匹配: 期望 " + texts.size()
                        + "，实际 " + (embedded == null ? "null" : embedded.size()));
            }
            vectors.addAll(embedded);
        }
        int dimension = embedder.dimension();
        for (float[] vector : vectors) {
            if (vector == null || vector.length != dimension) {
                throw new IllegalStateException("向量维度异常: 期望 " + dimension
                        + "，实际 " + (vector == null ? "null" : vector.length));
            }
        }
        log.info("分块完成：title={}, chunks={}", pageTitle, drafts.size());
        return new Prepared(drafts, vectors);
    }

    /**
     * 重建该文档的 chunk：先删后插，(doc_id, seq) 幂等；同步更新 chunk_count。
     *
     * <p>调用方已在事务中时加入同一事务（PROPAGATION_REQUIRED），整体回滚。</p>
     *
     * @param published 新 chunk 的 published 标记（跟文档 status 联动）
     * @return 块数
     */
    public int rebuild(long docId, Prepared prepared, boolean published) {
        Integer count = txTemplate.execute(status -> {
            jdbc.update(DELETE_DOC_CHUNKS_SQL, docId);
            insertChunks(docId, prepared, published);
            int size = prepared.drafts().size();
            jdbc.update(UPDATE_CHUNK_COUNT_SQL, size, docId);
            return size;
        });
        return count == null ? 0 : count;
    }

    /** 事务内插入 chunk 行（调用方保证已在事务里，或由 {@link #rebuild} 开事务）。 */
    public void insertChunks(long docId, Prepared prepared, boolean published) {
        List<ChunkDraft> drafts = prepared.drafts();
        if (drafts.isEmpty()) {
            return;
        }
        List<Object[]> rows = new ArrayList<>(drafts.size());
        for (int i = 0; i < drafts.size(); i++) {
            ChunkDraft draft = drafts.get(i);
            rows.add(new Object[]{
                    docId,
                    draft.seq(),
                    cut(draft.sourceKey(), 512),
                    cut(draft.pageTitle(), 512),
                    cut(draft.heading(), 512),
                    draft.content(),
                    draft.searchText(),
                    cut(draft.sourceUrl(), 1024),
                    draft.anchor(),
                    published ? 1 : 0,
                    toVectorLiteral(prepared.vectors().get(i))
            });
        }
        jdbc.batchUpdate(INSERT_CHUNK_SQL, rows);
    }

    private static String toVectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 12).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(Float.toString(vector[i]));
        }
        return sb.append(']').toString();
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
