package com.knowcache.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowcache.rag.Retriever;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F06 问答带引用 / F07 故障注入降级（W5 阶段 2）。
 *
 * <p>两条用例都不真调 DeepSeek：F06 用 LLM_ERROR 故障注入走「抽取式兜底」路径
 * （该路径同样按契约产出 citations），F07 用 RETRIEVAL_EMPTY 走「无证据兜底」。
 * 故障开关一律 try/finally 关闭，避免污染其它用例。</p>
 */
class ChatAnswerTest extends ApiTestBase {

    @Autowired
    private Retriever retriever;

    /** 兜底清理：即使事务回滚失效，也绝不把用例数据留在库里。 */
    @org.junit.jupiter.api.AfterEach
    void cleanUpW5Rows() {
        jdbc.update("DELETE FROM chat_message WHERE session_id IN "
                + "(SELECT id FROM (SELECT id FROM chat_session WHERE title LIKE 'W5-%') t)");
        jdbc.update("DELETE FROM chat_session WHERE title LIKE 'W5-%'");
    }

    private static final String FALLBACK_QUESTION = "maxmemory policy 设置为 allkeys-lru 之后会怎样";

    /**
     * 选一个「当前语料一定召回得了」的问题：W1b 可能清掉 Redis 旧语料，
     * 因此优先用 cleaning_manifest 里的 active 文档标题，再退回库里的 PUBLISHED 文档标题，
     * 最后退回 Redis 关键词。谁召回得了就用谁，保证 F06 断言不是空跑。
     */
    private String pickQuestion() {
        List<String> candidates = new java.util.ArrayList<>();
        Path manifest = Path.of("data/corpus_school/cleaning_manifest.jsonl");
        if (Files.isRegularFile(manifest)) {
            try {
                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                for (String line : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) {
                        continue;
                    }
                    com.fasterxml.jackson.databind.JsonNode node = mapper.readTree(line);
                    if ("active".equals(node.path("status").asText())) {
                        candidates.add(node.path("title").asText());
                        if (candidates.size() >= 3) {
                            break;
                        }
                    }
                }
            } catch (Exception ignored) {
                // 读不到 manifest 就用后面的候选
            }
        }
        candidates.add(FALLBACK_QUESTION);
        candidates.addAll(jdbc.queryForList(
                "SELECT title FROM knowledge_document WHERE status = 'PUBLISHED' ORDER BY id DESC LIMIT 5",
                String.class));

        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()
                    && !retriever.retrieve(candidate, 6).isEmpty()) {
                return candidate;
            }
        }
        return null;
    }

    /** 建会话，返回 sessionId。 */
    private long createSession(String userToken, String title) throws Exception {
        MvcResult result = mvc.perform(post("/api/chat/sessions")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("title", title))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.id").isNumber())
                .andReturn();
        return parse(result).path("data").path("id").asLong();
    }

    /** 提问，返回完整响应体。 */
    private JsonNode ask(String userToken, long sessionId, String question) throws Exception {
        MvcResult result = mvc.perform(post("/api/chat/sessions/" + sessionId + "/messages")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(java.util.Map.of("content", question))))
                .andReturn();
        return parse(result);
    }

    private void setFault(String adminToken, String fault, boolean enabled) throws Exception {
        MvcResult result = mvc.perform(post("/api/admin/fault-injection")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fault\":\"" + fault + "\",\"enabled\":" + enabled + "}"))
                .andExpect(status().isOk())
                .andReturn();
        assertEquals(0, parse(result).path("code").asInt(-1), safeBody(result));
    }

    // ---------------------------------------------------------------- F06

    @Test
    @DisplayName("F06 提问返回带 citations 结构的助手消息")
    void askShouldReturnCitations_F06() throws Exception {
        String adminToken = token("admin01");
        String userToken = token("user01");

        // 语料前置检查：至少要有一个问题召回得到片段，否则 citations 无从谈起
        String question = pickQuestion();
        assertNotNull(question,
                "当前语料下没有任何候选问题能召回片段——语料未导入或检索链路异常（F06 前置条件不满足）");
        assertFalse(retriever.retrieve(question, 6).isEmpty(),
                "候选问题应能召回片段：" + question);

        // 关掉真模型：LLM_ERROR → 走抽取式兜底，该路径按契约产出 citations + degraded
        setFault(adminToken, "LLM_ERROR", true);
        try {
            long sessionId = createSession(userToken, "W5-引用测试");
            JsonNode response = ask(userToken, sessionId, question);

            assertEquals(0, response.path("code").asInt(-1), "提问应成功：" + response);
            JsonNode assistant = response.path("data").path("assistantMessage");
            assertTrue(assistant.path("content").asText("").length() > 0, "助手消息应有正文");

            JsonNode citations = assistant.path("citations");
            assertTrue(citations.isArray(), "assistantMessage.citations 应为数组：" + assistant);
            assertTrue(citations.size() > 0, "citations 不应为空：" + assistant);

            JsonNode first = citations.get(0);
            for (String field : List.of("chunkId", "docId", "title", "snippet", "score")) {
                assertTrue(first.has(field), "引用缺少契约字段 " + field + "：" + first);
            }
            assertTrue(assistant.path("degraded").asBoolean(false),
                    "注入 LLM_ERROR 后必须走降级路径：" + assistant);

            // 落库校验：ASSISTANT 消息的 citations JSON 也应写入
            Integer withCitations = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM chat_message WHERE session_id = ? AND sender = 'ASSISTANT' "
                            + "AND citations IS NOT NULL AND citations <> '[]'",
                    Integer.class, sessionId);
            assertEquals(1, withCitations, "ASSISTANT 消息应持久化 citations");
        } finally {
            setFault(adminToken, "LLM_ERROR", false);
        }
    }

    // ---------------------------------------------------------------- F07

    @Test
    @DisplayName("F07 故障注入开关可查可关（正向）")
    void adminShouldToggleFaultInjection_F07() throws Exception {
        String adminToken = token("admin01");

        setFault(adminToken, "RETRIEVAL_EMPTY", true);

        MvcResult on = mvc.perform(get("/api/admin/fault-injection")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        assertEquals("RETRIEVAL_EMPTY", parse(on).path("data").path("fault").asText());
        assertTrue(parse(on).path("data").path("enabled").asBoolean());

        setFault(adminToken, "RETRIEVAL_EMPTY", false);

        MvcResult off = mvc.perform(get("/api/admin/fault-injection")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        assertFalse(parse(off).path("data").path("enabled").asBoolean(),
                "关闭后 enabled 应为 false：" + safeBody(off));
    }

    @Test
    @DisplayName("F07 RETRIEVAL_EMPTY 注入 → needHuman=true 的兜底降级")
    void retrievalEmptyFaultShouldDegradeToHuman_F07() throws Exception {
        String adminToken = token("admin01");
        String userToken = token("user01");

        setFault(adminToken, "RETRIEVAL_EMPTY", true);
        try {
            long sessionId = createSession(userToken, "W5-降级测试");
            JsonNode response = ask(userToken, sessionId, "Redis 的过期删除策略有哪些");

            assertEquals(0, response.path("code").asInt(-1), "提问应成功（降级也要 200）：" + response);
            JsonNode assistant = response.path("data").path("assistantMessage");

            assertTrue(assistant.path("needHuman").asBoolean(false),
                    "RETRIEVAL_EMPTY 必须置 needHuman=true：" + assistant);
            assertTrue(assistant.path("degraded").asBoolean(false),
                    "RETRIEVAL_EMPTY 必须 degraded=true：" + assistant);
            assertTrue(assistant.path("noEvidence").asBoolean(false),
                    "RETRIEVAL_EMPTY 必须 noEvidence=true：" + assistant);
            String content = assistant.path("content").asText("");
            assertTrue(content.contains("转人工"),
                    "兜底话术应提示转人工，实际：" + content);
            assertTrue(assistant.path("citations").isArray(), "citations 结构仍应存在（空数组）");
            assertEquals(0, assistant.path("citations").size(), "无证据时 citations 必须为空");

            // 落库校验：need_human / degraded 标记写入 chat_message
            Integer needHumanRows = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM chat_message WHERE session_id = ? AND sender = 'ASSISTANT' "
                            + "AND need_human = 1 AND degraded = 1",
                    Integer.class, sessionId);
            assertEquals(1, needHumanRows, "ASSISTANT 消息应持久化 need_human/degraded 标记");
        } finally {
            // 必须关闭开关，避免污染其它用例
            setFault(adminToken, "RETRIEVAL_EMPTY", false);
        }

        MvcResult after = mvc.perform(get("/api/admin/fault-injection")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        assertNotNull(parse(after).path("data"));
        assertFalse(parse(after).path("data").path("enabled").asBoolean(),
                "用例结束时故障开关必须已关闭：" + safeBody(after));
    }
}
