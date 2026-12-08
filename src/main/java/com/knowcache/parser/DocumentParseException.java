package com.knowcache.parser;

/**
 * 文档解析失败（F04）。
 *
 * <p>上传流程捕获本异常后写入 {@code knowledge_document.parse_error} 并仍返回 200 + 记录，
 * 不会把上传请求打成 500。</p>
 */
public class DocumentParseException extends Exception {

    public DocumentParseException(String message) {
        super(message);
    }

    public DocumentParseException(String message, Throwable cause) {
        super(message, cause);
    }
}
