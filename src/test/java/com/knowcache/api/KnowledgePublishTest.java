package com.knowcache.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowcache.rag.Retriever;
import com.knowcache.rag.RetrievedChunk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F03 文档状态机 + 「下线/未发布文档不被召回」（W5 阶段 2 / 阶段 3 前置）。
 *
 * <p>用例自带文档与 chunk（source_key 前缀 {@code w5-test-}），@AfterEach 自清，
 * 不碰 seed 与生产数据。</p>
 */
class KnowledgePublishTest extends ApiTestBase {

    private static final String KEY_PREFIX = "w5-test-";
    private static final String FEATURE = "W5超期旧规定特征词" + UUID.randomUUID().toString().substring(0, 8);

    @Autowired
    private Retriever retriever;

    @Autowired
    private com.knowcache.rag.EmbeddingClient embeddingClient;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE c FROM document_chunk c JOIN knowledge_document d ON d.id = c.doc_id "
                + "WHERE d.source_key LIKE ?", KEY_PREFIX + "%");
        jdbc.update("DELETE FROM knowledge_document WHERE source_key LIKE ?", KEY_PREFIX + "%");
    }

    /** 自建一个 OFFLINE 文档 + 1 个未发布 chunk（published=0）。 */
    private long createOfflineDocWithChunk() {
        String sourceKey = KEY_PREFIX + UUID.randomUUID();
        jdbc.update("INSERT INTO knowledge_document "
                        + "(title, source_type, source_key, status, chunk_count) VALUES (?,?,?,?,1)",
                "W5-旧规定-" + FEATURE, "TXT", sourceKey, "OFFLINE");
        Long docId = jdbc.queryForObject(
                "SELECT id FROM knowledge_document WHERE source_key = ?", Long.class, sourceKey);
        jdbc.update("INSERT INTO document_chunk (doc_id, seq, content, search_text, published, embedding) "
                        + "VALUES (?,1,?,?,0, VEC_FromText(?))",
                docId,
                "本条规定已于 " + FEATURE + " 起废止，旧流程不再执行。",
                "本条规定已于 " + FEATURE + " 起废止，旧流程不再执行。",
                // 用真实 query 向量做 chunk 向量：保证发布后余弦相似度≈1，能越过 minSimilarity 阈值
                vectorLiteral(embeddingClient.embedQuery(FEATURE)));
        return docId;
    }

    private static String vectorLiteral(float[] vector) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append(']').toString();
    }

    private JsonNode publish(String editorToken, long docId) throws Exception {
        MvcResult result = mvc.perform(post("/api/knowledge/documents/" + docId + "/publish")
                        .header("Authorization", "Bearer " + editorToken))
                .andReturn();
        return parse(result);
    }

    private JsonNode offline(String editorToken, long docId) throws Exception {
        MvcResult result = mvc.perform(post("/api/knowledge/documents/" + docId + "/offline")
                        .header("Authorization", "Bearer " + editorToken))
                .andReturn();
        return parse(result);
    }

    @Test
    @DisplayName("F03 重复发布已 PUBLISHED 文档 → HTTP 409 + code 40900")
    void duplicatePublishShouldReturn409_F03() throws Exception {
        String editorToken = token("editor01");
        long docId = createOfflineDocWithChunk();

        JsonNode first = publish(editorToken, docId);
        assertEquals(0, first.path("code").asInt(-1), "首次发布应成功：" + first);
        assertEquals("PUBLISHED", first.path("data").path("status").asText());

        MvcResult again = mvc.perform(post("/api/knowledge/documents/" + docId + "/publish")
                        .header("Authorization", "Bearer " + editorToken))
                .andExpect(status().isConflict())
                .andReturn();
        assertErrorShape(parse(again), 40900);

        String statusInDb = jdbc.queryForObject(
                "SELECT status FROM knowledge_document WHERE id = ?", String.class, docId);
        assertEquals("PUBLISHED", statusInDb, "重复发布失败不得改状态");
    }

    @Test
    @DisplayName("F03 发布→下线→再发布 全通过，chunk.published 随状态翻转")
    void publishOfflineRoundtripShouldFlipChunkFlag_F03() throws Exception {
        String editorToken = token("editor01");
        long docId = createOfflineDocWithChunk();

        assertEquals(0, publish(editorToken, docId).path("code").asInt(-1));
        assertEquals(1, chunkPublished(docId), "发布后 chunk.published 应为 1");

        JsonNode off = offline(editorToken, docId);
        assertEquals(0, off.path("code").asInt(-1), "下线应成功：" + off);
        assertEquals(0, chunkPublished(docId), "下线后 chunk.published 应为 0");

        MvcResult twice = mvc.perform(post("/api/knowledge/documents/" + docId + "/offline")
                        .header("Authorization", "Bearer " + editorToken))
                .andExpect(status().isConflict())
                .andReturn();
        assertErrorShape(parse(twice), 40900);

        assertEquals(0, publish(editorToken, docId).path("code").asInt(-1), "重新发布应成功");
        assertEquals(1, chunkPublished(docId));
    }

    @Test
    @DisplayName("旧规定不被召回：OFFLINE 文档的特征词检索 top5 全属 PUBLISHED 文档")
    void supersededDocumentShouldNotBeRecalled_F03() throws Exception {
        String editorToken = token("editor01");
        long docId = createOfflineDocWithChunk();

        // 1) SQL 层：该文档不是 PUBLISHED
        String docStatus = jdbc.queryForObject(
                "SELECT status FROM knowledge_document WHERE id = ?", String.class, docId);
        assertFalse("PUBLISHED".equals(docStatus), "测试文档不应是 PUBLISHED");

        // 2) 检索层：特征词 top5 里不得出现该文档的 chunk
        List<RetrievedChunk> hits = retriever.retrieve(FEATURE, 5);
        for (RetrievedChunk hit : hits) {
            assertFalse(hit.docId() == docId,
                    "旧规定文档被召回了：chunkId=" + hit.chunkId() + " docId=" + hit.docId());
        }

        // 3) 发布后应可被召回（反证：不是因为这个词检索不到）
        assertEquals(0, publish(editorToken, docId).path("code").asInt(-1));
        List<RetrievedChunk> afterPublish = retriever.retrieve(FEATURE, 5);
        assertTrue(afterPublish.stream().anyMatch(hit -> hit.docId() == docId),
                "发布后同一特征词应当能召回该文档，说明前一步断言有效");

        // 4) 下线后再次不被召回
        assertEquals(0, offline(editorToken, docId).path("code").asInt(-1));
        List<RetrievedChunk> afterOffline = retriever.retrieve(FEATURE, 5);
        assertFalse(afterOffline.stream().anyMatch(hit -> hit.docId() == docId),
                "下线后旧规定不得再被召回");
    }

    private int chunkPublished(long docId) {
        Integer value = jdbc.queryForObject(
                "SELECT published FROM document_chunk WHERE doc_id = ?", Integer.class, docId);
        return value == null ? -1 : value;
    }
}
