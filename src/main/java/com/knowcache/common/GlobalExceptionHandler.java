package com.knowcache.common;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.NoSuchElementException;

/**
 * 全局异常 → 契约错误体 {code,message,data:null,traceId} + 正确的 HTTP 状态码。
 * 状态码映射：40100→401、40300→403、40400→404、40900→409、41300→413、42900→429、
 * 50310/50330→503、40000→400、其它→500（与 ErrorResponseWriter.statusFor 同一规则）。
 * 500 兜底 code=50000（契约错误码表外），message「系统错误」，绝不返回 code=0。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** 契约错误码表没有 50000，兜底专用：内部错误，不向客户端泄漏细节。 */
    public static final int CODE_INTERNAL = 50000;

    private static ResponseEntity<ApiResponse<Void>> error(int code, String message) {
        return ResponseEntity.status(ErrorResponseWriter.statusFor(code))
                .body(ApiResponse.error(code, message));
    }

    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResponse<Void>> handleBiz(BizException ex) {
        if (ex.getCode() >= 50000) {
            log.warn("业务异常 code={}: {}", ex.getCode(), ex.getMessage());
        }
        return error(ex.getCode(), ex.getMessage());
    }

    /** 参数校验失败（@Valid / 绑定错误；MethodArgumentNotValidException 是 BindException 子类）→ 40000。 */
    @ExceptionHandler(org.springframework.validation.BindException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(org.springframework.validation.BindException ex) {
        String message = "参数校验失败";
        if (ex.getBindingResult().getFieldError() != null) {
            var err = ex.getBindingResult().getFieldError();
            message = err.getField() + " " + err.getDefaultMessage();
        }
        return error(40000, message);
    }

    /** 请求体不可读 / 类型不匹配 / 方法不支持 → 40000。 */
    @ExceptionHandler({HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            HttpRequestMethodNotSupportedException.class})
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception ex) {
        return error(40000, "参数校验失败：" + ex.getMessage());
    }

    /** 上传超限（20MB）→ 41300。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleTooLarge(MaxUploadSizeExceededException ex) {
        return error(41300, "文件超过 20MB 或类型不允许");
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotFound(NoSuchElementException ex) {
        return error(40400, ex.getMessage() == null ? "资源不存在" : ex.getMessage());
    }

    /** 状态机非法流转 / 资源冲突 → 40900。 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse<Void>> handleConflict(IllegalStateException ex) {
        return error(40900, ex.getMessage() == null ? "状态冲突" : ex.getMessage());
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiResponse<Void>> handleNoHandler(Exception ex, HttpServletRequest request) {
        return error(40400, "接口不存在: " + request.getMethod() + " " + request.getRequestURI());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnknown(Exception ex, HttpServletRequest request) {
        log.error("未处理异常 {} {}", request.getMethod(), request.getRequestURI(), ex);
        return error(CODE_INTERNAL, "系统错误");
    }
}
