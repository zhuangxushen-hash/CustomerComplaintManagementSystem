package com.tencent.entity;

import lombok.Data;

/**
 * 会话查询「按群汇总」单行结果。
 * <p>按 corpid + roomid 聚合 chat_message；群名取筛选范围内时间最新的一条非空 room_name
 * （群可能改名）；「所属团队」不存于 chat_message，由服务层按群主优先、发言最多员工兜底补齐，
 * 口径与明细视图 ContactDirectoryService.enrich() 一致。</p>
 */
@Data
public class ChatGroupStats {
    private String corpid;
    private String tenantName;
    private String roomId;
    private String groupName;
    /** 所属团队（群主部门完整路径，群主不可见时回退发言最多员工部门） */
    private String ownerDeptPath;
    /** 判定依据：群主 xxx / 发言最多 xxx（N 条） */
    private String teamBasis;
    /** 消息总数 */
    private long messageCount;
    /** 客户（EXTERNAL）消息数 */
    private long customerMessageCount;
    /** 员工（INTERNAL）消息数 */
    private long staffMessageCount;
    /** 参与客户数（去重 sender_id） */
    private long customerCount;
    /** 首次消息时间 yyyy-MM-dd HH:mm:ss */
    private String firstMessageTime;
    /** 末次消息时间 yyyy-MM-dd HH:mm:ss */
    private String lastMessageTime;
}
