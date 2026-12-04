/** 统一 API 异常输出：鉴权、业务冲突和输入绑定错误映射为 Result，内部异常不直接公开。 */
package com.fancy.taxiagent.exception;

import com.fancy.taxiagent.domain.response.Result;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.HttpMediaTypeNotSupportedException;

/**
 * 全局异常处理器
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 处理未授权异常
     */
    @ExceptionHandler(UnauthorizedException.class)
    public Result handleUnauthorized(UnauthorizedException e) {
        log.warn("Unauthorized: {}", e.getMessage());
        return Result.fail(401, e.getMessage());
    }

    /**
     * 处理禁止访问异常
     */
    @ExceptionHandler(ForbiddenException.class)
    public Result handleForbidden(ForbiddenException e) {
        log.warn("Forbidden: {}", e.getMessage());
        return Result.fail(403, e.getMessage());
    }

    /**
     * 处理业务异常
     */
    @ExceptionHandler(BusinessException.class)
    public Result handleBusiness(BusinessException e) {
        log.warn("Business exception: code={}, message={}", e.getCode(), e.getMessage());
        return Result.fail(e.getCode(), e.getMessage());
    }

    /**
     * 处理参数非法异常
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public Result handleIllegalArgument(IllegalArgumentException e) {
        log.warn("Illegal argument: {}", e.getMessage());
        return Result.fail(400, e.getMessage());
    }

    /** 缺失幂等请求头和非法 JSON 都属于客户端输入错误，不泄露绑定异常中的原始请求内容。 */
    @ExceptionHandler({MissingRequestHeaderException.class, HttpMessageNotReadableException.class, MissingServletRequestPartException.class,
            MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    public Result handleRequestBinding(Exception e) {
        log.warn("请求绑定失败: type={}", e.getClass().getSimpleName());
        return Result.fail(400, "请求内容或必填请求头格式非法");
    }
    /** Multipart 容器在读取超大原文时提前拒绝，不公开文件路径、原文或容器异常细节。 */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result> handleOversizedUpload(MaxUploadSizeExceededException e) {
        log.warn("上传文件超过 Multipart 限制");
        return ResponseEntity.status(413).body(Result.fail(413, "上传请求超过文件大小限制"));
    }
    /** 文档上传只接收 Multipart，不把错误媒体类型作为内部故障。 */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Result> handleMediaType(HttpMediaTypeNotSupportedException e) {
        log.warn("请求媒体类型不受支持");
        return ResponseEntity.status(415).body(Result.fail(415, "请求媒体类型不受支持"));
    }

    /**
     * 处理其他未知异常
     */
    @ExceptionHandler(Exception.class)
    public Result handleException(Exception e) {
        log.error("Unexpected error", e);
        return Result.fail(500, "服务器内部错误");
    }
}
