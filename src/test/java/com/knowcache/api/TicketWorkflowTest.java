package com.knowcache.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F10 工单状态机（W5 阶段 2）：正常流转 OPEN→ASSIGNED→RESOLVED→CLOSED，
 * 非法跳转 CLOSED→OPEN → 40900；越权改状态已在 {@link AuthAccessControlTest} 覆盖。
 *
 * <p>工单由用例自建（标题带 W5 标记），类上 {@code @Transactional} 跑完即回滚。</p>
 */
class TicketWorkflowTest extends ApiTestBase {

    private static final String TITLE = "W5-测试工单-状态机";

    /** 兜底清理：即使事务回滚失效，也绝不把用例数据留在库里。 */
    @org.junit.jupiter.api.AfterEach
    void cleanUpW5Rows() {
        jdbc.update("DELETE FROM ticket_history WHERE ticket_id IN "
                + "(SELECT id FROM (SELECT id FROM service_ticket WHERE title = ?) t)", TITLE);
        jdbc.update("DELETE FROM service_ticket WHERE title = ?", TITLE);
    }

    private long createTicket(String userToken) throws Exception {
        MvcResult result = mvc.perform(post("/api/tickets")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + TITLE + "\",\"content\":\"W5 自动化用例\","
                                + "\"category\":\"学籍异动\",\"priority\":\"HIGH\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("OPEN"))
                .andReturn();
        return parse(result).path("data").path("id").asLong();
    }

    private JsonNode changeStatus(String agentToken, long ticketId, String target) throws Exception {
        MvcResult result = mvc.perform(patch("/api/tickets/" + ticketId + "/status")
                        .header("Authorization", "Bearer " + agentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetStatus\":\"" + target + "\",\"remark\":\"W5 用例\"}"))
                .andReturn();
        return parse(result);
    }

    @Test
    @DisplayName("F10 正常流转 OPEN→ASSIGNED→RESOLVED→CLOSED，全程留痕")
    void ticketShouldFlowFromOpenToClosed_F10() throws Exception {
        String userToken = token("user01");
        String agentToken = token("agent01");
        long ticketId = createTicket(userToken);

        assertEquals(0, changeStatus(agentToken, ticketId, "ASSIGNED").path("code").asInt(-1));
        assertEquals(0, changeStatus(agentToken, ticketId, "RESOLVED").path("code").asInt(-1));
        JsonNode closed = changeStatus(agentToken, ticketId, "CLOSED");
        assertEquals(0, closed.path("code").asInt(-1), "CLOSED 应成功：" + closed);
        assertEquals("CLOSED", closed.path("data").path("status").asText());
        assertEquals("CLOSED", closed.path("data").path("ticket").path("status").asText());

        // 每一步都写 ticket_history：创建(null→OPEN) + 3 次流转
        Integer historyCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ticket_history WHERE ticket_id = ?", Integer.class, ticketId);
        assertEquals(4, historyCount, "状态机每一步都应留痕");

        // ASSIGNED 后 assignee 记为操作人（agent01）
        Long assigneeId = jdbc.queryForObject(
                "SELECT assignee_id FROM service_ticket WHERE id = ?", Long.class, ticketId);
        Integer agentId = jdbc.queryForObject(
                "SELECT id FROM sys_user WHERE username = 'agent01'", Integer.class);
        assertEquals(agentId.longValue(), assigneeId, "ASSIGNED 应记录受理坐席");

        // 坐席能查到自己的已关闭工单
        MvcResult list = mvc.perform(get("/api/tickets")
                        .param("status", "CLOSED")
                        .header("Authorization", "Bearer " + agentToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rows = parse(list).path("data").path("list");
        assertTrue(rows.isArray() && rows.size() > 0, "应能查到 CLOSED 工单：" + list);
        boolean found = false;
        for (JsonNode row : rows) {
            if (row.path("id").asLong() == ticketId) {
                found = true;
            }
        }
        assertTrue(found, "列表中应包含本用例创建的工单");
    }

    @Test
    @DisplayName("F10 非法跳转 CLOSED→OPEN → HTTP 409 + code 40900")
    void ticketIllegalTransitionClosedToOpenShouldReturn409_F10() throws Exception {
        String userToken = token("user01");
        String agentToken = token("agent01");
        long ticketId = createTicket(userToken);

        changeStatus(agentToken, ticketId, "ASSIGNED");
        changeStatus(agentToken, ticketId, "RESOLVED");
        changeStatus(agentToken, ticketId, "CLOSED");

        MvcResult result = mvc.perform(patch("/api/tickets/" + ticketId + "/status")
                        .header("Authorization", "Bearer " + agentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetStatus\":\"OPEN\"}"))
                .andExpect(status().isConflict())
                .andReturn();

        assertErrorShape(parse(result), 40900);

        // 非法流转不落库：状态仍是 CLOSED，且没有多余留痕
        String statusInDb = jdbc.queryForObject(
                "SELECT status FROM service_ticket WHERE id = ?", String.class, ticketId);
        assertEquals("CLOSED", statusInDb, "非法流转不得改状态");
        Integer historyCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ticket_history WHERE ticket_id = ?", Integer.class, ticketId);
        assertEquals(4, historyCount, "非法流转不得写留痕");
    }

    @Test
    @DisplayName("F10 跳级 OPEN→RESOLVED → HTTP 409 + code 40900")
    void ticketSkipLevelTransitionShouldReturn409_F10() throws Exception {
        String userToken = token("user01");
        String agentToken = token("agent01");
        long ticketId = createTicket(userToken);

        MvcResult result = mvc.perform(patch("/api/tickets/" + ticketId + "/status")
                        .header("Authorization", "Bearer " + agentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetStatus\":\"RESOLVED\"}"))
                .andExpect(status().isConflict())
                .andReturn();

        assertErrorShape(parse(result), 40900);

        List<String> statuses = jdbc.queryForList(
                "SELECT status FROM service_ticket WHERE id = ?", String.class, ticketId);
        assertEquals(List.of("OPEN"), statuses, "跳级流转不得改状态");
    }
}
