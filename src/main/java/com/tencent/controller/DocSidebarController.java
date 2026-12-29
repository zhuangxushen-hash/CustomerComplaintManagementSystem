package com.tencent.controller;

import com.tencent.entity.WeWorkConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.doc.DocCaseService;
import com.tencent.service.doc.DocPdfService;
import com.tencent.service.doc.DocSidebarService;
import com.tencent.service.doc.DocTemplateService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文书助手 · 侧边栏 H5 接口（最小验证版）。
 *
 * <p><b>多企微</b>：{@code corpid} 必须由侧边栏 URL 显式传入（每个企业的工具栏 URL 各自带自己的 corpid），
 * 服务端不做"默认企业"兜底，避免静默签错企业或用错分公司代理。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/doc/sidebar")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.doc", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DocSidebarController {

    private final DocSidebarService sidebarService;
    private final DocPdfService pdfService;
    private final DocCaseService caseService;
    private final WeWorkConfigService weWorkConfigService;
    private final DocTemplateService templateService;

    @Value("${wework.doc.llm.base-url:}")
    private String llmBaseUrl;
    @Value("${wework.doc.llm.api-key:}")
    private String llmApiKey;
    @Value("${wework.doc.llm.model:Qwen/Qwen2.5-7B-Instruct}")
    private String llmModel;
    @Value("${wework.doc.llm.timeout-seconds:20}")
    private int llmTimeout;

    /** 调试接口开关：暴露企业列表与代理路由信息，正式环境可关掉。 */
    @org.springframework.beans.factory.annotation.Value("${wework.doc.debug-api-enabled:true}")
    private boolean debugApiEnabled;

    private static Map<String, Object> fail(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", -1);
        body.put("message", message);
        return body;
    }

    // ==================== 多文书：类型 / 字段 / 回显 / 预览 ====================

    /** 可选文书类型（含各自依赖的字段），前端据此列勾选项。 */
    @GetMapping("/doc-templates")
    public ResponseEntity<Map<String, Object>> docTemplates() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("data", templateService.listTemplates());
        return ResponseEntity.ok(body);
    }

    /** 字段字典：key → 标签 / 分组 / 是否必填 / 提示。 */
    @GetMapping("/doc-vars")
    public ResponseEntity<Map<String, Object>> docVars() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("data", templateService.varDict());
        return ResponseEntity.ok(body);
    }

    /**
     * 回显：把同一份变量池套进选中的多份文书，返回每份的正文 HTML。
     *
     * <p>不落库、不生成 PDF，用于「填完先看效果，觉得对再提交」。</p>
     */
    @PostMapping("/doc-preview")
    public ResponseEntity<Map<String, Object>> docPreview(@RequestBody Map<String, Object> req) {
        String corpid = str(req.get("corpid"));
        if (!StringUtils.hasText(corpid)) {
            return ResponseEntity.ok(fail("缺少 corpid"));
        }
        WeWorkConfig cfg = weWorkConfigService.findEnabledByCorpid(corpid);
        if (cfg == null) {
            return ResponseEntity.ok(fail("corpid 未在配置中登记"));
        }
        List<String> keys = strList(req.get("templateKeys"));
        if (keys.isEmpty()) {
            return ResponseEntity.ok(fail("请至少选择一份文书"));
        }
        Map<String, String> vars = strMap(req.get("vars"));

        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : keys) {
            if (!templateService.exists(key)) {
                continue;
            }
            String html = templateService.render(key, cfg.getBranchId(), vars, null);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", key);
            item.put("name", templateService.templateName(key));
            item.put("html", html);
            out.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("data", out);
        return ResponseEntity.ok(body);
    }

    /** 单份 PDF 预览（前端 fetch 后转 blob 打开，或 wx.previewFile）。 */
    @PostMapping("/doc-preview-pdf")
    public ResponseEntity<byte[]> docPreviewPdf(@RequestBody Map<String, Object> req) {
        String corpid = str(req.get("corpid"));
        String key = str(req.get("templateKey"));
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(key)) {
            return ResponseEntity.badRequest().build();
        }
        WeWorkConfig cfg = weWorkConfigService.findEnabledByCorpid(corpid);
        if (cfg == null || !templateService.exists(key)) {
            return ResponseEntity.badRequest().build();
        }
        String html = templateService.render(key, cfg.getBranchId(), strMap(req.get("vars")), null);
        if (html == null) {
            return ResponseEntity.badRequest().build();
        }
        try {
            byte[] pdf = pdfService.render(html, templateService.templateName(key), templateService.templateCss());
            String fileName = URLEncoder.encode(templateService.templateName(key) + ".pdf", StandardCharsets.UTF_8);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename*=UTF-8''" + fileName)
                    .contentType(MediaType.APPLICATION_PDF)
                    .body(pdf);
        } catch (Exception e) {
            log.error("[文书] 预览 PDF 失败 key={}", key, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> strList(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> list) {
            for (Object it : list) {
                if (it != null && StringUtils.hasText(String.valueOf(it))) {
                    out.add(String.valueOf(it).trim());
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> strMap(Object o) {
        Map<String, String> out = new LinkedHashMap<>();
        if (o instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()),
                        e.getValue() == null ? "" : String.valueOf(e.getValue()));
            }
        }
        return out;
    }

    /**
     * 可选企业列表（调试用）：列出配置齐全、可签名的企微。
     * 前端本地调试时用它选 corpid；线上按 URL 参数固定。
     */
    @GetMapping("/configs")
    public ResponseEntity<Map<String, Object>> configs() {
        if (!debugApiEnabled) {
            return ResponseEntity.ok(fail("调试接口已关闭（wework.doc.debug-api-enabled=false）"));
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (WeWorkConfig c : weWorkConfigService.getEnabledConfigs()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("corpid", c.getCorpid());
            item.put("name", c.getName());
            item.put("branchId", c.getBranchId());
            item.put("agentId", c.getAgentId());
            boolean ready = c.getGroupInfoSecret() != null && !c.getGroupInfoSecret().isBlank()
                    && c.getAgentId() != null && !c.getAgentId().isBlank();
            item.put("ready", ready);
            list.add(item);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", 0);
        body.put("data", list);
        return ResponseEntity.ok(body);
    }

    /** 路由诊断：该 corpid 走哪个 API 地址 / 哪个分公司代理。多企微线上排查用。 */
    @GetMapping("/routing")
    public ResponseEntity<Map<String, Object>> routing(@RequestParam String corpid) {
        if (!debugApiEnabled) {
            return ResponseEntity.ok(fail("调试接口已关闭（wework.doc.debug-api-enabled=false）"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("corpid", corpid);
        body.put("detail", sidebarService.describeRouting(corpid));
        return ResponseEntity.ok(body);
    }

    /** H5 初始化：返回 wx.config / wx.agentConfig 所需签名。 */
    @GetMapping("/config")
    public ResponseEntity<Map<String, Object>> config(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String url) {
        if (corpid == null || corpid.isBlank()) {
            return ResponseEntity.ok(fail("缺少 corpid：侧边栏 URL 必须带 ?corpid=xxx"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("corpid", corpid);
        try {
            if (url != null && !url.isBlank()) {
                body.put("agentSign", sidebarService.agentSign(corpid, url));
                body.put("corpSign", sidebarService.corpSign(corpid, url));
            }
            body.put("code", 0);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.error("[文书侧边栏] 签名失败 corpid={} url={}", corpid, url, e);
            return ResponseEntity.ok(fail(e.getMessage()));
        }
    }

    /** 拼 OAuth2 授权跳转地址。 */
    @GetMapping("/oauth-url")
    public ResponseEntity<Map<String, Object>> oauthUrl(
            @RequestParam(required = false) String corpid,
            @RequestParam String redirectUri,
            @RequestParam(required = false) String state) {
        if (corpid == null || corpid.isBlank()) {
            return ResponseEntity.ok(fail("缺少 corpid"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        String url = sidebarService.oauthUrl(corpid, redirectUri, state);
        body.put("corpid", corpid);
        body.put("url", url);
        body.put("code", url == null ? -1 : 0);
        if (url == null) {
            body.put("message", "企业配置不全或分公司路由不可用");
        }
        return ResponseEntity.ok(body);
    }

    /** 用 code 换 userid；本地调试可直接传 mockUserid。 */
    @GetMapping("/context")
    public ResponseEntity<Map<String, Object>> context(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String mockUserid,
            @RequestParam(required = false) String mockExternalUserid) {
        if (corpid == null || corpid.isBlank()) {
            return ResponseEntity.ok(fail("缺少 corpid"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        boolean mock = mockUserid != null && !mockUserid.isBlank();
        String userid = mock ? mockUserid : sidebarService.resolveUserid(corpid, code);
        body.put("corpid", corpid);
        body.put("userid", userid);
        body.put("externalUserid", mockExternalUserid);
        body.put("mock", mock);
        body.put("code", userid == null ? -1 : 0);
        if (userid == null) {
            body.put("message", "code 无效或企业配置不全");
        }
        return ResponseEntity.ok(body);
    }

    /** 最小验证：生成一份测试 PDF。 */
    @GetMapping("/test-pdf")
    public ResponseEntity<byte[]> testPdf(@RequestParam(required = false) String title) {
        try {
            String t = title == null || title.isBlank() ? "律师函" : title.trim();
            byte[] pdf = pdfService.render(DocPdfService.sampleBody(), t);
            String fileName = "测试文书_" + t + ".pdf";
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.APPLICATION_PDF)
                    .contentLength(pdf.length)
                    .body(pdf);
        } catch (Exception e) {
            log.error("[文书侧边栏] 测试 PDF 生成失败 title={}", title, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /** 供 wx.previewFile 使用：返回测试 PDF 字节数（手机端 size 必须准确）。 */
    @GetMapping("/test-pdf-size")
    public ResponseEntity<Map<String, Object>> testPdfSize(@RequestParam(required = false) String title) {
        String t = title == null || title.isBlank() ? "律师函" : title.trim();
        Map<String, Object> body = new LinkedHashMap<>();
        try {
            byte[] pdf = pdfService.render(DocPdfService.sampleBody(), t);
            body.put("code", 0);
            body.put("size", pdf.length);
        } catch (Exception e) {
            body.put("code", -1);
            body.put("message", e.getMessage());
        }
        return ResponseEntity.ok(body);
    }

    // ================= 业务员办理（P0） =================
    //
    // 注意：P0 阶段 userid 由前端从 /context 拿到后带参传回（短期方案）。
    // P1 改为服务端签发短期 token 放 Header，避免 userid 被伪造。

    /** 建案：{docType, clientName, externalUserid, chatId, brief}。 */
    @PostMapping("/cases")
    public ResponseEntity<Map<String, Object>> createCase(@RequestBody Map<String, Object> req) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用（archive-db 未启用）"));
        }
        String corpid = str(req.get("corpid"));
        String userid = str(req.get("initiatorUserid"));
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(userid)) {
            return ResponseEntity.ok(fail("缺少 corpid 或 initiatorUserid"));
        }
        try {
            String branchId = weWorkConfigService.findBranchIdByCorpid(corpid);
            String briefJson = req.get("brief") == null ? null
                    : com.alibaba.fastjson.JSON.toJSONString(req.get("brief"));
            Map<String, Object> out = new LinkedHashMap<>(caseService.createCase(corpid, branchId,
                    str(req.get("docType")), str(req.get("clientName")), str(req.get("externalUserid")),
                    userid, str(req.get("chatId")), briefJson));
            out.put("code", 0);
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            log.error("[文书] 建案失败 corpid={}", corpid, e);
            return ResponseEntity.ok(fail(e.getMessage()));
        }
    }

    /** 保存事实卡：{brief}。 */
    @PutMapping("/cases/{id:\\d+}/brief")
    public ResponseEntity<Map<String, Object>> saveBrief(@PathVariable long id, @RequestBody Map<String, Object> req) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        try {
            caseService.saveBrief(id, com.alibaba.fastjson.JSON.toJSONString(req.get("brief")));
            body.put("code", 0);
        } catch (Exception e) {
            log.error("[文书] 保存事实卡失败 caseId={}", id, e);
            return ResponseEntity.ok(fail(e.getMessage()));
        }
        return ResponseEntity.ok(body);
    }

    /** 提交审核：{operator}。 */
    @PostMapping("/cases/{id:\\d+}/submit")
    public ResponseEntity<Map<String, Object>> submit(@PathVariable long id, @RequestBody(required = false) Map<String, Object> req) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        String op = req == null ? null : str(req.get("operator"));
        boolean ok = caseService.submit(id, op == null ? "sales" : op);
        body.put("code", ok ? 0 : -1);
        if (!ok) {
            body.put("message", "当前状态不可提交（需为采集中）");
        }
        return ResponseEntity.ok(body);
    }

    /** 退回后重新提交。 */
    @PostMapping("/cases/{id:\\d+}/resubmit")
    public ResponseEntity<Map<String, Object>> resubmit(@PathVariable long id, @RequestBody(required = false) Map<String, Object> req) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        String op = req == null ? null : str(req.get("operator"));
        String operator = op == null ? "sales" : op;
        Object varsObj = req == null ? null : req.get("vars");
        boolean ok = (varsObj instanceof Map<?, ?> && !((Map<?, ?>) varsObj).isEmpty())
                ? caseService.resubmitWithVars(id, operator, strMap(varsObj))
                : caseService.resubmit(id, operator);
        body.put("code", ok ? 0 : -1);
        if (!ok) {
            body.put("message", "当前状态不可重提（需为已退回）");
        }
        return ResponseEntity.ok(body);
    }

    /** 我的文书进展列表：?corpid=&userid=。 */
    @GetMapping("/cases")
    public ResponseEntity<Map<String, Object>> myCases(@RequestParam String corpid,
                                                      @RequestParam String userid,
                                                      @RequestParam(defaultValue = "50") int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        List<Map<String, Object>> rows = caseService.listForSales(corpid, userid, Math.min(limit, 200));
        log.info("[文书侧边栏] 我的文书查询 corpid={} userid={} 返回{}条", corpid, userid, rows.size());
        body.put("code", 0);
        body.put("data", rows);
        return ResponseEntity.ok(body);
    }

    /** 进展详情（含事实卡、最新稿、版本、审批记录）。 */
    @GetMapping("/cases/{id:\\d+}")
    public ResponseEntity<Map<String, Object>> caseDetail(@PathVariable long id) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        Map<String, Object> detail = caseService.detail(id);
        if (detail == null) {
            return ResponseEntity.ok(fail("案件不存在"));
        }
        body.put("code", 0);
        body.putAll(detail);
        return ResponseEntity.ok(body);
    }

    /** 下载已审定 PDF。 */
    @GetMapping("/cases/{id:\\d+}/download")
    public ResponseEntity<byte[]> download(@PathVariable long id,
                                          @RequestParam(required = false) String userid) {
        if (!caseService.available()) {
            return ResponseEntity.internalServerError().build();
        }
        try {
            java.nio.file.Path file = caseService.pdfForDownload(id, userid == null ? "sales" : userid);
            byte[] bytes = java.nio.file.Files.readAllBytes(file);
            String encoded = URLEncoder.encode(file.getFileName().toString(), StandardCharsets.UTF_8)
                    .replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.APPLICATION_PDF)
                    .contentLength(bytes.length)
                    .body(bytes);
        } catch (IllegalStateException | IllegalArgumentException e) {
            log.warn("[文书] 下载被拒 caseId={} 原因={}", id, e.getMessage());
            return ResponseEntity.status(409).build();
        } catch (Exception e) {
            log.error("[文书] 下载失败 caseId={}", id, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 整包提交：勾选的文书一次送审，每份建一条案件记录，共用同一批变量。
     *
     * @return 每份的 caseNo，前端据此提示和跳转
     */
    @PostMapping("/doc-submit")
    public ResponseEntity<Map<String, Object>> docSubmit(@RequestBody Map<String, Object> req) {
        String corpid = str(req.get("corpid"));
        String userid = str(req.get("userid"));
        if (!StringUtils.hasText(corpid)) {
            return ResponseEntity.ok(fail("缺少 corpid"));
        }
        if (!StringUtils.hasText(userid)) {
            return ResponseEntity.ok(fail("未识别使用者，请重新进入"));
        }
        WeWorkConfig cfg = weWorkConfigService.findEnabledByCorpid(corpid);
        if (cfg == null) {
            return ResponseEntity.ok(fail("corpid 未在配置中登记"));
        }
        List<String> keys = strList(req.get("templateKeys"));
        if (keys.isEmpty()) {
            return ResponseEntity.ok(fail("请至少选择一份文书"));
        }
        Map<String, String> vars = strMap(req.get("vars"));

        // 按选中文书的并集校验必填项
        List<String> missing = new ArrayList<>();
        for (String vk : templateService.unionRequires(keys)) {
            if (!StringUtils.hasText(vars.get(vk))) {
                missing.add(vk);
            }
        }
        Map<String, Object> dict = templateService.varDict();
        if (!missing.isEmpty()) {
            List<String> labels = new ArrayList<>();
            for (String vk : missing) {
                Object node = dict.get(vk);
                labels.add(node instanceof Map<?, ?> m && m.get("label") != null
                        ? String.valueOf(m.get("label")) : vk);
            }
            return ResponseEntity.ok(fail("还差：" + String.join("、", labels)));
        }

        try {
            List<Map<String, Object>> items = caseService.submitPack(
                    corpid, cfg.getBranchId(), userid,
                    str(req.get("externalUserid")), str(req.get("chatId")), keys, vars);
            if (items.isEmpty()) {
                return ResponseEntity.ok(fail("提交失败，请确认文书数据表可用"));
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", 0);
            body.put("count", items.size());
            body.put("data", items);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.error("[文书] 整包提交失败 corpid={}", corpid, e);
            return ResponseEntity.ok(fail(e.getMessage()));
        }
    }

    /**
     * 会话模式文书类型识别：前端正则不中时走大模型意图分析。
     *
     * <p>返回 {@code available:false} 表示大模型未配置或识别失败，前端应回落到类型点选 chips。</p>
     */
    @PostMapping("/intent")
    public ResponseEntity<Map<String, Object>> intent(@RequestBody Map<String, Object> req) {
        Map<String, Object> body = new LinkedHashMap<>();
        String text = str(req.get("text"));
        if (!StringUtils.hasText(text)) {
            return ResponseEntity.ok(fail("内容为空"));
        }
        if (!llmConfigured()) {
            body.put("code", 0);
            body.put("available", false);
            body.put("message", "意图识别未配置");
            return ResponseEntity.ok(body);
        }
        try {
            StringBuilder tpl = new StringBuilder();
            for (Map<String, Object> t : templateService.listTemplates()) {
                tpl.append(t.get("key")).append(' ').append(t.get("name")).append('\n');
            }
            String sys = """
                    你是法律文书意图识别器。根据用户输入判断他想办理哪种文书，并抽取输入里已经明确给出的信息。
                    只输出一个 JSON 对象，不要输出任何其他文字、解释或代码块标记。格式：
                    {"templateKey":"类型KEY","extracted":{"字段名":"值"}}
                    extracted 只填能明确识别的值，键必须来自下面的字段列表，识别不出就不要放。
                    判断提示：催款、欠款、还钱、发函给对方等未提法院案号的场景是律师函(LETTER)；
                    提到执行案号/判决后才可能是执行类文书；要向法院申请调取证据才是律师调查令(INVESTIGATION_ORDER)。""";
            String user = "可选文书类型：\n" + tpl
                    + "\n可抽取的字段：clientName(委托人全称)、opponentName(对方/被执行人全称)、"
                    + "amount(欠款金额,纯数字)、caseNo(案号)、courtName(法院全称)、cause(案由)、"
                    + "facts(事实经过)、lawyerName(承办律师)、investigateTarget(接受调查单位)"
                    + "\n\n用户输入：" + text;

            String raw = llmChat(sys, user);
            if (raw == null) {
                body.put("code", 0);
                body.put("available", false);
                body.put("message", "模型调用失败");
                return ResponseEntity.ok(body);
            }
            int b = raw.indexOf('{');
            int e = raw.lastIndexOf('}');
            if (b < 0 || e <= b) {
                body.put("code", 0);
                body.put("available", false);
                body.put("message", "未识别");
                return ResponseEntity.ok(body);
            }
            JsonNode node = new ObjectMapper().readTree(raw.substring(b, e + 1));
            String key = node.path("templateKey").asText("");
            boolean valid = templateService.listTemplates().stream()
                    .anyMatch(t -> key.equals(String.valueOf(t.get("key"))));
            body.put("code", 0);
            body.put("available", valid);
            if (valid) {
                body.put("templateKey", key);
                Map<String, String> extracted = new LinkedHashMap<>();
                JsonNode fields = node.path("extracted");
                if (fields.isObject()) {
                    var it = fields.fields();
                    while (it.hasNext()) {
                        var f = it.next();
                        String val = f.getValue().asText("");
                        if (!val.isBlank() && StringUtils.hasText(f.getKey())) {
                            extracted.put(f.getKey(), val);
                        }
                    }
                }
                body.put("extracted", extracted);
            } else {
                body.put("message", "未识别");
            }
            return ResponseEntity.ok(body);
        } catch (Exception ex) {
            log.error("[文书] 意图识别失败 text={}", text, ex);
            body.put("code", 0);
            body.put("available", false);
            body.put("message", "识别失败");
            return ResponseEntity.ok(body);
        }
    }

    private boolean llmConfigured() {
        return StringUtils.hasText(llmBaseUrl) && StringUtils.hasText(llmApiKey);
    }

    /** OpenAI 兼容 chat 调用；失败返回 null，由调用方降级。 */
    private String llmChat(String systemPrompt, String userPrompt) {
        try {
            List<Map<String, String>> messages = List.of(
                    Map.of("role", "system", "content", systemPrompt),
                    Map.of("role", "user", "content", userPrompt));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", llmModel);
            body.put("messages", messages);
            body.put("temperature", 0.2);
            body.put("max_tokens", 300);
            body.put("stream", false);
            String json = new ObjectMapper().writeValueAsString(body);

            java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(5))
                    .build();
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(llmBaseUrl.replaceAll("/+$", "") + "/chat/completions"))
                    .timeout(java.time.Duration.ofSeconds(Math.max(5, llmTimeout)))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + llmApiKey)
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            java.net.http.HttpResponse<String> resp =
                    http.send(request, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 != 2) {
                log.warn("[文书] 意图模型返回非 2xx：{}", resp.statusCode());
                return null;
            }
            JsonNode root = new ObjectMapper().readTree(resp.body());
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                return null;
            }
            String content = choices.get(0).path("message").path("content").asText("");
            return content.isBlank() ? null : content.trim();
        } catch (Exception ex) {
            log.warn("[文书] 意图模型调用异常：{}", ex.getMessage());
            return null;
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
