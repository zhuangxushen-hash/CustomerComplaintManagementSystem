package com.tencent.entity;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonProperty.Access;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 企业微信配置实体（持久化为 {@code wework-configs.json}）。
 */
@Data
public class WeWorkConfig {
    private String id;
    private String name;

    /** 所属分公司主体 id（6 位） */
    private String branchId;

    private String corpid;

    /**
     * 管理后台「聊天内容存档」Secret，用于 Finance SDK {@code Init} 与会话存档拉取。
     */
    @JsonProperty("sessionArchiveSecret")
    @JsonAlias("secret")
    private String sessionArchiveSecret;

    private long timeout = 10;
    private long limit = 1000;

    /**
     * 该企业会话存档 RSA 私钥 PEM <strong>正文</strong>（含 {@code -----BEGIN ...-----} 整段）。
     */
    private String privateKeyPem;

    /**
     * 「客户联系」等自建应用 Secret，用于获取 access_token 并调用「获取客户群详情」等 HTTP 接口，
     * <strong>不可</strong>与会话存档 Secret 混用；可选，未配置时敏感词命中无法解析客户群名称。
     */
    @JsonProperty("groupInfoSecret")
    @JsonAlias("contactCorpSecret")
    private String groupInfoSecret;

    /**
     * 自建应用 AgentId（管理后台 → 应用管理 → 目标应用详情中「AgentId」）。
     * 若企业长期未调用接口导致无法依赖某些内置能力时，需通过自建应用 {@link #groupInfoSecret} 换取 access_token 拉取群信息；
     * 保存该编号便于与 Secret 成对管理、日志排障及后续扩展。
     */
    private String agentId;

    /**
     * 告警「点击进群」与日报榜单 H5 页所属的企业微信可信域名（仅 host，不含 https:// 与路径）。
     * 随租户配置热加载，无需改 application.yml / 重启；留空时回退 {@code wework.group-jump.hosts}。
     */
    private String groupJumpHost;

    /**
     * 「每日总结播报」专用自建应用 AgentId。与 {@link #groupInfoSecret} 所在的客户联系应用分离：
     * 播报消息只发给本企业成员，用这个应用的凭据发；留空则播报降级跳过该企业。
     */
    private String digestAgentId;

    /**
     * 「每日总结播报」专用自建应用 Secret，与 {@link #digestAgentId} 成对。存于 wework-configs.json，
     * 不写入 application.yml / git。
     */
    private String digestSecret;

    /**
     * 业务侧「超时未回复」判定时间窗口（单位：分钟）。缺省或非法时在服务层归一为 120（等同原 2 小时）。
     */
    @JsonProperty("replyTimeoutMinutes")
    private Integer replyTimeoutMinutes;

    /**
     * 仅用于读取旧版 {@code wework-configs.json} 中的 {@code replyTimeoutHours}（按小时解释，会迁移为分钟）。
     */
    @JsonProperty(value = "replyTimeoutHours", access = Access.WRITE_ONLY)
    private Integer legacyReplyTimeoutHours;

    /**
     * 是否下发「客户群超时未跟」应用消息；为 false 时仍维护 SLA 状态但不通知（可由运营在 /ops 接口调整）。
     */
    private Boolean replyTimeoutNotifyEnabled;

    /**
     * 接收通知的企业成员 userid（与通讯录一致），可配置多个。
     */
    private List<String> notifyUserIds = new ArrayList<>();

    /**
     * 销售负责人姓名：客户询问联系方式时，问答库答案里的 {@code {salesName}} 占位符取此值。
     */
    private String salesName;

    /**
     * 联系电话：答案里的 {@code {salesPhone}} 取此值。
     */
    private String salesPhone;

    /**
     * 微信号（可选）：答案里的 {@code {salesWechat}} 取此值。
     */
    private String salesWechat;

    /**
     * 补充说明，如工作时间（可选）：答案里的 {@code {salesNote}} 取此值。
     */
    private String salesNote;

    /**
     * 客服电话（分公司级默认值）：答案里的 {@code {servicePhone}} 取此值。
     * 团队档案配了同名电话时以团队为准，团队没配才用这里。
     */
    private String servicePhone;

    /**
     * 消息类型（逗号分隔）：{@code ALERT}=预警消息 / {@code DAILY}=日报消息，可多选。
     * null/空表示兼容旧数据——视为两种都开（存量行为不变）。
     */
    private String messageTypes;

    /**
     * 该企业的消息类型集合。
     * <ul>
     *   <li>{@code messageTypes == null}：存量旧数据（字段从未配置）→ 视为两种都开，保证老企业行为不变；</li>
     *   <li>{@code messageTypes == ""}：用户在页面上明确全不选 → 返回空集合，不发送任何消息；</li>
     *   <li>其它：按逗号切分并归一。</li>
     * </ul>
     */
    public java.util.Set<String> enabledMessageTypes() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (messageTypes == null) {
            // 存量兼容：字段从未写过 → 两种都开
            out.add("ALERT");
            out.add("DAILY");
            return out;
        }
        if (messageTypes.isBlank()) {
            return out; // 明确全不选
        }
        for (String s : messageTypes.split(",")) {
            String v = s == null ? "" : s.trim().toUpperCase();
            if ("ALERT".equals(v) || "DAILY".equals(v)) {
                out.add(v);
            }
        }
        return out;
    }

    /** Nullable in request bodies: null means leave unchanged on update; persisted configs are normalized to non-null. */
    private Boolean enabled;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
