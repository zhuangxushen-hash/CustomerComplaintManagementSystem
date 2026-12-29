package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 企微通讯录（部门树 / 成员）本地副本同步配置。
 * <p>依赖 {@code wework.finance.archive-db.enabled=true} 提供的 MySQL 数据源。</p>
 */
@Data
@ConfigurationProperties(prefix = "wework.contact-directory")
public class ContactDirectoryProperties {

    /** 是否启用通讯录同步，默认开启 */
    private boolean enabled = true;

    /**
     * 每天同步 Cron（Spring 6 字段：秒 分 时 日 月 周），默认 04:10，
     * 刻意与客户群扫描（03:07）错开，避免两类企微接口同时打。
     */
    private String cron = "0 10 4 * * *";

    /**
     * 启动时若本地副本为空则立即补一次同步（延迟数秒执行，等数据源就绪）。
     * 用于新部署或清库后无需等到次日凌晨才有「所属团队」数据。
     */
    private boolean syncOnStartupIfEmpty = true;

    /** 启动时补同步的延迟秒数。 */
    private long startupDelaySeconds = 5L;
}
