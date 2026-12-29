package com.tencent.dto;

import lombok.Data;

/**
 * 在线测试入参。
 */
@Data
public class QaTestRequest {

    /** 分公司（企微主体）；后端据此反查租户 ID 与联系人信息 */
    private String corpid;

    /** 模拟客户提问 */
    private String question;

    /** 模拟的群名称，用于渲染 {groupName}；为空时按「测试群」处理 */
    private String groupName;

    /** 模拟的客户群 id（roomid）：填了就按「群 → 团队」解析，验证真实回话内容 */
    private String roomId;

    /** 指定团队部门 id：只在未填 roomId 时生效（用于单独验证某个团队的档案配置） */
    private String deptId;
}
