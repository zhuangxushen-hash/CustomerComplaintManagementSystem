package com.tencent.db;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话内容存档（chat_message 表）实体。对应 {@code sql/chat_message.sql}。
 */
@Data
public class ChatMessage {

    private Long id;

    /** 企业微信企业 ID */
    private String corpid;

    /** 企业微信租户展示名 */
    private String tenantName;

    /** 群聊房间 ID，单聊为空串 */
    private String roomid;

    /** 企微消息 ID */
    private String msgid;

    /** 企微会话存档序号 */
    private long seq;

    /** 消息类型：text/image/voice/video/file/... */
    private String msgtype;

    /** 发送方角色：EXTERNAL/INTERNAL/UNKNOWN */
    private String senderRole;

    /** 发送方用户 ID（内部 userid 或外部 external_userid） */
    private String senderId;

    /** 文本内容（text/markdown 正文，其它类型为原始描述） */
    private String content;

    /** 该条会话存档解密后的完整 JSON */
    private String rawJson;

    /** 消息发送时间 */
    private LocalDateTime msgTime;

    /** 入库时间 */
    private LocalDateTime createTime;

    /**
     * 发送人姓名（展示用，不入库）。由通讯录副本按 corpid + sender_id 翻译；
     * 外部客户查不到时保持 null，前端回退显示 sender_id。
     */
    private String senderName;

    /**
     * 所属团队：该群群主所在部门的完整路径，如「示例甲/业务中心/诉讼二部」（展示用，不入库）。
     * 群主未知或群不在客户群监控表中时为 null，前端显示为空。
     */
    private String ownerDeptPath;

    /**
     * 所属团队的判定依据（展示用，不入库），如「群主 张砚修」「发言最多 朱部长（870 条）」。
     * 供前端鼠标悬停提示，便于人工核对团队归属是否合理。
     */
    private String teamBasis;

    /**
     * 群名称（展示用，不入库）。由客户群监控表 customer_group 按 corpid + roomid 翻译；
     * 群不在监控表中时保持 null，前端详情页回退显示群 ID。
     */
    private String groupName;
}