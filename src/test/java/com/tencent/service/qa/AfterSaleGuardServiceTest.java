package com.tencent.service.qa;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AfterSaleGuardServiceTest {

    private AfterSaleGuardService build(Path dir, String wordsContent) throws Exception {
        Path words = dir.resolve("aftersale-words.txt");
        if (wordsContent != null) {
            Files.writeString(words, wordsContent);
        }
        AfterSaleGuardService svc = new AfterSaleGuardService(new ObjectMapper(),
                words.toString(), dir.resolve("hits").toString());
        svc.load();
        return svc;
    }

    @Test
    @DisplayName("命中售后词：退款/投诉/解约 都能识别")
    void matchesCoreWords(@TempDir Path dir) throws Exception {
        AfterSaleGuardService svc = build(dir, "退款\n退费\n投诉\n解除委托\n");
        assertFalse(svc.match("什么时候给我退款").isEmpty());
        assertFalse(svc.match("我要投诉你们").isEmpty());
        assertFalse(svc.match("我想解除委托").isEmpty());
    }

    @Test
    @DisplayName("普通问题不命中")
    void normalQuestionNoHit(@TempDir Path dir) throws Exception {
        AfterSaleGuardService svc = build(dir, "退款\n投诉\n");
        assertTrue(svc.match("怎么收费").isEmpty());
        assertTrue(svc.match("什么时候开庭").isEmpty());
    }

    @Test
    @DisplayName("注释行与空行不当作词")
    void ignoresCommentsAndBlanks(@TempDir Path dir) throws Exception {
        AfterSaleGuardService svc = build(dir, "# 注释\n\n退款\n");
        assertTrue(svc.match("# 注释").isEmpty());
        assertFalse(svc.match("退款").isEmpty());
    }

    @Test
    @DisplayName("词表缺失时自动生成种子词表，且能命中退款")
    void seedsWhenMissing(@TempDir Path dir) throws Exception {
        AfterSaleGuardService svc = build(dir, null);
        assertTrue(Files.exists(dir.resolve("aftersale-words.txt")));
        assertFalse(svc.match("我要退款").isEmpty());
    }

    @Test
    @DisplayName("写影子流水后可按企业读回，且文本被截断")
    void recordAndRead(@TempDir Path dir) throws Exception {
        AfterSaleGuardService svc = build(dir, "退款\n");
        List<String> hits = svc.match("我要退款");
        svc.recordShadow("renu25", "wwdemo0000000002", "wrRoom1", "msg1", "SCAN", hits,
                "我要退款".repeat(100), "OBSERVED");

        List<java.util.Map<String, Object>> rows = svc.recent("wwdemo0000000002", 10);
        assertFalse(rows.isEmpty());
        java.util.Map<String, Object> row = rows.get(0);
        assertTrue(String.valueOf(row.get("trigger")).equals("SCAN"));
        assertTrue(String.valueOf(row.get("text")).length() <= 121);
    }

    @Test
    @DisplayName("没有流水文件时读回空列表，不抛异常")
    void readMissingFile(@TempDir Path dir) throws Exception {
        AfterSaleGuardService svc = build(dir, "退款\n");
        assertTrue(svc.recent("ww_not_exist", 10).isEmpty());
    }
}
