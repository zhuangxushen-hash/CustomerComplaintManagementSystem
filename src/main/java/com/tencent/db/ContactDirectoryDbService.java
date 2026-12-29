package com.tencent.db;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 企微通讯录（部门树 / 成员）本地副本：建表、按企业全量替换、按需查询。
 * <p>数据来源为企微 {@code department/list} 与 {@code user/simplelist}，由定时任务每天同步一次；
 * 会话查询只查本地表，不在打开页面时实时调用企微接口（慢且吃接口配额）。</p>
 * <p>仅在 {@code archiveJdbcTemplate} 存在（即 {@code wework.finance.archive-db.enabled=true}）时装配。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class ContactDirectoryDbService {

    private final JdbcTemplate archiveJdbcTemplate;

    /** 部门树节点：企微 department/list 的一条记录。 */
    public record DeptRow(String deptId, String name, String parentId, int sortOrder) {}

    /** 通讯录成员：userid、姓名、所属部门 id 列表（逗号分隔，如 {@code "26,30"}）。 */
    public record UserRow(String userid, String name, String deptIds) {}

    @EventListener(ApplicationReadyEvent.class)
    public void initTables() {
        try {
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS ww_department (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " dept_id VARCHAR(32) NOT NULL," +
                            " name VARCHAR(255) NOT NULL DEFAULT ''," +
                            " parent_id VARCHAR(32) NOT NULL DEFAULT ''," +
                            " sort_order INT NOT NULL DEFAULT 0," +
                            " last_sync_at DATETIME DEFAULT NULL," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_corpid_dept (corpid, dept_id)," +
                            " KEY idx_corpid (corpid)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='企微部门树副本'");
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS ww_user (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " userid VARCHAR(64) NOT NULL," +
                            " name VARCHAR(255) NOT NULL DEFAULT ''," +
                            " dept_ids VARCHAR(255) NOT NULL DEFAULT ''," +
                            " last_sync_at DATETIME DEFAULT NULL," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_corpid_user (corpid, userid)," +
                            " KEY idx_corpid (corpid)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='企微通讯录成员副本'");
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS ww_former_user (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " userid VARCHAR(64) NOT NULL," +
                            " name VARCHAR(255) NOT NULL DEFAULT ''," +
                            " dept_ids VARCHAR(255) NOT NULL DEFAULT ''," +
                            " last_seen_at DATETIME DEFAULT NULL," +
                            " departed_at DATETIME DEFAULT NULL," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_corpid_user (corpid, userid)," +
                            " KEY idx_corpid (corpid)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='离职人员归档（通讯录同步时 diff 落表，用于未交接群取群主姓名）'");
            log.info("[通讯录同步] 数据表结构已就绪（ww_department / ww_user / ww_former_user）");
        } catch (Exception e) {
            log.error("[通讯录同步] 建表失败（请确认 archive-db 数据源可用）：{}", e.getMessage(), e);
        }
    }

    /**
     * 按企业全量替换部门树。仅在本次拉到非空数据时执行，避免接口故障把表清空。
     *
     * @return 写入条数
     */
    public int replaceDepartments(String corpid, String branchId, List<DeptRow> rows) {
        if (corpid == null || corpid.isBlank() || rows == null || rows.isEmpty()) {
            return 0;
        }
        archiveJdbcTemplate.update("DELETE FROM ww_department WHERE corpid = ?", corpid);
        String sql = "INSERT INTO ww_department " +
                "(corpid, branch_id, dept_id, name, parent_id, sort_order, last_sync_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)";
        archiveJdbcTemplate.batchUpdate(sql, rows, rows.size(), (ps, r) -> {
            ps.setString(1, corpid.trim());
            ps.setString(2, branchId == null ? "" : branchId);
            ps.setString(3, r.deptId());
            ps.setString(4, r.name());
            ps.setString(5, r.parentId() == null ? "" : r.parentId());
            ps.setInt(6, r.sortOrder());
            ps.setTimestamp(7, Timestamp.valueOf(LocalDateTime.now()));
        });
        return rows.size();
    }

    /** 按企业全量替换成员，语义同 {@link #replaceDepartments}。 */
    public int replaceUsers(String corpid, String branchId, List<UserRow> rows) {
        if (corpid == null || corpid.isBlank() || rows == null || rows.isEmpty()) {
            return 0;
        }
        archiveJdbcTemplate.update("DELETE FROM ww_user WHERE corpid = ?", corpid);
        String sql = "INSERT INTO ww_user " +
                "(corpid, branch_id, userid, name, dept_ids, last_sync_at) " +
                "VALUES (?, ?, ?, ?, ?, ?)";
        archiveJdbcTemplate.batchUpdate(sql, rows, rows.size(), (ps, r) -> {
            ps.setString(1, corpid.trim());
            ps.setString(2, branchId == null ? "" : branchId);
            ps.setString(3, r.userid());
            ps.setString(4, r.name());
            ps.setString(5, r.deptIds() == null ? "" : r.deptIds());
            ps.setTimestamp(6, Timestamp.valueOf(LocalDateTime.now()));
        });
        return rows.size();
    }

    /**
     * 通讯录全量替换前调用：比对「上次 ww_user 里有的」与「本次通讯录拉到的」，
     * 本次不在的人视为离职，把 userid / 姓名 / 部门归档到 {@code ww_former_user}。
     * <p>同时做复职清理：本次通讯录里还在、但曾落在离职表的人，从离职表移除（以在职为准）。</p>
     * <p>写入用 {@code ON DUPLICATE KEY UPDATE} 保持幂等；首次发现离职时写入的 departed_at 不覆盖。</p>
     *
     * @param currentUserids 本次通讯录同步拉到的 userid 集合（在职）
     * @return 本次新归档/更新的离职人数
     */
    public int archiveDepartedUsers(String corpid, String branchId, Collection<String> currentUserids) {
        if (corpid == null || corpid.isBlank()) {
            return 0;
        }
        String cid = corpid.trim();
        Set<String> current = currentUserids == null ? Set.of()
                : currentUserids.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .collect(Collectors.toSet());
        try {
            // 1) 复职清理：本次在职的人若曾归档为离职，移出离职表
            //    （离职表规模远小于在职表，先查离职表在内存比对，避免 IN 列表过长）
            if (!current.isEmpty()) {
                List<String> formerIds = archiveJdbcTemplate.queryForList(
                        "SELECT userid FROM ww_former_user WHERE corpid = ?", String.class, cid);
                List<String> rehired = new ArrayList<>();
                for (String uid : formerIds) {
                    if (uid != null && current.contains(uid.trim())) {
                        rehired.add(uid.trim());
                    }
                }
                if (!rehired.isEmpty()) {
                    Map<String, Object> delParams = new HashMap<>();
                    delParams.put("corpid", cid);
                    delParams.put("userids", rehired);
                    new NamedParameterJdbcTemplate(archiveJdbcTemplate).update(
                            "DELETE FROM ww_former_user WHERE corpid = :corpid AND userid IN (:userids)", delParams);
                }
            }
            // 2) 差异归档：上次 ww_user 在、本次通讯录不在 = 离职
            List<Map<String, Object>> oldRows = archiveJdbcTemplate.queryForList(
                    "SELECT userid, name, dept_ids FROM ww_user WHERE corpid = ?", cid);
            List<Map<String, Object>> departed = new ArrayList<>();
            for (Map<String, Object> r : oldRows) {
                String uid = r.get("userid") == null ? "" : r.get("userid").toString().trim();
                if (!uid.isEmpty() && !current.contains(uid)) {
                    departed.add(r);
                }
            }
            if (departed.isEmpty()) {
                return 0;
            }
            String sql = "INSERT INTO ww_former_user " +
                    "(corpid, branch_id, userid, name, dept_ids, last_seen_at, departed_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?) " +
                    "ON DUPLICATE KEY UPDATE name = VALUES(name), dept_ids = VALUES(dept_ids), " +
                    "branch_id = VALUES(branch_id), last_seen_at = VALUES(last_seen_at)";
            Timestamp now = Timestamp.valueOf(LocalDateTime.now());
            archiveJdbcTemplate.batchUpdate(sql, departed, departed.size(), (ps, r) -> {
                ps.setString(1, cid);
                ps.setString(2, branchId == null ? "" : branchId);
                ps.setString(3, str(r.get("userid")));
                ps.setString(4, str(r.get("name")));
                ps.setString(5, str(r.get("dept_ids")));
                ps.setTimestamp(6, now);
                ps.setTimestamp(7, now);
            });
            log.info("[通讯录同步][{}] 离职归档：新增/更新 {} 人", cid, departed.size());
            return departed.size();
        } catch (Exception e) {
            // 归档失败不阻断同步主流程
            log.warn("[通讯录同步][{}] 离职归档失败：{}", cid, e.getMessage());
            return 0;
        }
    }

    /**
     * 按 userid 批量取离职人员（姓名 + 部门）。
     * <p>供团队播报「离职群主/未交接群」名单把 userid 补回真名；查不到的不出现在结果中。</p>
     */
    public Map<String, UserRow> loadFormerUsers(String corpid, Collection<String> userids) {
        Map<String, UserRow> out = new HashMap<>();
        if (corpid == null || corpid.isBlank() || userids == null || userids.isEmpty()) {
            return out;
        }
        Map<String, Object> params = new HashMap<>();
        params.put("corpid", corpid.trim());
        params.put("userids", userids.stream().filter(s -> s != null && !s.isBlank()).distinct().toList());
        List<UserRow> rows = new NamedParameterJdbcTemplate(archiveJdbcTemplate).query(
                "SELECT userid, name, dept_ids FROM ww_former_user WHERE corpid = :corpid AND userid IN (:userids)",
                params,
                (rs, i) -> new UserRow(rs.getString("userid"), rs.getString("name"), rs.getString("dept_ids")));
        for (UserRow r : rows) {
            out.put(r.userid(), r);
        }
        return out;
    }

    /** 读取某企业的完整部门树（每家仅十几到几十条，可整表读取）。 */
    public List<DeptRow> loadDepartments(String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return List.of();
        }
        return archiveJdbcTemplate.query(
                "SELECT dept_id, name, parent_id, sort_order FROM ww_department WHERE corpid = ?",
                (rs, i) -> new DeptRow(rs.getString("dept_id"), rs.getString("name"),
                        rs.getString("parent_id"), rs.getInt("sort_order")),
                corpid.trim());
    }

    /** 按 userid 批量取成员（姓名 + 部门 id 串）；查不到的 userid 不出现在结果中。 */
    public Map<String, UserRow> loadUsers(String corpid, Collection<String> userids) {
        Map<String, UserRow> out = new HashMap<>();
        if (corpid == null || corpid.isBlank() || userids == null || userids.isEmpty()) {
            return out;
        }
        Map<String, Object> params = new HashMap<>();
        params.put("corpid", corpid.trim());
        params.put("userids", userids.stream().filter(s -> s != null && !s.isBlank()).distinct().toList());
        List<UserRow> rows = new NamedParameterJdbcTemplate(archiveJdbcTemplate).query(
                "SELECT userid, name, dept_ids FROM ww_user WHERE corpid = :corpid AND userid IN (:userids)",
                params,
                (rs, i) -> new UserRow(rs.getString("userid"), rs.getString("name"), rs.getString("dept_ids")));
        for (UserRow r : rows) {
            out.put(r.userid(), r);
        }
        return out;
    }

    /** 取某企业全部通讯录成员（userid → 姓名/部门串），供团队播报一次性反查负责人部门与离职判定。 */
    public Map<String, UserRow> loadAllUsers(String corpid) {
        Map<String, UserRow> out = new HashMap<>();
        if (corpid == null || corpid.isBlank()) {
            return out;
        }
        List<UserRow> rows = archiveJdbcTemplate.query(
                "SELECT userid, name, dept_ids FROM ww_user WHERE corpid = ?",
                (rs, i) -> new UserRow(rs.getString("userid"), rs.getString("name"), rs.getString("dept_ids")),
                corpid.trim());
        for (UserRow r : rows) {
            out.put(r.userid(), r);
        }
        return out;
    }

    /**
     * 按 chat_id 批量取群主 userid（来自客户群监控表 customer_group）。
     * <p>监控表覆盖不到的群（群主不在自建应用可见范围）不会出现在结果中，前端该列留空。</p>
     */
    public Map<String, String> loadGroupOwners(String corpid, Collection<String> chatIds) {
        Map<String, String> out = new HashMap<>();
        if (corpid == null || corpid.isBlank() || chatIds == null || chatIds.isEmpty()) {
            return out;
        }
        Map<String, Object> params = new HashMap<>();
        params.put("corpid", corpid.trim());
        params.put("chatIds", chatIds.stream().filter(s -> s != null && !s.isBlank()).distinct().toList());
        List<Map<String, Object>> rows = new NamedParameterJdbcTemplate(archiveJdbcTemplate)
                .queryForList("SELECT chat_id, owner FROM customer_group " +
                        "WHERE corpid = :corpid AND chat_id IN (:chatIds)", params);
        for (Map<String, Object> r : rows) {
            Object cid = r.get("chat_id");
            Object owner = r.get("owner");
            if (cid != null && owner != null && !owner.toString().isBlank()) {
                out.put(cid.toString(), owner.toString());
            }
        }
        return out;
    }

    /**
     * 按 chat_id 批量取群名（来自客户群监控表 customer_group）。
     * 与 {@link #loadGroupOwners} 同表同条件，供会话详情页标题「群名优先」使用。
     * 监控表覆盖不到（群主不在可见范围）的群不会出现在结果中，前端回退显示群 ID。
     */
    public Map<String, String> loadGroupNames(String corpid, Collection<String> chatIds) {
        Map<String, String> out = new HashMap<>();
        if (corpid == null || corpid.isBlank() || chatIds == null || chatIds.isEmpty()) {
            return out;
        }
        Map<String, Object> params = new HashMap<>();
        params.put("corpid", corpid.trim());
        params.put("chatIds", chatIds.stream().filter(s -> s != null && !s.isBlank()).distinct().toList());
        List<Map<String, Object>> rows = new NamedParameterJdbcTemplate(archiveJdbcTemplate)
                .queryForList("SELECT chat_id, name FROM customer_group " +
                        "WHERE corpid = :corpid AND chat_id IN (:chatIds)", params);
        for (Map<String, Object> r : rows) {
            Object cid = r.get("chat_id");
            Object name = r.get("name");
            if (cid != null && name != null && !name.toString().isBlank()) {
                out.put(cid.toString(), name.toString());
            }
        }
        return out;
    }

    /**
     * 按 roomid 批量取会话存档报文自带的最新群名（chat_message.room_name）。
     * <p>存档按员工维度采集，与群详情接口权限无关，恰好覆盖 customer_group 拿不到的 60011 盲区群；
     * 同一群可能存过多个历史名，按 msg_time 倒序取最近一条。</p>
     */
    public Map<String, String> loadRoomNames(String corpid, Collection<String> roomIds) {
        Map<String, String> out = new HashMap<>();
        if (corpid == null || corpid.isBlank() || roomIds == null || roomIds.isEmpty()) {
            return out;
        }
        Map<String, Object> params = new HashMap<>();
        params.put("corpid", corpid.trim());
        params.put("roomIds", roomIds.stream().filter(s -> s != null && !s.isBlank()).distinct().toList());
        List<Map<String, Object>> rows = new NamedParameterJdbcTemplate(archiveJdbcTemplate)
                .queryForList("SELECT roomid, room_name FROM chat_message " +
                        "WHERE corpid = :corpid AND roomid IN (:roomIds) " +
                        "AND room_name IS NOT NULL AND room_name <> '' " +
                        "ORDER BY msg_time DESC", params);
        for (Map<String, Object> r : rows) {
            Object rid = r.get("roomid");
            Object name = r.get("room_name");
            if (rid != null && name != null && !name.toString().isBlank()) {
                out.putIfAbsent(rid.toString(), name.toString());
            }
        }
        return out;
    }

    /** 本地副本总行数（部门 + 成员），用于判断是否需要首次同步。 */
    public long countAll() {
        Long d = archiveJdbcTemplate.queryForObject("SELECT COUNT(*) FROM ww_department", Long.class);
        Long u = archiveJdbcTemplate.queryForObject("SELECT COUNT(*) FROM ww_user", Long.class);
        return (d != null ? d : 0L) + (u != null ? u : 0L);
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
