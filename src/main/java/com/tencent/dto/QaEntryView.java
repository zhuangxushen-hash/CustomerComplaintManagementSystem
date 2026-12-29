package com.tencent.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 问答条目视图（后台列表与详情共用）。
 */
@Data
public class QaEntryView {

    private Long id;
    /** 租户 ID（BranchCompany.id），由后端反查，不接受前端传值 */
    private String branchId;
    /** 分公司（企微主体）corpid，scope=CORPID 时有效 */
    private String corpid;
    /** CORPID=分公司级 / BRANCH=租户级 / GLOBAL=全局级 */
    private String scope;
    private String category;
    private String question;
    private String answer;
    private Integer priority;
    private Boolean enabled;
    private Long hitCount;
    private LocalDateTime lastHitAt;
    private LocalDateTime createAt;
    private LocalDateTime updateAt;
    private List<Keyword> keywords = new ArrayList<>();

    /** 挂在条目下的一个关键词。 */
    @Data
    public static class Keyword {
        private Long id;
        private String keyword;
        /** CONTAINS / EXACT / REGEX */
        private String matchType;
        /** 逗号分隔，命中任一则该关键词失效 */
        private String excludeKeywords;
    }
}
