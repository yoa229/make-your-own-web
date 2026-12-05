package com.loom.common.api;

/**
 * 业务异常。所有"可以预期的失败"都用它抛出，由 {@link GlobalExceptionHandler} 转成统一信封。
 */
public class BizException extends RuntimeException {

    private final ErrorCode errorCode;

    public BizException(ErrorCode errorCode) {
        this(errorCode, errorCode.defaultMessage());
    }

    public BizException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public BizException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public boolean isForbidden() {
        return errorCode == ErrorCode.FORBIDDEN;
    }
}
