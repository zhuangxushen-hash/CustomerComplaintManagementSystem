package com.tencent.advice;

import com.tencent.exception.AuthException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.HashMap;
import java.util.Map;

/**
 * 将 {@link AuthException} 统一转换为 {code, message} 响应。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(AuthException.class)
    public ResponseEntity<Map<String, Object>> handleAuth(AuthException e) {
        Map<String, Object> body = new HashMap<>();
        body.put("code", -1);
        body.put("message", e.getMessage() != null ? e.getMessage() : "鉴权失败");
        return ResponseEntity.status(e.getHttpStatus()).body(body);
    }
}
