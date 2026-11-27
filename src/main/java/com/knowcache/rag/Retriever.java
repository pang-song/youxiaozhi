package com.knowcache.rag;

import java.util.List;

public interface Retriever {

    List<RetrievedChunk> retrieve(String question, int topK);
}
