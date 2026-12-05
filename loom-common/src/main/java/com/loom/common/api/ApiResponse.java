package com.loom.common.api;

import java.time.Instant;

/**
 * 统一响应信封。
 *
 * <pre>
 * 成功：{ "code":0, "message":"ok",   "data":{...}, "traceId":"...", "timestamp":"..." }
 * 失败：{ "code":30001, "message":"站点不存在", "data":null, "traceId":"...", "timestamp":"..." }
 * </pre>
 *
 * {@code code == 0} 表示成功；HTTP 状态码同时保持语义（400/401/403/404/409/500），
 * 前端以 {@code code} 为准做更细的分支判断。
 */
public record ApiResponse<T>(int code, String message, T data, String traceId, Instant timestamp) {

    public static final int OK = 0;

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>(OK, "ok", data, TraceIds.current(), Instant.now());
    }

    public static ApiResponse<Void> ok() {
        return ok(null);
    }

    public static <T> ApiResponse<T> fail(ErrorCode errorCode, String message) {
        return new ApiResponse<>(errorCode.code(), message, null, TraceIds.current(), Instant.now());
    }

    public static <T> ApiResponse<T> fail(int code, String message) {
        return new ApiResponse<>(code, message, null, TraceIds.current(), Instant.now());
    }
}
