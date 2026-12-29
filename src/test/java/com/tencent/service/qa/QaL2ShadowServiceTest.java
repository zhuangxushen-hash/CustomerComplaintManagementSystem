package com.tencent.service.qa;

import com.tencent.db.QaL2DbService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QaL2ShadowServiceTest {

    @Test
    @DisplayName("字符二元组 Dice：相同文本为 1，无关文本为 0")
    void diceBasics() {
        assertEquals(1.0, QaL2ShadowService.dice("怎么收费", "怎么收费"), 0.001);
        assertEquals(0.0, QaL2ShadowService.dice("怎么收费", "开户许可证"), 0.001);
    }

    @Test
    @DisplayName("中文短句语序不同仍高度相似")
    void diceTolerantToWordOrder() {
        double s = QaL2ShadowService.dice("立案需要什么材料", "需要什么材料立案");
        assertTrue(s > 0.6, "实际=" + s);
    }

    @Test
    @DisplayName("空串不报错")
    void diceEmpty() {
        assertEquals(0.0, QaL2ShadowService.dice("", "怎么收费"), 0.001);
        assertEquals(0.0, QaL2ShadowService.dice(null, "怎么收费"), 0.001);
    }

    @Test
    @DisplayName("粗筛按相似度倒序返回，且不超过 topN")
    void coarseRankOrder() {
        List<QaL2DbService.ChunkRow> chunks = List.of(
                new QaL2DbService.ChunkRow(1, "开户流程", "带上营业执照和公章", "流程", ""),
                new QaL2DbService.ChunkRow(2, "立案需要什么材料", "起诉状、证据、身份信息", "材料清单", ""),
                new QaL2DbService.ChunkRow(3, "怎么收费", "按案件类型确定", "收费", ""));
        List<QaL2ShadowService.Candidate> ranked = QaL2ShadowService.coarseRank("立案需要什么材料", chunks, 2);
        assertEquals(2, ranked.size());
        assertEquals(2L, ranked.get(0).chunk().id());
    }
}
