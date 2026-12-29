package com.tencent.config;

import com.tencent.interceptor.AuthInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 注册鉴权拦截器：所有 /api/** 需登录（除 /api/auth/login）。
 *
 * <p>{@code /jump-api/**} 是告警「点击进群」H5 页的签名接口，在企微内置浏览器打开时无后台登录态，
 * 故不纳入鉴权；其安全性由后端「仅对已登记 corpid 签名」保证。</p>
 *
 * <p>{@code /api/bot/**} 是 Mac 端机器人轮询发件箱的接口，无后台登录态，
 * 改由请求头 {@code X-Bot-Token} 校验，因此同样排除登录拦截器。</p>
 *
 * <p>{@code /api/doc/sidebar/**} 是企微聊天侧边栏 H5 的接口，跑在企微内置浏览器里、没有后台登录态。
 * 其安全性由「corpid 必须在配置中登记 + OAuth2 code 一次性」保证：签名只对已登记企业签发，
 * 不返回任何 secret。调试类接口（configs/routing）另有 {@code wework.doc.debug-api-enabled} 开关。</p>
 *
 * <p>{@code /api/integration/**} 供法智汇（律师端）调用，不走登录态，
 * 由 {@link com.tencent.filter.IntegrationKeyFilter} 按 {@code X-Integration-Key} 独立鉴权。</p>
 *
 * <p>{@code /digest-api/**} 是团队播报榜单 H5 的免登录接口（企微内置浏览器无后台登录态），
 * 不在 /api/** 下天然放行；安全性由 OAuth code 换 userid 且必须与快照收件人一致保证。</p>
 */
@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/auth/login",
                        "/api/bot/**",
                        "/api/doc/sidebar/**",
                        "/api/integration/**",
                        "/api/proxy/**");
        // jump-api 不在 /api/** 下，天然不受拦截器管辖；此处显式声明仅为阅读清晰
        // /api/integration/** 走 IntegrationKeyFilter 的 X-Integration-Key 独立鉴权
    }

    /**
     * 静态资源禁用强缓存。
     *
     * <p>前端是单文件 {@code index.html}，不带构建指纹（没有 hash 文件名）。
     * 默认响应只有 Last-Modified、没有 Cache-Control，浏览器会按启发式规则继续使用旧副本，
     * 导致发版后用户看到的还是上一版页面（曾出现「新增的 tab 看不到」）。
     * 这里显式声明 {@code no-cache}：允许缓存但每次都要回服务端校验，
     * 命中 304 时依然很快，同时保证发版即时生效。</p>
     */
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/**")
                .addResourceLocations("classpath:/static/")
                .setCacheControl(CacheControl.noCache());
    }
}
