package com.tencent.db;

import com.tencent.config.FinanceArchiveDbProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话内容（chat_message）入库与分页查询。
 * <p>仅在 {@link ArchiveDbConfig} 装配了 {@code archiveJdbcTemplate}（即
 * {@code wework.finance.archive-db.enabled=true}）时生效；未启用时本 Bean 不创建，
 * 拉取循环中的调用会因 {@code archiveDbService == null} 被安全跳过，不影响现有逻辑。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class ChatMessageArchiveDbService {

    private final JdbcTemplate archiveJdbcTemplate;
    private final FinanceArchiveDbProperties properties;

    /**
     * 列表/导出查询的投影列。刻意<strong>不含 {@code raw_json}</strong>：该列是 MEDIUMTEXT，
     * 存单条会话的完整解密 JSON，通常比正文大数倍，而列表页与 Excel 导出都不展示它。
     * 原实现用 {@code SELECT *} 会把整列读进内存再丢弃。
     */
    private static final String LIST_COLUMNS = "id, corpid, tenant_name, roomid, msgid, seq, msgtype, "
            + "sender_role, sender_id, content, msg_time, create_time";

    /** 与 {@link #LIST_COLUMNS} 配套的映射器（不读 raw_json） */
    private final RowMapper<ChatMessage> LIST_MAPPER = (ResultSet rs, int rowNum) -> {
        ChatMessage m = new ChatMessage();
        m.setId(rs.getObject("id", Long.class));
        m.setCorpid(rs.getString("corpid"));
        m.setTenantName(rs.getString("tenant_name"));
        m.setRoomid(rs.getString("roomid"));
        m.setMsgid(rs.getString("msgid"));
        m.setSeq(rs.getLong("seq"));
        m.setMsgtype(rs.getString("msgtype"));
        m.setSenderRole(rs.getString("sender_role"));
        m.setSenderId(rs.getString("sender_id"));
        m.setContent(rs.getString("content"));
        Timestamp mt = rs.getTimestamp("msg_time");
        m.setMsgTime(mt != null ? mt.toLocalDateTime() : null);
        Timestamp ct = rs.getTimestamp("create_time");
        m.setCreateTime(ct != null ? ct.toLocalDateTime() : null);
        return m;
    };

    /**
     * 批量写入消息。按 (corpid, msgid) 唯一键做 INSERT ... ON DUPLICATE KEY 去重，
     * 幂等写入不会产生重复记录。返回实际写入成功的条数。
     */
    public int saveAll(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int batchSize = Math.max(1, properties.getBatchSize());
        int inserted = 0;
        List<ChatMessage> chunk = new ArrayList<>();
        for (ChatMessage m : messages) {
            chunk.add(m);
            if (chunk.size() >= batchSize) {
                inserted += saveBatch(chunk);
                chunk.clear();
            }
        }
        if (!chunk.isEmpty()) {
            inserted += saveBatch(chunk);
        }
        return inserted;
    }

    private int saveBatch(List<ChatMessage> chunk) {
        String sql = "INSERT INTO chat_message " +
                "(corpid, tenant_name, roomid, msgid, seq, msgtype, sender_role, sender_id, content, raw_json, msg_time) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON DUPLICATE KEY UPDATE seq = VALUES(seq)";
        archiveJdbcTemplate.batchUpdate(sql, chunk, chunk.size(),
                (ps, m) -> {
                    ps.setString(1, m.getCorpid());
                    ps.setString(2, m.getTenantName());
                    ps.setString(3, m.getRoomid());
                    ps.setString(4, m.getMsgid());
                    ps.setLong(5, m.getSeq());
                    ps.setString(6, m.getMsgtype());
                    ps.setString(7, m.getSenderRole());
                    ps.setString(8, m.getSenderId());
                    ps.setString(9, m.getContent());
                    ps.setString(10, m.getRawJson());
                    ps.setTimestamp(11, Timestamp.valueOf(m.getMsgTime()));
                });
        return chunk.size();
    }

    /**
     * 分页查询（无分公司范围限制，兼容旧调用）。
     *
     * @see #query(String, String, String, LocalDateTime, LocalDateTime, int, int, List)
     */
    public List<ChatMessage> query(String corpidKey, String roomid, String keyword,
                                   LocalDateTime start, LocalDateTime end, int page, int pageSize) {
        return query(corpidKey, roomid, keyword, start, end, page, pageSize, null, null);
    }

    /**
     * 分页查询（带分公司范围隔离）。
     *
     * @param corpids 允许查询的企业 corpid 集合；传 {@code null} 表示不限制（兼容旧路径），
     *                传空集合表示「严格隔离：无可见企业」→ 返回空。
     */
    public List<ChatMessage> query(String corpidKey, String roomid, String keyword,
                                   LocalDateTime start, LocalDateTime end, int page, int pageSize,
                                   List<String> corpids) {
        return query(corpidKey, roomid, keyword, start, end, page, pageSize, corpids, null);
    }

    /**
     * 分页查询（群名模糊筛选：先按群名解析出 roomid 集合，再按群过滤该群全部历史消息）。
     *
     * @param roomIds 群名匹配到的 roomid 集合；{@code null}=不按群过滤；空集合=无匹配群→返回空。
     */
    public List<ChatMessage> query(String corpidKey, String roomid, String keyword,
                                   LocalDateTime start, LocalDateTime end, int page, int pageSize,
                                   List<String> corpids, Set<String> roomIds) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = buildWhere(corpidKey, roomid, keyword, start, end, corpids, roomIds, params);
        int safePage = Math.max(1, page);
        int safeSize = Math.min(500, Math.max(1, pageSize));
        int offset = (safePage - 1) * safeSize;

        String sql = "SELECT " + LIST_COLUMNS + " FROM chat_message" + where
                + " ORDER BY msg_time DESC LIMIT :limit OFFSET :offset";
        params.put("limit", safeSize);
        params.put("offset", offset);
        return new NamedParameterJdbcTemplate(archiveJdbcTemplate)
                .query(sql, params, LIST_MAPPER);
    }

    /** 查询返回总条数（无分公司范围限制，兼容旧调用）。 */
    public long count(String corpidKey, String roomid, String keyword,
                      LocalDateTime start, LocalDateTime end) {
        return count(corpidKey, roomid, keyword, start, end, null);
    }

    /** 查询返回总条数（带分公司范围隔离，语义同 {@link #query}）。 */
    public long count(String corpidKey, String roomid, String keyword,
                      LocalDateTime start, LocalDateTime end, List<String> corpids) {
        return count(corpidKey, roomid, keyword, start, end, corpids, null);
    }

    /** 查询返回总条数（群名模糊筛选，语义同 {@link #query}）。 */
    public long count(String corpidKey, String roomid, String keyword,
                      LocalDateTime start, LocalDateTime end, List<String> corpids, Set<String> roomIds) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = buildWhere(corpidKey, roomid, keyword, start, end, corpids, roomIds, params);
        Long n = new NamedParameterJdbcTemplate(archiveJdbcTemplate)
                .queryForObject("SELECT COUNT(*) FROM chat_message" + where, params, Long.class);
        return n != null ? n : 0L;
    }

    /**
     * 按群汇总：按 corpid + roomid 聚合消息数、客户/员工消息数、参与客户数、首末消息时间。
     * <p>群名取筛选范围内时间最新的一条非空 room_name（群可能改名）。筛选条件与
     * {@link #query} 完全一致（同一 buildWhere），保证「明细/按群汇总」两视图口径相同。</p>
     *
     * @return 聚合行（不含所属团队，团队由服务层按群批量补齐）
     */
    public List<Map<String, Object>> groupStats(String corpidKey, String roomid, String keyword,
                                                LocalDateTime start, LocalDateTime end,
                                                List<String> corpids, Set<String> roomIds) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = buildWhere(corpidKey, roomid, keyword, start, end, corpids, roomIds, params);
        // 取时间最新一条非空群名：拼 "14位时间戳|群名" 后取 MAX，再截掉前 15 位前缀。
        // 只统计非空群名（空串拼出来也能取到，但会覆盖成空，故用 CASE 过滤）。
        // 固定长度截取，群名本身含 '|' 或其他字符也不受影响。
        String sql = "SELECT corpid, "
                + "MAX(tenant_name) AS tenant_name, "
                + "roomid, "
                + "SUBSTRING(MAX(CASE WHEN room_name IS NOT NULL AND room_name <> '' "
                + "THEN CONCAT(DATE_FORMAT(msg_time, '%Y%m%d%H%i%s'), '|', room_name) ELSE '' END), 16) AS group_name, "
                + "COUNT(*) AS message_count, "
                + "SUM(CASE WHEN sender_role = 'EXTERNAL' THEN 1 ELSE 0 END) AS customer_message_count, "
                + "SUM(CASE WHEN sender_role = 'INTERNAL' THEN 1 ELSE 0 END) AS staff_message_count, "
                + "COUNT(DISTINCT CASE WHEN sender_role = 'EXTERNAL' THEN sender_id END) AS customer_count, "
                + "DATE_FORMAT(MIN(msg_time), '%Y-%m-%d %H:%i:%s') AS first_message_time, "
                + "DATE_FORMAT(MAX(msg_time), '%Y-%m-%d %H:%i:%s') AS last_message_time "
                + "FROM chat_message" + where
                + " GROUP BY corpid, roomid"
                + " ORDER BY message_count DESC";
        return new NamedParameterJdbcTemplate(archiveJdbcTemplate).queryForList(sql, params);
    }

    /**
     * 全量导出（供 Excel）：查询条件同 {@link #query}，但因可能量较大，默认按较大行数限制导出。
     *
     * @param maxRows 最多导出条数
     */
    public List<ChatMessage> export(String corpidKey, String roomid, String keyword,
                                    LocalDateTime start, LocalDateTime end, int maxRows) {
        return export(corpidKey, roomid, keyword, start, end, maxRows, null);
    }

    /**
     * 按 roomid 取会话存档里最近一次出现的历史群名；没有则返回 null。
     * 群名是扫描/拉取成功期回填的，用于 60011 权限盲区群的降级映射（覆盖率约 18%，作二级兜底）。
     */
    public String findLatestRoomName(String roomid) {
        if (roomid == null || roomid.isBlank()) {
            return null;
        }
        try {
            List<String> names = archiveJdbcTemplate.query(
                    "SELECT room_name FROM chat_message WHERE roomid = ? AND room_name IS NOT NULL AND room_name <> '' " +
                            "ORDER BY msg_time DESC LIMIT 1",
                    (rs, i) -> rs.getString(1), roomid.trim());
            return names.isEmpty() ? null : names.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    /** 全量导出（带分公司范围隔离，语义同 {@link #query}）。 */
    public List<ChatMessage> export(String corpidKey, String roomid, String keyword,
                                    LocalDateTime start, LocalDateTime end, int maxRows, List<String> corpids) {
        return export(corpidKey, roomid, keyword, start, end, maxRows, corpids, null);
    }

    /** 全量导出（群名模糊筛选，语义同 {@link #query}）。 */
    public List<ChatMessage> export(String corpidKey, String roomid, String keyword,
                                    LocalDateTime start, LocalDateTime end, int maxRows, List<String> corpids,
                                    Set<String> roomIds) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = buildWhere(corpidKey, roomid, keyword, start, end, corpids, roomIds, params);
        int limit = Math.min(100_000, Math.max(1, maxRows));
        String sql = "SELECT " + LIST_COLUMNS + " FROM chat_message" + where
                + " ORDER BY msg_time DESC LIMIT " + limit;
        return new NamedParameterJdbcTemplate(archiveJdbcTemplate).query(sql, params, LIST_MAPPER);
    }

    /**
     * 指定时间窗口内（start ≤ msg_time ≤ end）有聊天消息的群 roomid 集合（团队播报「统计周期活跃群」口径）。
     * <p>走 idx_corpid_msgtime 索引按 corpid + msg_time 范围扫描后 DISTINCT roomid；
     * 调用方负责再与该企业的监控群集合（customer_group）取交集。</p>
     */
    public Set<String> findActiveRoomIds(String corpid, LocalDateTime start, LocalDateTime end) {
        Set<String> out = new LinkedHashSet<>();
        if (corpid == null || corpid.isBlank() || start == null || end == null || !start.isBefore(end)) {
            return out;
        }
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("corpid", corpid.trim());
            params.put("start", start);
            params.put("end", end);
            NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(archiveJdbcTemplate);
            out.addAll(jdbc.queryForList(
                    "SELECT DISTINCT roomid FROM chat_message "
                            + "WHERE corpid = :corpid AND msg_time >= :start AND msg_time <= :end",
                    params, String.class));
        } catch (Exception e) {
            log.warn("[会话存档] 查询统计周期活跃群失败 corpid={} {}~{}：{}", corpid, start, end, e.getMessage());
        }
        out.removeIf(s -> s == null || s.isBlank());
        return out;
    }

    /**
     * 按群名模糊解析出匹配的 roomid 集合（两路合并）。
     * <p>① customer_group.name —— 客户群监控表权威群名，覆盖已监控群；
     * ② chat_message.room_name —— 会话存档报文自带群名，覆盖 60011 权限盲区那批群。</p>
     * <p>命中任一路即算匹配；返回空集合表示没查到任何同名群（调用方据此返回空结果）。
     * 群名解析受分公司范围隔离约束：{@code corpids} 为空集合时严格无可见企业→返回空。</p>
     *
     * @param groupName 群名关键字（模糊，前后自动加 %）
     * @param corpids   可见企业集合，{@code null}=不限制
     * @return 匹配的 roomid 集合（已去重）
     */
    public Set<String> resolveRoomIdsByGroupName(String groupName, List<String> corpids) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (groupName == null || groupName.isBlank()) {
            return out;
        }
        if (corpids != null && corpids.isEmpty()) {
            return out;
        }
        String like = "%" + groupName.trim() + "%";
        String scope = (corpids == null || corpids.isEmpty()) ? "" : " AND corpid IN (:corpids)";
        Map<String, Object> params = new HashMap<>();
        params.put("groupName", like);
        if (corpids != null && !corpids.isEmpty()) {
            params.put("corpids", corpids);
        }
        NamedParameterJdbcTemplate jdbc = new NamedParameterJdbcTemplate(archiveJdbcTemplate);
        // ① 客户群监控表（权威群名，chat_id 即 roomid）
        try {
            out.addAll(jdbc.queryForList(
                    "SELECT DISTINCT chat_id FROM customer_group WHERE name LIKE :groupName" + scope,
                    params, String.class));
        } catch (Exception e) {
            log.warn("[会话存档] 群名解析-客户群表失败 keyword={}：{}", groupName, e.getMessage());
        }
        // ② 会话存档自带群名（覆盖权限盲区群）
        try {
            out.addAll(jdbc.queryForList(
                    "SELECT DISTINCT roomid FROM chat_message WHERE room_name LIKE :groupName "
                            + "AND room_name IS NOT NULL AND room_name <> ''" + scope,
                    params, String.class));
        } catch (Exception e) {
            log.warn("[会话存档] 群名解析-存档群名失败 keyword={}：{}", groupName, e.getMessage());
        }
        out.removeIf(s -> s == null || s.isBlank());
        return out;
    }

    /**
     * 组装 WHERE 子句与命名参数。
     * <p>分公司范围隔离：当 {@code corpids} 非空时追加 {@code AND corpid IN (:corpids)}；
     * 当显式传入空集合时追加 {@code AND 1=0}（严格隔离：该分公司无可见企业，且避免 {@code IN ()} 非法 SQL）。</p>
     */
    private StringBuilder buildWhere(String corpidKey, String roomid, String keyword,
                                    LocalDateTime start, LocalDateTime end, List<String> corpids,
                                    Map<String, Object> params) {
        return buildWhere(corpidKey, roomid, keyword, start, end, corpids, null, params);
    }

    /**
     * 组装 WHERE 子句与命名参数。
     * <p>{@code roomIds} 用于群名模糊筛选：{@code null}=不按群过滤；空集合=没匹配到群→追加
     * {@code AND 1=0} 返回空；非空集合→追加 {@code roomid IN (:roomIds)}。</p>
     */
    private StringBuilder buildWhere(String corpidKey, String roomid, String keyword,
                                    LocalDateTime start, LocalDateTime end, List<String> corpids,
                                    Set<String> roomIds, Map<String, Object> params) {
        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
        if (corpids != null && !corpids.isEmpty()) {
            where.append(" AND corpid IN (:corpids) ");
            params.put("corpids", corpids);
        } else if (corpids != null) {
            where.append(" AND 1=0 ");
        }
        if (corpidKey != null && !corpidKey.isBlank()) {
            where.append(" AND corpid LIKE :corpidKey ");
            params.put("corpidKey", "%" + corpidKey.trim() + "%");
        }
        if (roomid != null && !roomid.isBlank()) {
            where.append(" AND roomid = :roomid ");
            params.put("roomid", roomid.trim());
        }
        if (roomIds != null) {
            if (roomIds.isEmpty()) {
                where.append(" AND 1=0 ");
            } else {
                where.append(" AND roomid IN (:roomIds) ");
                params.put("roomIds", roomIds);
            }
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND content LIKE :keyword ");
            params.put("keyword", "%" + keyword.trim() + "%");
        }
        if (start != null) {
            where.append(" AND msg_time >= :start ");
            params.put("start", start);
        }
        if (end != null) {
            where.append(" AND msg_time <= :end ");
            params.put("end", end);
        }
        return where;
    }
}