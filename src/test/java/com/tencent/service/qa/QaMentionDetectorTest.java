package com.tencent.service.qa;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @ 提及判定单测。
 *
 * <p>会话存档没有 {@code at_list}，只能按文本匹配，这里的边界值得单测兜住。</p>
 */
class QaMentionDetectorTest {

    @Test
    @DisplayName("正常 @ 命中")
    void matchBasic() {
        assertThat(QaMentionDetector.match("@张经理 这个多少钱", List.of("张经理"))).isEqualTo("张经理");
        assertThat(QaMentionDetector.match("@张经理这个多少钱", List.of("张经理"))).isEqualTo("张经理");
    }

    @Test
    @DisplayName("没 @ 就不命中")
    void noMention() {
        assertThat(QaMentionDetector.match("张经理这个多少钱", List.of("张经理"))).isNull();
        assertThat(QaMentionDetector.match("这个多少钱", List.of("张经理"))).isNull();
    }

    @Test
    @DisplayName("@ 的是别人，不命中")
    void mentionOther() {
        assertThat(QaMentionDetector.match("@李律师 你看下", List.of("张经理"))).isNull();
    }

    @Test
    @DisplayName("名字互相包含时优先匹配更长的")
    void longerNamePreferred() {
        // 「张三丰」与「张三」都在候选里，@张三丰 应返回张三丰
        assertThat(QaMentionDetector.match("@张三丰 明天有空吗", List.of("张三", "张三丰")))
                .isEqualTo("张三丰");
        // 候选顺序颠倒也要正确
        assertThat(QaMentionDetector.match("@张三丰 明天有空吗", List.of("张三丰", "张三")))
                .isEqualTo("张三丰");
    }

    @Test
    @DisplayName("空输入不抛异常")
    void emptyInputs() {
        assertThat(QaMentionDetector.match(null, List.of("张经理"))).isNull();
        assertThat(QaMentionDetector.match("", List.of("张经理"))).isNull();
        assertThat(QaMentionDetector.match("@张经理", List.of())).isNull();
        assertThat(QaMentionDetector.match("@张经理", List.of("  "))).isNull();
    }

    @Test
    @DisplayName("多个候选里命中任意一个")
    void multipleCandidates() {
        assertThat(QaMentionDetector.match("@王五 在吗", List.of("张经理", "王五")))
                .isEqualTo("王五");
    }
}
