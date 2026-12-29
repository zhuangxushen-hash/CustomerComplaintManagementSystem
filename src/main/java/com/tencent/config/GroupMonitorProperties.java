package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 客户群监控（群创建时间 / 成员关系）配置。
 * <p>依赖 {@code wework.finance.archive-db.enabled=true} 提供的 MySQL 数据源；
 * 未开启 archive-db 时，群监控相关 Bean 不装配。</p>
 */
@Data
@ConfigurationProperties(prefix = "wework.group-monitor")
public class GroupMonitorProperties {

    /** 是否启用客户群监控（定时扫描 + 查询接口），默认开启 */
    private boolean enabled = true;

    /**
     * 每天扫描 Cron（Spring 6 字段：秒 分 时 日 月 周），默认每天 03:07，
     * 避开整点高峰。仅当 {@link #enabled}=true 时生效。
     */
    private String cron = "0 7 3 * * *";

    /**
     * 群与群之间的等待间隔（毫秒），用于给企微接口限速。
     * <p>背景：企微 {@code externalcontact/groupchat/get} 对高频并发调用会直接拒绝，
     * 实测「9 路并发」下 100% 失败（errcode=60011），而「串行 + 低频」下成功率 42.5%。
     * 因此扫描必须串行并按此间隔限速。</p>
     * 默认 120ms：约 5700 个群一轮需 12~15 分钟。设为 ≤0 表示不限速（不建议）。
     */
    private long scanIntervalMs = 120L;
}
