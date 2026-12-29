package com.tencent.controller;

import com.tencent.config.TeamDigestProperties;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.TeamDigestRecipient;
import com.tencent.entity.SysUser;
import com.tencent.entity.WeWorkConfig;
import com.tencent.exception.AuthException;
import com.tencent.security.BranchScope;
import com.tencent.security.SecurityContext;
import com.tencent.service.BranchCompanyService;
import com.tencent.service.HolidayService;
import com.tencent.service.TeamDigestRecipientService;
import com.tencent.service.TeamDigestService;
import com.tencent.service.WeWorkConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 企业每日总结播报的后台配置。
 * <p>权限隔离：分公司用户只能看/改自己 branchIds 下企业的名单与配置；超管看全量，
 * 但前端需先选分公司再选企业。名单按 corpid 分文件存储。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/team-digest")
public class TeamDigestController {

    @Autowired private TeamDigestRecipientService recipientService;
    @Autowired private WeWorkConfigService configService;
    @Autowired private BranchCompanyService branchService;
    @Autowired private TeamDigestProperties props;
    @Autowired private TeamDigestService digestService;
    @Autowired private HolidayService holidayService;

    /** 当前用户可见的分公司列表（超管=全部，分公司用户=自己 branchIds）。 */
    @GetMapping("/branches")
    public Map<String, Object> branches() {
        Map<String, Object> result = new HashMap<>();
        try {
            SysUser u = requireLogin();
            List<String> allowed = BranchScope.allowedBranchIds(u);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (BranchCompany b : branchService.getAllBranches()) {
                if (allowed != null && !allowed.contains(b.getId())) {
                    continue;
                }
                Map<String, Object> row = new HashMap<>();
                row.put("id", b.getId());
                row.put("name", b.getName());
                rows.add(row);
            }
            result.put("code", 0);
            result.put("message", "ok");
            result.put("data", Map.of("branches", rows, "isSuperAdmin",
                    com.tencent.service.UserService.ROLE_SUPER_ADMIN.equals(u.getRole())));
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("[团队播报] 读取分公司失败", e);
            result.put("code", -1);
            result.put("message", e.getMessage());
        }
        return result;
    }

    /** 当前分公司下的企业列表（供下拉选企微）。branchId 由前端当前 workspace 传入，后端校验权限。 */
    @GetMapping("/enterprises")
    public Map<String, Object> enterprises(@RequestParam(required = false) String branchId) {
        Map<String, Object> result = new HashMap<>();
        try {
            SysUser u = requireLogin();
            BranchScope.resolveRequested(u, branchId); // 校验对该分公司有权限
            List<WeWorkConfig> configs = configsInScope(u, branchId);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (WeWorkConfig cfg : configs) {
                Map<String, Object> row = new HashMap<>();
                row.put("corpid", cfg.getCorpid());
                row.put("name", cfg.getName());
                row.put("branchId", cfg.getBranchId());
                row.put("configured", hasDigestCredential(cfg));
                rows.add(row);
            }
            result.put("code", 0);
            result.put("message", "ok");
            result.put("data", Map.of("enterprises", rows));
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("[团队播报] 读取企业列表失败", e);
            result.put("code", -1);
            result.put("message", e.getMessage());
        }
        return result;
    }

    /**
     * 配置页：给定分公司 + 企业，返回该企业的名单 + 凭据状态 + 全局开关参数。
     * branchId 由前端当前 workspace 传入；未选企业时 recipients 为空。
     */
    @GetMapping("/config")
    public Map<String, Object> getConfig(
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String corpid) {
        Map<String, Object> result = new HashMap<>();
        try {
            SysUser u = requireLogin();
            BranchScope.resolveRequested(u, branchId);
            Map<String, Object> data = new HashMap<>();
            data.put("enabled", props.isEnabled());
            data.put("hours", props.getHours());
            data.put("holidayApiUrl", props.getHolidayApiUrl());
            data.put("hosts", props.getHosts() == null ? Map.of() : props.getHosts());
            data.put("pagePath", props.getPagePath());
            data.put("todayWorkday", holidayService.isWorkday(LocalDate.now()));
            data.put("afterHoliday", holidayService.isFirstWorkdayAfterHoliday(LocalDate.now()));

            // 凭据状态：当前分公司下的企业
            List<Map<String, Object>> digestApps = new ArrayList<>();
            for (WeWorkConfig cfg : configsInScope(u, branchId)) {
                Map<String, Object> row = new HashMap<>();
                row.put("corpid", cfg.getCorpid());
                row.put("name", cfg.getName());
                row.put("agentId", cfg.getDigestAgentId());
                row.put("configured", hasDigestCredential(cfg));
                digestApps.add(row);
            }
            data.put("digestApps", digestApps);

            // 选中企业的名单
            List<TeamDigestRecipient> recipients = new ArrayList<>();
            if (corpid != null && !corpid.isBlank()) {
                requireCorpAccess(u, corpid);
                recipients = recipientService.listByCorp(corpid.trim());
            }
            data.put("recipients", recipients);
            result.put("code", 0);
            result.put("message", "ok");
            result.put("data", data);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("[团队播报] 读取配置失败", e);
            result.put("code", -1);
            result.put("message", e.getMessage() != null ? e.getMessage() : "读取失败");
        }
        return result;
    }

    /** 保存某企业的名单（分公司用户可改自己企业，超管可改全部）。 */
    @PostMapping("/recipients")
    public Map<String, Object> saveRecipients(
            @RequestParam String corpid,
            @RequestBody List<TeamDigestRecipient> recipients) {
        Map<String, Object> result = new HashMap<>();
        try {
            SysUser u = requireLogin();
            requireCorpAccess(u, corpid);
            String corp = corpid.trim();
            recipientService.saveAll(corp, recipients);
            result.put("code", 0);
            result.put("message", "保存成功");
            result.put("data", Map.of("corpid", corp, "total", recipientService.listByCorp(corp).size()));
            log.info("[团队播报] 名单已保存 corpid={} 共 {} 条", corp, recipientService.listByCorp(corp).size());
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("[团队播报] 保存名单失败", e);
            result.put("code", -1);
            result.put("message", "保存失败：" + e.getMessage());
        }
        return result;
    }

    /**
     * 保存本分公司某企业的播报专用应用凭据（仅超管）。Secret 留空=不修改；AgentId 留空=清除。
     * 超管已进入分公司 workspace，只能配该分公司下的企微。
     */
    @PostMapping("/credential")
    public Map<String, Object> saveCredential(
            @RequestParam(required = false) String branchId,
            @RequestParam String corpid,
            @RequestParam(required = false) String digestAgentId,
            @RequestParam(required = false) String digestSecret) {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            String corp = corpid.trim();
            WeWorkConfig existing = configService.findEnabledByCorpid(corp);
            if (existing == null) {
                throw new AuthException(404, "企业不存在或未启用：" + corp);
            }
            // 校验该企业属于当前分公司，禁止配非本分公司的企微
            if (branchId != null && !branchId.isBlank()
                    && !branchId.trim().equals(existing.getBranchId())) {
                throw new AuthException(403, "该企业不属于当前分公司");
            }
            WeWorkConfig patch = new WeWorkConfig();
            patch.setDigestAgentId(digestAgentId);
            patch.setDigestSecret(digestSecret);
            configService.updateConfig(existing.getId(), patch);
            result.put("code", 0);
            result.put("message", "播报专用应用凭据已保存");
            log.info("[团队播报] 更新播报凭据 corpid={} branchId={} agentId={}", corp, existing.getBranchId(), digestAgentId);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("[团队播报] 保存播报凭据失败", e);
            result.put("code", -1);
            result.put("message", "保存失败：" + e.getMessage());
        }
        return result;
    }

    /**
     * 手动发送指定企业当天日报（超管专属，不受总开关限制）。用于运营补发/验证。
     */
    @PostMapping("/send-now")
    public Map<String, Object> sendNow(
            @RequestParam String corpid,
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to,
            @RequestParam(required = false, defaultValue = "手动播报") String label) {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            requireCorpAccess(requireLogin(), corpid);
            LocalDate f = from != null ? from : LocalDate.now();
            LocalDate t = to != null ? to : f;
            int sent = digestService.sendOneCompany(corpid.trim(), f, t, label);
            result.put("code", 0);
            result.put("message", "已触发，成功发送 " + sent + " 条");
            result.put("data", Map.of("corpid", corpid.trim(), "sent", sent,
                    "from", f.toString(), "to", t.toString(), "label", label));
            log.info("[团队播报] 手动触发 corpid={} 窗口 {}~{} 成功 {} 条", corpid, f, t, sent);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("[团队播报] 手动发送失败", e);
            result.put("code", -1);
            result.put("message", "发送失败：" + e.getMessage());
        }
        return result;
    }

    /** 手动预览：可按 corpid 过滤，不发送。 */
    @GetMapping("/preview")
    public Map<String, Object> preview(
            @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to,
            @RequestParam(required = false) String corpid) {
        Map<String, Object> result = new HashMap<>();
        try {
            SysUser u = requireLogin();
            if (corpid != null && !corpid.isBlank()) {
                requireCorpAccess(u, corpid);
            }
            LocalDate f = from != null ? from : LocalDate.now();
            LocalDate t = to != null ? to : f;
            List<TeamDigestService.DigestMessage> messages = digestService.preview(f, t, "预览");
            if (corpid != null && !corpid.isBlank()) {
                String corp = corpid.trim();
                messages = messages.stream().filter(m -> corp.equals(m.corpid())).collect(java.util.stream.Collectors.toList());
            }
            result.put("code", 0);
            result.put("message", "ok");
            result.put("data", Map.of("messages", messages, "count", messages.size()));
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("[团队播报] 预览失败", e);
            result.put("code", -1);
            result.put("message", "预览失败：" + e.getMessage());
        }
        return result;
    }

    private List<WeWorkConfig> configsInScope(SysUser u, String branchId) {
        List<String> allowed = BranchScope.allowedBranchIds(u);
        if (allowed == null) {
            return (branchId == null || branchId.isBlank())
                    ? configService.getAllConfigs()
                    : configService.getConfigsByBranchId(branchId.trim());
        }
        if (branchId != null && !branchId.isBlank()) {
            if (!allowed.contains(branchId.trim())) {
                throw new AuthException(403, "无权访问该分公司");
            }
            return configService.getConfigsByBranchId(branchId.trim());
        }
        List<WeWorkConfig> all = new ArrayList<>();
        for (String b : allowed) {
            all.addAll(configService.getConfigsByBranchId(b));
        }
        return all;
    }

    /** 校验用户对某 corpid 有权限：查其 branchId 是否在可见范围。 */
    private void requireCorpAccess(SysUser u, String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return;
        }
        String branchId = configService.findBranchIdByCorpid(corpid.trim());
        List<String> allowed = BranchScope.allowedBranchIds(u);
        if (allowed != null && (branchId == null || !allowed.contains(branchId))) {
            throw new AuthException(403, "无权访问该企业");
        }
    }

    private boolean hasDigestCredential(WeWorkConfig cfg) {
        return cfg != null && cfg.getDigestSecret() != null && !cfg.getDigestSecret().isBlank()
                && cfg.getDigestAgentId() != null && !cfg.getDigestAgentId().isBlank();
    }

    private SysUser requireLogin() {
        SysUser u = SecurityContext.get();
        if (u == null) {
            throw new AuthException(401, "未登录");
        }
        return u;
    }

    private void requireSuperAdmin() {
        if (!com.tencent.service.UserService.ROLE_SUPER_ADMIN.equals(requireLogin().getRole())) {
            throw new AuthException(403, "需要超级管理员权限");
        }
    }

    private Map<String, Object> authFail(AuthException e) {
        Map<String, Object> m = new HashMap<>();
        m.put("code", -1);
        m.put("message", e.getMessage());
        return m;
    }
}
