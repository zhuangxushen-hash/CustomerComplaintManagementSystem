package com.tencent.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * 团队播报名单中的一条：一个企微成员 userid。
 *
 * <p>角色两类：</p>
 * <ul>
 *   <li>{@code OWNER} 团队负责人：运行时用其 userid 在通讯录（ww_user）反查所属部门，
 *       该部门（含子部门）下的客户群即他负责的范围，播报只发自己团队的数据；</li>
 *   <li>{@code MANAGER} 管理层：收一份全企微维度的汇总。</li>
 * </ul>
 *
 * <p>只要求填 userid（决策：用户只给 USERID）。姓名 / 部门归属 / 所属企业在运行时从通讯录解析，
 * 解析不到的条目在播报时跳过并记日志，不影响其他人。</p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TeamDigestRecipient {

    /** 企微成员 userid（必填） */
    private String userid;

    /**
     * 可选：显式指定该收件人所属企业 corpid。跨企业同名 userid 或通讯录反查不准时填；
     * 留空则运行时遍历各企业通讯录反查归属。企微硬约束：userid 必须是该 corpid 通讯录成员。
     */
    private String corpid;

    /** 角色：OWNER=团队负责人 / MANAGER=管理层，默认 OWNER */
    private String role = "OWNER";

    /** 可选备注（姓名 / 说明），仅后台展示用，不参与统计 */
    private String note;

    /** 是否启用，默认 true */
    private Boolean enabled = true;

    public TeamDigestRecipient() {}

    public TeamDigestRecipient(String userid, String role, String note) {
        this.userid = userid;
        this.role = role;
        this.note = note;
    }

    public static boolean isManager(TeamDigestRecipient r) {
        return r != null && "MANAGER".equalsIgnoreCase(nvl(r.getRole()));
    }

    public static boolean isEnabled(TeamDigestRecipient r) {
        return r != null && r.getUserid() != null && !r.getUserid().isBlank()
                && !Boolean.FALSE.equals(r.getEnabled());
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
