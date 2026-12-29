package com.tencent.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次播报的榜单快照：消息正文只留数字 + 链接，榜单/明细落盘到此结构，
 * H5 页通过免登录接口按快照 id 读取，保证「点开看到的数据」与「消息里的数字」是同一批。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TeamDigestSnapshot {

    /** 快照 id：{yyyyMMdd-HHmmss}-{corpid后缀6位}，作为链接参数 */
    private String id;

    /** 播报类型：工作日播报 / 假期汇总 / 周报 / 月报 */
    private String label;

    /** 快照周期类型：DAILY / WEEKLY / MONTHLY（历史快照无此字段，按 DAILY 兼容） */
    private String digestType;

    /** 快照所属企业 corpid（OAuth 按企业走代理；放头部便于按文件名/头部快速定位） */
    private String corpid;

    /** 生成时间 yyyy-MM-dd HH:mm:ss */
    private String generatedAt;

    /** 统计窗口 */
    private String from;
    private String to;

    /** 核心数字（与消息正文一致） */
    private int monitored;
    private int timeout;
    private double replyRate;
    private int sensitive;
    private int leftOwnerCount;

    /** 统计周期内活跃群数（播报窗口 from~to 内有消息的监控客户群 ∪ 窗口内有告警/敏感词记录的群）——超时预警率/敏感词群占比的分母 */
    private int activeRooms;
    /** 统计周期活跃率 = activeRooms / monitored */
    private double activeRate;

    /** 超时预警群数：窗口内触发过 reply_timeout 的群（含已回复），按群去重 */
    private int alertedRooms;
    /** 预警后已回复群数：上述群里 replied=true 的群，按群去重 */
    private int repliedAlertRooms;
    /** 超时预警率 = alertedRooms / activeRooms（活跃群数；历史快照旧口径为 /monitored） */
    private double alertRate;
    /** 超时回复率 = repliedAlertRooms / alertedRooms */
    private double alertReplyRate;
    /** 敏感词群占比 = sensitive / activeRooms（活跃群数；历史快照旧口径为 /monitored） */
    private double sensitiveRate;

    /** 群→群主映射（下沉明细按群主/群名过滤用）；历史快照无此字段时降级提示 */
    private List<RoomOwner> roomOwners = new ArrayList<>();

    /** 收件人 userid：H5 OAuth 拿到的 userid 必须等于它才能看（防转发泄露） */
    private String recipientUserid;

    /** 收件人角色：MANAGER / OWNER */
    private String recipientRole;

    /** 维度：企微=全局汇总 / 团队=负责人团队 */
    private String dimension = "企微";

    /** 维度名称，如「全企微」或团队部门路径 */
    private String dimensionName = "全企微";

    /** ① 群回复率榜单（按群，回复率从高到低） */
    private List<GroupRank> groupRanking = new ArrayList<>();

    /** ② 群主回复率榜单（按群主聚合，高到低） */
    private List<OwnerRank> ownerRanking = new ArrayList<>();

    /** ③ 敏感词榜单（按群主聚合的敏感触发群数，高到低） */
    private List<SensitiveOwnerRank> sensitiveOwnerRanking = new ArrayList<>();

    /** ④ 离职未变更群主明细 */
    private List<LeftOwner> leftOwners = new ArrayList<>();

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GroupRank {
        private String roomId;
        private String groupName;
        private int timeout;
        private int sensitive;
        private double replyRate;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OwnerRank {
        private String userid;
        private String name;
        private int groupCount;
        /** 该群主名下统计周期内活跃群数 */
        private int activeGroups;
        private int timeout;
        private double replyRate;
        /** 该群主触发过超时预警的群数（含已回） */
        private int alertedGroups;
        /** 上述群里已闭环的群数 */
        private int repliedAlertGroups;
        /** 超时回复率 = repliedAlertGroups / alertedGroups */
        private double alertReplyRate;
    }

    /** 敏感词榜单条目：群主名下的敏感词触发群数。userid="__UNASSIGNED__" 表示未分配（无群主）。 */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SensitiveOwnerRank {
        private String userid;
        private String name;
        private int sensitiveRooms;
        /** 该群主名下客户群总数 */
        private int groupCount;
        /** 该群主名下统计周期内活跃群数（敏感词率分母 + 榜单展示） */
        private int activeGroups;
        /** 敏感词率 = sensitiveRooms / activeGroups（活跃群数；历史快照旧口径为 /groupCount） */
        private double sensitiveRate;
    }

    /** 群→群主轻量映射，供明细接口按群主/roomId 过滤流水。 */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RoomOwner {
        private String roomId;
        private String userid;
        private String name;
        /** 群名，供未交接群按群名点开明细时反查 roomId */
        private String groupName;
        /** 群主是否已离职（无群主、离职未变更均视为可下沉到「未交接」） */
        private boolean left;
        /** 统计周期内是否活跃（有消息或有告警记录）；明细页个人指标分母用 */
        private boolean active;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LeftOwner {
        private String userid;
        private String name;
        private int groupCount;
        /** 该离职群主名下的群名（最多列几个） */
        private List<String> groupNames = new ArrayList<>();
    }
}
