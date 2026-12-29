package com.tencent.service.qa;

import java.util.Comparator;
import java.util.List;

/**
 * @ 提及判定（纯函数）。
 *
 * <p><b>协议限制：</b>会话存档里的 @ 只是纯文本（形如 {@code "@张三 这个多少钱"}），
 * <b>没有 {@code at_list} 字段</b>，拿不到被 @ 的 userid。所以只能拿机器人账号的姓名
 * 去文本里找 {@code "@" + 姓名}。</p>
 *
 * <p><b>名字互相包含时按长度倒序匹配：</b>若同时存在「张三」和「张三丰」，
 * 客户 @ 张三丰时不能误判成张三（虽然两者都会命中 {@code @张三}，但优先返回更长的更准确）。</p>
 */
public final class QaMentionDetector {

    private QaMentionDetector() {
    }

    /**
     * @param text      消息正文
     * @param candidates 机器人账号在群里的显示名（通讯录姓名）
     * @return 命中的姓名；未命中返回 {@code null}
     */
    public static String match(String text, Iterable<String> candidates) {
        if (text == null || text.isEmpty() || candidates == null) {
            return null;
        }
        List<String> names = new java.util.ArrayList<>();
        for (String c : candidates) {
            if (c != null && !c.trim().isEmpty()) {
                names.add(c.trim());
            }
        }
        if (names.isEmpty()) {
            return null;
        }
        names.sort(Comparator.comparingInt(String::length).reversed());
        for (String name : names) {
            if (text.contains("@" + name)) {
                return name;
            }
        }
        return null;
    }
}
