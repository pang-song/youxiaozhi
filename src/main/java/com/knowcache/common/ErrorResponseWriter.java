package com.knowcache.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * 供 filter（GlobalExceptionHandler 覆盖不到的阶段）直接写出契约错误体。
 * 体形状与 HTTP 状态码映射和 GlobalExceptionHandler 完全一致。
 */
public final class ErrorResponseWriter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ErrorResponseWriter() {
    }

    /** 按契约错误码推导 HTTP 状态码（与 GlobalExceptionHandler.statusFor 同一规则）。 */
    public static int statusFor(int code) {
        return switch (code) {
            case 40000 -> 400;
            case 40100 -> 401;
            case 40300 -> 403;
            case 40400 -> 404;
            case 40900 -> 409;
            case 41300 -> 413;
            case 42900 -> 429;
            case 50310, 50330 -> 503;
            default -> 500;
        };
    }

    public static void write(HttpServletResponse response, int code, String message) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(statusFor(code));
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(MAPPER.writeValueAsString(
                ApiResponse.error(code, message)));
    }
}
