package com.knowcache.rag;

import com.knowcache.config.KnowCacheProperties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用真实模型验证维度与语义区分度（不依赖数据库）。
 *
 * <p>模型目录由 {@code data/models/qwen3-embedding-0.6b} 提供；先执行 scripts/fetch-model.sh 下载。
 */
class OnnxEmbeddingClientTest {

    private static final Path MODEL_DIR = Path.of("data/models/qwen3-embedding-0.6b");

    private static OnnxEmbeddingClient client;

    @BeforeAll
    static void setUp() {
        assertTrue(Files.isDirectory(MODEL_DIR), "模型目录不存在：" + MODEL_DIR.toAbsolutePath());
        KnowCacheProperties properties = new KnowCacheProperties(
                new KnowCacheProperties.Embedding(MODEL_DIR.toString(), 8),
                new KnowCacheProperties.Rag(6, 40, 20, 0.45),
                new KnowCacheProperties.Llm("https://api.deepseek.com", "deepseek-flash", "", 30, 800));
        client = new OnnxEmbeddingClient(properties);
    }

    @AfterAll
    static void tearDown() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void dimensionIs1024() {
        assertEquals(1024, client.dimension());
        assertEquals(1024, client.embedQuery("你好").length);
    }

    @Test
    void relatedDocumentScoresHigherThanUnrelated() {
        float[] query = client.embedQuery("七天无理由退货的运费谁承担？");

        List<String> documents = List.of(
                "退款政策 7.2 七天无理由退货：自签收之日起七天内，商品未使用且包装完好，可申请无理由退货。运费由买家承担。",
                "发票说明 3.1 电子发票：订单完成后可在订单详情页申请电子发票，一般在三个工作日内开出。",
                "会员权益 5.4 积分抵扣：每消费一元累计一积分，积分可在结算时抵扣，100 积分抵 1 元。");

        List<float[]> vectors = client.embedDocuments(documents);
        assertEquals(documents.size(), vectors.size());

        float related = dot(query, vectors.get(0));
        float invoice = dot(query, vectors.get(1));
        float points = dot(query, vectors.get(2));

        assertTrue(related > 0.6f,
                "相关文档相似度应明显偏高，实际=" + related);
        assertTrue(invoice < 0.5f,
                "无关的发票文档相似度应偏低，实际=" + invoice);
        assertTrue(points < 0.5f,
                "无关的积分文档相似度应偏低，实际=" + points);
        assertTrue(related > invoice && related > points,
                "相关文档必须高于无关文档：" + related + " vs " + invoice + " / " + points);
    }

    private static float dot(float[] a, float[] b) {
        float sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }
}
