package com.tencent.entity;

import lombok.Data;

/**
 * 客户端机器人发件箱任务。
 *
 * <p>由后端写入、Mac 端轮询取走并在企业微信客户端发送，落盘为 {@code data/bot-outbox/outbox.json}。</p>
 */
@Data
public class BotOutboxTask {

    /** 待发送（可被轮询取走） */
    public static final String STATUS_PENDING = "PENDING";
    /** 已被客户端取走，租约内不再重复下发 */
    public static final String STATUS_CLAIMED = "CLAIMED";
    /** 客户端回执发送成功，等待云端会话存档二次确认 */
    public static final String STATUS_CONFIRMING = "CONFIRMING";
    /** 发送成功（已通过云端确认） */
    public static final String STATUS_SENT = "SENT";
    /** 发送失败（已用尽回执），保留原因供排查 */
    public static final String STATUS_FAILED = "FAILED";

    /** 自动回复客户消息 */
    public static final String KIND_AUTO_REPLY = "AUTO_REPLY";
    /** 超时提醒（发到客户群的安抚话术或内部提醒） */
    public static final String KIND_TIMEOUT_NOTICE = "TIMEOUT_NOTICE";
    /**
     * 历史超时补发：一次性给「欠客户回复」的群补一条安抚话术。
     *
     * <p>与 {@link #KIND_TIMEOUT_NOTICE} 的唯一区别是过期策略——常规超时话术 30 分钟发不出去就作废，
     * 补发要覆盖半个月的历史群、发送耗时较长，单独给 12 小时。</p>
     */
    public static final String KIND_BACKFILL_NOTICE = "BACKFILL_NOTICE";

    private String id;

    /** 所属企业 corpid，用于多租户排查 */
    private String corpid;

    /** 目标客户群 roomid（会话存档中的 roomid 即客户群 chat_id） */
    private String roomId;

    /** 目标群名称，Mac 端发送前据此校验，防止发错群 */
    private String groupName;

    /** 待发送正文 */
    private String content;

    /** 任务类型：{@link #KIND_AUTO_REPLY} / {@link #KIND_TIMEOUT_NOTICE} */
    private String kind;

    /** 任务状态：{@link #STATUS_PENDING} / {@link #STATUS_CLAIMED} / {@link #STATUS_SENT} / {@link #STATUS_FAILED} */
    private String status;

    /** 已被取走次数 */
    private int attempts;

    /** 创建时间（毫秒） */
    private long createTimeMs;

    /** 最近更新时间（毫秒） */
    private long updateTimeMs;

    /** 本次租约开始时间（毫秒），仅 CLAIMED 状态有效 */
    private long claimedAtMs;

    /** 发送成功时间（毫秒） */
    private long sentAtMs;

    /** 云端二次确认通过时间（毫秒）：CONFIRMING → SENT 时写入 */
    private long confirmedAtMs;

    /** 云端确认已尝试次数：最多 {@value com.tencent.config.BotAgentProperties#DEFAULT_MAX_CONFIRM_ATTEMPTS} 次，达到仍失败则置 FAILED + abnormal */
    private int confirmAttempts;

    /** 异常标记：非空表示云端确认连续失败 N 次仍未通过，任务最终置 FAILED */
    private String abnormalReason;

    /** 最近一次失败原因 */
    private String lastError;

    /** 来源消息 msgid（用于自动回复去重，可为空） */
    private String sourceMsgId;

    /**
     * 答案来源：{@code L1}（关键词命中）/ {@code L3}（兜底话术）/ {@code TEMPLATE}（问答库未启用时的固定话术）。
     * 仅用于排查与统计，不参与发送逻辑。
     */
    private String answerSource;
}
