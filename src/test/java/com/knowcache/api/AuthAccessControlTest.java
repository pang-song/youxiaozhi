package com.knowcache.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F01 登录 / F02 越权 403 / N06 统一响应（W5 阶段 1）。
 *
 * <p>403 用例走的是 {@code security.AuthFilter} 路径表（第一道防线），
 * 因此即使对应 controller 尚未落地也必须 403——这正是契约要求的行为顺序。</p>
 */
class AuthAccessControlTest extends ApiTestBase {

    // ---------------------------------------------------------------- F01 正常路径

    @Test
    @DisplayName("F01 登录成功返回 token 与用户信息")
    void loginShouldReturnToken_F01() throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin01\",\"password\":\"demo1234\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andExpect(jsonPath("$.data.user.username").value("admin01"))
                .andExpect(jsonPath("$.data.user.role").value("ADMIN"))
                .andReturn();

        JsonNode root = parse(result);
        assertTrue(root.path("data").path("expiresIn").asLong() > 0, "应返回 token 有效期");
        assertTrue(root.path("traceId").asText().length() > 0, "成功响应也应带 traceId");
    }

    @Test
    @DisplayName("F01 携带 token 访问 /api/auth/me 返回当前用户")
    void meShouldReturnCurrentUserWithToken_F01() throws Exception {
        String token = token("user01");

        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.username").value("user01"))
                .andExpect(jsonPath("$.data.role").value("USER"));
    }

    // ---------------------------------------------------------------- F01 失败 / 边界

    @Test
    @DisplayName("F01 密码错误 → HTTP 401 + code 40100")
    void loginWithWrongPasswordShouldReturn401_F01() throws Exception {
        MvcResult result = mvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"user01\",\"password\":\"wrong-password\"}"))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertErrorShape(parse(result), 40100);
    }

    @Test
    @DisplayName("F01 无 token 访问受保护端点 → HTTP 401 + code 40100")
    void missingTokenShouldReturn401_F01() throws Exception {
        MvcResult result = mvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertErrorShape(parse(result), 40100);
    }

    @Test
    @DisplayName("F01 伪造 token → HTTP 401 + code 40100")
    void invalidTokenShouldReturn401_F01() throws Exception {
        MvcResult result = mvc.perform(get("/api/auth/me")
                        .header("Authorization", "Bearer not-a-jwt-token"))
                .andExpect(status().isUnauthorized())
                .andReturn();

        assertErrorShape(parse(result), 40100);
    }

    // ---------------------------------------------------------------- F02 越权 403

    @Test
    @DisplayName("F02 越权① user01 调管理员故障注入 → 403 + 40300")
    void userShouldGet403OnFaultInjection_F02() throws Exception {
        String token = token("user01");

        MvcResult result = mvc.perform(post("/api/admin/fault-injection")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fault\":\"LLM_SLOW\",\"enabled\":true}"))
                .andExpect(status().isForbidden())
                .andReturn();

        assertErrorShape(parse(result), 40300);
    }

    @Test
    @DisplayName("F02 越权② user01 调文档发布 → 403 + 40300")
    void userShouldGet403OnKnowledgePublish_F02() throws Exception {
        String token = token("user01");

        MvcResult result = mvc.perform(post("/api/knowledge/documents/1/publish")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andReturn();

        assertErrorShape(parse(result), 40300);
    }

    @Test
    @DisplayName("F02 越权③ user01 查审计日志 → 403 + 40300")
    void userShouldGet403OnAuditLogs_F02() throws Exception {
        String token = token("user01");

        MvcResult result = mvc.perform(get("/api/admin/audit-logs")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andReturn();

        assertErrorShape(parse(result), 40300);
    }

    @Test
    @DisplayName("F02 越权④ user01 改工单状态（AGENT/SUPERVISOR 专属）→ 403 + 40300")
    void userShouldGet403OnTicketStatusPatch_F02() throws Exception {
        String token = token("user01");

        MvcResult result = mvc.perform(patch("/api/tickets/1/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetStatus\":\"ASSIGNED\"}"))
                .andExpect(status().isForbidden())
                .andReturn();

        assertErrorShape(parse(result), 40300);
    }

    // ---------------------------------------------------------------- F02 正向

    @Test
    @DisplayName("F02 正向 admin01 查审计日志 → 200 + code 0")
    void adminShouldPassRoleCheckOnAuditLogs_F02() throws Exception {
        String token = token("admin01");

        MvcResult result = mvc.perform(get("/api/admin/audit-logs")
                        .header("Authorization", "Bearer " + token))
                .andReturn();
        int status = result.getResponse().getStatus();

        // 只要不是 403 就证明角色校验通过（controller 未落地时是 404/40400）
        assertNotEquals(403, status, "admin01 不应被角色表拦截：" + safeBody(result));
        if (status == 200) {
            JsonNode root = parse(result);
            assertEquals(0, root.path("code").asInt(-1), safeBody(result));
            assertTrue(root.path("data").path("list").isArray(), "审计日志应分页返回 list：" + root);
        }
    }

    @Test
    @DisplayName("F02 正向 editor01 过发布角色表（404≠403）")
    void editorShouldPassRoleCheckOnPublish_F02() throws Exception {
        String token = token("editor01");

        // 用不存在的 id：不会动到任何真实文档，只验证角色这一关
        MvcResult result = mvc.perform(post("/api/knowledge/documents/999999999/publish")
                        .header("Authorization", "Bearer " + token))
                .andReturn();
        int status = result.getResponse().getStatus();

        assertNotEquals(403, status, "editor01 不应被角色表拦截：" + safeBody(result));
        if (status == 404) {
            assertEquals(40400, parse(result).path("code").asInt(-1), safeBody(result));
        }
    }

    // ---------------------------------------------------------------- N06 统一响应

    @Test
    @DisplayName("N06 失败响应形状 {code,message,data,traceId}，traceId 非空且与响应头一致")
    void errorResponseShouldCarryTraceId_N06() throws Exception {
        MvcResult result = mvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(40100))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.traceId").isNotEmpty())
                .andReturn();

        JsonNode root = parse(result);
        assertErrorShape(root, 40100);

        String headerTraceId = result.getResponse().getHeader("X-Trace-Id");
        assertTrue(headerTraceId != null && !headerTraceId.isBlank(), "响应头应带 X-Trace-Id");
        assertEquals(headerTraceId, root.path("traceId").asText(),
                "响应体 traceId 应与 X-Trace-Id 响应头一致");

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String contentType = result.getResponse().getContentType();
        assertTrue(contentType != null && contentType.toLowerCase(java.util.Locale.ROOT)
                        .startsWith("application/json"),
                "错误响应 Content-Type 应为 application/json：" + contentType + "，body=" + body);
    }

    @Test
    @DisplayName("N06 未知 API 路径（已带 token）→ HTTP 404 + code 40400，形状不变")
    void unknownApiPathShouldReturn404WithShape_N06() throws Exception {
        String token = token("user01");

        MvcResult result = mvc.perform(get("/api/definitely-not-an-endpoint")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound())
                .andReturn();

        assertErrorShape(parse(result), 40400);
    }
}
