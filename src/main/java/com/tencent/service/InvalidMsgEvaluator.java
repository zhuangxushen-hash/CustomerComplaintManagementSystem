package com.tencent.service;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 无效客户消息判定（纯函数，无状态）。
 *
 * <p>设计见 docs/invalid-msg-filter-design.md：
 * 只做「已知水聊模式」，宁漏勿杀——不设裸长度阈值，防止误杀「在吗 / 急 / 求报价」等高价值短消息。</p>
 *
 * <p>判定顺序：msgtype 分流 → 文本归一化（全角转半角 / 小写 / 重复字符坍缩）→
 * 纯符号表情判定 → 白名单整条精确匹配。</p>
 */
public final class InvalidMsgEvaluator {

    /** 纯符号 / 纯表情（text 里发的一串 emoji 也属 \p{S}）：整条消息全部由符号组成即无效。 */
    private static final Pattern PURE_SYMBOL = Pattern.compile("[\\s\\p{P}\\p{S}\\p{C}]*");

    /** 消息内容为这些类型时才做文本规则判定；其余（image/video/file/voice 等）默认有效。 */
    private static final Set<String> TEXTUAL_TYPES = Set.of("text", "markdown", "mixed");

    /** 表情消息：几乎都是闲聊，直接判无效（决策 B）。 */
    private static final String EMOTION_TYPE = "emotion";

    private InvalidMsgEvaluator() {}

    /**
     * @param msgType   明文根节点 msgtype
     * @param segments  该消息抽取出的文本片段（text/markdown/mixed 才有；可传空列表）
     * @param whitelist 已归一化的白名单（整条精确匹配）
     */
    public static boolean isInvalid(String msgType, List<String> segments, Set<String> whitelist) {
        if (msgType == null) {
            return false;
        }
        if (EMOTION_TYPE.equals(msgType)) {
            return true;
        }
        if (!TEXTUAL_TYPES.contains(msgType)) {
            return false;
        }
        if (segments == null || segments.isEmpty()) {
            // 文本类消息抽取不出任何片段：视为空消息，判无效
            return true;
        }
        String joined = normalize(String.join("\n", segments));
        if (joined.isEmpty() || PURE_SYMBOL.matcher(joined).matches()) {
            return true;
        }
        return whitelist.contains(joined);
    }

    /**
     * 文本归一化：
     * 1) 全角 ASCII/空格转半角；2) 英文字母转小写；3) 连续相同字符坍缩（「哈哈哈哈」→「哈」）。
     */
    public static String normalize(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(text.length());
        char prev = '\0';
        boolean hasPrev = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            c = fullWidthToHalfWidth(c);
            if (c >= 'A' && c <= 'Z') {
                c = (char) (c + 32);
            }
            if (hasPrev && c == prev) {
                continue; // 重复坍缩
            }
            b.append(c);
            prev = c;
            hasPrev = true;
        }
        String collapsed = b.toString().trim();
        return collapseRepeatedUnit(collapsed);
    }

    /**
     * 整条消息若为同一个 1~2 字单元的重复（「好的好的」→「好的」、「是的是的」→「是的」），坍缩为单元一次。
     * 注意只做全串重复判定：交替拼接的普通词句（如「爸爸在吗」）不受影响。
     */
    private static String collapseRepeatedUnit(String s) {
        if (s.isEmpty()) {
            return s;
        }
        for (int unit = 1; unit <= 2; unit++) {
            if (s.length() > unit && s.length() % unit == 0) {
                String head = s.substring(0, unit);
                boolean allSame = true;
                for (int i = unit; i < s.length(); i += unit) {
                    if (!s.regionMatches(i, head, 0, unit)) {
                        allSame = false;
                        break;
                    }
                }
                if (allSame) {
                    return head;
                }
            }
        }
        return s;
    }

    /** 归一化白名单条目（入库与比对共用，保证两边口径一致）。 */
    public static String normalizeRule(String rule) {
        return normalize(rule);
    }

    private static char fullWidthToHalfWidth(char c) {
        if (c == '\u3000') {
            return ' '; // 全角空格
        }
        if (c >= '\uFF01' && c <= '\uFF5E') {
            return (char) (c - 0xFEE0);
        }
        return c;
    }
}
