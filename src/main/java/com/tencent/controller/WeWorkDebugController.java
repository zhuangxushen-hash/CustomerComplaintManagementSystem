package com.tencent.controller;

import com.tencent.dto.GroupChatProbeRequest;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.SysUser;
import com.tencent.entity.WeWorkConfig;
import com.tencent.exception.AuthException;
import com.tencent.security.SecurityContext;
import com.tencent.service.BranchCompanyService;
import com.tencent.service.UserService;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.WeWorkExternalContactClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/wework/debug")
@RequiredArgsConstructor
public class WeWorkDebugController {

    private final WeWorkExternalContactClient externalContactClient;
    private final WeWorkConfigService weWorkConfigService;
    private final BranchCompanyService branchCompanyService;

    @PostMapping("/group-chat")
    public ResponseEntity<Map<String, Object>> probeGroupChat(@RequestBody GroupChatProbeRequest req) {
        Map<String, Object> envelope = new HashMap<>();
        try {
            requireSuperAdmin();
            if (req == null || !StringUtils.hasText(req.getChatId())) {
                envelope.put("code", -1);
                envelope.put("message", "chatId 不能为空");
                return ResponseEntity.badRequest().body(envelope);
            }
            String chatId = req.getChatId().trim();

            String corpid;
            String groupInfoSecret;
            String agentId;
            BranchCompany branch = null;

            if (StringUtils.hasText(req.getConfigId())) {
                WeWorkConfig cfg = weWorkConfigService.getConfigById(req.getConfigId().trim());
                if (cfg == null) {
                    envelope.put("code", -1);
                    envelope.put("message", "配置不存在：" + req.getConfigId());
                    return ResponseEntity.status(404).body(envelope);
                }
                corpid = cfg.getCorpid();
                groupInfoSecret = cfg.getGroupInfoSecret();
                agentId = cfg.getAgentId();
                if (cfg.getBranchId() != null && !cfg.getBranchId().isBlank()) {
                    branch = branchCompanyService.resolveForHttpRouting(cfg.getBranchId(), cfg.getName());
                } else {
                    branch = branchCompanyService.resolveForHttpRouting(null, cfg.getName());
                }
                if (StringUtils.hasText(req.getAgentId())) {
                    agentId = req.getAgentId().trim();
                }
            } else {
                corpid = req.getCorpid();
                groupInfoSecret = req.getGroupInfoSecret();
                agentId = req.getAgentId();
                if (StringUtils.hasText(req.getBranchId())) {
                    branch = branchCompanyService.resolveForHttpRouting(req.getBranchId().trim(), "debug");
                }
            }

            if (!StringUtils.hasText(corpid) || !StringUtils.hasText(groupInfoSecret)) {
                envelope.put("code", -1);
                envelope.put("message", "请提供 configId，或同时提供 corpid 与 groupInfoSecret");
                return ResponseEntity.badRequest().body(envelope);
            }

            int needName = req.getNeedName() != null && req.getNeedName() == 1 ? 1 : 0;
            Map<String, Object> data =
                    externalContactClient.probeCustomerGroupChat(
                            branch, corpid.trim(), groupInfoSecret.trim(), agentId, chatId, needName);

            envelope.put("code", 0);
            envelope.put("message", "已请求企微（详见 data.gettoken / data.groupchat_get）");
            envelope.put("data", data);
            return ResponseEntity.ok(envelope);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("[调试] 客户群探测失败", e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "探测异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    private SysUser requireSuperAdmin() {
        SysUser u = SecurityContext.get();
        if (u == null) {
            throw new AuthException(401, "未登录");
        }
        if (!UserService.ROLE_SUPER_ADMIN.equals(u.getRole())) {
            throw new AuthException(403, "需要超级管理员权限");
        }
        return u;
    }

    private ResponseEntity<Map<String, Object>> unauthorized(AuthException e) {
        Map<String, Object> m = new HashMap<>();
        m.put("code", -1);
        m.put("message", e.getMessage());
        return ResponseEntity.status(e.getHttpStatus()).body(m);
    }
}
