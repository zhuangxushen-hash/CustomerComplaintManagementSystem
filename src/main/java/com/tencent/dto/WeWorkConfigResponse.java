package com.tencent.dto;

import com.tencent.entity.WeWorkConfig;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 返回给管理端的企业微信配置视图：不包含秘钥明文、不包含 RSA 私钥 PEM 正文。
 */
@Data
@Builder
public class WeWorkConfigResponse {

    private String id;
    private String name;
    private String branchId;
    private String corpid;

    /** 自建应用 AgentId（非秘钥，可与 corpid 一起在管理台展示） */
    private String agentId;

    /** 告警「点击进群」/ 日报榜单可信域名（非秘钥；留空时回退 application.yml 映射） */
    private String groupJumpHost;

    /** 每日总结播报专用应用 AgentId（非秘钥） */
    private String digestAgentId;

    /** 是否已保存播报专用应用 Secret（接口不返回 Secret 本身） */
    private boolean digestSecretConfigured;

    /** 是否已保存会话存档 Secret（接口不返回 Secret 本身） */
    private boolean sessionArchiveSecretConfigured;

    /** 是否已保存群信息相关 HTTP 接口用 Secret（接口不返回 Secret 本身） */
    private boolean groupInfoSecretConfigured;

    /** 是否已为该企业保存解密用 RSA 私钥 PEM 正文；接口<strong>永不</strong>返回私钥明文。 */
    private boolean privateKeyConfigured;

    private long timeout;
    private long limit;

    /** 超时回复时间阈值（分钟），默认 120 */
    private int replyTimeoutMinutes;

    /** 是否向配置人员发送「客户群超时未跟」应用消息（默认开） */
    private boolean replyTimeoutNotifyEnabled;

    /** 通知人员名单（userid） */
    private List<String> notifyUserIds;

    /** 销售负责人姓名：问答库答案 {salesName} 占位符取值来源 */
    private String salesName;
    /** 联系电话：{salesPhone} 占位符取值来源 */
    private String salesPhone;
    /** 微信号：{salesWechat} 占位符取值来源 */
    private String salesWechat;
    /** 补充说明：{salesNote} 占位符取值来源 */
    private String salesNote;
    /** 客服电话（分公司默认值）：{servicePhone} 占位符取值来源；团队档案优先 */
    private String servicePhone;

    /** 消息类型（逗号分隔 ALERT,DAILY）；前端据此回显类型复选。 */
    private String messageTypes;

    private Boolean enabled;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    public static WeWorkConfigResponse fromEntity(WeWorkConfig c) {
        if (c == null) {
            return null;
        }
        boolean pemOk = c.getPrivateKeyPem() != null && !c.getPrivateKeyPem().isBlank();
        boolean archiveOk = c.getSessionArchiveSecret() != null && !c.getSessionArchiveSecret().isBlank();
        boolean groupOk = c.getGroupInfoSecret() != null && !c.getGroupInfoSecret().isBlank();
        boolean digestOk = c.getDigestSecret() != null && !c.getDigestSecret().isBlank();
        int replyMin =
                c.getReplyTimeoutMinutes() != null && c.getReplyTimeoutMinutes() > 0
                        ? c.getReplyTimeoutMinutes()
                        : 120;
        boolean replyNotify =
                c.getReplyTimeoutNotifyEnabled() == null || Boolean.TRUE.equals(c.getReplyTimeoutNotifyEnabled());
        List<String> notify =
                c.getNotifyUserIds() != null ? new ArrayList<>(c.getNotifyUserIds()) : new ArrayList<>();
        return WeWorkConfigResponse.builder()
                .id(c.getId())
                .name(c.getName())
                .branchId(c.getBranchId())
                .corpid(c.getCorpid())
                .agentId(c.getAgentId())
                .groupJumpHost(c.getGroupJumpHost())
                .digestAgentId(c.getDigestAgentId())
                .digestSecretConfigured(digestOk)
                .sessionArchiveSecretConfigured(archiveOk)
                .groupInfoSecretConfigured(groupOk)
                .privateKeyConfigured(pemOk)
                .timeout(c.getTimeout())
                .limit(c.getLimit())
                .replyTimeoutMinutes(replyMin)
                .replyTimeoutNotifyEnabled(replyNotify)
                .notifyUserIds(notify)
                .messageTypes(c.getMessageTypes())
                .salesName(c.getSalesName())
                .salesPhone(c.getSalesPhone())
                .salesWechat(c.getSalesWechat())
                .salesNote(c.getSalesNote())
                .servicePhone(c.getServicePhone())
                .enabled(c.getEnabled())
                .createTime(c.getCreateTime())
                .updateTime(c.getUpdateTime())
                .build();
    }
}
