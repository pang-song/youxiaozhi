package com.knowcache.parser;

/**
 * 一个待入库的知识块草稿（分块产物，尚未向量化）。
 *
 * @param seq        文档内序号，从 0 开始；(doc_id, seq) 唯一，重解析幂等重建的键
 * @param sourceKey  溯源键 = 基础键 + "#" + seq（D4：url#seq）
 * @param pageTitle  所属文档标题
 * @param heading    标题路径（如 "第三章 条件 > 休学"），无标题为 null
 * @param content    块文本 = 标题路径 + 正文，单块 ≤ 1000 字符
 * @param searchText FULLTEXT 检索文本 = 标题 + heading + content（D8）
 * @param sourceUrl  引用跳转 URL（可空）
 * @param anchor     页内锚点（可空）
 */
public record ChunkDraft(
        int seq,
        String sourceKey,
        String pageTitle,
        String heading,
        String content,
        String searchText,
        String sourceUrl,
        String anchor) {
}
