package com.tencent.service.qa;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把「标准问法」并入匹配规则。
 *
 * <p><b>为什么需要：</b>运营在后台录入一条问答时，最容易填的是「标准问法」，关键词经常漏填或只填一两个。
 * 之前问法只用于列表展示、不参与匹配，导致「配了知识库却怎么问都不命中」——这条规则把这个坑堵上：
 * 每条启用中的条目，其标准问法自动作为一条 {@link MatchType#CONTAINS} 规则参与匹配。</p>
 *
 * <p>关键词栏的定位随之变成「补充同义说法」，不再是唯一的命中入口。</p>
 */
public final class QaQuestionRuleExpander {

    /**
     * 条目元信息（只取生成规则需要的字段）。
     */
    public record EntryMeta(long entryId, String question, String answer, int priority,
            QaScope scope, long updateAtMs) {
    }

    private QaQuestionRuleExpander() {
    }

    /**
     * @param keywordRules 从关键词表加载出来的规则
     * @param entries      同作用域下启用中的条目
     * @return 关键词规则 + 由标准问法补出的规则（同一问法已存在为关键词时不重复添加）
     */
    public static List<CompiledRule> expand(List<CompiledRule> keywordRules, List<EntryMeta> entries) {
        List<CompiledRule> out = new ArrayList<>(keywordRules == null ? List.of() : keywordRules);
        if (entries == null || entries.isEmpty()) {
            return out;
        }

        Map<Long, Set<String>> existing = new HashMap<>();
        for (CompiledRule r : out) {
            existing.computeIfAbsent(r.entryId(), k -> new HashSet<>()).add(r.keyword());
        }

        for (EntryMeta e : entries) {
            if (e == null) {
                continue;
            }
            String key = QaText.prepare(e.question());
            if (key.isEmpty()) {
                continue;
            }
            Set<String> have = existing.computeIfAbsent(e.entryId(), k -> new HashSet<>());
            if (!have.add(key)) {
                continue;   // 问法与已有某个关键词归一化后相同，不重复
            }
            out.add(CompiledRule.create(
                    e.entryId(), e.question(), e.answer(), e.priority(),
                    e.scope() == null ? QaScope.CORPID : e.scope(),
                    e.question(), MatchType.CONTAINS.name(), null, e.updateAtMs()));
        }
        return out;
    }
}
