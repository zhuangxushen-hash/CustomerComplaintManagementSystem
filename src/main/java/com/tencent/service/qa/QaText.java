package com.tencent.service.qa;

import com.tencent.service.InvalidMsgEvaluator;

import java.util.regex.Pattern;

/**
 * 问答库文本归一化工具：问题与关键词共用同一套规则，保证两侧口径一致。
 */
public final class QaText {

    /**
     * @ 提及：{@code @} 前必须是行首或空白，避免误伤 {@code a@b.com} 这类邮箱。
     *
     * <p>客户群里的 @ 在会话存档中只有纯文本（没有 at_list 字段），只能按此规则剥离，
     * 否则「@张三 多少钱」里的名字会干扰关键词匹配。</p>
     *
     * <p><b>分隔符必须按 Unicode 空白类判断（{@code \p{Z}}），不能只认 {@code \s}：</b>
     * 企微在 @ 之后插入的是 {@code U+2005}（四分之一宽空格）而不是普通空格。
     * 只写 {@code [\s\u3000]} 时，姓名会一直吞到句子末尾，把整句问话当成名字剥掉，
     * 结果归一化后变成空串——表现为「客户 @ 了机器人却永远不命中关键词」。</p>
     */
    private static final Pattern AT_MENTION =
            Pattern.compile("(?<=^|[\\s\\p{Z}])@[^\\s\\p{Z}@]{1,20}[\\s\\p{Z}]*");

    /** 任意 Unicode 空白（含全角空格、NBSP、U+2005 等），统一压成一个半角空格。 */
    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");

    private QaText() {
    }

    /** 剥离 @ 提及（连同其后的空白），替换为单个空格。 */
    public static String stripMention(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return AT_MENTION.matcher(raw).replaceAll(" ");
    }

    /**
     * 归一化：去 @ → 全角转半角 / 英文小写 / 重复字符坍缩 / 整串重复单元坍缩。
     *
     * <p>复用 {@link InvalidMsgEvaluator#normalize(String)}，与站内「无效消息判定」保持同一口径，
     * 不另造一套规则。</p>
     */
    public static String prepare(String raw) {
        String stripped = SPACES.matcher(stripMention(raw)).replaceAll(" ");
        return InvalidMsgEvaluator.normalize(stripped);
    }

    public static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
