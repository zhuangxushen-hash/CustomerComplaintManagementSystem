package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "wework.http")
public class WeWorkHttpProperties {

    /** {@link com.tencent.entity.BranchCompany#domain} 为空时使用的官方 API 根地址 */
    private String directApiBase = "https://qyapi.weixin.qq.com";

    /**
     * 分公司配置了 domain 但未指定 port 时的默认端口（走 {@link #proxyScheme}）。
     */
    private int defaultPort = 80;

    /** 分公司 Nginx 正向代理入口协议，通常为 {@code http} */
    private String proxyScheme = "http";
}
