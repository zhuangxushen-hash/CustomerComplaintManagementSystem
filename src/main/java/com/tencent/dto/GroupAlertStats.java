package com.tencent.dto;

import lombok.Data;

/**
 * 告警流水按群聚合统计（一个客户群一行）。
 * <p>与「群告警清单」导出口径一致：超时告警与敏感词命中两类合并统计，按群汇总。</p>
 */
@Data
public class GroupAlertStats {

    /** 企业 corpid */
    private String corpid;

    /** 租户（企业）名称 */
    private String tenantName;

    /** 群 roomid */
    private String roomId;

    /** 群名（取筛选范围内最新一条非空群名，可能为空） */
    private String groupName;

    /** 超时未回复告警次数 */
    private long timeoutCount;

    /** 敏感词命中告警次数 */
    private long sensitiveCount;

    /** 告警合计（超时 + 敏感词） */
    private long totalCount;

    /** 首次告警时间，格式 {@code yyyy-MM-dd HH:mm:ss} */
    private String firstAlertTime;

    /** 末次告警时间，格式 {@code yyyy-MM-dd HH:mm:ss} */
    private String lastAlertTime;

    /** 区间内最长超时时长（分钟），无超时记录时为 null */
    private Long maxOvertimeMinutes;
}
