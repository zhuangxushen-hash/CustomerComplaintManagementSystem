package com.tencent.service.qa;

import com.tencent.db.QaL2DbService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QaVectorTrackTest {

    @Test
    @DisplayName("余弦：同向=1，正交=0，反向=-1")
    void cosineBasics() {
        assertEquals(1.0, QaL2ShadowService.cosine(List.of(1d, 0d), List.of(2d, 0d)), 0.001);
        assertEquals(0.0, QaL2ShadowService.cosine(List.of(1d, 0d), List.of(0d, 1d)), 0.001);
        assertEquals(-1.0, QaL2ShadowService.cosine(List.of(1d, 0d), List.of(-1d, 0d)), 0.001);
    }

    @Test
    @DisplayName("维度不一致视为 0")
    void cosineDifferentDim() {
        assertEquals(0.0, QaL2ShadowService.cosine(List.of(1d, 0d), List.of(1d, 0d, 0d)), 0.001);
    }

    @Test
    @DisplayName("空向量不报错")
    void cosineEmpty() {
        assertEquals(0.0, QaL2ShadowService.cosine(List.of(), List.of(1d)), 0.001);
        assertEquals(0.0, QaL2ShadowService.cosine(null, List.of(1d)), 0.001);
    }

    @Test
    @DisplayName("近义句余弦高于无关句")
    void cosineSemanticOrdering() {
        double close = QaL2ShadowService.cosine(List.of(0.8, 0.6, 0.1), List.of(0.79, 0.61, 0.1));
        double far = QaL2ShadowService.cosine(List.of(0.8, 0.6, 0.1), List.of(0.1, 0.2, 0.97));
        assertTrue(close > far);
    }

    private static QaL2DbService.VectorChunk vc(long id, String q, List<Double> vec) {
        return new QaL2DbService.VectorChunk(id, q, "答案" + id, vec);
    }

    @Test
    @DisplayName("向量召回：按余弦倒序取 topN")
    void vectorRankOrder() {
        List<QaL2DbService.VectorChunk> chunks = List.of(
                vc(1, "怎么收费", List.of(0.1, 0.1, 0.9)),
                vc(2, "立案材料", List.of(0.9, 0.1, 0.1)),
                vc(3, "收费口径", List.of(0.85, 0.1, 0.15)));
        List<Double> q = List.of(1d, 0d, 0d);
        List<QaL2ShadowService.Candidate> ranked = QaL2ShadowService.vectorRank(q, chunks, 2);
        assertEquals(2, ranked.size());
        assertTrue(ranked.get(0).roughScore() > ranked.get(1).roughScore());
        // chunk2/chunk3 都偏第一维，chunk1 偏第三维，应被排除在 top2 之外或排末位
        assertTrue(ranked.get(0).chunk().id() == 2 || ranked.get(0).chunk().id() == 3);
    }

    @Test
    @DisplayName("向量召回：topN 大于候选数时全返回")
    void vectorRankTopNLarger() {
        List<QaL2DbService.VectorChunk> chunks = List.of(
                vc(1, "a", List.of(1d, 0d)), vc(2, "b", List.of(0d, 1d)));
        assertEquals(2, QaL2ShadowService.vectorRank(List.of(1d, 0d), chunks, 20).size());
    }

    @Test
    @DisplayName("向量召回：空候选返回空，不抛异常")
    void vectorRankEmpty() {
        assertTrue(QaL2ShadowService.vectorRank(List.of(1d), List.of(), 5).isEmpty());
    }

    @Test
    @DisplayName("合并链路：候选的 roughScore 由余弦给出（0~1），与 Dice 同量纲可比")
    void mergedRecallScoreScale() {
        List<QaL2DbService.VectorChunk> chunks = List.of(vc(1, "同向", List.of(1d, 0d)));
        double score = QaL2ShadowService.vectorRank(List.of(1d, 0d), chunks, 5).get(0).roughScore();
        assertEquals(1.0, score, 0.001);
        assertTrue(score >= 0d && score <= 1d);
    }
}
