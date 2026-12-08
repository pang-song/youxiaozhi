package com.knowcache.common;

import org.slf4j.MDC;

/**
 * N06 统一响应体：{code, message, data, traceId}。
 * 成功 code=0；失败 code 见 docs/api-contract.json conventions.error_codes。
 */
public record ApiResponse<T>(int code, String message, T data, String traceId) {

    private static final String OK_MESSAGE = "ok";

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(0, OK_MESSAGE, data, currentTraceId());
    }

    public static <T> ApiResponse<T> error(int code, String message) {
        return new ApiResponse<>(code, message, null, currentTraceId());
    }

    public static ApiResponse<Void> error(int code, String message, Void ignored) {
        return new ApiResponse<>(code, message, null, currentTraceId());
    }

    /** traceId 一律从 MDC 取（由 TraceIdFilter 写入），保证与响应头 X-Trace-Id 一致。 */
    public static String currentTraceId() {
        String traceId = MDC.get("traceId");
        return traceId == null ? "" : traceId;
    }
}
