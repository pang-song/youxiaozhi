package com.knowcache.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowcache.rag.Retriever;
import com.knowcache.rag.RetrievedChunk;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 硬指标：「旧规定不被召回」（W5 阶段 3，依赖 W1b 入库 + W1a cleaning_manifest.jsonl）。
 *
 * <p>取 manifest 中 {@code status=superseded} 的文档特征词（用整条旧标题，保证不与
 * 新版标题互相包含），分两层断言：</p>
 * <ol>
 *   <li>SQL 层：{@code SELECT status FROM knowledge_document WHERE title LIKE '%特征词%'} 的行
 *       全部 {@code <> 'PUBLISHED'}（另以 source_key 交叉校验）；</li>
 *   <li>检索层：{@code HybridRetriever} 用同一特征词查 top5，命中的每个 chunk 经 doc_id
 *       join 回 {@code knowledge_document} 后必须都是 {@code PUBLISHED}。</li>
 * </ol>
 *
 * <p>语料尚未入库时（W1b 未执行）用 Assumptions 跳过并给出原因，不误报失败；
 * 入库后本用例自动转为真实执行。</p>
 */
class SupersededRecallTest extends ApiTestBase {

    private static final Path MANIFEST = Path.of("data/corpus_school/cleaning_manifest.jsonl");
    private static final int SAMPLE = 3;

    @Autowired
    private Retriever retriever;

    private record ManifestEntry(String slug, String title, String status) {
    }

    @Test
    @DisplayName("旧规定不被召回：superseded 文档 SQL 非 PUBLISHED 且检索 top5 全属 PUBLISHED 文档")
    void supersededDocumentShouldNotBeRecalled_Retrieval() throws Exception {
        Assumptions.assumeTrue(Files.isRegularFile(MANIFEST),
                "cleaning_manifest.jsonl 不存在（W1a/W1b 未就绪）：" + MANIFEST.toAbsolutePath());

        List<ManifestEntry> superseded = readSuperseded();
        Assumptions.assumeTrue(superseded.size() >= SAMPLE,
                "manifest 中 superseded 文档不足 " + SAMPLE + " 条，实际 " + superseded.size());

        List<ManifestEntry> imported = new ArrayList<>();
        for (ManifestEntry entry : superseded) {
            if (countByKey(entry.slug()) > 0) {
                imported.add(entry);
            }
        }
        Assumptions.assumeTrue(imported.size() >= SAMPLE,
                "W1b 尚未入库：manifest 里 superseded 文档只有 " + imported.size()
                        + " 条在 knowledge_document 中（需 " + SAMPLE + " 条）");

        int checked = 0;
        for (ManifestEntry entry : imported) {
            if (checked >= SAMPLE) {
                break;
            }
            checked++;
            assertNotPublishedInSql(entry);
            assertRecallOnlyPublished(entry);
        }
        assertEquals(SAMPLE, checked, "至少应完成 " + SAMPLE + " 条旧规定文档的两层断言");
    }

    /** 正向对照：active 文档的特征词必须能召回（且召回的都属于 PUBLISHED 文档）。 */
    @Test
    @DisplayName("对照组：active 文档特征词可被正常召回，证明上一条断言非空跑")
    void activeDocumentShouldStillBeRecalled_Control() throws Exception {
        Assumptions.assumeTrue(Files.isRegularFile(MANIFEST),
                "cleaning_manifest.jsonl 不存在（W1a/W1b 未就绪）");

        List<ManifestEntry> active = new ArrayList<>();
        for (ManifestEntry entry : readAll()) {
            if ("active".equals(entry.status()) && countByKey(entry.slug()) > 0) {
                active.add(entry);
            }
        }
        Assumptions.assumeTrue(!active.isEmpty(), "W1b 尚未入库：没有 active 文档可做对照");

        // 至少要有一个 active 文档标题召回得到（证明检索链路不是空跑），
        // 且所有召回 chunk 都属于 PUBLISHED 文档
        boolean anyRecalled = false;
        int checked = 0;
        for (ManifestEntry entry : active) {
            if (checked >= 5) {
                break;
            }
            checked++;
            List<RetrievedChunk> hits = retriever.retrieve(entry.title(), 5);
            if (!hits.isEmpty()) {
                anyRecalled = true;
            }
            for (RetrievedChunk hit : hits) {
                assertEquals("PUBLISHED", statusOf(hit.docId()),
                        "召回了非 PUBLISHED 文档的 chunk：docId=" + hit.docId()
                                + "（查询词=" + entry.title() + "）");
            }
        }
        assertTrue(anyRecalled,
                "抽查的 " + checked + " 个 active 文档标题全部无召回——检索链路可能有问题");
    }

    // ---------------------------------------------------------------- 断言

    private void assertNotPublishedInSql(ManifestEntry entry) throws Exception {
        // 1) 契约要求的 title LIKE 断言
        List<String> byTitle = jdbc.queryForList(
                "SELECT status FROM knowledge_document WHERE title LIKE ?",
                String.class, "%" + entry.title() + "%");
        if (containedInActiveTitle(entry)) {
            // 旧标题是某个 active 新版标题的真子串，LIKE 必然连带命中新版（PUBLISHED），
            // 这种条目不能要求「全部非 PUBLISHED」，改为要求至少命中一行（查询本身有效）
            assertTrue(!byTitle.isEmpty(),
                    "title LIKE 应至少命中一行（含新版文档）：" + entry.title());
        } else {
            for (String status : byTitle) {
                assertFalse("PUBLISHED".equals(status),
                        "旧规定文档被置为 PUBLISHED：title=" + entry.title() + " status=" + status);
            }
        }
        // 2) 以 source_key 精确交叉校验（标题可能被截断/规整）
        List<String> byKey = jdbc.queryForList(
                "SELECT status FROM knowledge_document WHERE source_key = ?",
                String.class, "corpus:" + entry.slug());
        assertFalse(byKey.isEmpty(), "superseded 文档未入库：" + entry.title());
        for (String status : byKey) {
            assertFalse("PUBLISHED".equals(status),
                    "superseded 文档 status 不得为 PUBLISHED：" + entry.title() + " → " + status);
        }
        // title LIKE 与 source_key 两种定位方式至少要有一种命中，否则断言是空跑
        assertTrue(!byTitle.isEmpty() || !byKey.isEmpty(),
                "两种定位方式都没查到旧规定文档：" + entry.title());
    }

    private void assertRecallOnlyPublished(ManifestEntry entry) {
        List<RetrievedChunk> hits = retriever.retrieve(entry.title(), 5);
        for (RetrievedChunk hit : hits) {
            assertEquals("PUBLISHED", statusOf(hit.docId()),
                    "旧规定被召回：特征词=" + entry.title()
                            + " chunkId=" + hit.chunkId() + " docId=" + hit.docId()
                            + " status=" + statusOf(hit.docId()));
        }
    }

    private String statusOf(long docId) {
        List<String> rows = jdbc.queryForList(
                "SELECT status FROM knowledge_document WHERE id = ?", String.class, docId);
        return rows.isEmpty() ? "<文档不存在>" : rows.get(0);
    }

    private int countByKey(String slug) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM knowledge_document WHERE source_key = ?",
                Integer.class, "corpus:" + slug);
        return count == null ? 0 : count;
    }

    // ---------------------------------------------------------------- manifest 读取

    private List<ManifestEntry> readSuperseded() throws Exception {
        List<ManifestEntry> result = new ArrayList<>();
        for (ManifestEntry entry : readAll()) {
            if ("superseded".equals(entry.status())) {
                result.add(entry);
            }
        }
        return result;
    }

    /** 旧标题是否是某个 active（PUBLISHED）标题的真子串——是则 title LIKE 会连带命中新版文档。 */
    private boolean containedInActiveTitle(ManifestEntry entry) throws Exception {
        for (ManifestEntry other : readAll()) {
            if ("active".equals(other.status())
                    && !other.title().equals(entry.title())
                    && other.title().contains(entry.title())) {
                return true;
            }
        }
        return false;
    }

    private List<ManifestEntry> readAll() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        List<ManifestEntry> result = new ArrayList<>();
        for (String line : Files.readAllLines(MANIFEST, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode node = mapper.readTree(line);
            result.add(new ManifestEntry(
                    node.path("slug").asText(),
                    node.path("title").asText(),
                    node.path("status").asText()));
        }
        return result;
    }
}
