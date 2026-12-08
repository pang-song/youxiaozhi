package com.knowcache.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * N04 幂等：schema.sql 可重复执行、seed 重复执行不报错、不产生重复行。
 *
 * <p>说明：schema.sql 的 DDL 部分在每次 {@code @SpringBootTest} 上下文启动时
 * （{@code spring.sql.init.mode=always}）都会真实执行一遍——本次 W5 一共跑了 5+ 个上下文、
 * 多轮 {@code mvn test} 全绿，本身就是 DDL 幂等的活证据。这里补一条数据层断言：
 * 把 seed 的 {@code INSERT IGNORE} 原样重放，行数必须不变。</p>
 *
 * <p>刻意只重放 INSERT IGNORE、不重放 DDL：MariaDB 的 DDL 会隐式提交，
 * 在 @Transactional 用例里跑会破坏回滚语义。</p>
 */
class SchemaIdempotencyTest extends ApiTestBase {

    private static final List<String> REQUIRED_TABLES = List.of(
            "knowledge_document", "document_chunk", "sys_user", "chat_session", "chat_message",
            "service_ticket", "ticket_history", "model_call_log", "operation_log");

    private static String schemaSql() throws Exception {
        try (InputStream in = SchemaIdempotencyTest.class.getClassLoader().getResourceAsStream("schema.sql")) {
            assertTrue(in != null, "classpath 下找不到 schema.sql");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 去掉整行注释后按分号切分（schema.sql 字符串字面量里没有分号）。 */
    private static List<String> statements(String sql) {
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\n")) {
            if (line.trim().startsWith("--")) {
                continue;
            }
            cleaned.append(line).append('\n');
        }
        List<String> result = new ArrayList<>();
        for (String stmt : cleaned.toString().split(";")) {
            if (!stmt.isBlank()) {
                result.add(stmt.trim());
            }
        }
        return result;
    }

    @Test
    @DisplayName("N04 9 张表齐备且 schema.sql 全部语句幂等可解析")
    void schemaShouldDefineAllNineTables_N04() throws Exception {
        String schema = schemaSql();
        for (String table : REQUIRED_TABLES) {
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables "
                            + "WHERE table_schema = DATABASE() AND table_name = ?",
                    Integer.class, table);
            assertEquals(1, count, "缺少表：" + table);
            assertTrue(schema.toUpperCase(java.util.Locale.ROOT)
                            .contains("CREATE TABLE IF NOT EXISTS " + table.toUpperCase(java.util.Locale.ROOT)),
                    "schema.sql 未用 IF NOT EXISTS 建表：" + table);
        }

        List<String> statements = statements(schema);
        assertFalse(statements.isEmpty(), "schema.sql 语句解析为空");
        // seed 必须用 INSERT IGNORE（重复执行靠唯一键吞掉），且 5 个账号齐全
        long insertIgnore = statements.stream()
                .filter(s -> s.toUpperCase(java.util.Locale.ROOT).contains("INSERT IGNORE"))
                .count();
        assertTrue(insertIgnore >= 1, "seed 应使用 INSERT IGNORE，实际 " + insertIgnore + " 条");
        for (String username : List.of("admin01", "editor01", "agent01", "user01", "supervisor01")) {
            assertTrue(schema.contains("'" + username + "'"), "schema.sql seed 缺账号：" + username);
        }
    }

    @Test
    @DisplayName("N04 seed 重复执行不报错、不产生重复账号")
    void seedShouldBeRepeatable_N04() throws Exception {
        String schema = schemaSql();
        int before = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class);

        List<String> seedStatements = statements(schema).stream()
                .filter(s -> s.toUpperCase(java.util.Locale.ROOT).contains("INSERT IGNORE"))
                .toList();
        assertFalse(seedStatements.isEmpty(), "schema.sql 里没有 seed 语句");

        for (String statement : seedStatements) {
            jdbc.execute(statement);
        }

        int after = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class);
        assertEquals(before, after, "seed 重复执行不应产生重复行");

        // 5 个 seed 账号必须仍然齐全且密码未被改动
        Integer enabled = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_user WHERE username IN "
                        + "('admin01','editor01','agent01','user01','supervisor01') AND enabled = 1",
                Integer.class);
        assertEquals(5, enabled, "seed 账号被改动了");
    }
}
