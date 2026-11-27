package com.knowcache.cli;

import com.knowcache.rag.AnswerService;
import com.knowcache.rag.ChunkImporter;
import com.knowcache.rag.ImportResult;
import com.knowcache.rag.RagAnswer;
import com.knowcache.rag.RetrievedChunk;
import com.knowcache.rag.VectorRetriever;
import com.knowcache.rag.KeywordRetriever;
import com.knowcache.rag.HybridRetriever;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 第一跳 CLI：只验证「导入 → 检索 → 生成」通路，不做 HTTP 层。
 */
@Component
public class RagCommand implements ApplicationRunner {

    private final ChunkImporter importer;
    private final AnswerService answerService;
    private final JdbcTemplate jdbc;
    private final VectorRetriever vectorRetriever;
    private final KeywordRetriever keywordRetriever;
    private final HybridRetriever hybridRetriever;

    public RagCommand(ChunkImporter importer, AnswerService answerService, JdbcTemplate jdbc,
                      VectorRetriever vectorRetriever, KeywordRetriever keywordRetriever,
                      HybridRetriever hybridRetriever) {
        this.importer = importer;
        this.answerService = answerService;
        this.jdbc = jdbc;
        this.vectorRetriever = vectorRetriever;
        this.keywordRetriever = keywordRetriever;
        this.hybridRetriever = hybridRetriever;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (args.containsOption("stats")) {
            stats();
            return;
        }
        if (args.containsOption("ingest")) {
            String path = firstValue(args, "ingest", "data/corpus/docs.ndjson.gz");
            int limit = intValue(args, "limit", 0);
            boolean reset = args.containsOption("reset");
            ImportResult result = importer.importFile(Path.of(path), limit, reset);
            System.out.printf("导入完成：文档 %d，chunk %d，耗时 %.1fs%n",
                    result.documents(), result.chunks(), result.millis() / 1000.0);
            return;
        }
        if (args.containsOption("ask")) {
            String question = firstValue(args, "ask", null);
            if (question == null || question.isBlank()) {
                System.err.println("用法: --ask=\"你的问题\"");
                return;
            }
            print(answerService.ask(question));
            return;
        }
        if (args.containsOption("search") || args.containsOption("search-vector")
                || args.containsOption("search-keyword")) {
            String question = firstValue(args, args.containsOption("search") ? "search"
                    : args.containsOption("search-vector") ? "search-vector" : "search-keyword", null);
            if (question == null) {
                System.err.println("用法: --search=\"问题\"");
                return;
            }
            List<RetrievedChunk> hits;
            if (args.containsOption("search-vector")) {
                hits = vectorRetriever.search(question, 10);
            } else if (args.containsOption("search-keyword")) {
                hits = keywordRetriever.search(question, 10);
            } else {
                hits = hybridRetriever.retrieve(question, 10);
            }
            for (RetrievedChunk h : hits) {
                System.out.printf("#%d sim=%s rrf=%.5f %s | %s | %s%n", h.chunkId(),
                        h.similarity() == null ? "-" : String.format("%.4f", h.similarity()),
                        h.score(), h.matchedBy(), h.heading(), h.sourceUrl());
            }
            return;
        }
        System.out.println("""
                KnowCache 第一跳（RAG 通路验证）
                  --stats                       查看已入库数量
                  --ingest[=路径] [--limit=N]   导入 NDJSON 语料（默认 data/corpus/docs.ndjson.gz）
                                 [--reset]      先清空已有语料
                  --ask="问题"                  检索 + 生成，打印答案与引用
                  --search="问题"               只看混合检索结果（调试用）
                  --search-vector / --search-keyword
                """);
    }

    private void stats() {
        Long docs = jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document", Long.class);
        Long chunks = jdbc.queryForObject("SELECT COUNT(*) FROM document_chunk", Long.class);
        System.out.printf("文档 %d 篇，chunk %d 条%n", docs, chunks);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, title, chunk_count, status FROM knowledge_document ORDER BY id");
        rows.forEach(r -> System.out.printf("  #%s %s (%s 段, %s)%n",
                r.get("id"), r.get("title"), r.get("chunk_count"), r.get("status")));
    }

    private void print(RagAnswer answer) {
        System.out.println();
        System.out.println(answer.answer());
        System.out.println();
        System.out.printf("confidence=%s needHuman=%s model=%s tokens=%d+%d latency=%dms%n",
                answer.confidence(), answer.needHuman(), answer.model(),
                answer.promptTokens(), answer.completionTokens(), answer.latencyMillis());
        if (answer.citations().isEmpty()) {
            System.out.println("引用：无");
            return;
        }
        System.out.println("引用：");
        for (RagAnswer.Citation c : answer.citations()) {
            System.out.printf("  [C%d] %s / %s%n        %s%n", c.chunkId(), c.title(), c.heading(),
                    c.snippet());
            if (c.url() != null && !c.url().isBlank()) {
                System.out.printf("        %s%n", c.url());
            }
        }
    }

    private static String firstValue(ApplicationArguments args, String name, String fallback) {
        List<String> values = args.getOptionValues(name);
        if (values == null || values.isEmpty()) {
            return fallback;
        }
        String value = values.get(0);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static int intValue(ApplicationArguments args, String name, int fallback) {
        String value = firstValue(args, name, null);
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            System.err.printf("忽略非法 --%s=%s%n", name, value);
            return fallback;
        }
    }
}
