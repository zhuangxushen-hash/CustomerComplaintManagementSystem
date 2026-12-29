package com.tencent.db;

import com.tencent.dto.QaEntryView;
import com.tencent.service.qa.CompiledRule;
import com.tencent.service.qa.QaQuestionRuleExpander;
import com.tencent.service.qa.QaScope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 问答库数据访问：建表、条目与关键词的增删改查、路由规则加载。
 *
 * <p>仅在 {@code archiveJdbcTemplate} 存在（即 {@code wework.finance.archive-db.enabled=true}）时装配。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class QaDbService {

    private final JdbcTemplate archiveJdbcTemplate;

    private static LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private final RowMapper<QaEntryView> ENTRY_ROW_MAPPER = (ResultSet rs, int rowNum) -> {
        QaEntryView v = new QaEntryView();
        v.setId(rs.getLong("id"));
        v.setBranchId(rs.getString("branch_id"));
        v.setCorpid(rs.getString("corpid"));
        v.setScope(rs.getString("scope"));
        v.setCategory(rs.getString("category"));
        v.setQuestion(rs.getString("question"));
        v.setAnswer(rs.getString("answer"));
        v.setPriority(rs.getInt("priority"));
        v.setEnabled(rs.getInt("enabled") == 1);
        v.setHitCount(rs.getLong("hit_count"));
        v.setLastHitAt(toLocal(rs.getTimestamp("last_hit_at")));
        v.setCreateAt(toLocal(rs.getTimestamp("create_at")));
        v.setUpdateAt(toLocal(rs.getTimestamp("update_at")));
        return v;
    };

    // ------------------------------------------------------------------
    // 建表
    // ------------------------------------------------------------------

    @EventListener(ApplicationReadyEvent.class)
    public void initTables() {
        try {
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS qa_entry (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " corpid VARCHAR(64) NOT NULL DEFAULT ''," +
                            " scope VARCHAR(16) NOT NULL DEFAULT 'CORPID'," +
                            " category VARCHAR(64) NOT NULL DEFAULT ''," +
                            " question VARCHAR(255) NOT NULL," +
                            " answer TEXT NOT NULL," +
                            " priority INT NOT NULL DEFAULT 100," +
                            " enabled TINYINT NOT NULL DEFAULT 1," +
                            " hit_count BIGINT NOT NULL DEFAULT 0," +
                            " last_hit_at DATETIME DEFAULT NULL," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " KEY idx_scope (scope, branch_id, corpid, enabled)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问答库-L1 条目'");

            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS qa_entry_keyword (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " entry_id BIGINT UNSIGNED NOT NULL," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " keyword VARCHAR(128) NOT NULL," +
                            " match_type VARCHAR(16) NOT NULL DEFAULT 'CONTAINS'," +
                            " exclude_keywords VARCHAR(255) NOT NULL DEFAULT ''," +
                            " PRIMARY KEY (id)," +
                            " KEY idx_entry (entry_id)," +
                            " KEY idx_branch (branch_id)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问答库-L1 关键词'");

            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS qa_route_log (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " corpid VARCHAR(64) NOT NULL DEFAULT ''," +
                            " room_id VARCHAR(128) NOT NULL DEFAULT ''," +
                            " source_msg_id VARCHAR(128) NOT NULL DEFAULT ''," +
                            " question TEXT NOT NULL," +
                            " trigger_type VARCHAR(16) NOT NULL DEFAULT 'TIMEOUT'," +
                            " layer VARCHAR(8) NOT NULL DEFAULT 'L3'," +
                            " entry_id BIGINT UNSIGNED DEFAULT NULL," +
                            " entry_scope VARCHAR(16) NOT NULL DEFAULT ''," +
                            " matched_keyword VARCHAR(128) NOT NULL DEFAULT ''," +
                            " answer TEXT," +
                            " degraded_reason VARCHAR(128) NOT NULL DEFAULT ''," +
                            " latency_ms INT NOT NULL DEFAULT 0," +
                            " outbox_task_id VARCHAR(64) NOT NULL DEFAULT ''," +
                            " executor_userid VARCHAR(64) NOT NULL DEFAULT ''," +
                            " feedback VARCHAR(16) NOT NULL DEFAULT ''," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_msg (corpid, source_msg_id, trigger_type)," +
                            " KEY idx_branch_time (branch_id, create_at)," +
                            " KEY idx_layer (layer)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问答库-路由日志'");

            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS qa_config (" +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " corpid VARCHAR(64) NOT NULL DEFAULT ''," +
                            " auto_reply_enabled TINYINT NOT NULL DEFAULT 0," +
                            " trigger_timeout TINYINT NOT NULL DEFAULT 1," +
                            " trigger_mention TINYINT NOT NULL DEFAULT 0," +
                            " fallback_content VARCHAR(512) NOT NULL DEFAULT ''," +
                            " fallback_min_hours INT NOT NULL DEFAULT 24," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (branch_id, corpid)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问答库-分公司配置'");

            // 兼容已存在的旧表：CREATE TABLE IF NOT EXISTS 不会给旧表补列
            ensureColumn("qa_route_log", "executor_userid",
                    "ALTER TABLE qa_route_log ADD COLUMN executor_userid VARCHAR(64) NOT NULL DEFAULT '' AFTER outbox_task_id");

            log.info("[问答库] 数据表检查完成");
        } catch (Exception e) {
            log.error("[问答库] 建表失败，问答库功能不可用", e);
        }
    }

    /** 幂等补列：列已存在则跳过。 */
    private void ensureColumn(String table, String column, String ddl) {
        try {
            Integer n = archiveJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS" +
                            " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                    Integer.class, table, column);
            if (n != null && n > 0) {
                return;
            }
            archiveJdbcTemplate.execute(ddl);
            log.info("[问答库] 已为 {}.{} 补列", table, column);
        } catch (Exception e) {
            log.warn("[问答库] 补列失败 {}.{}: {}", table, column, e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 条目
    // ------------------------------------------------------------------

    public long insertEntry(QaEntryView v) {
        archiveJdbcTemplate.update(
                "INSERT INTO qa_entry (branch_id, corpid, scope, category, question, answer," +
                        " priority, enabled, hit_count, create_at, update_at)" +
                        " VALUES (?,?,?,?,?,?,?,?,0,NOW(),NOW())",
                v.getBranchId(), v.getCorpid(), v.getScope(), v.getCategory(),
                v.getQuestion(), v.getAnswer(), v.getPriority(), Boolean.TRUE.equals(v.getEnabled()) ? 1 : 0);
        Long id = archiveJdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return id == null ? 0L : id;
    }

    public void updateEntry(QaEntryView v) {
        archiveJdbcTemplate.update(
                "UPDATE qa_entry SET corpid=?, scope=?, category=?, question=?, answer=?," +
                        " priority=?, enabled=?, update_at=NOW() WHERE id=?",
                v.getCorpid(), v.getScope(), v.getCategory(), v.getQuestion(), v.getAnswer(),
                v.getPriority(), Boolean.TRUE.equals(v.getEnabled()) ? 1 : 0, v.getId());
    }

    public void deleteEntry(long id) {
        archiveJdbcTemplate.update("DELETE FROM qa_entry_keyword WHERE entry_id=?", id);
        archiveJdbcTemplate.update("DELETE FROM qa_entry WHERE id=?", id);
    }

    public void updateEnabled(long id, boolean enabled) {
        archiveJdbcTemplate.update("UPDATE qa_entry SET enabled=?, update_at=NOW() WHERE id=?",
                enabled ? 1 : 0, id);
    }

    public void increaseHitCount(long id) {
        archiveJdbcTemplate.update("UPDATE qa_entry SET hit_count=hit_count+1, last_hit_at=NOW() WHERE id=?", id);
    }

    public QaEntryView findEntry(long id) {
        List<QaEntryView> list = archiveJdbcTemplate.query(
                "SELECT * FROM qa_entry WHERE id=?", ENTRY_ROW_MAPPER, id);
        if (list.isEmpty()) {
            return null;
        }
        QaEntryView v = list.get(0);
        v.setKeywords(listKeywords(id));
        return v;
    }

    public List<QaEntryView> queryEntries(String branchId, String corpid, String scope, String keyword,
            int offset, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM qa_entry");
        List<Object> args = new ArrayList<>();
        appendWhere(sql, args, branchId, corpid, scope, keyword);
        sql.append(" ORDER BY update_at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        List<QaEntryView> list = archiveJdbcTemplate.query(sql.toString(), ENTRY_ROW_MAPPER, args.toArray());
        attachKeywords(list);
        return list;
    }

    public long countEntries(String branchId, String corpid, String scope, String keyword) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM qa_entry");
        List<Object> args = new ArrayList<>();
        appendWhere(sql, args, branchId, corpid, scope, keyword);
        Long total = archiveJdbcTemplate.queryForObject(sql.toString(), Long.class, args.toArray());
        return total == null ? 0L : total;
    }

    private void appendWhere(StringBuilder sql, List<Object> args, String branchId, String corpid,
            String scope, String keyword) {
        List<String> conditions = new ArrayList<>();
        if (StringUtils.hasText(branchId)) {
            conditions.add("branch_id = ?");
            args.add(branchId.trim());
        }
        if (StringUtils.hasText(corpid)) {
            conditions.add("corpid = ?");
            args.add(corpid.trim());
        }
        if (StringUtils.hasText(scope)) {
            conditions.add("scope = ?");
            args.add(scope.trim());
        }
        if (StringUtils.hasText(keyword)) {
            conditions.add("(question LIKE ? OR category LIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
        }
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
    }

    // ------------------------------------------------------------------
    // 关键词
    // ------------------------------------------------------------------

    public List<QaEntryView.Keyword> listKeywords(long entryId) {
        return archiveJdbcTemplate.query(
                "SELECT id, keyword, match_type, exclude_keywords FROM qa_entry_keyword WHERE entry_id=? ORDER BY id",
                (rs, rowNum) -> {
                    QaEntryView.Keyword k = new QaEntryView.Keyword();
                    k.setId(rs.getLong("id"));
                    k.setKeyword(rs.getString("keyword"));
                    k.setMatchType(rs.getString("match_type"));
                    k.setExcludeKeywords(rs.getString("exclude_keywords"));
                    return k;
                }, entryId);
    }

    private void attachKeywords(List<QaEntryView> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        for (QaEntryView e : entries) {
            e.setKeywords(listKeywords(e.getId()));
        }
    }

    /** 全量替换条目的关键词：先删后插，避免维护 diff。 */
    public void replaceKeywords(long entryId, String branchId, List<QaEntryView.Keyword> keywords) {
        archiveJdbcTemplate.update("DELETE FROM qa_entry_keyword WHERE entry_id=?", entryId);
        if (keywords == null || keywords.isEmpty()) {
            return;
        }
        List<Object[]> batch = new ArrayList<>();
        for (QaEntryView.Keyword k : keywords) {
            if (!StringUtils.hasText(k.getKeyword())) {
                continue;
            }
            batch.add(new Object[] {
                    entryId, branchId,
                    k.getKeyword().trim(),
                    StringUtils.hasText(k.getMatchType()) ? k.getMatchType().trim() : "CONTAINS",
                    k.getExcludeKeywords() == null ? "" : k.getExcludeKeywords().trim()
            });
        }
        if (batch.isEmpty()) {
            return;
        }
        archiveJdbcTemplate.batchUpdate(
                "INSERT INTO qa_entry_keyword (entry_id, branch_id, keyword, match_type, exclude_keywords)" +
                        " VALUES (?,?,?,?,?)",
                batch);
    }

    // ------------------------------------------------------------------
    // 路由规则加载
    // ------------------------------------------------------------------

    /**
     * 加载某「租户 + 分公司」可见的全部可用规则（分公司级 + 租户级 + 全局级），并已按匹配优先级排序。
     */
    public List<CompiledRule> loadRules(String branchId, String corpid) {
        String safeBranch = branchId == null ? "" : branchId;
        String safeCorpid = corpid == null ? "" : corpid;
        List<CompiledRule> rules = archiveJdbcTemplate.query(
                "SELECT e.id AS entry_id, e.question, e.answer, e.priority, e.scope, e.update_at," +
                        " k.keyword, k.match_type, k.exclude_keywords" +
                        " FROM qa_entry e JOIN qa_entry_keyword k ON k.entry_id = e.id" +
                        " WHERE e.enabled = 1 AND (" +
                        "   (e.scope = 'CORPID' AND e.corpid = ?)" +
                        "   OR (e.scope = 'BRANCH' AND e.branch_id = ?)" +
                        "   OR (e.scope = 'GLOBAL')" +
                        " )",
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("update_at");
                    return CompiledRule.create(
                            rs.getLong("entry_id"),
                            rs.getString("question"),
                            rs.getString("answer"),
                            rs.getInt("priority"),
                            QaScope.from(rs.getString("scope"), QaScope.CORPID),
                            rs.getString("keyword"),
                            rs.getString("match_type"),
                            rs.getString("exclude_keywords"),
                            ts == null ? 0L : ts.getTime());
                },
                safeCorpid, safeBranch);

        // 标准问法也参与匹配：运营漏填关键词时，至少「照着问法问」能命中
        List<QaQuestionRuleExpander.EntryMeta> entries = archiveJdbcTemplate.query(
                "SELECT e.id, e.question, e.answer, e.priority, e.scope, e.update_at" +
                        " FROM qa_entry e WHERE e.enabled = 1 AND (" +
                        "   (e.scope = 'CORPID' AND e.corpid = ?)" +
                        "   OR (e.scope = 'BRANCH' AND e.branch_id = ?)" +
                        "   OR (e.scope = 'GLOBAL')" +
                        " )",
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp("update_at");
                    return new QaQuestionRuleExpander.EntryMeta(
                            rs.getLong("id"),
                            rs.getString("question"),
                            rs.getString("answer"),
                            rs.getInt("priority"),
                            QaScope.from(rs.getString("scope"), QaScope.CORPID),
                            ts == null ? 0L : ts.getTime());
                },
                safeCorpid, safeBranch);

        return QaQuestionRuleExpander.expand(
                rules == null ? Collections.emptyList() : rules, entries);
    }
}
