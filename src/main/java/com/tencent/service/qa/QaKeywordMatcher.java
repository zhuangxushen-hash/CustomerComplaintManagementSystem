package com.tencent.service.qa;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * L1 关键词匹配（纯函数，无 IO、无状态，便于完整单测）。
 *
 * <p><b>排序规则（覆盖语义的关键）：</b></p>
 * <pre>
 * 1. 关键词长度 desc      —— 越具体越优先，可跨作用域比较
 * 2. scope 具体度 asc     —— 同长度时：CORPID(0) &gt; BRANCH(1) &gt; GLOBAL(2)
 * 3. priority desc
 * 4. updateAtMs desc
 * </pre>
 *
 * <p>为什么长度排在作用域之前：若作用域优先，全局级「样品价格」（4 字）会被分公司级
 * 「价格」（2 字）抢走，客户问「样品价格」时反而命中更宽泛的规则。先比长度后比作用域，
 * 两个诉求都能满足——分公司覆盖租户话术时用同一个词（长度相同），作用域才生效。</p>
 */
public final class QaKeywordMatcher {

    private QaKeywordMatcher() {
    }

    /** 按匹配优先级排序，返回新列表，不修改入参。 */
    public static List<CompiledRule> sort(List<CompiledRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return List.of();
        }
        List<CompiledRule> copy = new ArrayList<>(rules);
        copy.sort(ORDER);
        return copy;
    }

    private static final Comparator<CompiledRule> ORDER = Comparator
            .comparingInt(CompiledRule::keywordLength).reversed()
            .thenComparingInt(CompiledRule::scopeRank)
            .thenComparing(Comparator.comparingInt(CompiledRule::priority).reversed())
            .thenComparing(Comparator.comparingLong(CompiledRule::updateAtMs).reversed());

    /**
     * 在已排序的规则集里取第一条命中。
     *
     * @param preparedQuestion 已归一化的问题（{@link QaText#prepare(String)}）
     * @param sortedRules      已按 {@link #sort(List)} 排好序的规则
     * @return 命中的规则；无命中返回 {@code null}
     */
    public static CompiledRule match(String preparedQuestion, List<CompiledRule> sortedRules) {
        if (preparedQuestion == null || preparedQuestion.isEmpty()
                || sortedRules == null || sortedRules.isEmpty()) {
            return null;
        }
        for (CompiledRule rule : sortedRules) {
            if (!rule.usable()) {
                continue;
            }
            if (excluded(preparedQuestion, rule)) {
                continue;
            }
            if (hits(preparedQuestion, rule)) {
                return rule;
            }
        }
        return null;
    }

    private static boolean excluded(String question, CompiledRule rule) {
        for (String ex : rule.excludes()) {
            if (!ex.isEmpty() && question.contains(ex)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hits(String question, CompiledRule rule) {
        String kw = rule.keyword();
        return switch (rule.matchType()) {
            case CONTAINS -> question.contains(kw);
            case EXACT -> question.equals(kw);
            case REGEX -> rule.regex().matcher(question).find();
        };
    }
}
