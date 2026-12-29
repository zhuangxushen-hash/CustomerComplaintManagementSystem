package com.tencent.service.qa;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L1 关键词匹配的单元测试。
 *
 * <p>重点覆盖三类易错点：最长词优先、作用域具体度、关键词长度与作用域的先后顺序；
 * 以及归一化的边界（全角、重复字符、@ 提及、邮箱）。</p>
 */
class QaKeywordMatcherTest {

    /** 构造一条 CONTAINS 规则，便于用例紧凑。 */
    private static CompiledRule rule(long id, String keyword, QaScope scope, int priority) {
        return CompiledRule.create(id, "Q" + id, "A" + id, priority, scope, keyword,
                "CONTAINS", "", 1000L);
    }

    private static CompiledRule rule(long id, String keyword, QaScope scope) {
        return rule(id, keyword, scope, 100);
    }

    private static CompiledRule match(String question, CompiledRule... rules) {
        return QaKeywordMatcher.match(QaText.prepare(question), QaKeywordMatcher.sort(List.of(rules)));
    }

    @Test
    @DisplayName("基本包含匹配")
    void basicContains() {
        CompiledRule r = rule(1, "多少钱", QaScope.CORPID);
        assertThat(match("你们多少钱", r)).isSameAs(r);
        assertThat(match("在吗", r)).isNull();
    }

    @Test
    @DisplayName("最长词优先：样品价格 优先于 价格")
    void longestKeywordWins() {
        CompiledRule broad = rule(1, "价格", QaScope.CORPID);
        CompiledRule precise = rule(2, "样品价格", QaScope.CORPID);
        assertThat(match("样品价格怎么算", broad, precise)).isSameAs(precise);
    }

    @Test
    @DisplayName("排除词生效：不是价格的问题 不命中 价格")
    void excludeKeywordBlocks() {
        CompiledRule r = CompiledRule.create(1, "报价", "A", 100, QaScope.CORPID,
                "价格", "CONTAINS", "不是,不关心", 1000L);
        assertThat(match("不是价格的问题", r)).isNull();
        assertThat(match("价格怎么算", r)).isSameAs(r);
    }

    @Test
    @DisplayName("全角与大小写归一化：ＡＢＣ报价 命中 abc报价")
    void fullWidthNormalized() {
        CompiledRule r = rule(1, "abc报价", QaScope.CORPID);
        assertThat(match("ＡＢＣ报价多少", r)).isSameAs(r);
    }

    @Test
    @DisplayName("重复字符坍缩：哈哈哈哈多少钱 命中 多少钱")
    void repeatedCharsCollapsed() {
        CompiledRule r = rule(1, "多少钱", QaScope.CORPID);
        assertThat(match("哈哈哈哈多少钱啊", r)).isSameAs(r);
    }

    @Test
    @DisplayName("@ 提及被剥离：@张三 多少钱 命中 多少钱")
    void mentionStripped() {
        assertThat(QaText.prepare("@张三 多少钱")).isEqualTo("多少钱");
        CompiledRule r = rule(1, "多少钱", QaScope.CORPID);
        assertThat(match("@张三 多少钱", r)).isSameAs(r);
    }

    @Test
    @DisplayName("邮箱不被误剥离：a@b.com 报价")
    void emailNotStripped() {
        String prepared = QaText.prepare("a@b.com 报价");
        assertThat(prepared).contains("a@b.com").contains("报价");
        CompiledRule r = rule(1, "报价", QaScope.CORPID);
        assertThat(match("a@b.com 报价", r)).isSameAs(r);
    }

    @Test
    @DisplayName("同关键词时分公司级覆盖租户级")
    void corpidBeatsBranch() {
        CompiledRule branchRule = rule(1, "价格", QaScope.BRANCH);
        CompiledRule corpidRule = rule(2, "价格", QaScope.CORPID);
        assertThat(match("价格多少", branchRule, corpidRule)).isSameAs(corpidRule);
    }

    @Test
    @DisplayName("长度优先于作用域：全局级 样品价格 胜过 租户级 价格")
    void lengthBeatsScope() {
        CompiledRule branchRule = rule(1, "价格", QaScope.BRANCH);
        CompiledRule globalRule = rule(2, "样品价格", QaScope.GLOBAL);
        assertThat(match("样品价格怎么算", branchRule, globalRule)).isSameAs(globalRule);
    }

    @Test
    @DisplayName("同长度同作用域按 priority 倒序")
    void priorityBreaksTie() {
        CompiledRule low = rule(1, "价格", QaScope.CORPID, 10);
        CompiledRule high = rule(2, "价格", QaScope.CORPID, 900);
        assertThat(match("价格", low, high)).isSameAs(high);
    }

    @Test
    @DisplayName("正则匹配")
    void regexMatch() {
        CompiledRule r = CompiledRule.create(1, "金额", "A", 100, QaScope.CORPID,
                "\\d+元", "REGEX", "", 1000L);
        assertThat(match("报价500元一位", r)).isSameAs(r);
        assertThat(match("报价很便宜", r)).isNull();
    }

    @Test
    @DisplayName("正则语法错误时规则静默失效，不影响其他规则")
    void invalidRegexDoesNotBreakOthers() {
        CompiledRule bad = CompiledRule.create(1, "坏正则", "A", 100, QaScope.CORPID,
                "[未闭合", "REGEX", "", 1000L);
        CompiledRule good = rule(2, "价格", QaScope.CORPID);
        assertThat(bad.usable()).isFalse();
        assertThat(match("价格多少", bad, good)).isSameAs(good);
    }

    @Test
    @DisplayName("空规则集与空问题返回 null，不抛异常")
    void emptyInputsAreSafe() {
        assertThat(QaKeywordMatcher.match("价格", List.of())).isNull();
        assertThat(QaKeywordMatcher.match("", List.of(rule(1, "价格", QaScope.CORPID)))).isNull();
        assertThat(QaKeywordMatcher.match(null, List.of(rule(1, "价格", QaScope.CORPID)))).isNull();
        assertThat(QaKeywordMatcher.sort(null)).isEmpty();
        assertThat(QaText.prepare(null)).isEmpty();
    }

    @Test
    @DisplayName("REGEX 关键词不做归一化，保留 \\D 等语义")
    void regexKeywordNotNormalized() {
        CompiledRule r = CompiledRule.create(1, "非数字", "A", 100, QaScope.CORPID,
                "\\D+元", "REGEX", "", 1000L);
        assertThat(r.keyword()).isEqualTo("\\D+元");
        assertThat(r.regex()).isNotNull();
    }
}
