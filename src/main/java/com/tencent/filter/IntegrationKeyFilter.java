package com.tencent.filter;

import com.tencent.entity.SysUser;
import com.tencent.security.SecurityContext;
import com.tencent.service.UserService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;

/**
 * 服务间调用鉴权：只拦 {@code /api/integration/**}，校验 {@code X-Integration-Key}。
 *
 * <p>这些接口供法智汇（律师端）调用，不走后台登录态，因此必须有自己的凭据。
 * Key 从环境变量注入（{@code WEWORK_DOC_INTEGRATION_KEY}），<b>不硬编码、不落盘、不进日志</b>。
 * 未配置 key 时一律拒绝（安全默认，避免误开放）。</p>
 *
 * <p>{@code /api/proxy/**} 是「法智汇 B 端新前端」的通用代理前缀：同样用本 key 鉴权，
 * 校验通过后注入一个「系统超管」到 SecurityContext，使现有 Controller 的分公司隔离逻辑
 * 以「查全部」运行（权限边界由法智汇侧控制）。代理请求不经过 AuthInterceptor，
 * 故需在本 Filter 内自行清理 SecurityContext，避免线程复用污染。</p>
 */
@Slf4j
@Component
@Order(1)
public class IntegrationKeyFilter extends OncePerRequestFilter {

    private static final String HEADER = "X-Integration-Key";
    private static final String PREFIX = "/api/integration/";
    private static final String PROXY_PREFIX = "/api/proxy/";

    @Value("${wework.doc.integration-key:}")
    private String expectedKey;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return !uri.startsWith(PREFIX) && !uri.startsWith(PROXY_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (expectedKey == null || expectedKey.isBlank()) {
            log.warn("[集成接口] 未配置 wework.doc.integration-key，拒绝访问 uri={}", request.getRequestURI());
            deny(response, "集成接口未启用");
            return;
        }
        String provided = request.getHeader(HEADER);
        if (provided == null || !constantTimeEquals(provided, expectedKey)) {
            log.warn("[集成接口] 校验失败 uri={} from={}", request.getRequestURI(), request.getRemoteAddr());
            deny(response, "凭据无效");
            return;
        }
        // 代理前缀：注入系统超管到 SecurityContext（现有 Controller 的分公司隔离据此查全部）
        boolean proxy = request.getRequestURI().startsWith(PROXY_PREFIX);
        if (proxy) {
            SysUser sys = new SysUser();
            sys.setId("integration-proxy");
            sys.setUsername("integration-proxy");
            sys.setDisplayName("集成代理");
            sys.setRole(UserService.ROLE_SUPER_ADMIN);
            sys.setBranchIds(new ArrayList<>());
            sys.setEnabled(true);
            SecurityContext.set(sys);
        }
        try {
            chain.doFilter(request, response);
        } finally {
            if (proxy) {
                SecurityContext.clear();
            }
        }
    }

    /** 定时比较，避免按字符逐位比较带来的时间侧信道。 */
    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static void deny(HttpServletResponse response, String msg) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":-1,\"message\":\"" + msg + "\"}");
    }
}
