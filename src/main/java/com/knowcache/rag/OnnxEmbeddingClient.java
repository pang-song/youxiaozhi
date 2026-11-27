package com.knowcache.rag;

import ai.djl.huggingface.tokenizers.Encoding;
import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.djl.huggingface.tokenizers.PadTokenResolver;
import ai.djl.huggingface.tokenizers.TokenizerConfig;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.knowcache.config.KnowCacheProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Qwen3-Embedding-0.6B（int8 ONNX）的本地实现。
 *
 * <p>模型在第一次调用时懒加载，之后作为单例复用；查询侧加 Instruct 前缀，文档侧不加。
 * 批量向量化使用左 padding，输出取每行最后一个有效 token 的 hidden state 并做 L2 归一化。
 */
@Component
public class OnnxEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(OnnxEmbeddingClient.class);

    private static final int DIMENSION = 1024;
    private static final int BATCH_SIZE = 8;
    private static final int KV_LAYERS = 28;
    private static final int KV_HEADS = 8;
    private static final int KV_HEAD_DIM = 128;
    private static final long[] KV_SHAPE = {1, KV_HEADS, 0, KV_HEAD_DIM};

    private static final String QUERY_PREFIX =
            "Instruct: Given a customer support question, retrieve relevant knowledge base passages\nQuery: ";

    private static final String MODEL_FILE = "model_int8.onnx";
    private static final String TOKENIZER_FILE = "tokenizer.json";
    private static final String TOKENIZER_CONFIG_FILE = "tokenizer_config.json";

    private final KnowCacheProperties properties;

    private OrtEnvironment environment;
    private OrtSession session;
    private HuggingFaceTokenizer tokenizer;
    private int padTokenId;

    public OnnxEmbeddingClient(KnowCacheProperties properties) {
        this.properties = properties;
    }

    @Override
    public int dimension() {
        return DIMENSION;
    }

    @Override
    public synchronized float[] embedQuery(String text) {
        ensureInitialized();
        return embedBatch(List.of(QUERY_PREFIX + text)).get(0);
    }

    @Override
    public synchronized List<float[]> embedDocuments(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        ensureInitialized();
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, texts.size());
            vectors.addAll(embedBatch(texts.subList(start, end)));
        }
        return vectors;
    }

    private List<float[]> embedBatch(List<String> texts) {
        int batch = texts.size();
        long[][] ids = new long[batch][];
        long[][] masks = new long[batch][];
        int maxLength = 0;

        // 单条编码，批量里再统一左 padding（而不是用 tokenizer 的 padding 策略，便于控制 mask）。
        for (int i = 0; i < batch; i++) {
            Encoding encoding = tokenizer.encode(texts.get(i));
            ids[i] = encoding.getIds();
            masks[i] = encoding.getAttentionMask();
            maxLength = Math.max(maxLength, ids[i].length);
        }

        long[][] paddedIds = new long[batch][maxLength];
        long[][] paddedMasks = new long[batch][maxLength];
        long[][] positionIds = new long[batch][maxLength];

        for (int i = 0; i < batch; i++) {
            int offset = maxLength - ids[i].length;
            for (int j = 0; j < maxLength; j++) {
                if (j < offset) {
                    paddedIds[i][j] = padTokenId;
                    paddedMasks[i][j] = 0;
                    positionIds[i][j] = 0;
                } else {
                    int src = j - offset;
                    paddedIds[i][j] = ids[i][src];
                    paddedMasks[i][j] = masks[i][src];
                    // position_ids = cumsum(attention_mask) - 1，对左侧 pad 保持 0。
                    if (masks[i][src] == 1) {
                        positionIds[i][j] = (src == 0) ? 0 : positionIds[i][j - 1] + 1;
                    } else {
                        positionIds[i][j] = (j == 0) ? 0 : positionIds[i][j - 1];
                    }
                }
            }
        }

        return runModel(paddedIds, paddedMasks, positionIds);
    }

    private List<float[]> runModel(long[][] ids, long[][] masks, long[][] positions) {
        int batch = ids.length;
        int length = ids[0].length;
        long[] flatIds = flatten(ids);
        long[] flatMasks = flatten(masks);
        long[] flatPositions = flatten(positions);
        long[] shape = {batch, length};

        Map<String, OnnxTensor> feeds = new HashMap<>(4 + KV_LAYERS * 2);
        List<OnnxTensor> kvTensors = new ArrayList<>(KV_LAYERS * 2);

        try (OnnxTensor idsTensor = OnnxTensor.createTensor(environment, LongBuffer.wrap(flatIds), shape);
             OnnxTensor masksTensor = OnnxTensor.createTensor(environment, LongBuffer.wrap(flatMasks), shape);
             OnnxTensor positionsTensor = OnnxTensor.createTensor(environment, LongBuffer.wrap(flatPositions), shape)) {

            feeds.put("input_ids", idsTensor);
            feeds.put("attention_mask", masksTensor);
            feeds.put("position_ids", positionsTensor);

            // Qwen3 的 ONNX 图带 28 层 KV cache 输入，必须喂 [1,8,0,128] 的空张量。
            for (int layer = 0; layer < KV_LAYERS; layer++) {
                for (String kind : new String[]{"key", "value"}) {
                    OnnxTensor empty = OnnxTensor.createTensor(environment, FloatBuffer.allocate(0), KV_SHAPE);
                    kvTensors.add(empty);
                    feeds.put("past_key_values." + layer + "." + kind, empty);
                }
            }

            try (OrtSession.Result result = session.run(feeds)) {
                Optional<ai.onnxruntime.OnnxValue> value = result.get("last_hidden_state");
                if (value.isEmpty()) {
                    throw new IllegalStateException("ONNX 输出缺少 last_hidden_state");
                }
                OnnxTensor hiddenTensor = (OnnxTensor) value.get();
                float[][][] hidden = (float[][][]) hiddenTensor.getValue();
                return extractLastTokens(hidden, masks);
            }
        } catch (OrtException e) {
            throw new IllegalStateException("ONNX 推理失败：" + e.getMessage(), e);
        } finally {
            for (OnnxTensor tensor : kvTensors) {
                try {
                    tensor.close();
                } catch (Exception e) {
                    log.warn("关闭 KV 空张量失败：{}", e.getMessage());
                }
            }
        }
    }

    private List<float[]> extractLastTokens(float[][][] hidden, long[][] masks) {
        int batch = masks.length;
        List<float[]> vectors = new ArrayList<>(batch);
        for (int i = 0; i < batch; i++) {
            int last = -1;
            for (int j = 0; j < masks[i].length; j++) {
                if (masks[i][j] == 1) {
                    last = j;
                }
            }
            if (last < 0) {
                throw new IllegalStateException("输入文本没有有效 token，无法取向量");
            }
            float[] vector = hidden[i][last].clone();
            if (vector.length != DIMENSION) {
                throw new IllegalStateException("模型输出维度为 " + vector.length + "，期望 " + DIMENSION);
            }
            normalize(vector);
            vectors.add(vector);
        }
        return vectors;
    }

    private static void normalize(float[] vector) {
        double sum = 0;
        for (float v : vector) {
            sum += (double) v * v;
        }
        double norm = Math.sqrt(sum);
        if (norm == 0) {
            return;
        }
        for (int i = 0; i < vector.length; i++) {
            vector[i] /= (float) norm;
        }
    }

    private static long[] flatten(long[][] values) {
        int rows = values.length;
        int cols = rows == 0 ? 0 : values[0].length;
        long[] flat = new long[rows * cols];
        for (int i = 0; i < rows; i++) {
            System.arraycopy(values[i], 0, flat, i * cols, cols);
        }
        return flat;
    }

    private synchronized void ensureInitialized() {
        if (session != null) {
            return;
        }

        Path modelDir = Path.of(properties.embedding().modelDir());
        Path modelPath = modelDir.resolve(MODEL_FILE);
        Path tokenizerPath = modelDir.resolve(TOKENIZER_FILE);
        if (!Files.isRegularFile(modelPath) || !Files.isRegularFile(tokenizerPath)) {
            throw new IllegalStateException("Embedding 模型文件不存在：" + modelDir
                    + "（需要 " + MODEL_FILE + " 与 " + TOKENIZER_FILE + "）");
        }

        long started = System.currentTimeMillis();
        try {
            tokenizer = HuggingFaceTokenizer.builder()
                    .optTokenizerPath(modelDir)
                    .optAddSpecialTokens(true)
                    .optMaxLength(1024)
                    .optTruncation(true)
                    .build();
            padTokenId = resolvePadTokenId(modelDir);

            environment = OrtEnvironment.getEnvironment();
            try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
                options.setIntraOpNumThreads(properties.embedding().threads());
                session = environment.createSession(modelPath.toString(), options);
            }
            log.info("Embedding 模型加载完成：{}，dim={}，padTokenId={}，耗时 {}ms",
                    modelDir, DIMENSION, padTokenId, System.currentTimeMillis() - started);
        } catch (Exception e) {
            close();
            throw new IllegalStateException("加载 Embedding 模型失败：" + modelDir, e);
        }
    }

    /**
     * 从 tokenizer.json / tokenizer_config.json 解析 pad token id；解析不到时退回 0。
     */
    private static int resolvePadTokenId(Path modelDir) {
        try {
            TokenizerConfig config = TokenizerConfig.load(modelDir.resolve(TOKENIZER_CONFIG_FILE));
            String tokenizerJson = Files.readString(modelDir.resolve(TOKENIZER_FILE));
            PadTokenResolver.PadInfo info = PadTokenResolver.extractPadInfo(tokenizerJson, config);
            if (info != null && info.getPadId() >= 0) {
                return info.getPadId();
            }
        } catch (Exception e) {
            log.warn("未能从 tokenizer 解析 pad token，回退为 0：{}", e.getMessage());
        }
        return 0;
    }

    @PreDestroy
    public synchronized void close() {
        if (tokenizer != null) {
            try {
                tokenizer.close();
            } catch (Exception e) {
                log.warn("关闭 tokenizer 失败：{}", e.getMessage());
            }
            tokenizer = null;
        }
        if (session != null) {
            try {
                session.close();
            } catch (Exception e) {
                log.warn("关闭 ONNX session 失败：{}", e.getMessage());
            }
            session = null;
        }
        // OrtEnvironment 是进程级单例，不在这里关闭。
        environment = null;
    }
}
