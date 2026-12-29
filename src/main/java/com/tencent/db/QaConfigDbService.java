package com.tencent.db;

import com.tencent.dto.QaConfigView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 问答库分公司配置数据访问（开关 + 兜底话术 + 同群频控）。
 *
 * <p>建表在 {@link QaDbService#initTables()} 统一完成。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class QaConfigDbService {

    private final JdbcTemplate archiveJdbcTemplate;

    public QaConfigView find(String branchId, String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return null;
        }
        List<QaConfigView> list = archiveJdbcTemplate.query(
                "SELECT * FROM qa_config WHERE branch_id=? AND corpid=?",
                (rs, rowNum) -> {
                    QaConfigView v = new QaConfigView();
                    v.setBranchId(rs.getString("branch_id"));
                    v.setCorpid(rs.getString("corpid"));
                    v.setAutoReplyEnabled(rs.getInt("auto_reply_enabled") == 1);
                    v.setTriggerTimeout(rs.getInt("trigger_timeout") == 1);
                    v.setTriggerMention(rs.getInt("trigger_mention") == 1);
                    v.setFallbackContent(rs.getString("fallback_content"));
                    v.setFallbackMinHours(rs.getInt("fallback_min_hours"));
                    return v;
                },
                branchId == null ? "" : branchId, corpid.trim());
        return list.isEmpty() ? null : list.get(0);
    }

    public void upsert(QaConfigView v) {
        archiveJdbcTemplate.update(
                "INSERT INTO qa_config (branch_id, corpid, auto_reply_enabled, trigger_timeout," +
                        " trigger_mention, fallback_content, fallback_min_hours, update_at)" +
                        " VALUES (?,?,?,?,?,?,?,NOW())" +
                        " ON DUPLICATE KEY UPDATE" +
                        " auto_reply_enabled=VALUES(auto_reply_enabled)," +
                        " trigger_timeout=VALUES(trigger_timeout)," +
                        " trigger_mention=VALUES(trigger_mention)," +
                        " fallback_content=VALUES(fallback_content)," +
                        " fallback_min_hours=VALUES(fallback_min_hours)," +
                        " update_at=NOW()",
                v.getBranchId(),
                v.getCorpid(),
                Boolean.TRUE.equals(v.getAutoReplyEnabled()) ? 1 : 0,
                Boolean.TRUE.equals(v.getTriggerTimeout()) ? 1 : 0,
                Boolean.TRUE.equals(v.getTriggerMention()) ? 1 : 0,
                v.getFallbackContent() == null ? "" : v.getFallbackContent(),
                v.getFallbackMinHours() == null ? 24 : v.getFallbackMinHours());
    }
}
