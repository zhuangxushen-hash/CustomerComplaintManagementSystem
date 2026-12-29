package com.tencent.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

/**
 * 告警流水（敏感词命中 / 群内超时未回复）的一条记录视图。
 * <p>对应 {@code data/sensitive-notify-records/{corpid}_notify.jsonl} 中的一行 JSON；
 * 仅保留展示所需字段，忽略 seq / msgid / customerLastMsgEpochMs 等内部字段。</p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class NotifyRecordView {

    /** 记录时间，格式 {@code yyyy-MM-dd HH:mm:ss} */
    private String time;

    /** 租户（企业）名称 */
    private String tenantName;

    /** 企业 corpid */
    private String corpid;

    /** 群 roomid */
    private String roomId;

    /** 群名（可能为空） */
    private String groupName;

    /** 记录类型：{@code sensitive_hit} 敏感词 / {@code reply_timeout} 超时未回复 */
    private String recordType;

    /** 企微应用消息是否发送成功 */
    private Boolean notifySendOk;

    /** 超时阈值（分钟），仅超时未回复记录有值 */
    private Integer replyTimeoutMinutes;

    /** 触发告警的消息摘要 */
    private String textSummary;

    /** 命中的敏感词列表（仅敏感词记录有值） */
    private List<String> hits;

    /** 被通知的成员 userid 列表 */
    private List<String> notifyUserIds;

    /**
     * 客户末条消息时间（epoch ms），仅超时记录有值。
     * <p>与闭环事件（{@code reply_closed} 行）的关联键，页面不直接展示。</p>
     */
    private Long customerLastMsgEpochMs;

    /**
     * 是否已闭环（仅超时记录有值）：
     * {@code true} 告警后群内已出现员工发言；{@code false} 尚未回复；
     * {@code null} 表示该记录早于闭环统计上线，无闭环数据。
     */
    private Boolean replied;

    /** 闭环（员工首次回复）时间，格式 {@code yyyy-MM-dd HH:mm:ss} */
    private String repliedAt;

    /** 告警发出时间（闭环事件记录），格式 {@code yyyy-MM-dd HH:mm:ss}；无闭环数据时为空 */
    private String alertTime;

    /** 响应时长（分钟）：告警发出 → 员工回复（旧数据回退为「客户末条 → 回复」） */
    private Long replyLatencyMinutes;

    /** 告警时已超时时长（分钟）：客户末条 → 告警发出，应接近 SLA 阈值 + 检测周期漂移 */
    private Long overtimeMinutes;

    /** 闭环事件内部字段（{@code reply_closed} 行的员工回复时间 epoch ms），不对外展示 */
    private Long repliedAtEpochMs;

    /** 闭环事件内部字段（告警发出时间 epoch ms），不对外展示 */
    private Long alertEpochMs;
}
