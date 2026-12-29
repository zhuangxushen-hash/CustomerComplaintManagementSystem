package com.tencent.service.qa;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 已编译的匹配规则：一条「关键词」对应一个实例，同一问答条目下挂多个关键词即为多个实例。
 *
 * <p>关键词与排除词在构造时已归一化（{@link QaText#prepare(String)}），与用户问题同一口径；
 * 正则规则例外——归一化会破坏正则语义（如把 {@code \\D} 小写成 {@code \\d}），故保留原文。</p>
 *
 * @param entryId   所属问答条目 id
 * @param question  标准问法，同时会作为一条 CONTAINS 规则参与匹配（见 {@link QaQuestionRuleExpander}）
 * @param answer    答案模板，可能含 {groupName} {salesName} 等占位符
 * @param priority  同长度同作用域时的优先级，越大越优先
 * @param scope     作用域
 * @param keyword   已归一化的关键词（正则时为原始正则串）
 * @param matchType 匹配方式
 * @param excludes  已归一化的排除词；命中任一则该规则失效
 * @param regex     已编译正则，仅 {@link MatchType#REGEX} 且语法合法时非空
 * @param updateAtMs 条目更新时间，用于同优先级时取最新
 */
public record CompiledRule(
        long entryId,
        String question,
        String answer,
        int priority,
        QaScope scope,
        String keyword,
        MatchType matchType,
        List<String> excludes,
        Pattern regex,
        long updateAtMs) {

    public int keywordLength() {
        return keyword == null ? 0 : keyword.length();
    }

    public int scopeRank() {
        return scope.rank();
    }

    /** 正则语法错误或关键词为空时该规则不可用，匹配阶段直接跳过。 */
    public boolean usable() {
        if (keyword == null || keyword.isEmpty()) {
            return false;
        }
        return matchType != MatchType.REGEX || regex != null;
    }

    public static CompiledRule create(long entryId, String question, String answer, int priority,
            QaScope scope, String keyword, String matchType, String excludeCsv, long updateAtMs) {
        MatchType type = MatchType.from(matchType);
        // 正则保留原文：归一化会把 \\D 变 \\d、把重复字符吞掉，语义就变了
        String normalizedKeyword = type == MatchType.REGEX
                ? (keyword == null ? "" : keyword.trim())
                : QaText.prepare(keyword);

        List<String> excludes = splitCsv(excludeCsv);
        List<String> normalizedExcludes = new ArrayList<>(excludes.size());
        for (String ex : excludes) {
            String n = QaText.prepare(ex);
            if (!n.isEmpty()) {
                normalizedExcludes.add(n);
            }
        }

        Pattern regex = null;
        if (type == MatchType.REGEX && !normalizedKeyword.isEmpty()) {
            try {
                regex = Pattern.compile(normalizedKeyword, Pattern.CASE_INSENSITIVE);
            } catch (PatternSyntaxException e) {
                // 运营写错正则不能拖垮整条路由：该规则静默失效，日志里能看到它从未命中
                regex = null;
            }
        }

        return new CompiledRule(entryId, question, answer, priority,
                scope == null ? QaScope.CORPID : scope,
                normalizedKeyword, type, List.copyOf(normalizedExcludes), regex, updateAtMs);
    }

    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.trim().isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String s : csv.split("[,，]")) {
            String t = s.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }
}
