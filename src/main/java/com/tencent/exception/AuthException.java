package com.tencent.exception;

/**
 * 鉴权/授权异常。由 {@code GlobalExceptionHandler} 统一转换为 JSON 响应。
 */
public class AuthException extends RuntimeException {

    private final int httpStatus;

    public AuthException(int httpStatus, String message) {
        super(message);
        this.httpStatus = httpStatus;
    }

    public int getHttpStatus() {
        return httpStatus;
    }
}
