package com.tencent.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 新增 / 编辑问答条目入参。
 *
 * <p><b>不含 branchId</b>：租户 ID 一律由后端按 corpid 反查，防止伪造他租户 ID 越权写入。</p>
 */
@Data
public class QaEntryRequest {

    /** CORPID=分公司级（默认）/ BRANCH=租户级 / GLOBAL=全局级（仅超管） */
    private String scope;
    private String corpid;
    private String category;
    private String question;
    private String answer;
    private Integer priority;
    private Boolean enabled;
    private List<Keyword> keywords = new ArrayList<>();

    /** 关键词入参。 */
    @Data
    public static class Keyword {
        private String keyword;
        private String matchType;
        private String excludeKeywords;
    }
}
