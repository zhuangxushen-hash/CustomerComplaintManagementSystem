package com.tencent.controller;

import com.tencent.db.DocDbService;
import com.tencent.security.SecurityContext;
import com.tencent.entity.SysUser;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.doc.DocCaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 律师审核台接口（旧位置，待下线）。
 *
 * <p><b>⚠️ 定位已修正</b>：律师审核属于法智汇（律师业务系统，有律师账号体系），
 * 不应放在 QwProject（运营监控后台）。按方案 A，QwProject 只保留企微接入能力
 * （双 ticket 签名、OAuth2 换 userid、取当前客户），业务数据与审核全部迁往法智汇。</p>
 *
 * <p>本类默认关闭（{@code wework.doc.review-enabled=false}），代码保留作为迁移参考。
 * 迁移完成后整类删除。详见 {@code docs/doc-planA-fazhihui-integration.md}。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/doc/review")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.doc", name = "review-enabled", havingValue = "true")
public class DocReviewController {

    private final DocCaseService caseService;
    private final WeWorkConfigService weWorkConfigService;

    private static Map<String, Object> fail(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", -1);
        m.put("message", msg);
        return m;
    }

    private String currentUser() {
        SysUser u = SecurityContext.get();
        return u == null ? null : u.getUsername();
    }

    /** 分公司数据权限：超管放行；普通用户须在 branchIds 内。包级可见，便于单测。 */
    boolean canAccess(String corpid) {
        SysUser u = SecurityContext.get();
        if (u == null) {
            return false;
        }
        if ("SUPER_ADMIN".equalsIgnoreCase(u.getRole())) {
            return true;
        }
        String branchId = weWorkConfigService.findBranchIdByCorpid(corpid);
        return branchId != null && u.getBranchIds() != null && u.getBranchIds().contains(branchId);
    }

    /** 按案件 id 校验：先查 corpid 再判权限。 */
    @SuppressWarnings("unchecked")
    private boolean canAccessCase(long caseId) {
        Map<String, Object> detail = caseService.detail(caseId);
        if (detail == null) {
            return false;
        }
        Map<String, Object> c = (Map<String, Object>) detail.get("case");
        return c != null && canAccess(String.valueOf(c.get("corpid")));
    }

    /** 待审 / 全部列表：?corpid=&status=PENDING。 */
    @GetMapping("/cases")
    public ResponseEntity<Map<String, Object>> list(@RequestParam String corpid,
                                                    @RequestParam(required = false) String status,
                                                    @RequestParam(defaultValue = "100") int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用（archive-db 未启用）"));
        }
        if (!canAccess(corpid)) {
            return ResponseEntity.status(403).body(fail("无权查看该分公司数据"));
        }
        body.put("code", 0);
        body.put("data", caseService.listForLawyer(corpid, status, Math.min(limit, 500)));
        return ResponseEntity.ok(body);
    }

    /** 案件详情：案件 + 事实卡 + 最新稿 + 版本 + 审批记录。 */
    @GetMapping("/cases/{id:\\d+}")
    public ResponseEntity<Map<String, Object>> detail(@PathVariable long id) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        Map<String, Object> detail = caseService.detail(id);
        if (detail == null) {
            return ResponseEntity.ok(fail("案件不存在"));
        }
        if (!canAccessCase(id)) {
            return ResponseEntity.status(403).body(fail("无权查看该案件"));
        }
        body.put("code", 0);
        body.putAll(detail);
        return ResponseEntity.ok(body);
    }

    /** 保存律师改稿：{content}。返回新版本号。 */
    @PutMapping("/cases/{id:\\d+}/draft")
    public ResponseEntity<Map<String, Object>> saveDraft(@PathVariable long id,
                                                        @RequestBody Map<String, Object> req) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        if (!canAccessCase(id)) {
            return ResponseEntity.status(403).body(fail("无权修改该案件"));
        }
        Object content = req.get("content");
        if (content == null || String.valueOf(content).isBlank()) {
            return ResponseEntity.ok(fail("正文不能为空"));
        }
        try {
            int v = caseService.saveDraft(id, String.valueOf(content), currentUser());
            body.put("code", 0);
            body.put("version", v);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.error("[文书] 保存改稿失败 caseId={}", id, e);
            return ResponseEntity.ok(fail(e.getMessage()));
        }
    }

    /** 通过并生成 PDF。 */
    @PostMapping("/cases/{id:\\d+}/approve")
    public ResponseEntity<Map<String, Object>> approve(@PathVariable long id) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        if (!canAccessCase(id)) {
            return ResponseEntity.status(403).body(fail("无权审核该案件"));
        }
        try {
            String pdf = caseService.approve(id, currentUser());
            body.put("code", 0);
            body.put("pdf", pdf);
            return ResponseEntity.ok(body);
        } catch (IllegalStateException e) {
            return ResponseEntity.ok(fail(e.getMessage()));
        } catch (Exception e) {
            log.error("[文书] 审核通过失败 caseId={}", id, e);
            return ResponseEntity.ok(fail(e.getMessage()));
        }
    }

    /** 退回：{reason} 必填。 */
    @PostMapping("/cases/{id:\\d+}/reject")
    public ResponseEntity<Map<String, Object>> reject(@PathVariable long id,
                                                     @RequestBody Map<String, Object> req) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        if (!canAccessCase(id)) {
            return ResponseEntity.status(403).body(fail("无权退回该案件"));
        }
        Object reason = req.get("reason");
        if (reason == null || String.valueOf(reason).isBlank()) {
            return ResponseEntity.ok(fail("退回原因必填"));
        }
        caseService.reject(id, currentUser(), String.valueOf(reason));
        body.put("code", 0);
        return ResponseEntity.ok(body);
    }

    /** 审批记录（详情里也有，这里单独提供便于轮询）。 */
    @GetMapping("/cases/{id:\\d+}/events")
    public ResponseEntity<Map<String, Object>> events(@PathVariable long id) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!caseService.available()) {
            return ResponseEntity.ok(fail("文书数据表不可用"));
        }
        if (!canAccessCase(id)) {
            return ResponseEntity.status(403).body(fail("无权查看该案件"));
        }
        body.put("code", 0);
        body.put("data", caseService.events(id));
        return ResponseEntity.ok(body);
    }
}
