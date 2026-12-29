package com.tencent.service.qa;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * L2 影子用的"前文上下文"：取同一客户群、当前消息之前、最近 N 条客户文本消息。
 *
 * <p><b>为什么只给 L2 不给 L1：</b>2026-12-04 A/B 实测（20 条样本）显示，
 * 带上前 3 条使重排命中率从 25% 升到 60%，带前 20 条反而降到 40%。
 * 但 L1 是关键词包含匹配，拼长文本会误伤，所以只有 L2 用上下文字段。</p>
 *
 * <p><b>时间窗：</b>默认 24 小时。超过窗口的历史对话与当前问题基本无关，
 * 且会稀释重排判断。查询走 roomid + msg_time，不做全表 join。</p>
 */
@Slf4j
@Service
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class QaContextService {

    /** 回读条数，A/B 实测的最优值。 */
    @Value("${wework.qa.l2-shadow.context-limit:3}")
    private int contextLimit;

    /** 前文时间窗（小时）。 */
    @Value("${wework.qa.l2-shadow.context-hours:24}")
    private int contextHours;

    private final JdbcTemplate archiveJdbcTemplate;

    public QaContextService(JdbcTemplate archiveJdbcTemplate) {
        this.archiveJdbcTemplate = archiveJdbcTemplate;
    }

    /**
     * 构造带前文的影子输入。任何异常都退回原 question，绝不影响主链路。
     *
     * @return 形如「【客户前文】\n1. ...\n2. ...\n【当前问题】\n...」；无前文时原样返回 question
     */
    public String withContext(String corpid, String roomId, String question) {
        if (!StringUtils.hasText(question) || !StringUtils.hasText(roomId)) {
            return question;
        }
        int limit = Math.max(0, Math.min(10, contextLimit));
        if (limit == 0) {
            return question;
        }
        try {
            LocalDateTime from = LocalDateTime.now().minusHours(Math.max(1, contextHours));
            // 只取客户发的文本类消息；按 msg_time DESC 取最近 limit 条
            List<String> texts = archiveJdbcTemplate.queryForList(
                    "SELECT content FROM chat_message" +
                            " WHERE corpid = ? AND roomid = ?" +
                            "   AND sender_role = 'EXTERNAL'" +
                            "   AND msgtype IN ('text','markdown','mixed')" +
                            "   AND msg_time >= ? AND msg_time < NOW()" +
                            " ORDER BY msg_time DESC LIMIT " + limit,
                    String.class, value(corpid), value(roomId), Timestamp.valueOf(from));
            if (texts == null || texts.isEmpty()) {
                return question;
            }
            return assemble(texts, question);
        } catch (Exception e) {
            log.debug("[L2影子] 取前文失败，按原问题处理 roomId={}: {}", roomId, e.getMessage());
            return question;
        }
    }

    /** 纯拼接逻辑，便于单测（无 DB 依赖）。 */
    static String assemble(List<String> texts, String question) {
        if (texts == null || texts.isEmpty()) {
            return question;
        }
        StringBuilder sb = new StringBuilder("【客户前文】\n");
        int n = 0;
        for (String raw : texts) {
            String t = brief(raw);
            if (t.isEmpty()) {
                continue;
            }
            sb.append(++n).append(". ").append(t).append('\n');
        }
        if (n == 0) {
            return question;
        }
        return sb.append("【当前问题】\n").append(question).toString();
    }

    private static String value(String s) {
        return s == null ? "" : s;
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        return t.length() <= 70 ? t : t.substring(0, 70) + "…";
    }
}
