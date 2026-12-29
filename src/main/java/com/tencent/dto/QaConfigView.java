package com.tencent.dto;

import lombok.Data;

/**
 * 分公司问答库配置：自动回复开关 + 兜底话术 + 同群频控。
 *
 * <p>兜底话术按<b>分公司（corpid）</b>配置；不填时回落到 yml 全局模板
 * {@code wework.reply-timeout.group-notice-content}，保证灰度期行为与上线前一致。</p>
 */
@Data
public class QaConfigView {

    private String branchId;
    private String corpid;
    private Boolean autoReplyEnabled;
    private Boolean triggerTimeout;
    private Boolean triggerMention;
    /** 兜底话术，支持 {groupName} {salesName} 等占位符 */
    private String fallbackContent;
    /** 同群兜底最小间隔（小时） */
    private Integer fallbackMinHours;
}
