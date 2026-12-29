package com.tencent.db;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 客户群成员关系（customer_group_member 表）。每次扫描对单个群全量替换。
 */
@Data
public class CustomerGroupMemberRecord {

    private Long id;

    private String corpid;

    private String branchId;

    private String chatId;

    /** 成员 userid（内部成员）或 external_userid（外部联系人） */
    private String userid;

    /** 成员类型：1=企业成员，2=外部联系人 */
    private int type;

    /** 加入时间 */
    private LocalDateTime joinTime;

    /** 入群方式场景值 */
    private int joinScene;

    /** 邀请人 userid（若有） */
    private String invitorUserid;

    /** 最近一次扫描时间 */
    private LocalDateTime lastScanAt;
}
