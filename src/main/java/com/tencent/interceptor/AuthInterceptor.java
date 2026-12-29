package com.tencent.interceptor;

import com.tencent.entity.SysUser;
import com.tencent.security.SecurityContext;
import com.tencent.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;

/**
 * 鉴权拦截器：对所有 /api/** 校验 Bearer token（/api/auth/login 除外）。
 * 校验通过后将用户信息写入请求属性与 {@link SecurityContext}，供 Controller 取用。
 */
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

    private static final String AUTH_HEADER = "Authorization";
    private static final String TOKEN_PREFIX = "Bearer ";
    private static final String USER_ATTR = "currentUser";

    private final AuthService authService;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String uri = request.getRequestURI();
        if (uri.endsWith("/api/auth/login")) {
            return true;
        }
        SysUser user = authService.resolve(extractToken(request.getHeader(AUTH_HEADER)));
        if (user == null) {
            writeUnauthorized(response);
            return false;
        }
        request.setAttribute(USER_ATTR, user);
        SecurityContext.set(user);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        SecurityContext.clear();
    }

    private String extractToken(String header) {
        if (header == null) {
            return null;
        }
        if (header.startsWith(TOKEN_PREFIX)) {
            return header.substring(TOKEN_PREFIX.length()).trim();
        }
        return header.trim();
    }

    private void writeUnauthorized(HttpServletResponse response) throws Exception {
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":-1,\"message\":\"未登录或登录已过期\"}");
    }
}
