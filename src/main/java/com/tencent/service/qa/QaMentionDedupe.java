package com.tencent.service.qa;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * @ 触发的重复回复判定。
 *
 * <p><b>为什么不再用「同群 5 分钟静音」：</b>按群静音不区分问题，客户问完「怎么收费」
 * 又问「能上门吗」，第二条会被直接吃掉。现在改成按「同群 + 同一句话」判定，
 * 换了问题照常回复。</p>
 *
 * <p><b>兜底也算数：</b>同一句话在窗口内只回一次，不管上次答的是知识库还是兜底话术。
 * 客户连点两次 @ 不会收到两条一模一样的内容。</p>
 *
 * <p>单实例内存态，重启丢失可接受（本项目当前单实例部署）。</p>
 */
@Component
public class QaMentionDedupe {

    /** 同一句话的判定窗口。 */
    static final long WINDOW_MS = 5 * 60_000L;

    /**
     * 去重键只保留文字：标点、符号、表情、空白全部丢掉。
     *
     * <p>否则「怎么收费」和「怎么收费？？？」会被当成两个问题——客户多打一个问号就绕过判重，
     * 这个判重就形同虚设。</p>
     */
    private static final Pattern NOISE = Pattern.compile("[\\p{P}\\p{S}\\s]");

    private final ConcurrentHashMap<String, Entry> lastByRoom = new ConcurrentHashMap<>();

    private static final class Entry {
        final String question;
        final long atMs;

        Entry(String question, long atMs) {
            this.question = question;
            this.atMs = atMs;
        }
    }

    /**
     * 允许本次 @ 触发则登记并返回 true；判定为重复则返回 false，调用方直接跳过。
     */
    public boolean tryAcquire(String corpid, String roomId, String question) {
        String normalized = keyOf(question);
        if (normalized.isEmpty()) {
            return true;
        }
        String key = corpid + "::" + roomId;
        long now = System.currentTimeMillis();
        Entry prev = lastByRoom.get(key);
        if (prev != null && normalized.equals(prev.question) && now - prev.atMs < WINDOW_MS) {
            return false;
        }
        lastByRoom.put(key, new Entry(normalized, now));
        cleanup(now);
        return true;
    }

    /** 提交失败（群名解析不到等）时撤销登记，别白占一个窗口。 */
    public void release(String corpid, String roomId) {
        lastByRoom.remove(corpid + "::" + roomId);
    }

    /** 去重键：先做通用归一化（去 @、全角转半角、小写、重复坍缩），再抹掉标点与空白。 */
    static String keyOf(String question) {
        return NOISE.matcher(QaText.prepare(question)).replaceAll("");
    }

    private void cleanup(long now) {
        long cutoff = now - 3_600_000L;
        lastByRoom.entrySet().removeIf(e -> e.getValue().atMs < cutoff);
    }
}
