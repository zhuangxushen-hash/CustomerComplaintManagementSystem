package com.tencent.service.doc;

import com.alibaba.fastjson.JSON;
import com.tencent.db.DocDbService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文书业务编排：建案 → 事实卡 → 提交 → 律师改稿 → 通过（固化 PDF）/退回 → 业务员下载。
 *
 * <p>最终 PDF **以律师改后的正文为准**（`doc_draft.content`），不从事实卡重新生成。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocCaseService {

    private final ObjectProvider<DocDbService> dbProvider;
    private final DocPdfService pdfService;
    private final DocTemplateService templateService;

    @Value("${wework.doc.pdf-dir:data/doc-pdf}")
    private String pdfDir;

    private DocDbService db() {
        DocDbService db = dbProvider.getIfAvailable();
        if (db == null) {
            throw new IllegalStateException("文书数据表不可用（archive-db 未启用）");
        }
        return db;
    }

    public boolean available() {
        return dbProvider.getIfAvailable() != null;
    }

    /** 建案（侧边栏提交时调用），返回 {id, caseNo, status}。 */
    public Map<String, Object> createCase(String corpid, String branchId, String docType, String clientName,
                                          String externalUserid, String initiatorUserid, String chatId,
                                          String briefJson) {
        return db().createCase(corpid, branchId, docType, clientName, externalUserid,
                initiatorUserid, chatId, briefJson);
    }

    public void saveBrief(long caseId, String briefJson) {
        db().updateBrief(caseId, briefJson);
    }

    /**
     * 提交审核：生成文号 + 按律所模板渲染首版正文。
     *
     * <p>文号在提交时分配（草稿阶段可能废弃，不占号）；模板渲染失败时降级为纯事实段，
     * 不让业务员卡在提交这一步。</p>
     */
    /**
     * 整包提交：一次把多份文书提交律师审核。
     *
     * <p>每份文书建一条 {@code doc_case}（同一 {@code batchId} 串在 brief 里），
     * 初稿直接写渲染好的正文，状态置为 PENDING。这样律师端能逐份审核，业务员也能逐份看进展。</p>
     *
     * @return 每份的结果（caseId / caseNo / key / name）
     */
    public List<Map<String, Object>> submitPack(String corpid, String branchId, String userid,
                                                String externalUserid, String chatId,
                                                List<String> keys, Map<String, String> vars) {
        DocDbService db = db();
        String batchId = "B" + System.currentTimeMillis();
        List<Map<String, Object>> out = new ArrayList<>();
        if (keys == null || keys.isEmpty()) {
            return out;
        }
        String client = "";
        if (vars != null) {
            String c = vars.get("clientName");
            client = c == null ? "" : c.trim();
        }

        for (String key : keys) {
            if (!templateService.exists(key)) {
                log.warn("[文书] 整包提交跳过未知模板 key={}", key);
                continue;
            }
            String name = templateService.templateName(key);
            String html = templateService.render(key, branchId, vars, null);
            if (html == null) {
                continue;
            }

            Map<String, Object> brief = new LinkedHashMap<>();
            brief.put("batchId", batchId);
            brief.put("templateKey", key);
            brief.put("vars", vars == null ? Map.of() : vars);

            Map<String, Object> created = db.createCase(corpid, branchId, name, client,
                    externalUserid, userid, chatId, JSON.toJSONString(brief));
            long id = created.get("id") instanceof Number n ? n.longValue() : 0L;
            if (id <= 0) {
                log.warn("[文书] 整包提交建案失败 key={} caseNo={}", key, created.get("caseNo"));
                continue;
            }
            db.saveDraft(id, html, userid, DocDbService.ACT_AI_DRAFTED);
            db.submit(id, userid);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("caseId", id);
            item.put("caseNo", created.get("caseNo"));
            item.put("key", key);
            item.put("name", name);
            out.add(item);
        }
        log.info("[文书] 整包提交完成 batch={} 份数={} client={}", batchId, out.size(), client);
        return out;
    }

    public boolean submit(long caseId, String operator) {
        Map<String, Object> c = db().getCase(caseId);
        if (c == null) {
            return false;
        }
        if (db().latestDraft(caseId) == null) {
            String branchId = String.valueOf(c.getOrDefault("branchId", ""));
            int year = java.time.LocalDate.now().getYear();
            int seq = db().nextSerial(branchId, year);
            String serialNo = "";
            String html = null;

            var meta = templateService.tenantMeta(branchId);
            if (meta != null) {
                serialNo = templateService.serialNo(meta, year, seq);
                com.alibaba.fastjson.JSONObject brief = parseBrief(c.get("briefJson"));
                html = templateService.renderLetter(branchId, serialNo, new DocTemplateService.RenderInput(
                        brief.getString("opponent"),
                        String.valueOf(c.getOrDefault("clientName", "")),
                        brief.getString("amount"),
                        brief.getString("facts"),
                        brief.getIntValue("days") <= 0 ? 3 : brief.getIntValue("days"),
                        brief.getString("lawyer"),
                        DocTemplateService.today()));
                if (html != null) {
                    db().updateSerial(caseId, seq, serialNo, year);
                    log.info("[文书] 分配文号 caseId={} serial={}", caseId, serialNo);
                }
            }
            if (html == null) {
                // 分公司未配模板：降级为纯事实段，保证流程能继续
                html = fallbackHtml(c);
                log.warn("[文书] 模板渲染失败，降级为纯文本稿 caseId={} branchId={}", caseId, branchId);
            }
            db().saveDraft(caseId, html, "system", DocDbService.ACT_AI_DRAFTED);
        }
        return db().submit(caseId, operator);
    }

    private static com.alibaba.fastjson.JSONObject parseBrief(Object briefJson) {
        if (briefJson == null) {
            return new com.alibaba.fastjson.JSONObject();
        }
        try {
            com.alibaba.fastjson.JSONObject o = com.alibaba.fastjson.JSON.parseObject(String.valueOf(briefJson));
            return o == null ? new com.alibaba.fastjson.JSONObject() : o;
        } catch (Exception e) {
            return new com.alibaba.fastjson.JSONObject();
        }
    }

    public boolean resubmit(long caseId, String operator) {
        return db().resubmit(caseId, operator);
    }

    /**
     * 退回后补充：业务员只能改变量，正文用模板重新渲染，不直接编辑全文。
     *
     * <p>兼容旧数据：旧 brief_json 是 {opponent, amount, facts, days, lawyer} 平铺结构，
     * 新结构是 {templateKey, vars:{...}}；统一映射成变量池后重渲。</p>
     */
    public boolean resubmitWithVars(long caseId, String operator, Map<String, String> vars) {
        if (vars == null || vars.isEmpty()) {
            return resubmit(caseId, operator);
        }
        DocDbService db = db();
        Map<String, Object> c = db.getCase(caseId);
        if (c == null || !DocDbService.ST_REJECTED.equals(String.valueOf(c.get("status")))) {
            return false;
        }

        Map<String, Object> brief = new LinkedHashMap<>();
        try {
            com.alibaba.fastjson.JSONObject old = JSON.parseObject(String.valueOf(c.getOrDefault("briefJson", "")));
            if (old != null) {
                for (Map.Entry<String, Object> e : old.entrySet()) {
                    brief.put(e.getKey(), e.getValue());
                }
            }
        } catch (Exception ignore) {
            // 老数据可能不是合法 JSON，走空 brief
        }

        String templateKey = String.valueOf(brief.getOrDefault("templateKey", "LETTER"));
        if (!templateService.exists(templateKey)) {
            templateKey = "LETTER";
        }

        Map<String, String> merged = new LinkedHashMap<>();
        Object oldVars = brief.get("vars");
        if (oldVars instanceof Map<?, ?> om) {
            for (Map.Entry<?, ?> e : om.entrySet()) {
                if (e.getValue() != null) {
                    merged.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        } else {
            // 旧平铺结构 → 新字段名
            String[] legacy = {"clientName", "opponent", "amount", "facts", "days", "lawyer"};
            for (String k : legacy) {
                Object v = brief.get(k);
                if (v != null) {
                    String nk = "opponent".equals(k) ? "opponentName" : ("lawyer".equals(k) ? "lawyerName" : k);
                    merged.put(nk, String.valueOf(v));
                }
            }
        }
        for (Map.Entry<String, String> e : vars.entrySet()) {
            if (e.getValue() != null) {
                merged.put(e.getKey(), e.getValue());
            }
        }
        if (!StringUtils.hasText(merged.get("clientName")) && c.get("clientName") != null) {
            merged.put("clientName", String.valueOf(c.get("clientName")));
        }

        String html = templateService.render(templateKey, String.valueOf(c.getOrDefault("branchId", "")),
                merged, String.valueOf(brief.getOrDefault("serial", "")));
        if (html == null) {
            log.warn("[文书] 补充重提渲染失败 caseId={} templateKey={}", caseId, templateKey);
            return false;
        }

        brief.put("templateKey", templateKey);
        brief.put("vars", merged);
        brief.put("resubmittedAt", java.time.LocalDateTime.now().toString());
        db.updateBrief(caseId, JSON.toJSONString(brief));
        db.saveDraft(caseId, html, operator, DocDbService.ACT_RESUBMITTED);
        return db.resubmit(caseId, operator);
    }

    public List<Map<String, Object>> listForSales(String corpid, String initiatorUserid, int limit) {
        return db().listForSales(corpid, initiatorUserid, limit);
    }

    public List<Map<String, Object>> listForLawyer(String corpid, String status, int limit) {
        return db().listForLawyer(corpid, status, limit);
    }

    /** 案件详情：案件 + 最新稿 + 版本列表 + 审批记录。 */
    public Map<String, Object> detail(long caseId) {
        Map<String, Object> c = db().getCase(caseId);
        if (c == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("case", c);
        out.put("draft", db().latestDraft(caseId));
        out.put("versions", db().listDrafts(caseId));
        out.put("events", db().listEvents(caseId));
        return out;
    }

    public List<Map<String, Object>> events(long caseId) {
        return db().listEvents(caseId);
    }

    /** 律师保存改稿，返回新版本号。 */
    public int saveDraft(long caseId, String content, String operator) {
        return db().saveDraft(caseId, content, operator, DocDbService.ACT_LAWYER_EDITED);
    }

    /**
     * 审核通过：用**当前最新稿正文**渲染 PDF，落盘后置状态。
     *
     * @return PDF 文件名；失败抛异常
     */
    public String approve(long caseId, String operator) throws IOException {
        Map<String, Object> draft = db().latestDraft(caseId);
        if (draft == null) {
            throw new IllegalStateException("没有可审定的稿件，请先生成或保存正文");
        }
        Map<String, Object> c = db().getCase(caseId);
        String caseNo = String.valueOf(c.get("caseNo"));
        int version = ((Number) draft.get("version")).intValue();
        String content = String.valueOf(draft.get("content"));

        byte[] pdf = pdfService.render(content, String.valueOf(c.get("docType")), templateService.templateCss());
        Path dir = Paths.get(pdfDir);
        Files.createDirectories(dir);
        String fileName = caseNo + "-v" + version + ".pdf";
        Path file = dir.resolve(fileName);
        Files.write(file, pdf);

        long draftId = ((Number) draft.get("id")).longValue();
        db().approve(caseId, draftId, file.toString(), operator);
        log.info("[文书] 审核通过 caseNo={} 版本=v{} PDF={} 字节={}", caseNo, version, file, pdf.length);
        return fileName;
    }

    public void reject(long caseId, String operator, String reason) {
        db().reject(caseId, operator, reason);
    }

    /** 业务员下载：只允许已通过的案件，返回 PDF 文件。 */
    public Path pdfForDownload(long caseId, String operator) throws IOException {
        Map<String, Object> c = db().getCase(caseId);
        if (c == null) {
            throw new IllegalArgumentException("案件不存在");
        }
        String status = String.valueOf(c.get("status"));
        if (!DocDbService.ST_APPROVED.equals(status) && !DocDbService.ST_DELIVERED.equals(status)) {
            throw new IllegalStateException("案件尚未通过审核，不能下载");
        }
        Map<String, Object> draft = db().latestDraft(caseId);
        Object p = draft == null ? null : draft.get("pdfPath");
        if (p == null || !StringUtils.hasText(String.valueOf(p))) {
            throw new IllegalStateException("PDF 未生成");
        }
        Path file = Paths.get(String.valueOf(p));
        if (!Files.exists(file)) {
            // 兜底：文件丢了就按当前正文重新渲染
            byte[] bytes = pdfService.render(String.valueOf(draft.get("content")),
                    String.valueOf(c.get("docType")), templateService.templateCss());
            Files.createDirectories(Paths.get(pdfDir));
            Files.write(file, bytes);
        }
        db().markDownloaded(caseId, operator);
        return file;
    }

    /** 分公司未配模板时的降级稿：只放事实，律师自行补全文。 */
    private String fallbackHtml(Map<String, Object> c) {
        String type = String.valueOf(c.getOrDefault("docType", "文书"));
        String facts = "";
        Object bj = c.get("briefJson");
        if (bj != null) {
            try {
                facts = parseBrief(bj).getString("facts");
            } catch (Exception ignore) {
                // 降级路径不因解析失败中断
            }
        }
        return "<h2>" + escape(type) + "</h2>"
                + "<p>（本分公司尚未配置文书模板，以下为业务员填写的事实，请律师补充完整正文。）</p>"
                + (StringUtils.hasText(facts) ? "<p>" + escape(facts) + "</p>" : "<p>（无事实描述）</p>");
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
