package com.tencent.service.qa;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 归一化口径的回归测试。
 *
 * <p>重点是「@ 后面那个空格到底是谁」——企微实际发的是 U+2005，不是 ASCII 空格。</p>
 */
class QaTextTest {

    /** 企微 @ 之后真实使用的四分之一宽空格。 */
    private static final String WECOM_SEP = "\u2005";

    @Test
    @DisplayName("企微 U+2005 分隔符：@ 与姓名整体剥离，问句完整保留")
    void stripsMentionWithU2005() {
        String raw = "@示例员工" + WECOM_SEP + "怎么收费";
        assertEquals("怎么收费", QaText.prepare(raw));
    }

    @Test
    @DisplayName("全角空格分隔也能剥离")
    void stripsMentionWithIdeographicSpace() {
        assertEquals("怎么收费", QaText.prepare("@示例员工\u3000怎么收费"));
    }

    @Test
    @DisplayName("NBSP 分隔也能剥离")
    void stripsMentionWithNbsp() {
        assertEquals("怎么收费", QaText.prepare("@示例员工\u00A0怎么收费"));
    }

    @Test
    @DisplayName("普通空格仍然正常（在线测试框输入的场景）")
    void stripsMentionWithAsciiSpace() {
        assertEquals("怎么收费", QaText.prepare("@示例员工 怎么收费"));
    }

    @Test
    @DisplayName("前缀 @ 不会把整句吞掉（曾经的真实故障）")
    void mentionDoesNotSwallowQuestion() {
        String prepared = QaText.prepare("@示例员工" + WECOM_SEP + "怎么收费");
        assertFalse(prepared.isEmpty(), "归一化后不应为空");
        assertTrue(prepared.contains("怎么收费"));
    }

    @Test
    @DisplayName("邮箱里的 @ 不被当作提及")
    void keepsEmail() {
        String prepared = QaText.prepare("a@b.com 报价");
        assertTrue(prepared.contains("@"), "邮箱中的 @ 应保留：" + prepared);
    }
}
