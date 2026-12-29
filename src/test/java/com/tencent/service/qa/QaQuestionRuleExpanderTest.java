package com.tencent.service.qa;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class QaQuestionRuleExpanderTest {

    private static final long ENTRY_ID = 1L;

    private static QaQuestionRuleExpander.EntryMeta entry(String question) {
        return new QaQuestionRuleExpander.EntryMeta(ENTRY_ID, question, "具体可以电话沟通", 100,
                QaScope.CORPID, 0L);
    }

    @Test
    @DisplayName("没配关键词时，问法本身就能命中")
    void questionAloneHits() {
        List<CompiledRule> rules = QaQuestionRuleExpander.expand(List.of(), List.of(entry("怎么收费")));
        assertEquals(1, rules.size());
        assertNotNull(QaKeywordMatcher.match(QaText.prepare("怎么收费"), rules));
        assertNotNull(QaKeywordMatcher.match(QaText.prepare("请问怎么收费呢"), rules));
    }

    @Test
    @DisplayName("问法与已有关键词相同则不重复添加")
    void noDuplicate() {
        List<CompiledRule> base = List.of(CompiledRule.create(ENTRY_ID, "怎么收费", "a", 100,
                QaScope.CORPID, "怎么收费", "CONTAINS", null, 0L));
        List<CompiledRule> rules = QaQuestionRuleExpander.expand(base, List.of(entry("怎么收费")));
        assertEquals(1, rules.size());
    }

    @Test
    @DisplayName("问法与关键词不同则两者都生效")
    void questionAndKeywordCoexist() {
        List<CompiledRule> base = List.of(CompiledRule.create(ENTRY_ID, "怎么收费", "a", 100,
                QaScope.CORPID, "多少钱", "CONTAINS", null, 0L));
        List<CompiledRule> rules = QaQuestionRuleExpander.expand(base, List.of(entry("怎么收费")));
        assertEquals(2, rules.size());
        assertNotNull(QaKeywordMatcher.match(QaText.prepare("多少钱"), rules));
        assertNotNull(QaKeywordMatcher.match(QaText.prepare("怎么收费"), rules));
    }

    @Test
    @DisplayName("问法为空或空白不生成规则")
    void blankQuestionSkipped() {
        assertEquals(0, QaQuestionRuleExpander.expand(List.of(), List.of(entry(""))).size());
        assertEquals(0, QaQuestionRuleExpander.expand(List.of(), List.of(entry("   "))).size());
        assertEquals(0, QaQuestionRuleExpander.expand(List.of(), List.of(entry(null))).size());
    }

    @Test
    @DisplayName("问法带 @ 前缀也能命中")
    void atPrefixStripped() {
        List<CompiledRule> rules = QaQuestionRuleExpander.expand(List.of(), List.of(entry("@示例员工 怎么收费")));
        assertNotNull(QaKeywordMatcher.match(QaText.prepare("@示例员工 怎么收费"), rules));
        assertNotNull(QaKeywordMatcher.match(QaText.prepare("怎么收费"), rules));
    }

    @Test
    @DisplayName("无关问题不命中")
    void unrelatedNoHit() {
        List<CompiledRule> rules = QaQuestionRuleExpander.expand(List.of(), List.of(entry("怎么收费")));
        assertNull(QaKeywordMatcher.match(QaText.prepare("你们在哪个区"), rules));
    }
}
