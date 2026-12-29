package com.tencent.db;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 群归属团队（本地推算）：每个群取其「发言最多的内部员工」，据此推出部门。
 * <p>存在意义：企微 {@code groupchat/get} 大面积返回 60011（群主不在自建应用可见范围），
 * 群主 {@code customer_group.owner} 长期拿不到；而会话存档里本来就有每个群的发言人，
 * 与通讯录副本 {@code ww_user} 一 join 即可得出部门，<b>完全不依赖企微客户群权限</b>，
 * 实测覆盖 93%（5721 / 6152 个群）。</p>
 * <p>查询优先级（在 {@link com.tencent.service.ContactDirectoryService} 中）：
 * 群主部门 &gt; 本表的「发言最多员工」部门。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class RoomTeamDbService {

    private final JdbcTemplate archiveJdbcTemplate;

    /** 群 → 主责员工（本地推算结果）。 */
    public record RoomTeamRow(String roomid, String userid, String userName, String deptIds,
                              long msgCount, java.time.LocalDateTime lastMsgTime) {}

    @EventListener(ApplicationReadyEvent.class)
    public void initTables() {
        try {
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS room_team (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " roomid VARCHAR(64) NOT NULL," +
                            " userid VARCHAR(64) NOT NULL DEFAULT ''," +
                            " user_name VARCHAR(255) NOT NULL DEFAULT ''," +
                            " dept_ids VARCHAR(255) NOT NULL DEFAULT ''," +
                            " msg_count BIGINT NOT NULL DEFAULT 0," +
                            " last_msg_time DATETIME DEFAULT NULL," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_corpid_room (corpid, roomid)," +
                            " KEY idx_corpid (corpid)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='群归属团队（群内发言最多员工的部门）'");
            log.info("[群归属团队] 数据表结构已就绪（room_team）");
        } catch (Exception e) {
            log.error("[群归属团队] 建表失败（请确认 archive-db 数据源可用）：{}", e.getMessage(), e);
        }
    }

    /**
     * 全量重算：按 (企业, 群) 分组统计内部员工发言数，取发言最多的那位作为该群主责人。
     * <p>只统计 {@code sender_role='INTERNAL'} 且能在通讯录副本 {@code ww_user} 中命中的发言人；
     * 并列时取最近发言时间较晚的。先清空再写入，保证离职/退群导致的旧归属不再残留。</p>
     *
     * @return 写入条数；0 表示本次无结果（此时保留旧表内容，见实现）
     */
    public int refreshAll() {
        long startedAt = System.currentTimeMillis();
        try {
            // 先算到临时结果，再判断非空才整体替换，避免异常情况下把表清空
            List<Map<String, Object>> rows = archiveJdbcTemplate.queryForList(
                    "SELECT corpid, roomid, userid, user_name, dept_ids, msg_count, last_msg_time FROM (" +
                            "  SELECT t.*, ROW_NUMBER() OVER (" +
                            "    PARTITION BY t.corpid, t.roomid " +
                            "    ORDER BY t.msg_count DESC, t.last_msg_time DESC) AS rn" +
                            "  FROM (" +
                            "    SELECT cm.corpid AS corpid, cm.roomid AS roomid, cm.sender_id AS userid," +
                            "           MAX(u.name) AS user_name, MAX(u.dept_ids) AS dept_ids," +
                            "           COUNT(*) AS msg_count, MAX(cm.msg_time) AS last_msg_time" +
                            "    FROM chat_message cm" +
                            "    JOIN ww_user u ON u.corpid = cm.corpid AND u.userid = cm.sender_id" +
                            "    WHERE cm.sender_role = 'INTERNAL' AND cm.roomid IS NOT NULL AND cm.roomid <> ''" +
                            "    GROUP BY cm.corpid, cm.roomid, cm.sender_id" +
                            "  ) t" +
                            ") r WHERE r.rn = 1");
            if (rows.isEmpty()) {
                log.warn("[群归属团队] 重算结果为空（会话存档或通讯录副本无数据），保留原有表内容");
                return 0;
            }
            archiveJdbcTemplate.update("DELETE FROM room_team");
            String sql = "INSERT INTO room_team " +
                    "(corpid, roomid, userid, user_name, dept_ids, msg_count, last_msg_time) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?)";
            archiveJdbcTemplate.batchUpdate(sql, rows, rows.size(), (ps, r) -> {
                ps.setString(1, str(r.get("corpid")));
                ps.setString(2, str(r.get("roomid")));
                ps.setString(3, str(r.get("userid")));
                ps.setString(4, str(r.get("user_name")));
                ps.setString(5, str(r.get("dept_ids")));
                ps.setLong(6, r.get("msg_count") == null ? 0L : ((Number) r.get("msg_count")).longValue());
                Object lt = r.get("last_msg_time");
                if (lt instanceof java.sql.Timestamp ts) {
                    ps.setTimestamp(7, ts);
                } else if (lt instanceof java.time.LocalDateTime ldt) {
                    ps.setTimestamp(7, java.sql.Timestamp.valueOf(ldt));
                } else {
                    ps.setNull(7, java.sql.Types.TIMESTAMP);
                }
            });
            log.info("[群归属团队] 重算完成：{} 个群，耗时 {} 秒",
                    rows.size(), (System.currentTimeMillis() - startedAt) / 1000);
            return rows.size();
        } catch (Exception e) {
            log.error("[群归属团队] 重算失败：{}", e.getMessage(), e);
            return 0;
        }
    }

    /** 按群批量取本地推算的主责员工。 */
    public Map<String, RoomTeamRow> loadTeams(String corpid, Collection<String> roomIds) {
        Map<String, RoomTeamRow> out = new HashMap<>();
        if (corpid == null || corpid.isBlank() || roomIds == null || roomIds.isEmpty()) {
            return out;
        }
        Map<String, Object> params = new HashMap<>();
        params.put("corpid", corpid.trim());
        params.put("roomIds", roomIds.stream().filter(s -> s != null && !s.isBlank()).distinct().toList());
        List<Map<String, Object>> rows = new NamedParameterJdbcTemplate(archiveJdbcTemplate).queryForList(
                "SELECT roomid, userid, user_name, dept_ids, msg_count, last_msg_time " +
                        "FROM room_team WHERE corpid = :corpid AND roomid IN (:roomIds)", params);
        for (Map<String, Object> r : rows) {
            Object rid = r.get("roomid");
            if (rid == null) {
                continue;
            }
            java.time.LocalDateTime lmt = null;
            Object lt = r.get("last_msg_time");
            if (lt instanceof java.sql.Timestamp ts) {
                lmt = ts.toLocalDateTime();
            } else if (lt instanceof java.time.LocalDateTime ldt) {
                lmt = ldt;
            }
            out.put(rid.toString(), new RoomTeamRow(
                    rid.toString(),
                    str(r.get("userid")),
                    str(r.get("user_name")),
                    str(r.get("dept_ids")),
                    r.get("msg_count") == null ? 0L : ((Number) r.get("msg_count")).longValue(),
                    lmt));
        }
        return out;
    }

    /** 取某企业全部群的主责员工（不分页），供团队播报一次性分组。 */
    public Map<String, RoomTeamRow> loadAllTeams(String corpid) {
        Map<String, RoomTeamRow> out = new HashMap<>();
        if (corpid == null || corpid.isBlank()) {
            return out;
        }
        List<Map<String, Object>> rows = archiveJdbcTemplate.queryForList(
                "SELECT roomid, userid, user_name, dept_ids, msg_count, last_msg_time " +
                        "FROM room_team WHERE corpid = ?", corpid.trim());
        for (Map<String, Object> r : rows) {
            Object rid = r.get("roomid");
            if (rid == null) {
                continue;
            }
            java.time.LocalDateTime lmt = null;
            Object lt = r.get("last_msg_time");
            if (lt instanceof java.sql.Timestamp ts) {
                lmt = ts.toLocalDateTime();
            } else if (lt instanceof java.time.LocalDateTime ldt) {
                lmt = ldt;
            }
            out.put(rid.toString(), new RoomTeamRow(
                    rid.toString(),
                    str(r.get("userid")),
                    str(r.get("user_name")),
                    str(r.get("dept_ids")),
                    r.get("msg_count") == null ? 0L : ((Number) r.get("msg_count")).longValue(),
                    lmt));
        }
        return out;
    }

    /** 本地推算结果行数，用于判断是否需要首次重算。 */
    public long count() {
        Long n = archiveJdbcTemplate.queryForObject("SELECT COUNT(*) FROM room_team", Long.class);
        return n != null ? n : 0L;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
