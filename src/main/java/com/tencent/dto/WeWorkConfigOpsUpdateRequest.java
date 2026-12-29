package com.tencent.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 运营人员可修改：显示名称、回复超时（分钟）、通知人员、是否开启超时未跟应用消息通知、
 * 销售负责人联系方式（问答库答案占位符取值来源）。
 */
@Data
public class WeWorkConfigOpsUpdateRequest {
    private String name;
    private Integer replyTimeoutMinutes;
    private List<String> notifyUserIds = new ArrayList<>();
    /** null 表示本次不修改该开关 */
    private Boolean replyTimeoutNotifyEnabled;

    /** 销售负责人姓名 */
    private String salesName;
    /** 联系电话 */
    private String salesPhone;
    /** 微信号（可选） */
    private String salesWechat;
    /** 补充说明，如工作时间（可选） */
    private String salesNote;
    /** 客服电话（分公司默认值）：{servicePhone} 取值；null 表示本次不修改 */
    private String servicePhone;

    /** 消息类型（逗号分隔 ALERT,DAILY）；null 表示本次不修改 */
    private String messageTypes;
}
