package com.loom.common.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.nio.charset.StandardCharsets;

/**
 * 全局异常收敛：把各类异常统一成 {@link ApiResponse} 信封。
 * <p>
 * 只在这里产出错误响应，业务代码里不需要 try-catch。
 *
 * <p><b>为什么每个响应都显式指定 {@code application/json}</b>：
 * SSE 端点（{@code @PostMapping(produces = TEXT_EVENT_STREAM_VALUE)}）出错时，
 * 浏览器发来的 {@code Accept} 只有 {@code text/event-stream}，Spring 若按内容协商
 * 选媒体类型会抛 {@code HttpMediaTypeNotAcceptableException}，前端只会收到一个
 * 空体会 500，看不到真正的错误码。显式预设 Content-Type 会跳过协商，
 * 保证任何情况下都能把错误码交给前端。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final MediaType JSON_UTF8 = new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8);

    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiResponse<Void>> handleBiz(BizException e, HttpServletRequest request) {
        ErrorCode code = e.errorCode();
        // 4xx 是可预期的业务失败，不打堆栈；5xx 才需要排查
        if (code.status().is5xxServerError()) {
            log.error("[{}] {} {} -> {}", TraceIds.current(), request.getMethod(), request.getRequestURI(), e.getMessage(), e);
        } else {
            log.info("[{}] {} {} -> {} {}", TraceIds.current(), request.getMethod(),
                    request.getRequestURI(), code.code(), e.getMessage());
        }
        return json(code.status(), ApiResponse.fail(code, e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidBody(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(this::describe)
                .orElse(ErrorCode.PARAM_INVALID.defaultMessage());
        return badRequest(message);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleInvalidParam(ConstraintViolationException e) {
        String message = e.getConstraintViolations().stream()
                .findFirst()
                .map(v -> v.getPropertyPath() + " " + v.getMessage())
                .orElse(ErrorCode.PARAM_INVALID.defaultMessage());
        return badRequest(message);
    }

    @ExceptionHandler({
            IllegalArgumentException.class,
            HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(Exception e) {
        return badRequest(e.getMessage() == null ? ErrorCode.PARAM_INVALID.defaultMessage() : e.getMessage());
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnauthenticated(AuthenticationException e) {
        return json(ErrorCode.UNAUTHORIZED.status(),
                ApiResponse.fail(ErrorCode.UNAUTHORIZED, ErrorCode.UNAUTHORIZED.defaultMessage()));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleForbidden(AccessDeniedException e) {
        return json(ErrorCode.FORBIDDEN.status(),
                ApiResponse.fail(ErrorCode.FORBIDDEN, ErrorCode.FORBIDDEN.defaultMessage()));
    }

    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiResponse<Void>> handleNotFound(Exception e) {
        return json(ErrorCode.NOT_FOUND.status(),
                ApiResponse.fail(ErrorCode.NOT_FOUND, "接口不存在"));
    }

    /** 兜底：非预期异常。绝不把堆栈返回给前端。 */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception e, HttpServletRequest request) {
        log.error("[{}] 未处理异常 {} {}", TraceIds.current(), request.getMethod(), request.getRequestURI(), e);
        return json(ErrorCode.INTERNAL_ERROR.status(),
                ApiResponse.fail(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.defaultMessage()));
    }

    private ResponseEntity<ApiResponse<Void>> badRequest(String message) {
        return json(ErrorCode.PARAM_INVALID.status(),
                ApiResponse.fail(ErrorCode.PARAM_INVALID, message));
    }

    /** 显式预设 Content-Type，跳过内容协商，保证 SSE 端点也能返回 JSON 错误体 */
    private static ResponseEntity<ApiResponse<Void>> json(HttpStatus status, ApiResponse<Void> body) {
        return ResponseEntity.status(status).contentType(JSON_UTF8).body(body);
    }

    private String describe(FieldError error) {
        return error.getField() + " " + error.getDefaultMessage();
    }
}
