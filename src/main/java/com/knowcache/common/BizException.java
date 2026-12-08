package com.knowcache.common;

/**
 * 业务异常：携带契约错误码，由 GlobalExceptionHandler 翻译为 HTTP 状态码。
 *
 * 常用码：40000 参数校验 / 40100 未登录 / 40300 越权 / 40400 不存在 /
 * 40900 状态机非法流转 / 41300 文件不合规 / 42900 限流 / 50310、50330 下游不可用。
 */
public class BizException extends RuntimeException {

    private final int code;

    public BizException(int code, String message) {
        super(message);
        this.code = code;
    }

    public BizException(int code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public int getCode() {
        return code;
    }
}
