package com.knowcache.rag;

/**
 * 语料入库结果：文档数（按清洗状态拆分）、chunk 数、耗时。
 *
 * @param documents    本次导入的文档数
 * @param publishedDocs 其中 status=PUBLISHED（manifest active）的文档数
 * @param offlineDocs  其中 status=OFFLINE（superseded/duplicate）的文档数
 * @param chunks       本次写入的 chunk 数
 * @param millis       耗时（毫秒）
 */
public record CorpusImportResult(int documents, int publishedDocs, int offlineDocs,
                                 int chunks, long millis) {
}
