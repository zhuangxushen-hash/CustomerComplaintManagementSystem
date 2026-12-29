package com.tencent.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 无效客户消息判定评测（设计文档 §5 边界样本）。
 * 白名单口径：归一化后整条精确匹配；不设裸长度阈值，高价值短消息必须保留。
 */
class InvalidMsgEvaluatorTest {

    private static final Set<String> WL = Set.of(
            "哈", "嗯", "哦", "噢", "呃", "额", "呵", "嘻", "嘿", "嘿哈",
            "好", "好的", "好滴", "好嘞", "好耶", "好呀",
            "行", "行的", "行吧", "对", "对对", "对的对的",
            "是的", "是滴", "嗯呐", "嗯嗯好的", "好的好的", "好的收到",
            "ok", "okk", "收到", "谢谢", "谢啦", "多谢", "不客气",
            "啦", "呗", "6", "66", "666", "六六六");

    // ===== 必须剔除（设计正例） =====

    @Test
    void waterChat_exactHits() {
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("哈哈哈"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("哈哈哈哈哈哈哈哈"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("嗯嗯嗯"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("好的"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("OK"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("OkK"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("666"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("好的好的好的"), WL));
    }

    @Test
    void pureSymbolsAndEmoji() {
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("。。。"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("？？？"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("！！"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("😀😂"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("~"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("   "), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of(), WL));
    }

    @Test
    void emotionTypeAlwaysInvalid() {
        assertTrue(InvalidMsgEvaluator.isInvalid("emotion", List.of(), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("emotion", List.of("[表情]"), WL));
    }

    @Test
    void fullWidthAndCaseNormalized() {
        // 全角 OK 与小写 ok 等价
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("ＯＫ"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("text", List.of("ＯＫＫ"), WL));
    }

    // ===== 必须保留（高价值短消息 / 误杀防线） =====

    @Test
    void highValueShortMessages() {
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("在吗"), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("急"), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("求报价"), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("等等我"), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("多少钱"), WL));
    }

    @Test
    void wholeMatchNotContains() {
        // 包含白名单词但整条是有效句子：必须保留
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("好的，我明天上午来"), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("收到，马上处理"), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("OK镜头发你了"), WL));
    }

    @Test
    void collapseDoesNotBreakCompoundWords() {
        // 交替重复不受坍缩影响
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("爸爸在吗"), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("text", List.of("哦买噶"), WL));
    }

    // ===== msgtype 分流（决策 B） =====

    @Test
    void mediaTypesAlwaysValid() {
        assertFalse(InvalidMsgEvaluator.isInvalid("image", List.of(), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("video", List.of(), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("file", List.of(), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("voice", List.of(), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid("mixed", List.of("图片"), WL));
    }

    @Test
    void markdownAndMixedJudgedByText() {
        assertTrue(InvalidMsgEvaluator.isInvalid("markdown", List.of("好的"), WL));
        assertTrue(InvalidMsgEvaluator.isInvalid("mixed", List.of("哈哈"), WL));
    }

    @Test
    void unknownTypeDefaultsValid() {
        assertFalse(InvalidMsgEvaluator.isInvalid("revoke", List.of(), WL));
        assertFalse(InvalidMsgEvaluator.isInvalid(null, List.of(), WL));
    }

    // ===== 归一化口径自检 =====

    @Test
    void normalizeBehavior() {
        assertEquals("哈", InvalidMsgEvaluator.normalize("哈哈哈哈"));
        assertEquals("ok", InvalidMsgEvaluator.normalize("ＯＫ"));
        assertEquals("好的", InvalidMsgEvaluator.normalize("好的"));
        // normalize 只做归一化不删符号；纯符号剔除在 isInvalid 的 PURE_SYMBOL 步骤完成
        assertEquals("。", InvalidMsgEvaluator.normalize("。。。"));
        assertEquals("6", InvalidMsgEvaluator.normalize("666"));
    }
}
