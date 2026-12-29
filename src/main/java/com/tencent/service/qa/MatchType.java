package com.tencent.service.qa;

/**
 * 关键词匹配方式。
 */
public enum MatchType {

    /** 包含匹配（默认），最宽松，配合排除词使用。 */
    CONTAINS,

    /** 整句精确匹配（归一化后完全相等）。 */
    EXACT,

    /** 正则匹配（{@code find()} 语义，不要求整串匹配）。 */
    REGEX;

    public static MatchType from(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return CONTAINS;
        }
        String v = raw.trim();
        for (MatchType t : values()) {
            if (t.name().equalsIgnoreCase(v)) {
                return t;
            }
        }
        return CONTAINS;
    }
}
