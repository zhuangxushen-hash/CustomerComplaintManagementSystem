package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 后台登录鉴权配置（前缀 {@code app.auth}）。
 */
@Data
@ConfigurationProperties(prefix = "app.auth")
public class AppAuthProperties {

    /** 用户存储文件路径 */
    private String storePath = "data/users.json";

    /** 会话有效期（分钟），默认 8 小时 */
    private int sessionTtlMinutes = 480;
}
