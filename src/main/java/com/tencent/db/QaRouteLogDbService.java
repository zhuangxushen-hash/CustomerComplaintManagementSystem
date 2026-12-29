package com.tencent.db;

import com.tencent.dto.QaRouteLogRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 路由日志数据访问。
 *
 * <p>写入使用 {@code INSERT IGNORE} 配合唯一键 {@code uk_msg(corpid, source_msg_id, trigger_type)}，
 * 保证同一客户末条消息只留一条日志——重复触发（多租户定时任务重叠、重试）不会污染统计。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class QaRouteLogDbService {

    private final JdbcTemplate archiveJdbcTemplate;

    /** @return 实际写入行数：0 表示命中唯一键被忽略 */
    public int insertIgnore(QaRouteLogRecord r) {
        return archiveJdbcTemplate.update(
                "INSERT IGNORE INTO qa_route_log (branch_id, corpid, room_id, source_msg_id, question," +
                        " trigger_type, layer, entry_id, entry_scope, matched_keyword, answer," +
                        " degraded_reason, latency_ms, outbox_task_id, executor_userid, create_at)" +
                        " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NOW())",
                nvl(r.branchId()), nvl(r.corpid()), nvl(r.roomId()), nvl(r.sourceMsgId()), nvl(r.question()),
                nvl(r.triggerType()), nvl(r.layer()), r.entryId(), nvl(r.entryScope()),
                nvl(r.matchedKeyword()), nvl(r.answer()), nvl(r.degradedReason()),
                r.latencyMs(), nvl(r.outboxTaskId()), nvl(r.executorUserid()));
    }

    public List<Map<String, Object>> query(String branchId, String corpid, String layer,
            String startDate, String endDate, int offset, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, branch_id, corpid, room_id, question, trigger_type, layer, entry_id," +
                        " entry_scope, matched_keyword, answer, degraded_reason, latency_ms," +
                        " outbox_task_id, create_at FROM qa_route_log");
        List<Object> args = new ArrayList<>();
        List<String> conditions = new ArrayList<>();
        if (StringUtils.hasText(branchId)) {
            conditions.add("branch_id = ?");
            args.add(branchId.trim());
        }
        if (StringUtils.hasText(corpid)) {
            conditions.add("corpid = ?");
            args.add(corpid.trim());
        }
        if (StringUtils.hasText(layer)) {
            conditions.add("layer = ?");
            args.add(layer.trim());
        }
        if (StringUtils.hasText(startDate)) {
            conditions.add("create_at >= ?");
            args.add(startDate.trim() + " 00:00:00");
        }
        if (StringUtils.hasText(endDate)) {
            conditions.add("create_at <= ?");
            args.add(endDate.trim() + " 23:59:59");
        }
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        sql.append(" ORDER BY id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);

        return archiveJdbcTemplate.query(sql.toString(), (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("branchId", rs.getString("branch_id"));
            m.put("corpid", rs.getString("corpid"));
            m.put("roomId", rs.getString("room_id"));
            m.put("question", rs.getString("question"));
            m.put("triggerType", rs.getString("trigger_type"));
            m.put("layer", rs.getString("layer"));
            m.put("entryId", rs.getObject("entry_id"));
            m.put("entryScope", rs.getString("entry_scope"));
            m.put("matchedKeyword", rs.getString("matched_keyword"));
            m.put("answer", rs.getString("answer"));
            m.put("degradedReason", rs.getString("degraded_reason"));
            m.put("latencyMs", rs.getInt("latency_ms"));
            m.put("outboxTaskId", rs.getString("outbox_task_id"));
            Timestamp ts = rs.getTimestamp("create_at");
            m.put("createAt", ts == null ? null : ts.toLocalDateTime().toString().replace('T', ' '));
            return m;
        }, args.toArray());
    }

    public long count(String branchId, String corpid, String layer, String startDate, String endDate) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM qa_route_log");
        List<Object> args = new ArrayList<>();
        List<String> conditions = new ArrayList<>();
        if (StringUtils.hasText(branchId)) {
            conditions.add("branch_id = ?");
            args.add(branchId.trim());
        }
        if (StringUtils.hasText(corpid)) {
            conditions.add("corpid = ?");
            args.add(corpid.trim());
        }
        if (StringUtils.hasText(layer)) {
            conditions.add("layer = ?");
            args.add(layer.trim());
        }
        if (StringUtils.hasText(startDate)) {
            conditions.add("create_at >= ?");
            args.add(startDate.trim() + " 00:00:00");
        }
        if (StringUtils.hasText(endDate)) {
            conditions.add("create_at <= ?");
            args.add(endDate.trim() + " 23:59:59");
        }
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        Long total = archiveJdbcTemplate.queryForObject(sql.toString(), Long.class, args.toArray());
        return total == null ? 0L : total;
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
