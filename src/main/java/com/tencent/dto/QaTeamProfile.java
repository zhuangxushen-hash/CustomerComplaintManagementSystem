package com.tencent.dto;

import lombok.Data;

/**
 * 问答库「团队档案」：一个部门一行，存该团队的销售负责人信息。
 *
 * <p>问答答案里的 {@code {salesName}} / {@code {salesPhone}} / {@code {salesWechat}} /
 * {@code {salesNote}} / {@code {servicePhone}} 占位符，先按「群所属团队」取本档案，
 * 团队未配或字段留空时再回落分公司默认档案。</p>
 */
@Data
public class QaTeamProfile {

    /** 自增主键；新增时为空 */
    private Long id;

    /** 企业微信主体 */
    private String corpid;

    /** 通讯录部门 id（字符串存，部门 id 可能是 32 位无符号数） */
    private String deptId;

    /** 部门完整路径（只读，后端按部门树算出，如「示例甲/业务中心/诉讼二部」） */
    private String deptPath;

    /** 销售负责人姓名：{salesName} 取值 */
    private String salesName;

    /** 联系电话：{salesPhone} 取值 */
    private String salesPhone;

    /** 微信号：{salesWechat} 取值 */
    private String salesWechat;

    /** 补充说明（如工作时间）：{salesNote} 取值 */
    private String salesNote;

    /** 客服电话：{servicePhone} 取值；留空则用分公司配置的客服电话 */
    private String servicePhone;

    /** 最后修改时间（只读） */
    private String updateAt;
}
