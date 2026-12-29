package com.tencent.service.qa;

/**
 * 路由结果。
 *
 * @param content        最终发送正文（占位符已渲染）
 * @param layer          {@code L1} 关键词命中 / {@code L3} 兜底
 * @param entryId        命中的条目 id，兜底时为 null
 * @param entryScope     命中的作用域（CORPID/BRANCH/GLOBAL）
 * @param matchedKeyword 命中的关键词
 * @param degradedReason 降级原因，命中时为 null
 * @param latencyMs      路由耗时
 */
public record QaAnswer(
        String content,
        String layer,
        Long entryId,
        String entryScope,
        String matchedKeyword,
        String degradedReason,
        long latencyMs) {

    public static final String LAYER_L1 = "L1";
    public static final String LAYER_L2 = "L2";
    public static final String LAYER_L3 = "L3";

    public static final String REASON_NO_KEYWORD_HIT = "NO_KEYWORD_HIT";
    public static final String REASON_PLACEHOLDER_MISSING = "PLACEHOLDER_MISSING";
    public static final String REASON_FALLBACK_RATE_LIMITED = "FALLBACK_RATE_LIMITED";
    public static final String REASON_QA_DISABLED = "QA_DISABLED";
    /** 灰度门槛：该群（含继承上级）未配团队档案，本次不发，日志保留「本来会回什么」 */
    public static final String REASON_TEAM_NOT_CONFIGURED = "TEAM_NOT_CONFIGURED";

    /**
     * 售后高风险（退款 / 投诉 / 解约等）：按业务口径<b>不自动回复</b>，交给人工受理。
     *
     * <p>机器人在这类问题上答错或答慢都会升级冲突，比沉默更糟；安全网是既有的超时告警。</p>
     */
    public static final String REASON_SKIPPED_HIGH_RISK = "SKIPPED_HIGH_RISK";

    public static QaAnswer l1(String content, CompiledRule rule, long latencyMs) {
        return new QaAnswer(content, LAYER_L1, rule.entryId(),
                rule.scope() == null ? null : rule.scope().name(),
                rule.keyword(), null, latencyMs);
    }

    public static QaAnswer l3(String content, String degradedReason, long latencyMs) {
        return new QaAnswer(content, LAYER_L3, null, null, null, degradedReason, latencyMs);
    }
}
