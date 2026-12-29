package com.tencent.dto;

import lombok.Data;

/**
 * 在线测试结果。不写路由日志、不进入发件箱。
 */
@Data
public class QaTestResponse {

    /** L1 / L2 / L3 */
    private String layer;
    private Long entryId;
    private String entryScope;
    private String matchedKeyword;
    /** 渲染占位符后的最终发送内容 */
    private String answer;
    /** 降级原因：NO_KEYWORD_HIT / PLACEHOLDER_MISSING / FALLBACK_RATE_LIMITED / QA_DISABLED */
    private String degradedReason;
    private long latencyMs;
    /** 归一化后的问题，便于运营理解为什么没命中 */
    private String normalizedQuestion;

    /** 群所属团队（完整路径），如「示例甲/业务中心/诉讼二部」；未传群则 null */
    private String teamOfRoom;
    /** 群 → 团队的判定依据，如「群主 张砚修」「发言最多 朱部长（870 条）」 */
    private String teamBasis;
    /** 实际取到档案的团队路径；命中上级部门时形态为「示例甲/业务中心（继承上级）」 */
    private String teamProfilePath;
    /** 取值来源：TEAM=团队档案 / CORPID_DEFAULT=分公司默认档案 */
    private String teamSource;
}
