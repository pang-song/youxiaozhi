package com.knowcache.cli;

import com.knowcache.rag.AnswerService;
import com.knowcache.rag.ChunkImporter;
import com.knowcache.rag.CorpusImporter;
import com.knowcache.rag.CorpusImportResult;
import com.knowcache.rag.ImportResult;
import com.knowcache.rag.RagAnswer;
import com.knowcache.rag.RetrievedChunk;
import com.knowcache.rag.VectorRetriever;
import com.knowcache.rag.KeywordRetriever;
import com.knowcache.rag.HybridRetriever;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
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
    private final CorpusImporter corpusImporter;
    private final AnswerService answerService;
    private final JdbcTemplate jdbc;
    private final VectorRetriever vectorRetriever;
    private final KeywordRetriever keywordRetriever;
    private final HybridRetriever hybridRetriever;
    private final ApplicationContext context;

    public RagCommand(ChunkImporter importer, CorpusImporter corpusImporter, AnswerService answerService,
                      JdbcTemplate jdbc, VectorRetriever vectorRetriever, KeywordRetriever keywordRetriever,
                      HybridRetriever hybridRetriever, ApplicationContext context) {
        this.importer = importer;
        this.corpusImporter = corpusImporter;
        this.answerService = answerService;
        this.jdbc = jdbc;
        this.vectorRetriever = vectorRetriever;
        this.keywordRetriever = keywordRetriever;
        this.hybridRetriever = hybridRetriever;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (args.containsOption("import-corpus") || args.containsOption("import-docs")) {
            // --import-docs 是 KnowCacheApplication.CLI_OPTIONS 里预注册的别名，
            // 走它可确保以 WebApplicationType.NONE 启动；--import-corpus 为任务书正式名。
            String manifest = firstValue(args, "import-corpus",
                    firstValue(args, "import-docs", "data/corpus_school/cleaning_manifest.jsonl"));
            String corpusDir = firstValue(args, "corpus-dir", "data/corpus_school");
            int limit = intValue(args, "limit", 0);
            boolean reset = args.containsOption("reset");
            String only = firstValue(args, "only", "all");
            CorpusImportResult result =
                    corpusImporter.importManifest(Path.of(manifest), Path.of(corpusDir), limit, only, reset);
            System.out.printf("语料入库完成：文档 %d（PUBLISHED=%d, OFFLINE=%d），chunk %d，耗时 %.1fs%n",
                    result.documents(), result.publishedDocs(), result.offlineDocs(),
                    result.chunks(), result.millis() / 1000.0);
            exitIfWebMode();
            return;
        }
        if (args.containsOption("stats-corpus")) {
            statsCorpus();
            exitIfWebMode();
            return;
        }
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
            int limit = intValue(args, "limit", 10);
            if (args.containsOption("search-vector")) {
                hits = vectorRetriever.search(question, limit);
            } else if (args.containsOption("search-keyword")) {
                hits = keywordRetriever.search(question, limit);
            } else {
                hits = hybridRetriever.retrieve(question, limit);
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
                  --stats-corpus                语料入库统计 + 全量分块预估（只读）
                  --ingest[=路径] [--limit=N]   导入 NDJSON 语料（默认 data/corpus/docs.ndjson.gz）
                                 [--reset]      先清空已有语料
                  --import-corpus[=manifest] [--reset] [--limit=N] [--only=active|all]
                                 [--corpus-dir=目录]
                                             语料入库（W1b，默认 data/corpus_school/cleaning_manifest.jsonl；
                                             --reset 只清旧 Redis 语料；--import-docs 为等价别名）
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

    /**
     * 语料侧统计：清洗语料入库情况 + 旧 Redis 语料是否还在 + 全量分块预估（只读）。
     * 不依赖 cleaning_manifest.jsonl 是否存在，manifest 未验收时也能看库内现状。
     */
    private void statsCorpus() {
        List<Map<String, Object>> docStats = jdbc.queryForList(
                "SELECT status, COUNT(*) AS n FROM knowledge_document "
                        + "WHERE source_key LIKE 'corpus:%' GROUP BY status");
        long docs = docStats.stream().mapToLong(r -> ((Number) r.get("n")).longValue()).sum();
        long published = docStats.stream()
                .filter(r -> "PUBLISHED".equals(r.get("status")))
                .mapToLong(r -> ((Number) r.get("n")).longValue()).sum();
        long offline = docs - published;
        Long chunks = jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_chunk WHERE doc_id IN "
                        + "(SELECT id FROM knowledge_document WHERE source_key LIKE 'corpus:%')",
                Long.class);
        Long publishedChunks = jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_chunk WHERE published = 1 AND doc_id IN "
                        + "(SELECT id FROM knowledge_document WHERE source_key LIKE 'corpus:%')",
                Long.class);
        System.out.printf("语料文档 %d（PUBLISHED=%d, OFFLINE=%d），chunk %d（published=%d）%n",
                docs, published, offline, chunks, publishedChunks);

        List<Map<String, Object>> redisDocs = jdbc.queryForList(
                "SELECT id, status, chunk_count FROM knowledge_document WHERE source_key = 'redis-docs'");
        if (redisDocs.isEmpty()) {
            System.out.println("旧 Redis 语料：已清理");
        } else {
            redisDocs.forEach(r -> System.out.printf("旧 Redis 语料：doc #%s status=%s chunk_count=%s（--reset 才会清）%n",
                    r.get("id"), r.get("status"), r.get("chunk_count")));
        }

        try {
            long[] preview = corpusImporter.previewChunkCount(Path.of("data/corpus_school"));
            if (preview[0] > 0) {
                System.out.printf("语料文件 %d 篇，分块预估 %d（均 %.1f chunk/篇，单块 ≤1000 字符）%n",
                        preview[0], preview[1], preview[1] / (double) preview[0]);
            }
        } catch (RuntimeException e) {
            System.out.println("语料分块预估失败：" + e.getMessage());
        }
    }

    /** 新增 CLI 选项若以 web 模式启动（未命中 KnowCacheApplication.CLI_OPTIONS），跑完主动退出进程。 */
    private void exitIfWebMode() {
        if (context instanceof WebServerApplicationContext) {
            System.out.flush();
            System.exit(0);
        }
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
