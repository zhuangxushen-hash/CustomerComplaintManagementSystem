package com.tencent.db;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 客户群监控数据访问：建表、upsert 群快照、全量替换群成员、分页查询与按成员反查。
 * <p>仅在 {@code archiveJdbcTemplate} 存在（即 {@code wework.finance.archive-db.enabled=true}）时装配。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class CustomerGroupDbService {

    private final JdbcTemplate archiveJdbcTemplate;

    private final RowMapper<CustomerGroupRecord> GROUP_ROW_MAPPER = (ResultSet rs, int rowNum) -> {
        CustomerGroupRecord r = new CustomerGroupRecord();
        r.setId(rs.getObject("id", Long.class));
        r.setCorpid(rs.getString("corpid"));
        r.setBranchId(rs.getString("branch_id"));
        r.setChatId(rs.getString("chat_id"));
        r.setName(rs.getString("name"));
        r.setOwner(rs.getString("owner"));
        Timestamp ct = rs.getTimestamp("create_time");
        r.setCreateTime(ct != null ? ct.toLocalDateTime() : null);
        r.setMemberCount(rs.getInt("member_count"));
        Timestamp fs = rs.getTimestamp("first_seen_at");
        r.setFirstSeenAt(fs != null ? fs.toLocalDateTime() : null);
        Timestamp ls = rs.getTimestamp("last_scan_at");
        r.setLastScanAt(ls != null ? ls.toLocalDateTime() : null);
        r.setRawJson(rs.getString("raw_json"));
        Timestamp cat = rs.getTimestamp("create_at");
        r.setCreateAt(cat != null ? cat.toLocalDateTime() : null);
        Timestamp uat = rs.getTimestamp("update_at");
        r.setUpdateAt(uat != null ? uat.toLocalDateTime() : null);
        return r;
    };

    private final RowMapper<CustomerGroupMemberRecord> MEMBER_ROW_MAPPER = (ResultSet rs, int rowNum) -> {
        CustomerGroupMemberRecord m = new CustomerGroupMemberRecord();
        m.setId(rs.getObject("id", Long.class));
        m.setCorpid(rs.getString("corpid"));
        m.setBranchId(rs.getString("branch_id"));
        m.setChatId(rs.getString("chat_id"));
        m.setUserid(rs.getString("userid"));
        m.setType(rs.getInt("type"));
        Timestamp jt = rs.getTimestamp("join_time");
        m.setJoinTime(jt != null ? jt.toLocalDateTime() : null);
        m.setJoinScene(rs.getInt("join_scene"));
        m.setInvitorUserid(rs.getString("invitor_userid"));
        Timestamp ls = rs.getTimestamp("last_scan_at");
        m.setLastScanAt(ls != null ? ls.toLocalDateTime() : null);
        return m;
    };

    @EventListener(ApplicationReadyEvent.class)
    public void initTables() {
        try {
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS customer_group (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " chat_id VARCHAR(64) NOT NULL," +
                            " name VARCHAR(255) NOT NULL DEFAULT ''," +
                            " owner VARCHAR(64) NOT NULL DEFAULT ''," +
                            " create_time DATETIME DEFAULT NULL," +
                            " member_count INT NOT NULL DEFAULT 0," +
                            " first_seen_at DATETIME DEFAULT NULL," +
                            " last_scan_at DATETIME DEFAULT NULL," +
                            " raw_json MEDIUMTEXT," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_corpid_chat (corpid, chat_id)," +
                            " KEY idx_corpid_owner (corpid, owner)," +
                            " KEY idx_create_time (create_time)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS customer_group_member (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " chat_id VARCHAR(64) NOT NULL," +
                            " userid VARCHAR(64) NOT NULL," +
                            " type TINYINT NOT NULL DEFAULT 1," +
                            " join_time DATETIME DEFAULT NULL," +
                            " join_scene TINYINT DEFAULT NULL," +
                            " invitor_userid VARCHAR(64) DEFAULT NULL," +
                            " last_scan_at DATETIME DEFAULT NULL," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_corpid_chat_user (corpid, chat_id, userid)," +
                            " KEY idx_userid (userid)," +
                            " KEY idx_corpid_chat (corpid, chat_id)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS customer_group_list (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " chat_id VARCHAR(64) NOT NULL," +
                            " fetch_status VARCHAR(16) NOT NULL DEFAULT 'OK'," +
                            " errcode VARCHAR(16) DEFAULT NULL," +
                            " errmsg VARCHAR(255) DEFAULT NULL," +
                            " last_scan_at DATETIME DEFAULT NULL," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_corpid_chat (corpid, chat_id)," +
                            " KEY idx_corpid_status (corpid, fetch_status)," +
                            " KEY idx_status (fetch_status)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            log.info("[客户群监控] 数据表结构已就绪（customer_group / customer_group_member / customer_group_list）");
        } catch (Exception e) {
            log.error("[客户群监控] 建表失败（请确认 archive-db 数据源可用）：{}", e.getMessage(), e);
        }
    }

    /** 取某企业全部客户群（不分页），供团队播报一次性统计；仅取统计所需列。 */
    public List<CustomerGroupRecord> loadAllGroupsForDigest(String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return List.of();
        }
        return archiveJdbcTemplate.query(
                "SELECT id, corpid, branch_id, chat_id, name, owner, member_count, first_seen_at, last_scan_at " +
                        "FROM customer_group WHERE corpid = ?",
                (rs, i) -> {
                    CustomerGroupRecord g = new CustomerGroupRecord();
                    g.setCorpid(rs.getString("corpid"));
                    g.setBranchId(rs.getString("branch_id"));
                    g.setChatId(rs.getString("chat_id"));
                    g.setName(rs.getString("name"));
                    g.setOwner(rs.getString("owner"));
                    g.setMemberCount(rs.getInt("member_count"));
                    return g;
                },
                corpid.trim());
    }

    /**
     * 播报专用：取「统计周期内有会话内容存档覆盖账号在群内的客户群」。
     *
     * <p>「人在」按成员关系判定，不要求群里有消息，由两部分并集组成：</p>
     * <ol>
     *   <li>已登记群：群与成员（{@code customer_group_member}，type=1 员工）自 {@code scanStart}
     *       起仍有扫描记录（不限制上界，因为下一次每日扫描会把所有活跃群的 {@code last_scan_at}
     *       刷新到周期结束之后，若限制上界会导致历史窗口的群集体掉出），且群首次出现时间不晚于
     *       {@code scanEnd}（排除周期结束后才新建的群）；群内至少有一名员工属于会话内容存档覆盖账号
     *       （在 {@code chat_message} 中留有 {@code sender_role='INTERNAL'} 发言）。
     *       成员表每次扫描先删后插，代表当前仍在群内的成员；此条件即「周期末已存在且当前仍有人在群」
     *       的近似。窗口开始前已停扫的历史残留群（{@code last_scan_at < scanStart}）不计入。</li>
     *   <li>新建群：会话存档准实时拉取，当天新建的群次日 03:07 才会进客户群清单。对尚未进入
     *       {@code customer_group} 的群，以统计周期内有存档员工 {@code INTERNAL} 发言作为「人在」的证据。</li>
     * </ol>
     * <p>监控群总数、活跃群数及各率值分母均基于本方法结果。</p>
     */
    public List<CustomerGroupRecord> loadArchiveCoveredGroupsForDigest(
            String corpid, LocalDateTime scanStart, LocalDateTime scanEnd) {
        if (corpid == null || corpid.isBlank() || scanStart == null || scanEnd == null) {
            return List.of();
        }
        String key = corpid.trim();
        return archiveJdbcTemplate.query(
                "SELECT DISTINCT corpid, chat_id, name, owner, member_count, branch_id FROM (" +
                        " SELECT g.corpid, g.chat_id, g.name, g.owner, g.member_count, g.branch_id" +
                        " FROM customer_group g" +
                        " JOIN customer_group_member m" +
                        "   ON m.corpid = g.corpid AND m.chat_id = g.chat_id AND m.type = 1" +
                        " JOIN (SELECT DISTINCT sender_id FROM chat_message" +
                        "       WHERE corpid = ? AND sender_role = 'INTERNAL'" +
                        "         AND sender_id IS NOT NULL AND sender_id <> '') s" +
                        "   ON s.sender_id = m.userid" +
                        " WHERE g.corpid = ? AND g.last_scan_at >= ?" +
                        "   AND COALESCE(g.first_seen_at, g.last_scan_at) <= ?" +
                        "   AND m.last_scan_at >= ?" +
                        " UNION ALL" +
                        " SELECT c.corpid, c.roomid, MAX(COALESCE(c.room_name, '')), '', 0, ''" +
                        " FROM chat_message c" +
                        " LEFT JOIN customer_group g2" +
                        "   ON g2.corpid = c.corpid AND g2.chat_id = c.roomid" +
                        " WHERE c.corpid = ? AND c.sender_role = 'INTERNAL'" +
                        "   AND c.sender_id IS NOT NULL AND c.sender_id <> ''" +
                        "   AND c.msg_time BETWEEN ? AND ? AND g2.chat_id IS NULL" +
                        " GROUP BY c.corpid, c.roomid" +
                        ") t",
                (rs, i) -> {
                    CustomerGroupRecord g = new CustomerGroupRecord();
                    g.setCorpid(rs.getString("corpid"));
                    g.setBranchId(rs.getString("branch_id"));
                    g.setChatId(rs.getString("chat_id"));
                    g.setName(rs.getString("name"));
                    g.setOwner(rs.getString("owner"));
                    g.setMemberCount(rs.getInt("member_count"));
                    return g;
                },
                key, key, scanStart, scanEnd, scanStart, key, scanStart, scanEnd);
    }

    /** 群快照 upsert：唯一键 (corpid, chat_id)；first_seen_at 仅首次写入，create_time 仅在非空时更新。 */
    public void upsertGroup(CustomerGroupRecord g) {
        if (g == null) {
            return;
        }
        String sql = "INSERT INTO customer_group " +
                "(corpid, branch_id, chat_id, name, owner, create_time, member_count, first_seen_at, last_scan_at, raw_json, create_at, update_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW()) " +
                "ON DUPLICATE KEY UPDATE " +
                " name = VALUES(name)," +
                " owner = VALUES(owner)," +
                " create_time = COALESCE(VALUES(create_time), create_time)," +
                " member_count = VALUES(member_count)," +
                " last_scan_at = VALUES(last_scan_at)," +
                " raw_json = VALUES(raw_json)," +
                " first_seen_at = COALESCE(first_seen_at, VALUES(first_seen_at))," +
                " update_at = NOW()";
        archiveJdbcTemplate.update(sql,
                g.getCorpid(), g.getBranchId(), g.getChatId(), g.getName(), g.getOwner(),
                toTs(g.getCreateTime()), g.getMemberCount(), toTs(g.getFirstSeenAt()), toTs(g.getLastScanAt()), g.getRawJson());
    }

    /**
     * 客户群清单注册：记录某 chat_id 是否成功拉到详情（fetch_status='OK'）或失败（'FAIL'，附 errcode）。
     * 唯一键 (corpid, chat_id)；每次扫描都会 upsert，使清单始终等于「企微 groupchat/list 返回的全量」。
     * 这是「总数 = 已监控 + 未覆盖」自洽的数据基础。
     */
    public void upsertGroupList(String corpid, String branchId, String chatId,
                                String fetchStatus, String errcode, String errmsg, LocalDateTime lastScanAt) {
        if (corpid == null || chatId == null) {
            return;
        }
        String sql = "INSERT INTO customer_group_list " +
                "(corpid, branch_id, chat_id, fetch_status, errcode, errmsg, last_scan_at, create_at, update_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, NOW(), NOW()) " +
                "ON DUPLICATE KEY UPDATE " +
                " branch_id = VALUES(branch_id)," +
                " fetch_status = VALUES(fetch_status)," +
                " errcode = VALUES(errcode)," +
                " errmsg = VALUES(errmsg)," +
                " last_scan_at = VALUES(last_scan_at)," +
                " update_at = NOW()";
        archiveJdbcTemplate.update(sql, corpid, branchId, chatId, fetchStatus, errcode, errmsg, toTs(lastScanAt));
    }

    /**
     * 未覆盖群数：清单中标记为拉取失败（fetch_status='FAIL'）且尚未成功入库的群。
     * 排除已成功入库的（如曾经成功、后来解散），避免与「已监控」重复计数。
     */
    public long countFailGroups(List<String> corpids) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = new StringBuilder(" WHERE cgl.fetch_status = 'FAIL' ");
        appendCorpids(where, params, corpids);
        where.append(" AND NOT EXISTS (SELECT 1 FROM customer_group cg " +
                "WHERE cg.corpid = cgl.corpid AND cg.chat_id = cgl.chat_id)");
        Long n = new NamedParameterJdbcTemplate(archiveJdbcTemplate)
                .queryForObject("SELECT COUNT(*) FROM customer_group_list cgl" + where, params, Long.class);
        return n != null ? n : 0L;
    }

    /**
     * 权限盲区数：未覆盖群中因「群主不在自建应用可见范围」（errcode=60011）导致的部分，
     * 可去企微后台把自建应用可见范围扩到全公司后重试扫描补回。
     */
    public long countPermissionBlindGroups(List<String> corpids) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = new StringBuilder(" WHERE cgl.fetch_status = 'FAIL' AND cgl.errcode = '60011' ");
        appendCorpids(where, params, corpids);
        where.append(" AND NOT EXISTS (SELECT 1 FROM customer_group cg " +
                "WHERE cg.corpid = cgl.corpid AND cg.chat_id = cgl.chat_id)");
        Long n = new NamedParameterJdbcTemplate(archiveJdbcTemplate)
                .queryForObject("SELECT COUNT(*) FROM customer_group_list cgl" + where, params, Long.class);
        return n != null ? n : 0L;
    }

    /**
     * 按 chat_id 取历史群名（群主曾可见时的每日扫描快照）；没有则返回 null。
     * 用于 60011 权限盲区群的降级映射：groupchat/get 被拒时，用扫描成功期的旧群名发告警，
     * 覆盖约 50% 的盲区群（2026-12-01 实测 3384 个 60011 群中 1709 个有历史记录）。
     */
    public String findGroupNameByChatId(String corpid, String chatId) {
        if (corpid == null || corpid.isBlank() || chatId == null || chatId.isBlank()) {
            return null;
        }
        try {
            List<String> names = archiveJdbcTemplate.query(
                    "SELECT name FROM customer_group WHERE corpid = ? AND chat_id = ? AND name <> '' " +
                            "ORDER BY update_at DESC LIMIT 1",
                    (rs, i) -> rs.getString(1), corpid.trim(), chatId.trim());
            return names.isEmpty() ? null : names.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    /** 单个群的成员全量替换：先删后插，反映当次扫描的成员进出变动。 */
    public void replaceMembers(String corpid, String branchId, String chatId, List<CustomerGroupMemberRecord> members) {
        if (corpid == null || chatId == null) {
            return;
        }
        archiveJdbcTemplate.update(
                "DELETE FROM customer_group_member WHERE corpid = ? AND chat_id = ?", corpid, chatId);
        if (members == null || members.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO customer_group_member " +
                "(corpid, branch_id, chat_id, userid, type, join_time, join_scene, invitor_userid, last_scan_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        archiveJdbcTemplate.batchUpdate(sql, members, members.size(), (ps, m) -> {
            ps.setString(1, m.getCorpid());
            ps.setString(2, m.getBranchId());
            ps.setString(3, m.getChatId());
            ps.setString(4, m.getUserid());
            ps.setInt(5, m.getType());
            ps.setTimestamp(6, toTs(m.getJoinTime()));
            ps.setObject(7, m.getJoinScene() == 0 ? null : m.getJoinScene(), java.sql.Types.TINYINT);
            ps.setString(8, m.getInvitorUserid());
            ps.setTimestamp(9, toTs(m.getLastScanAt()));
        });
    }

    /**
     * 分页查询群列表（带分公司范围隔离）。
     *
     * @param corpids 允许查询的企业 corpid 集合；null=不限制，空集合=严格隔离（1=0）
     */
    public List<CustomerGroupRecord> queryGroups(String corpidKey, String name, String owner,
                                                LocalDateTime createStart, LocalDateTime createEnd,
                                                int page, int pageSize, List<String> corpids) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = buildWhere(corpidKey, name, owner, createStart, createEnd, corpids, params);
        int safePage = Math.max(1, page);
        int safeSize = Math.min(500, Math.max(1, pageSize));
        int offset = (safePage - 1) * safeSize;
        String sql = "SELECT * FROM customer_group" + where +
                " ORDER BY (create_time IS NULL), create_time DESC LIMIT :limit OFFSET :offset";
        params.put("limit", safeSize);
        params.put("offset", offset);
        return new NamedParameterJdbcTemplate(archiveJdbcTemplate).query(sql, params, GROUP_ROW_MAPPER);
    }

    public long countGroups(String corpidKey, String name, String owner,
                            LocalDateTime createStart, LocalDateTime createEnd, List<String> corpids) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = buildWhere(corpidKey, name, owner, createStart, createEnd, corpids, params);
        Long n = new NamedParameterJdbcTemplate(archiveJdbcTemplate)
                .queryForObject("SELECT COUNT(*) FROM customer_group" + where, params, Long.class);
        return n != null ? n : 0L;
    }

    /**
     * 某企业客户群快照数（不受分公司隔离；专供「首条消息自动补群名」的幂等判断）。
     * 查询失败按 0 处理（fail-open：允许触发一次扫描，避免库抖动导致首日群名永久缺失）。
     */
    public long countGroupsByCorpid(String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return 0L;
        }
        try {
            Long n = archiveJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM customer_group WHERE corpid = ?", Long.class, corpid.trim());
            return n != null ? n : 0L;
        } catch (Exception e) {
            log.warn("[客户群监控] 统计企业群快照数失败 corpid={}: {}", sanitize(corpid), e.getMessage());
            return 0L;
        }
    }

    private static String sanitize(String id) {
        if (id == null) {
            return "unknown";
        }
        String t = id.trim();
        return t.isEmpty() ? "unknown" : t.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    /**
     * 参照全集：会话存档中出现过「外部联系人发言」的群数量（客户群总数口径）。
     * 用作覆盖度分母——这是本地能拿到的「更全」的群清单（不受群主可见范围限制）。
     */
    public long countArchiveCustomerGroups(List<String> corpids) {
        Map<String, Object> params = new HashMap<>();
        String sql = "SELECT COUNT(*) FROM (" + archiveCustomerGroupRef(corpids, params) + ") ref";
        Long n = new NamedParameterJdbcTemplate(archiveJdbcTemplate).queryForObject(sql, params, Long.class);
        return n != null ? n : 0L;
    }

    /**
     * 未覆盖群数：在会话存档中有客户发言、但不在客户群监控表中的群（差集）。
     * 常见原因是群主不在自建应用可见范围，导致 groupchat/list 拉不到该群。
     */
    public long countUncoveredGroups(List<String> corpids) {
        Map<String, Object> params = new HashMap<>();
        String sql = "SELECT COUNT(*) FROM (" + archiveCustomerGroupRef(corpids, params) + ") ref " +
                "WHERE NOT EXISTS (SELECT 1 FROM customer_group cg " +
                "WHERE cg.corpid = ref.corpid AND cg.chat_id = ref.roomid)";
        Long n = new NamedParameterJdbcTemplate(archiveJdbcTemplate).queryForObject(sql, params, Long.class);
        return n != null ? n : 0L;
    }

    /**
     * 会话存档侧「含外部客户发言的群」子查询，输出 corpid/roomid 两列。
     * 分公司过滤在此下推到 chat_message 的 WHERE 中（而非在外层再筛），
     * 使每个分公司只扫描自己的消息，避免全表分组后再丢弃——多分公司场景下差距明显。
     */
    private String archiveCustomerGroupRef(List<String> corpids, Map<String, Object> params) {
        StringBuilder sb = new StringBuilder(
                "SELECT cm.corpid, cm.roomid FROM chat_message cm " +
                        "WHERE cm.roomid IS NOT NULL AND cm.roomid <> '' ");
        appendCorpids(sb, params, corpids);
        sb.append(" GROUP BY cm.corpid, cm.roomid HAVING SUM(cm.sender_role = 'EXTERNAL') > 0");
        return sb.toString();
    }

    /** 查询某群成员（带分公司范围隔离）。 */
    public List<CustomerGroupMemberRecord> queryMembers(String chatId, List<String> corpids) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
        appendCorpids(where, params, corpids);
        if (chatId != null && !chatId.isBlank()) {
            where.append(" AND chat_id = :chatId ");
            params.put("chatId", chatId.trim());
        }
        String sql = "SELECT * FROM customer_group_member" + where + " ORDER BY join_time ASC";
        return new NamedParameterJdbcTemplate(archiveJdbcTemplate).query(sql, params, MEMBER_ROW_MAPPER);
    }

    /** 反查：某 userid 当前所在的所有客户群（带分公司范围隔离）。 */
    public List<CustomerGroupRecord> queryGroupsByUser(String userid, List<String> corpids) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder where = new StringBuilder(" WHERE g.corpid IN (:corpids) ");
        params.put("corpids", corpids != null && !corpids.isEmpty() ? corpids : List.of("__none__"));
        where.append(" AND EXISTS (SELECT 1 FROM customer_group_member m " +
                "WHERE m.corpid = g.corpid AND m.chat_id = g.chat_id AND m.userid = :userid) ");
        params.put("userid", userid != null ? userid.trim() : "");
        String sql = "SELECT g.* FROM customer_group g" + where + " ORDER BY (g.create_time IS NULL), g.create_time DESC";
        return new NamedParameterJdbcTemplate(archiveJdbcTemplate).query(sql, params, GROUP_ROW_MAPPER);
    }

    private StringBuilder buildWhere(String corpidKey, String name, String owner,
                                    LocalDateTime createStart, LocalDateTime createEnd,
                                    List<String> corpids, Map<String, Object> params) {
        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
        appendCorpids(where, params, corpids);
        if (corpidKey != null && !corpidKey.isBlank()) {
            where.append(" AND corpid LIKE :corpidKey ");
            params.put("corpidKey", "%" + corpidKey.trim() + "%");
        }
        if (name != null && !name.isBlank()) {
            where.append(" AND name LIKE :name ");
            params.put("name", "%" + name.trim() + "%");
        }
        if (owner != null && !owner.isBlank()) {
            where.append(" AND owner = :owner ");
            params.put("owner", owner.trim());
        }
        if (createStart != null) {
            where.append(" AND create_time >= :createStart ");
            params.put("createStart", createStart);
        }
        if (createEnd != null) {
            where.append(" AND create_time <= :createEnd ");
            params.put("createEnd", createEnd);
        }
        return where;
    }

    private void appendCorpids(StringBuilder where, Map<String, Object> params, List<String> corpids) {
        if (corpids != null && !corpids.isEmpty()) {
            where.append(" AND corpid IN (:corpids) ");
            params.put("corpids", corpids);
        } else if (corpids != null) {
            where.append(" AND 1=0 ");
        }
    }

    private static Timestamp toTs(LocalDateTime t) {
        return t != null ? Timestamp.valueOf(t) : null;
    }
}
