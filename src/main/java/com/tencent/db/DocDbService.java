package com.tencent.db;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文书助手数据访问：案件、文书稿、审批记录。
 *
 * <p><b>P0 表结构说明</b>：事实卡暂以 JSON 存在 {@code doc_case.brief_json}，
 * 不再单开 {@code doc_brief} 表；待 P1 需要按字段溯源（每个字段记业务员原话）时再拆。</p>
 *
 * <p>仅在 {@code archiveJdbcTemplate} 存在时装配（与客户群监控一致）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class DocDbService {

    private final JdbcTemplate archiveJdbcTemplate;

    /** 案件状态。 */
    public static final String ST_DRAFT = "DRAFT";           // 采集中
    public static final String ST_PENDING = "PENDING";       // 待律师审核
    public static final String ST_APPROVED = "APPROVED";     // 已通过（可下载）
    public static final String ST_REJECTED = "REJECTED";     // 已退回
    public static final String ST_DELIVERED = "DELIVERED";   // 已下载

    /** 审批动作（两端共用的时间线数据源）。 */
    public static final String ACT_SUBMITTED = "SUBMITTED";
    public static final String ACT_AI_DRAFTED = "AI_DRAFTED";
    public static final String ACT_LAWYER_EDITED = "LAWYER_EDITED";
    public static final String ACT_APPROVED = "APPROVED";
    public static final String ACT_REJECTED = "REJECTED";
    public static final String ACT_RESUBMITTED = "RESUBMITTED";
    public static final String ACT_PDF_GENERATED = "PDF_GENERATED";
    public static final String ACT_DOWNLOADED = "DOWNLOADED";

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @EventListener(ApplicationReadyEvent.class)
    public void initTables() {
        try {
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS doc_case (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " case_no VARCHAR(32) NOT NULL," +
                            " corpid VARCHAR(64) NOT NULL," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " doc_type VARCHAR(32) NOT NULL DEFAULT ''," +
                            " client_name VARCHAR(128) NOT NULL DEFAULT ''," +
                            " external_userid VARCHAR(64) DEFAULT NULL," +
                            " initiator_userid VARCHAR(64) NOT NULL DEFAULT ''," +
                            " chat_id VARCHAR(64) DEFAULT NULL," +
                            " brief_json MEDIUMTEXT," +
                            " status VARCHAR(24) NOT NULL DEFAULT 'DRAFT'," +
                            " reject_reason VARCHAR(512) DEFAULT NULL," +
                            " reviewed_by VARCHAR(64) DEFAULT NULL," +
                            " reviewed_at DATETIME DEFAULT NULL," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_case_no (case_no)," +
                            " KEY idx_corpid_status (corpid, status)," +
                            " KEY idx_initiator (corpid, initiator_userid)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS doc_draft (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " case_id BIGINT UNSIGNED NOT NULL," +
                            " version INT NOT NULL DEFAULT 1," +
                            " content MEDIUMTEXT," +
                            " status VARCHAR(16) NOT NULL DEFAULT 'DRAFT'," +
                            " pdf_path VARCHAR(512) DEFAULT NULL," +
                            " operator VARCHAR(64) DEFAULT NULL," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " KEY idx_case (case_id, version)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS doc_draft_event (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " case_id BIGINT UNSIGNED NOT NULL," +
                            " draft_id BIGINT UNSIGNED DEFAULT NULL," +
                            " action VARCHAR(24) NOT NULL," +
                            " operator VARCHAR(64) DEFAULT NULL," +
                            " detail VARCHAR(512) DEFAULT NULL," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " KEY idx_case_time (case_id, create_at)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            log.info("[文书] 数据表结构已就绪（doc_case / doc_draft / doc_draft_event）");
            // 文号字段：老库通过 ALTER 补列，已存在会抛异常，忽略即可
            ensureColumn("ALTER TABLE doc_case ADD COLUMN doc_serial INT DEFAULT NULL");
            ensureColumn("ALTER TABLE doc_case ADD COLUMN doc_serial_no VARCHAR(64) DEFAULT NULL");
            ensureColumn("ALTER TABLE doc_case ADD COLUMN doc_serial_year INT DEFAULT NULL");
        } catch (Exception e) {
            log.error("[文书] 建表失败（请确认 archive-db 数据源可用）：{}", e.getMessage(), e);
        }
    }

    private void ensureColumn(String ddl) {
        try {
            archiveJdbcTemplate.execute(ddl);
            log.info("[文书] 已补列：{}", ddl);
        } catch (Exception ignore) {
            // 列已存在，正常跳过
        }
    }

    /**
     * 取该分公司当年下一个文号序号（001 起，跨年重置）。
     *
     * <p>P0 业务量低，先查后写足够；将来并发写文号需加唯一键 + 重试。</p>
     */
    public int nextSerial(String branchId, int year) {
        Integer max = archiveJdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(doc_serial), 0) FROM doc_case WHERE branch_id = ? AND doc_serial_year = ?",
                Integer.class, nz(branchId), year);
        return (max == null ? 0 : max) + 1;
    }

    /** 回写文号。 */
    public void updateSerial(long caseId, int serial, String serialNo, int year) {
        archiveJdbcTemplate.update(
                "UPDATE doc_case SET doc_serial = ?, doc_serial_no = ?, doc_serial_year = ? WHERE id = ?",
                serial, serialNo, year, caseId);
    }

    // ---------- 案件 ----------

    /** 建案，返回 id 与案件号。 */
    public Map<String, Object> createCase(String corpid, String branchId, String docType, String clientName,
                                          String externalUserid, String initiatorUserid, String chatId, String briefJson) {
        String caseNo = nextCaseNo(corpid);
        KeyHolder kh = new GeneratedKeyHolder();
        archiveJdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO doc_case (case_no, corpid, branch_id, doc_type, client_name, external_userid," +
                            " initiator_userid, chat_id, brief_json, status) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, caseNo);
            ps.setString(2, corpid);
            ps.setString(3, nz(branchId));
            ps.setString(4, nz(docType));
            ps.setString(5, nz(clientName));
            ps.setString(6, externalUserid);
            ps.setString(7, nz(initiatorUserid));
            ps.setString(8, chatId);
            ps.setString(9, briefJson);
            ps.setString(10, ST_DRAFT);
            return ps;
        }, kh);
        Number key = kh.getKey();
        long id = key == null ? 0L : key.longValue();
        addEvent(id, null, ACT_SUBMITTED, initiatorUserid, "建案 " + caseNo);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("caseNo", caseNo);
        out.put("status", ST_DRAFT);
        return out;
    }

    /** 当天该企业第 N 个案件：AL + yyyyMMdd + '-' + 3 位序号。 */
    private String nextCaseNo(String corpid) {
        String day = LocalDate.now().format(DAY);
        String prefix = "AL" + day + "-";
        Integer cnt = archiveJdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM doc_case WHERE corpid = ? AND case_no LIKE ?",
                Integer.class, corpid, prefix + "%");
        int seq = (cnt == null ? 0 : cnt) + 1;
        return prefix + String.format("%03d", seq);
    }

    public void updateBrief(long caseId, String briefJson) {
        archiveJdbcTemplate.update("UPDATE doc_case SET brief_json = ? WHERE id = ?", briefJson, caseId);
    }

    /** 提交审核：DRAFT → PENDING。 */
    public boolean submit(long caseId, String operator) {
        int n = archiveJdbcTemplate.update(
                "UPDATE doc_case SET status = ? WHERE id = ? AND status = ?", ST_PENDING, caseId, ST_DRAFT);
        if (n > 0) {
            addEvent(caseId, null, ACT_SUBMITTED, operator, "提交审核");
            return true;
        }
        return false;
    }

    public Map<String, Object> getCase(long caseId) {
        List<Map<String, Object>> list = archiveJdbcTemplate.query(
                "SELECT * FROM doc_case WHERE id = ?", (rs, i) -> caseRow(rs), caseId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 业务员进展列表（按 corpid + 发起人过滤，最新在前）。 */
    public List<Map<String, Object>> listForSales(String corpid, String initiatorUserid, int limit) {
        return archiveJdbcTemplate.query(
                "SELECT * FROM doc_case WHERE corpid = ? AND initiator_userid = ?" +
                        " ORDER BY id DESC LIMIT ?", (rs, i) -> caseRow(rs), corpid, initiatorUserid, limit);
    }

    /** 律师待办/全部列表（按 corpid + 状态过滤；status 为空则全部）。 */
    public List<Map<String, Object>> listForLawyer(String corpid, String status, int limit) {
        if (status == null || status.isBlank()) {
            return archiveJdbcTemplate.query(
                    "SELECT * FROM doc_case WHERE corpid = ? ORDER BY id DESC LIMIT ?",
                    (rs, i) -> caseRow(rs), corpid, limit);
        }
        return archiveJdbcTemplate.query(
                "SELECT * FROM doc_case WHERE corpid = ? AND status = ? ORDER BY id DESC LIMIT ?",
                (rs, i) -> caseRow(rs), corpid, status, limit);
    }

    private Map<String, Object> caseRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("caseNo", rs.getString("case_no"));
        m.put("corpid", rs.getString("corpid"));
        m.put("branchId", rs.getString("branch_id"));
        m.put("docType", rs.getString("doc_type"));
        m.put("clientName", rs.getString("client_name"));
        m.put("externalUserid", rs.getString("external_userid"));
        m.put("initiatorUserid", rs.getString("initiator_userid"));
        m.put("chatId", rs.getString("chat_id"));
        m.put("briefJson", rs.getString("brief_json"));
        m.put("status", rs.getString("status"));
        m.put("rejectReason", rs.getString("reject_reason"));
        m.put("reviewedBy", rs.getString("reviewed_by"));
        m.put("reviewedAt", fmt(rs.getTimestamp("reviewed_at")));
        m.put("createAt", fmt(rs.getTimestamp("create_at")));
        m.put("updateAt", fmt(rs.getTimestamp("update_at")));
        return m;
    }

    // ---------- 文书写稿 ----------

    /** 保存一版新稿（律师改稿），返回新版本号。 */
    public int saveDraft(long caseId, String content, String operator, String action) {
        Integer maxV = archiveJdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(version), 0) FROM doc_draft WHERE case_id = ?", Integer.class, caseId);
        int v = (maxV == null ? 0 : maxV) + 1;
        KeyHolder kh = new GeneratedKeyHolder();
        archiveJdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO doc_draft (case_id, version, content, status, operator) VALUES (?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, caseId);
            ps.setInt(2, v);
            ps.setString(3, content);
            ps.setString(4, ST_DRAFT);
            ps.setString(5, operator);
            return ps;
        }, kh);
        Number id = kh.getKey();
        addEvent(caseId, id == null ? null : id.longValue(),
                action == null ? ACT_LAWYER_EDITED : action, operator, "保存第 " + v + " 版");
        return v;
    }

    public Map<String, Object> latestDraft(long caseId) {
        List<Map<String, Object>> list = archiveJdbcTemplate.query(
                "SELECT * FROM doc_draft WHERE case_id = ? ORDER BY version DESC LIMIT 1",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("version", rs.getInt("version"));
                    m.put("content", rs.getString("content"));
                    m.put("status", rs.getString("status"));
                    m.put("pdfPath", rs.getString("pdf_path"));
                    m.put("operator", rs.getString("operator"));
                    m.put("createAt", fmt(rs.getTimestamp("create_at")));
                    return m;
                }, caseId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<Map<String, Object>> listDrafts(long caseId) {
        return archiveJdbcTemplate.query(
                "SELECT id, version, status, operator, create_at FROM doc_draft WHERE case_id = ? ORDER BY version",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("version", rs.getInt("version"));
                    m.put("status", rs.getString("status"));
                    m.put("operator", rs.getString("operator"));
                    m.put("createAt", fmt(rs.getTimestamp("create_at")));
                    return m;
                }, caseId);
    }

    // ---------- 审批 ----------

    /** 通过：写入 PDF 路径 + 状态置 APPROVED。 */
    public void approve(long caseId, long draftId, String pdfPath, String operator) {
        archiveJdbcTemplate.update(
                "UPDATE doc_draft SET status = 'APPROVED', pdf_path = ? WHERE id = ?", pdfPath, draftId);
        archiveJdbcTemplate.update(
                "UPDATE doc_case SET status = ?, reviewed_by = ?, reviewed_at = ?, reject_reason = NULL WHERE id = ?",
                ST_APPROVED, operator, Timestamp.valueOf(LocalDateTime.now()), caseId);
        addEvent(caseId, draftId, ACT_APPROVED, operator, "审核通过");
        addEvent(caseId, draftId, ACT_PDF_GENERATED, operator, "生成 PDF");
    }

    /** 退回：状态置 REJECTED 并记录原因。 */
    public void reject(long caseId, String operator, String reason) {
        archiveJdbcTemplate.update(
                "UPDATE doc_case SET status = ?, reject_reason = ?, reviewed_by = ?, reviewed_at = ? WHERE id = ?",
                ST_REJECTED, reason, operator, Timestamp.valueOf(LocalDateTime.now()), caseId);
        addEvent(caseId, null, ACT_REJECTED, operator, reason);
    }

    /** 业务员重新提交（退回后回到 PENDING）。 */
    public boolean resubmit(long caseId, String operator) {
        int n = archiveJdbcTemplate.update(
                "UPDATE doc_case SET status = ?, reject_reason = NULL WHERE id = ? AND status = ?",
                ST_PENDING, caseId, ST_REJECTED);
        if (n > 0) {
            addEvent(caseId, null, ACT_SUBMITTED, operator, "退回后重新提交");
            return true;
        }
        return false;
    }

    /** 记录下载动作。 */
    public void markDownloaded(long caseId, String operator) {
        addEvent(caseId, null, ACT_DOWNLOADED, operator, "业务员下载 PDF");
    }

    /** 审批记录时间线。 */
    public List<Map<String, Object>> listEvents(long caseId) {
        return archiveJdbcTemplate.query(
                "SELECT * FROM doc_draft_event WHERE case_id = ? ORDER BY id", (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("action", rs.getString("action"));
                    m.put("operator", rs.getString("operator"));
                    m.put("detail", rs.getString("detail"));
                    m.put("createAt", fmt(rs.getTimestamp("create_at")));
                    return m;
                }, caseId);
    }

    private void addEvent(Long caseId, Long draftId, String action, String operator, String detail) {
        if (caseId == null) {
            return;
        }
        archiveJdbcTemplate.update(
                "INSERT INTO doc_draft_event (case_id, draft_id, action, operator, detail) VALUES (?,?,?,?,?)",
                caseId, draftId, action, operator, detail);
    }

    private static String fmt(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime().format(TS);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
