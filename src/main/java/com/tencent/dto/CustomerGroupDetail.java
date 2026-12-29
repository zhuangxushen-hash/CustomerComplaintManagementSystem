package com.tencent.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 「获取客户群详情」({@code externalcontact/groupchat/get}) 返回的结构化结果。
 */
@Data
public class CustomerGroupDetail {

    /** 客户群 ID（与会话存档 roomid 一致） */
    private String chatId;

    /** 群名 */
    private String name;

    /** 群主 userid */
    private String owner;

    /** 群创建时间（秒级 epoch） */
    private long createTime;

    /** 群成员列表 */
    private List<Member> members = new ArrayList<>();

    @Data
    public static class Member {

        /** 成员 userid（内部成员）或 external_userid（外部联系人） */
        private String userid;

        /** 成员类型：1=企业成员，2=外部联系人 */
        private int type;

        /** 加入时间（秒级 epoch） */
        private long joinTime;

        /** 入群方式（场景值） */
        private int joinScene;

        /** 邀请人 userid（若有） */
        private String invitorUserid;
    }
}
