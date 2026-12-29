package com.tencent.service.qa;

/**
 * 问答条目作用域。
 *
 * <p>业务叫法（见 {@code docs/qa-p1-design.md} 第零节）：
 * <ul>
 *   <li>{@link #CORPID} = <b>分公司级</b>（单个企微主体），默认</li>
 *   <li>{@link #BRANCH} = <b>租户级</b>（该租户下所有分公司共用）</li>
 *   <li>{@link #GLOBAL} = 全局级（全部租户共用，仅超管可建）</li>
 * </ul></p>
 */
public enum QaScope {

    /** 分公司级：只对单个 corpid 生效。 */
    CORPID(0),

    /** 租户级：该 branch_id 下所有分公司共用。 */
    BRANCH(1),

    /** 全局级：全部租户共用。 */
    GLOBAL(2);

    private final int rank;

    QaScope(int rank) {
        this.rank = rank;
    }

    /** 越小越具体；匹配排序时同长度关键词按此升序优先。 */
    public int rank() {
        return rank;
    }

    public static QaScope from(String raw, QaScope fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return fallback;
        }
        String v = raw.trim();
        for (QaScope s : values()) {
            if (s.name().equalsIgnoreCase(v)) {
                return s;
            }
        }
        return fallback;
    }
}
