package com.knowcache.rag;

import java.util.List;

/**
 * 文本向量化。查询侧带 Instruct 前缀，文档侧不带，由实现内部区分。
 */
public interface EmbeddingClient {

    int dimension();

    float[] embedQuery(String text);

    List<float[]> embedDocuments(List<String> texts);
}
