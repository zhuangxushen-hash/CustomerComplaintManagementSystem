package com.tencent.controller;

import com.tencent.service.doc.DocCaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 服务间接口：供法智汇（律师审核台）调用。
 *
 * <p><b>鉴权</b>：不走后台登录态，由 {@link com.tencent.filter.IntegrationKeyFilter}
 * 校验 {@code X-Integration-Key}。请求必须带该头。</p>
 *
 * <p><b>数据归属</b>：业务员的案件数据存在本系统（QwProject 为单一真源），
 * 法智汇只做审核界面，不另建业务表。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/integration/doc")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.doc", name = "enabled", havingValue = "true", matchIfMissing = true)
public class IntegrationDocController {

    private final DocCaseService caseService;
    private final com.tencent.service.WeWorkConfigService weWorkConfigService;

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", -1);
        m.put("message", msg);
        return m;
    }

    private static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", 0);
        return m;
    }

    /** 企业列表（供法智汇律师端下拉选择）。 */
    @GetMapping("/tenants")
    public ResponseEntity<Map<String, Object>> tenants() {
        java.util.List<Map<String, Object>> list = new java.util.ArrayList<>();
        for (com.tencent.entity.WeWorkConfig c : weWorkConfigService.getEnabledConfigs()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("corpid", c.getCorpid());
            item.put("name", c.getName());
            item.put("branchId", c.getBranchId());
            list.add(item);
        }
        Map<String, Object> body = ok();
        body.put("data", list);
        return ResponseEntity.ok(body);
    }

    /** 待审列表。status 默认 PENDING；branchId 可选（按分公司过滤）。 */
    @GetMapping("/pending")
    public ResponseEntity<Map<String, Object>> pending(@RequestParam String corpid,
                                                      @RequestParam(required = false) String status,
                                                      @RequestParam(defaultValue = "200") int limit) {
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用（archive-db 未启用）"));
        }
        String st = (status == null || status.isBlank()) ? "PENDING" : status;
        // ALL = 全部状态；listForLawyer 的 null 表示不过滤
        String queryStatus = "ALL".equalsIgnoreCase(st) ? null : st;
        Map<String, Object> body = ok();
        body.put("data", caseService.listForLawyer(corpid, queryStatus, Math.min(limit, 500)));
        return ResponseEntity.ok(body);
    }

    /** 案件详情：案件 + 事实卡 + 最新稿 + 版本 + 时间线。 */
    @GetMapping("/{id:\\d+}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable long id) {
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        Map<String, Object> detail = caseService.detail(id);
        if (detail == null) {
            return ResponseEntity.ok(fail("案件不存在"));
        }
        Map<String, Object> body = ok();
        body.putAll(detail);
        return ResponseEntity.ok(body);
    }

    /** 律师保存改稿：{content, operator}。返回新版本号。 */
    @PutMapping("/{id:\\d+}/draft")
    public ResponseEntity<Map<String, Object>> saveDraft(@PathVariable long id,
                                                        @RequestBody Map<String, Object> req) {
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        Object content = req.get("content");
        if (content == null || String.valueOf(content).isBlank()) {
            return ResponseEntity.ok(fail("正文不能为空"));
        }
        String operator = str(req.get("operator"), "fazhihui-lawyer");
        try {
            int v = caseService.saveDraft(id, String.valueOf(content), operator);
            Map<String, Object> body = ok();
            body.put("version", v);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.error("[集成接口] 保存改稿失败 caseId={}", id, e);
            return ResponseEntity.ok(fail(e.getMessage()));
        }
    }

    /** 通过并生成 PDF：{operator}。返回 PDF 文件名。 */
    @PostMapping("/{id:\\d+}/approve")
    public ResponseEntity<Map<String, Object>> approve(@PathVariable long id,
                                                      @RequestBody(required = false) Map<String, Object> req) {
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        String operator = req == null ? "fazhihui-lawyer" : str(req.get("operator"), "fazhihui-lawyer");
        try {
            String pdf = caseService.approve(id, operator);
            Map<String, Object> body = ok();
            body.put("pdf", pdf);
            return ResponseEntity.ok(body);
        } catch (IllegalStateException e) {
            return ResponseEntity.ok(fail(e.getMessage()));
        } catch (Exception e) {
            log.error("[集成接口] 审核通过失败 caseId={}", id, e);
            return ResponseEntity.ok(fail(e.getMessage()));
        }
    }

    /** 退回：{reason, operator}。 */
    @PostMapping("/{id:\\d+}/reject")
    public ResponseEntity<Map<String, Object>> reject(@PathVariable long id,
                                                     @RequestBody Map<String, Object> req) {
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        String reason = str(req.get("reason"), "");
        if (reason.isBlank()) {
            return ResponseEntity.ok(fail("退回原因必填"));
        }
        String operator = str(req.get("operator"), "fazhihui-lawyer");
        caseService.reject(id, operator, reason);
        return ResponseEntity.ok(ok());
    }

    /** 已审定 PDF 二进制（法智汇可能要归档到案件附件）。 */
    @GetMapping("/{id:\\d+}/pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable long id,
                                     @RequestParam(required = false) String operator) {
        if (!caseService.available()) {
            return ResponseEntity.internalServerError().build();
        }
        try {
            java.nio.file.Path file = caseService.pdfForDownload(id,
                    operator == null ? "fazhihui-lawyer" : operator);
            byte[] bytes = java.nio.file.Files.readAllBytes(file);
            String encoded = URLEncoder.encode(file.getFileName().toString(), StandardCharsets.UTF_8)
                    .replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.APPLICATION_PDF)
                    .contentLength(bytes.length)
                    .body(bytes);
        } catch (IllegalStateException | IllegalArgumentException e) {
            log.warn("[集成接口] 取 PDF 被拒 caseId={} 原因={}", id, e.getMessage());
            return ResponseEntity.status(409).build();
        } catch (Exception e) {
            log.error("[集成接口] 取 PDF 失败 caseId={}", id, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private static String str(Object o, String def) {
        if (o == null) {
            return def;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? def : s;
    }
}
