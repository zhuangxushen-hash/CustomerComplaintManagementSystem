package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 客户端机器人（Mac RPA）发件箱配置（前缀 {@code wework.bot-agent}）。
 *
 * <p>后端只负责把待发消息落到发件箱，由 Mac 端轮询脚本取走并在企业微信客户端发送，
 * 用于官方接口无法直接触达的客户群场景。</p>
 */
@Data
@ConfigurationProperties(prefix = "wework.bot-agent")
public class BotAgentProperties {

    /** 云端二次确认默认最大尝试次数（final 常量，供注解引用） */
    public static final int DEFAULT_MAX_CONFIRM_ATTEMPTS = 3;

    /** 云端二次确认默认间隔分钟数 */
    public static final int DEFAULT_CONFIRM_INTERVAL_MINUTES = 5;

    /** 是否启用发件箱接口，默认开启；关闭后所有 /api/bot 请求一律拒绝。 */
    private boolean enabled = true;

    /**
     * Mac 端轮询脚本使用的共享 token（请求头 {@code X-Bot-Token}）。
     * 留空表示未配置，接口会直接拒绝，避免裸奔。
     */
    private String token = "";

    /** 发件箱落盘目录。 */
    private String outboxDir = "data/bot-outbox";

    /** 任务被取走后的租约时长（秒）；超时未回执自动退回待发，避免 Mac 掉线丢任务。 */
    private int claimLeaseSeconds = 60;

    /** 已完成任务（SENT / FAILED）保留天数，超过则在下次读写时清理。 */
    private int retentionDays = 7;

    /**
     * PENDING 状态兜底过期分钟数：从入箱起超过这么久还没被领走，一律置 FAILED 避免发件箱无限膨胀。
     * 默认 240 分钟（4 小时），足够让客户端重启/故障恢复后仍能领走。
     * 设 0 表示不兜底过期（不推荐）。
     */
    private int pendingExpireMinutes = 240;

    /** 单次轮询最多下发的任务数，默认 1 条，便于后端精确控制发送节奏。 */
    private int maxBatchSize = 1;

    /** 同一客户群两次发送的最小间隔（秒）。 */
    private int minIntervalSameRoomSeconds = 2;

    /** 跨客户群两次发送的最小间隔（秒），对应风控要求的 3~5 秒。 */
    private int minIntervalCrossRoomSeconds = 4;

    /** 每分钟最多发送条数。 */
    private int maxPerMinute = 20;

    /** 每小时最多发送条数。 */
    private int maxPerHour = 200;
}
