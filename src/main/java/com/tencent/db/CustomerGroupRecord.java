package com.tencent.db;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 客户群快照（customer_group 表）。每次扫描 upsert 一条。
 */
@Data
public class CustomerGroupRecord {

    private Long id;

    /** 企业微信企业 ID */
    private String corpid;

    /** 所属分公司主体 id（6 位） */
    private String branchId;

    /** 客户群 ID */
    private String chatId;

    /** 群名 */
    private String name;

    /** 群主 userid */
    private String owner;

    /** 群真实创建时间（来自 group_chat.create_time） */
    private LocalDateTime createTime;

    /** 当前成员数（扫描当时） */
    private int memberCount;

    /** 本系统首次发现该群的时间（≈开始监控到新建的时间） */
    private LocalDateTime firstSeenAt;

    /** 最近一次扫描时间 */
    private LocalDateTime lastScanAt;

    /** 原始 group_chat JSON（便于回溯） */
    private String rawJson;

    private LocalDateTime createAt;

    private LocalDateTime updateAt;
}
