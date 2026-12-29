package com.tencent.service.qa;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QaMentionDedupeTest {

    private QaMentionDedupe dedupe;

    @BeforeEach
    void setUp() {
        dedupe = new QaMentionDedupe();
    }

    private static final String CORP = "wwdemo0000000002";
    private static final String ROOM = "wrTestRoom001";

    @Test
    @DisplayName("同一句话 5 分钟内第二次被拦")
    void sameQuestionBlocked() {
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "@示例员工 怎么收费"));
        assertFalse(dedupe.tryAcquire(CORP, ROOM, "@示例员工 怎么收费"));
    }

    @Test
    @DisplayName("换了问题照常放行")
    void differentQuestionAllowed() {
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "@示例员工 怎么收费"));
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "@示例员工 能上门吗"));
    }

    @Test
    @DisplayName("仅仅是 @ 后缀不同不算新问题")
    void mentionPrefixIgnored() {
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "@示例员工 怎么收费"));
        assertFalse(dedupe.tryAcquire(CORP, ROOM, "怎么收费"));
    }

    @Test
    @DisplayName("全角、重复字符、大小写差异视为同一句")
    void normalizedEquality() {
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "怎么收费"));
        assertFalse(dedupe.tryAcquire(CORP, ROOM, "怎么收费？？？"));
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "ＡＢＣ报价"));
        assertFalse(dedupe.tryAcquire(CORP, ROOM, "abc报价"));
    }

    @Test
    @DisplayName("不同群互不影响")
    void differentRoomIndependent() {
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "怎么收费"));
        assertTrue(dedupe.tryAcquire(CORP, "wrOtherRoom", "怎么收费"));
    }

    @Test
    @DisplayName("不同企业互不影响")
    void differentCorpIndependent() {
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "怎么收费"));
        assertTrue(dedupe.tryAcquire("wwother", ROOM, "怎么收费"));
    }

    @Test
    @DisplayName("提交失败可撤销登记，窗口不被白占")
    void releaseFreesWindow() {
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "怎么收费"));
        dedupe.release(CORP, ROOM);
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "怎么收费"));
    }

    @Test
    @DisplayName("空内容不参与去重，直接放行")
    void blankQuestionAllowed() {
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "@示例员工 "));
        assertTrue(dedupe.tryAcquire(CORP, ROOM, "@示例员工 "));
    }
}
