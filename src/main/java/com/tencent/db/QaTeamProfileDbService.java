package com.tencent.db;

import com.tencent.dto.QaTeamProfile;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 问答库团队销售档案数据访问（{@code qa_team_profile}）。
 *
 * <p>唯一键 {@code (corpid, dept_id)}：一个部门一份档案，重复保存即更新
 * （{@code ON DUPLICATE KEY UPDATE}），前端不用自己区分新增/修改。</p>
 *
 * <p>建表在本类完成（与 {@link RoomTeamDbService} 同风格），不依赖 {@link QaDbService}，
 * 避免动既有建表流程。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class QaTeamProfileDbService {

    private static final String COLUMNS =
            " id, corpid, dept_id, sales_name, sales_phone, sales_wechat, sales_note, service_phone, update_at";

    private final JdbcTemplate archiveJdbcTemplate;

    @EventListener(ApplicationReadyEvent.class)
    public void initTables() {
        try {
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS qa_team_profile (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " dept_id VARCHAR(32) NOT NULL," +
                            " sales_name VARCHAR(255) NOT NULL DEFAULT ''," +
                            " sales_phone VARCHAR(64) NOT NULL DEFAULT ''," +
                            " sales_wechat VARCHAR(128) NOT NULL DEFAULT ''," +
                            " sales_note VARCHAR(500) NOT NULL DEFAULT ''," +
                            " service_phone VARCHAR(64) NOT NULL DEFAULT ''," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_corpid_dept (corpid, dept_id)," +
                            " KEY idx_corpid (corpid)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问答库团队销售档案（按部门）'");
            log.info("[问答库] 数据表结构已就绪（qa_team_profile）");
        } catch (Exception e) {
            log.error("[问答库] 建表失败 qa_team_profile（请确认 archive-db 数据源可用）：{}", e.getMessage(), e);
        }
        // 存量表补列：MySQL 5.7/PolarDB 不支持 ADD COLUMN IF NOT EXISTS，
        // 改为先查 information_schema 判断列是否存在（不能靠 catch「重复列」：
        // Spring 的 BadSqlGrammarException.getMessage() 不含 nested cause，2026-11-30 每次启动都误报 ERROR）。
        try {
            Integer exists = archiveJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'qa_team_profile' " +
                            "AND COLUMN_NAME = 'service_phone'",
                    Integer.class);
            if (exists != null && exists > 0) {
                log.debug("[问答库] service_phone 列已存在，跳过补列");
            } else {
                archiveJdbcTemplate.execute(
                        "ALTER TABLE qa_team_profile ADD COLUMN service_phone VARCHAR(64) NOT NULL DEFAULT '' " +
                                "AFTER sales_note");
                log.info("[问答库] qa_team_profile 已补列 service_phone");
            }
        } catch (Exception e) {
            log.warn("[问答库] 补列 service_phone 未执行（不影响主流程）：{}", e.getMessage());
        }
    }

    /** 按企业取全部团队档案；部门路径由服务层补。 */
    public List<QaTeamProfile> findAll(String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return List.of();
        }
        return archiveJdbcTemplate.query(
                "SELECT" + COLUMNS + " FROM qa_team_profile WHERE corpid = ? ORDER BY dept_id",
                (rs, i) -> mapRow(rs),
                corpid.trim());
    }

    /** 新增或覆盖同一部门的档案。 */
    public void upsert(QaTeamProfile p) {
        archiveJdbcTemplate.update(
                "INSERT INTO qa_team_profile" +
                        " (corpid, dept_id, sales_name, sales_phone, sales_wechat, sales_note, service_phone)" +
                        " VALUES (?,?,?,?,?,?,?)" +
                        " ON DUPLICATE KEY UPDATE" +
                        " sales_name=VALUES(sales_name)," +
                        " sales_phone=VALUES(sales_phone)," +
                        " sales_wechat=VALUES(sales_wechat)," +
                        " sales_note=VALUES(sales_note)," +
                        " service_phone=VALUES(service_phone)",
                p.getCorpid().trim(),
                p.getDeptId().trim(),
                nvl(p.getSalesName()),
                nvl(p.getSalesPhone()),
                nvl(p.getSalesWechat()),
                nvl(p.getSalesNote()),
                nvl(p.getServicePhone()));
    }

    /** 按主键删除；返回受影响行数（0 表示已被删除）。 */
    public int deleteById(long id) {
        return archiveJdbcTemplate.update("DELETE FROM qa_team_profile WHERE id = ?", id);
    }

    /** 取单条（保存后回显用）。 */
    public QaTeamProfile findById(long id) {
        List<QaTeamProfile> list = archiveJdbcTemplate.query(
                "SELECT" + COLUMNS + " FROM qa_team_profile WHERE id = ?",
                (rs, i) -> mapRow(rs),
                id);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 按 (企业, 部门) 取单条；新增后拿自增主键用。 */
    public QaTeamProfile findByDept(String corpid, String deptId) {
        List<QaTeamProfile> list = archiveJdbcTemplate.query(
                "SELECT" + COLUMNS + " FROM qa_team_profile WHERE corpid = ? AND dept_id = ?",
                (rs, i) -> mapRow(rs),
                corpid.trim(), deptId.trim());
        return list.isEmpty() ? null : list.get(0);
    }

    private static QaTeamProfile mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        QaTeamProfile p = new QaTeamProfile();
        p.setId(rs.getLong("id"));
        p.setCorpid(rs.getString("corpid"));
        p.setDeptId(rs.getString("dept_id"));
        p.setSalesName(rs.getString("sales_name"));
        p.setSalesPhone(rs.getString("sales_phone"));
        p.setSalesWechat(rs.getString("sales_wechat"));
        p.setSalesNote(rs.getString("sales_note"));
        p.setServicePhone(rs.getString("service_phone"));
        java.sql.Timestamp ts = rs.getTimestamp("update_at");
        p.setUpdateAt(ts == null ? null : ts.toLocalDateTime().toString().replace('T', ' '));
        return p;
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
