package com.knowcache.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * W5 测试基类：MockMvc + 真实 Spring 上下文 + 真实 knowcache 库 + 事务回滚。
 *
 * <ul>
 *   <li>{@code @Transactional}：每个用例跑在事务里，跑完自动回滚——登录审计、
 *       建会话、建工单等副作用都不会留在库里，seed 账号与生产数据不受影响；</li>
 *   <li>数据源凭据：优先取进程环境变量（DB_USER/DB_PASSWORD），缺失时读仓库根 {@code .env}
 *       （该文件被 .gitignore 排除，不会入库），保证别人裸跑 {@code mvn test} 也能连上库；</li>
 *   <li>端口：MOCK 环境 + MockMvc，不占用 8090。</li>
 * </ul>
 */
@SpringBootTest
@Transactional
@AutoConfigureMockMvc
public abstract class ApiTestBase {

    /** seed 账号统一密码（见 schema.sql D6）。 */
    protected static final String SEED_PASSWORD = "demo1234";

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected JdbcTemplate jdbc;

    @DynamicPropertySource
    static void knowcacheDataSource(DynamicPropertyRegistry registry) {
        Map<String, String> envFile = readEnvFile(Path.of(".env"));
        String user = firstNonBlank(System.getenv("DB_USER"), envFile.get("DB_USER"));
        String password = firstNonBlank(System.getenv("DB_PASSWORD"), envFile.get("DB_PASSWORD"));
        if (user != null) {
            registry.add("spring.datasource.username", () -> user);
        }
        if (password != null) {
            registry.add("spring.datasource.password", () -> password);
        }
    }

    private static Map<String, String> readEnvFile(Path path) {
        Map<String, String> result = new HashMap<>();
        if (!Files.isRegularFile(path)) {
            return result;
        }
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, eq).trim();
                String value = trimmed.substring(eq + 1).trim();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                result.put(key, value);
            }
        } catch (Exception ignored) {
            // .env 读不到就退回环境变量/默认值
        }
        return result;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 助手
    // ------------------------------------------------------------------

    /** 用 seed 账号登录，返回 data.token；失败直接断言失败。 */
    protected String token(String username) {
        return login(username, SEED_PASSWORD);
    }

    /** POST /api/auth/login，返回 data.token。 */
    protected String login(String username, String password) {
        try {
            MvcResult result = mvc.perform(post("/api/auth/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                    .andReturn();
            JsonNode root = parse(result);
            Assertions.assertEquals(0, root.path("code").asInt(-1),
                    "登录应当成功，实际响应：" + root);
            return root.path("data").path("token").asText();
        } catch (Exception e) {
            throw new AssertionError("登录请求失败: " + username, e);
        }
    }

    /** 响应体解析（统一编码 UTF-8，避免中文 message 乱码导致解析失败）。 */
    protected JsonNode parse(MvcResult result) {
        try {
            String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            return objectMapper.readTree(text);
        } catch (Exception e) {
            throw new AssertionError("响应不是合法 JSON: " + safeBody(result), e);
        }
    }

    protected String safeBody(MvcResult result) {
        try {
            return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "<读取失败>";
        }
    }

    /** 断言统一错误响应形状 {code,message,data,traceId} 并返回 code。 */
    protected int assertErrorShape(JsonNode root, int expectedCode) {
        Assertions.assertTrue(root.has("code"), "响应缺少 code 字段: " + root);
        Assertions.assertTrue(root.has("message"), "响应缺少 message 字段: " + root);
        Assertions.assertTrue(root.has("data"), "响应缺少 data 字段: " + root);
        Assertions.assertTrue(root.has("traceId"), "响应缺少 traceId 字段: " + root);
        Assertions.assertEquals(expectedCode, root.path("code").asInt(-1), "错误码不符: " + root);
        Assertions.assertTrue(root.path("traceId").asText().length() > 0, "traceId 不应为空: " + root);
        Assertions.assertTrue(root.path("data").isNull(), "错误响应 data 应为 null: " + root);
        return root.path("code").asInt();
    }
}
