package com.tencent.service.qa;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QaContextServiceTest {

    @Test
    @DisplayName("无前文时原样返回问题")
    void noContext() {
        assertEquals("怎么收费", QaContextService.assemble(Collections.emptyList(), "怎么收费"));
        assertEquals("怎么收费", QaContextService.assemble(null, "怎么收费"));
    }

    @Test
    @DisplayName("前文按序编号，当前问题放在末尾")
    void assembleOrder() {
        String out = QaContextService.assemble(Arrays.asList("第一天问过材料", "昨天催过进度"), "现在什么情况");
        assertTrue(out.startsWith("【客户前文】\n"));
        assertTrue(out.contains("1. 第一天问过材料"));
        assertTrue(out.contains("2. 昨天催过进度"));
        assertTrue(out.endsWith("【当前问题】\n现在什么情况"));
    }

    @Test
    @DisplayName("空文本/空白行被跳过，不产生空编号")
    void skipBlank() {
        String out = QaContextService.assemble(Arrays.asList("", "  ", "有效的一句"), "问题");
        assertFalse(out.contains("1. \n"));
        assertTrue(out.contains("1. 有效的一句"));
    }

    @Test
    @DisplayName("每条前文截断到 70 字，避免长文本稀释重排")
    void truncateLong() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            b.append("字");
        }
        String out = QaContextService.assemble(Collections.singletonList(b.toString()), "问题");
        assertTrue(out.contains("…"), out);
        assertTrue(out.length() < 150, "实际长度=" + out.length());
    }

    @Test
    @DisplayName("换行和多余空白被压平")
    void flattenWhitespace() {
        String out = QaContextService.assemble(Collections.singletonList("你好\n  世界\t！"), "问题");
        assertTrue(out.contains("你好 世界 ！"), out);
        assertFalse(out.contains("\n  世界"));
    }

    @Test
    @DisplayName("全部前文为空时退回原问题")
    void allBlankFallback() {
        assertEquals("问题", QaContextService.assemble(Arrays.asList("", "   "), "问题"));
    }
}
