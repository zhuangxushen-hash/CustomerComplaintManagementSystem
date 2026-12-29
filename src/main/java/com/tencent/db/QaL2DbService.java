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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L2 影子（L2-K）数据访问：知识切片与影子运行记录。
 *
 * <p>两张表都独立于现有 qa_* 四张表：影子实验随时可能整体关掉或推翻，
 * 拆开可以做到"删两张表就干净"，不污染主链路。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class QaL2DbService {

    private final JdbcTemplate archiveJdbcTemplate;

    public record ChunkRow(long id, String question, String answer, String category, String caseType) {
    }

    /** 已有向量的切片（双轨的向量召回只用这批）。 */
    public record VectorChunk(long id, String question, String answer, List<Double> vector) {
    }

    /** 取已向量化且启用的切片。embedding 列损坏时跳过该条，不影响其它。 */
    public List<VectorChunk> loadVectorChunks(String branchId, String corpid) {
        try {
            return archiveJdbcTemplate.query(
                    "SELECT id, question, answer, embedding FROM qa_l2_chunk" +
                            " WHERE enabled = 1 AND embedding IS NOT NULL AND embedding <> ''" +
                            " AND (corpid = ? OR (corpid = '' AND (branch_id = ? OR branch_id = '')))",
                    (rs, i) -> {
                        List<Double> vec;
                        try {
                            com.fasterxml.jackson.databind.JsonNode n = new com.fasterxml.jackson.databind.ObjectMapper()
                                    .readTree(rs.getString("embedding"));
                            vec = new ArrayList<>();
                            n.forEach(v -> vec.add(v.asDouble()));
                        } catch (Exception e) {
                            return null;
                        }
                        return new VectorChunk(rs.getLong("id"), rs.getString("question"),
                                rs.getString("answer"), vec);
                    },
                    corpid == null ? "" : corpid, branchId == null ? "" : branchId)
                    .stream().filter(java.util.Objects::nonNull).toList();
        } catch (Exception e) {
            log.warn("[L2影子] 加载向量切片失败：{}", e.getMessage());
            return List.of();
        }
    }

    /** 保存切片向量。 */
    public int saveChunkVector(long chunkId, String vectorJson) {
        try {
            return archiveJdbcTemplate.update(
                    "UPDATE qa_l2_chunk SET embedding = ? WHERE id = ?", vectorJson, chunkId);
        } catch (Exception e) {
            log.warn("[L2影子] 保存切片向量失败 id={}：{}", chunkId, e.getMessage());
            return 0;
        }
    }

    /** 保存双轨的向量召回结果（历史方法，保留兼容）。 */
    public int updateVectorResult(long shadowId, Long chunkId, Double score, boolean noAnswer, String answer) {
        try {
            return archiveJdbcTemplate.update(
                    "UPDATE qa_l2_shadow SET vec_top1_chunk_id = ?, vec_top1_score = ?, vec_no_answer = ?, vec_answer = ?" +
                            " WHERE id = ?",
                    chunkId, score, noAnswer ? 1 : 0, answer == null ? "" : answer, shadowId);
        } catch (Exception e) {
            log.warn("[L2影子] 更新向量结果失败 id={}：{}", shadowId, e.getMessage());
            return 0;
        }
    }

    /** 合并链路：只写向量召回的原始 top1 分数作为诊断列。 */
    public int updateVectorTopScore(long shadowId, double score) {
        try {
            return archiveJdbcTemplate.update(
                    "UPDATE qa_l2_shadow SET vec_top1_score = ? WHERE id = ?", score, shadowId);
        } catch (Exception e) {
            log.warn("[L2影子] 更新向量分数失败 id={}：{}", shadowId, e.getMessage());
            return 0;
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void ensureTables() {
        try {
            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS qa_l2_chunk (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " corpid VARCHAR(64) NOT NULL DEFAULT ''," +
                            " category VARCHAR(64) NOT NULL DEFAULT ''," +
                            " case_type VARCHAR(32) NOT NULL DEFAULT ''," +
                            " question VARCHAR(255) NOT NULL DEFAULT ''," +
                            " answer TEXT NOT NULL," +
                            " embedding MEDIUMTEXT NULL COMMENT 'bge-m3 向量 JSON，空=未向量化'," +
                            " source VARCHAR(64) NOT NULL DEFAULT ''," +
                            " enabled TINYINT NOT NULL DEFAULT 0," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " update_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                            " PRIMARY KEY (id)," +
                            " KEY idx_scope (branch_id, corpid, enabled)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问答库-L2K 知识切片（影子期）'");

            archiveJdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS qa_l2_shadow (" +
                            " id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT," +
                            " create_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                            " branch_id VARCHAR(16) NOT NULL DEFAULT ''," +
                            " corpid VARCHAR(64) NOT NULL DEFAULT ''," +
                            " room_id VARCHAR(128) NOT NULL DEFAULT ''," +
                            " msg_id VARCHAR(128) NOT NULL DEFAULT ''," +
                            " trigger_type VARCHAR(16) NOT NULL DEFAULT ''," +
                            " question TEXT NOT NULL," +
                            " candidate_count INT NOT NULL DEFAULT 0," +
                            " top1_chunk_id BIGINT UNSIGNED DEFAULT NULL," +
                            " top1_score DECIMAL(5,2) DEFAULT NULL," +
                            " top2_chunk_id BIGINT UNSIGNED DEFAULT NULL," +
                            " top2_score DECIMAL(5,2) DEFAULT NULL," +
                            " top3_chunk_id BIGINT UNSIGNED DEFAULT NULL," +
                            " top3_score DECIMAL(5,2) DEFAULT NULL," +
                            " answer TEXT," +
                            " no_answer TINYINT NOT NULL DEFAULT 0," +
                            " latency_ms INT NOT NULL DEFAULT 0," +
                            " model VARCHAR(64) NOT NULL DEFAULT ''," +
                            " vec_top1_chunk_id BIGINT UNSIGNED DEFAULT NULL," +
                            " vec_top1_score DECIMAL(5,2) DEFAULT NULL," +
                            " vec_no_answer TINYINT NOT NULL DEFAULT 0," +
                            " vec_answer TEXT," +
                            " error VARCHAR(255) NOT NULL DEFAULT ''," +
                            " recall_mode VARCHAR(16) NOT NULL DEFAULT ''," +
                            " PRIMARY KEY (id)," +
                            " UNIQUE KEY uk_msg (corpid, msg_id)," +
                            " KEY idx_time (create_at)" +
                            ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='问答库-L2K 影子运行记录'");

            // 已建好的表用 CREATE TABLE IF NOT EXISTS 不会加列，这里幂等补列
            addColumnIfMissing("qa_l2_chunk", "embedding", "MEDIUMTEXT NULL COMMENT 'bge-m3 向量 JSON' AFTER answer");
            addColumnIfMissing("qa_l2_shadow", "vec_top1_chunk_id", "BIGINT UNSIGNED DEFAULT NULL AFTER model");
            addColumnIfMissing("qa_l2_shadow", "vec_top1_score", "DECIMAL(5,2) DEFAULT NULL AFTER vec_top1_chunk_id");
            addColumnIfMissing("qa_l2_shadow", "vec_no_answer", "TINYINT NOT NULL DEFAULT 0 AFTER vec_top1_score");
            addColumnIfMissing("qa_l2_shadow", "vec_answer", "TEXT AFTER vec_no_answer");
            addColumnIfMissing("qa_l2_shadow", "recall_mode", "VARCHAR(16) NOT NULL DEFAULT '' AFTER error");

            log.info("[L2影子] 数据表检查完成");
        } catch (Exception e) {
            log.error("[L2影子] 建表失败，影子功能不可用", e);
        }
    }

    /** 幂等补列：列已存在就跳过，不影响线上数据。 */
    private void addColumnIfMissing(String table, String column, String definition) {
        try {
            Integer count = archiveJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS" +
                            " WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                    Integer.class, table, column);
            if (count != null && count == 0) {
                archiveJdbcTemplate.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
                log.info("[L2影子] 已补列 {}.{}", table, column);
            }
        } catch (Exception e) {
            log.warn("[L2影子] 补列失败 {}.{}：{}", table, column, e.getMessage());
        }
    }

    /** 取该「租户+分公司」可见的切片：分公司级 + 全局级（corpid 为空）。 */
    public List<ChunkRow> loadChunks(String branchId, String corpid) {
        try {
            List<ChunkRow> rows = archiveJdbcTemplate.query(
                    "SELECT id, question, answer, category, case_type FROM qa_l2_chunk" +
                            " WHERE enabled = 1 AND (corpid = ? OR (corpid = '' AND (branch_id = ? OR branch_id = '')))",
                    (rs, i) -> new ChunkRow(rs.getLong("id"), rs.getString("question"),
                            rs.getString("answer"), rs.getString("category"), rs.getString("case_type")),
                    corpid == null ? "" : corpid, branchId == null ? "" : branchId);
            return rows == null ? Collections.emptyList() : rows;
        } catch (Exception e) {
            log.warn("[L2影子] 加载切片失败（本轮跳过）：{}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * 写一条影子记录。重复 msgid 直接忽略（重跑不产生重复）。
     *
     * @return 新记录 id（重复 msgid 被忽略时返回 0）
     */
    public long insertShadow(String branchId, String corpid, String roomId, String msgId, String triggerType,
            String question, int candidateCount, List<Long> chunkIds, List<Double> scores,
            String answer, boolean noAnswer, int latencyMs, String model, String error, String recallMode) {
        try {
            KeyHolder kh = new GeneratedKeyHolder();
            int rows = archiveJdbcTemplate.update(conn -> {
                PreparedStatement ps = conn.prepareStatement(
                        "INSERT IGNORE INTO qa_l2_shadow (branch_id, corpid, room_id, msg_id, trigger_type, question," +
                                " candidate_count, top1_chunk_id, top1_score, top2_chunk_id, top2_score," +
                                " top3_chunk_id, top3_score, answer, no_answer, latency_ms, model, error, recall_mode)" +
                                " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setString(1, nvl(branchId));
                ps.setString(2, nvl(corpid));
                ps.setString(3, nvl(roomId));
                ps.setString(4, nvl(msgId));
                ps.setString(5, nvl(triggerType));
                ps.setString(6, nvl(question));
                ps.setInt(7, candidateCount);
                for (int i = 0; i < 3; i++) {
                    if (i < chunkIds.size() && chunkIds.get(i) != null) {
                        ps.setLong(8 + i * 2, chunkIds.get(i));
                        ps.setDouble(9 + i * 2, scores.size() > i && scores.get(i) != null ? scores.get(i) : 0d);
                    } else {
                        ps.setNull(8 + i * 2, java.sql.Types.BIGINT);
                        ps.setNull(9 + i * 2, java.sql.Types.DECIMAL);
                    }
                }
                ps.setString(14, answer == null ? "" : answer);
                ps.setInt(15, noAnswer ? 1 : 0);
                ps.setInt(16, latencyMs);
                ps.setString(17, nvl(model));
                ps.setString(18, error == null ? "" : error);
                ps.setString(19, nvl(recallMode));
                return ps;
            }, kh);
            if (rows <= 0 || kh.getKey() == null) {
                return 0L;
            }
            return kh.getKey().longValue();
        } catch (Exception e) {
            log.warn("[L2影子] 写记录失败（忽略）：{}", e.getMessage());
            return 0L;
        }
    }

    /** 最近 N 天概览：总量、无答案数、平均时延、top 命中切片。 */
    public Map<String, Object> stats(int days) {
        int d = days <= 0 ? 7 : Math.min(days, 90);
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("total", archiveJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM qa_l2_shadow WHERE create_at >= DATE_SUB(NOW(), INTERVAL ? DAY)",
                    Long.class, d));
            // 模型调用失败单独计数，不计入 no_answer（否则隧道一断，无答案率虚高到 100%）
            out.put("noAnswer", archiveJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM qa_l2_shadow WHERE no_answer = 1" +
                            " AND error <> 'LLM_UNAVAILABLE' AND create_at >= DATE_SUB(NOW(), INTERVAL ? DAY)",
                    Long.class, d));
            out.put("llmUnavailable", archiveJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM qa_l2_shadow WHERE error = 'LLM_UNAVAILABLE'" +
                            " AND create_at >= DATE_SUB(NOW(), INTERVAL ? DAY)",
                    Long.class, d));
            out.put("avgLatencyMs", archiveJdbcTemplate.queryForObject(
                    "SELECT COALESCE(ROUND(AVG(latency_ms)),0) FROM qa_l2_shadow" +
                            " WHERE error <> 'LLM_UNAVAILABLE' AND create_at >= DATE_SUB(NOW(), INTERVAL ? DAY)",
                    Long.class, d));
            out.put("avgTop1Score", archiveJdbcTemplate.queryForObject(
                    "SELECT COALESCE(ROUND(AVG(top1_score),2),0) FROM qa_l2_shadow WHERE top1_score IS NOT NULL AND create_at >= DATE_SUB(NOW(), INTERVAL ? DAY)",
                    Double.class, d));
            out.put("byDay", archiveJdbcTemplate.queryForList(
                    "SELECT DATE_FORMAT(create_at,'%m-%d') d, COUNT(*) c," +
                            " SUM(CASE WHEN error = 'LLM_UNAVAILABLE' THEN 0 ELSE no_answer END) na," +
                            " SUM(CASE WHEN error = 'LLM_UNAVAILABLE' THEN 1 ELSE 0 END) llm_fail" +
                            " FROM qa_l2_shadow WHERE create_at >= DATE_SUB(NOW(), INTERVAL ? DAY)" +
                            " GROUP BY DATE_FORMAT(create_at,'%m-%d') ORDER BY d", d));
            // 合并链路后按召回方式分组：VECTOR / DICE / DICE_FALLBACK
            out.put("byRecallMode", archiveJdbcTemplate.queryForList(
                    "SELECT COALESCE(NULLIF(recall_mode,''),'LEGACY') mode, COUNT(*) c," +
                            " SUM(no_answer) na, ROUND(AVG(top1_score),2) avg_score" +
                            " FROM qa_l2_shadow WHERE create_at >= DATE_SUB(NOW(), INTERVAL ? DAY)" +
                            " GROUP BY recall_mode ORDER BY c DESC", d));
            out.put("topHitChunks", archiveJdbcTemplate.queryForList(
                    "SELECT s.top1_chunk_id id, c.question, COUNT(*) c2" +
                            " FROM qa_l2_shadow s LEFT JOIN qa_l2_chunk c ON c.id = s.top1_chunk_id" +
                            " WHERE s.top1_chunk_id IS NOT NULL AND s.create_at >= DATE_SUB(NOW(), INTERVAL ? DAY)" +
                            " GROUP BY s.top1_chunk_id, c.question ORDER BY c2 DESC LIMIT 20", d));
            out.put("recent", archiveJdbcTemplate.queryForList(
                    "SELECT create_at, recall_mode, trigger_type, LEFT(question,50) question, top1_score, no_answer, error," +
                            " LEFT(answer,80) answer FROM qa_l2_shadow" +
                            " WHERE create_at >= DATE_SUB(NOW(), INTERVAL ? DAY) ORDER BY id DESC LIMIT 50", d));
            return out;
        } catch (Exception e) {
            out.put("error", e.getMessage());
            return out;
        }
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
