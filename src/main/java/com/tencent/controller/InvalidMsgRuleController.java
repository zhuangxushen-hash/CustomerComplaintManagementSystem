package com.tencent.controller;

import com.tencent.entity.SysUser;
import com.tencent.exception.AuthException;
import com.tencent.security.SecurityContext;
import com.tencent.service.InvalidCustomerMsgService;
import com.tencent.service.ReplyTimeoutSlaService;
import com.tencent.service.UserService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 无效客户消息剔除规则管理（与敏感词管理同套路；写操作仅限超级管理员）。
 */
@Slf4j
@RestController
@RequestMapping("/api/wework/invalid-msg-rules")
public class InvalidMsgRuleController {

    @Autowired
    private InvalidCustomerMsgService invalidCustomerMsgService;

    @Autowired
    private ReplyTimeoutSlaService replyTimeoutSlaService;

    @GetMapping("/list")
    public Map<String, Object> list() {
        Map<String, Object> result = new HashMap<>();
        try {
            requireLogin();
            List<String> rules = invalidCustomerMsgService.getAllRules();
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", rules);
            result.put("count", rules.size());
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("获取无效消息规则列表失败", e);
            result.put("code", -1);
            result.put("message", "获取无效消息规则列表失败：" + e.getMessage());
        }
        return result;
    }

    @PostMapping("/batch-add")
    public Map<String, Object> addBatch(@RequestBody Map<String, List<String>> request) {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            List<String> rules = request != null ? request.get("rules") : null;
            int count = invalidCustomerMsgService.addRules(rules);
            Map<String, Object> data = new HashMap<>();
            data.put("added", count);
            result.put("code", 0);
            result.put("message", String.format("成功添加 %d 条无效消息规则", count));
            result.put("data", data);
            log.info("批量添加无效消息规则成功，共 {} 条", count);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("批量添加无效消息规则失败", e);
            result.put("code", -1);
            result.put("message", "批量添加无效消息规则失败：" + e.getMessage());
        }
        return result;
    }

    @PostMapping("/delete")
    public Map<String, Object> delete(@RequestBody Map<String, String> request) {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            String rule = request != null ? request.get("rule") : null;
            boolean success = invalidCustomerMsgService.removeRule(rule);
            if (success) {
                result.put("code", 0);
                result.put("message", "删除无效消息规则成功");
            } else {
                result.put("code", -1);
                result.put("message", "删除失败，规则不存在");
            }
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("删除无效消息规则失败", e);
            result.put("code", -1);
            result.put("message", "删除无效消息规则失败：" + e.getMessage());
        }
        return result;
    }

    @PostMapping("/remove-batch")
    public Map<String, Object> removeBatch(@RequestBody List<String> rules) {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            int count = invalidCustomerMsgService.removeRules(rules);
            Map<String, Object> data = new HashMap<>();
            data.put("count", count);
            result.put("code", 0);
            result.put("message", String.format("成功删除 %d 条无效消息规则", count));
            result.put("data", data);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("批量删除无效消息规则失败", e);
            result.put("code", -1);
            result.put("message", "批量删除无效消息规则失败：" + e.getMessage());
        }
        return result;
    }

    @PostMapping("/clear")
    public Map<String, Object> clear() {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            invalidCustomerMsgService.clearRules();
            result.put("code", 0);
            result.put("message", "清空无效消息规则成功");
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("清空无效消息规则失败", e);
            result.put("code", -1);
            result.put("message", "清空无效消息规则失败：" + e.getMessage());
        }
        return result;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> result = new HashMap<>();
        try {
            requireLogin();
            Map<String, Object> data = new HashMap<>();
            data.put("enabled", invalidCustomerMsgService.isEnabled());
            data.put("shadow", invalidCustomerMsgService.isShadow());
            data.put("suppressionActive", invalidCustomerMsgService.isSuppressionActive());
            data.put("shadowActive", invalidCustomerMsgService.isShadowActive());
            data.put("filePath", invalidCustomerMsgService.getFilePath());
            data.put("count", invalidCustomerMsgService.getAllRules().size());
            data.put("invalidSuppressedCount", replyTimeoutSlaService.getInvalidSuppressedCount());
            data.put("invalidShadowHitCount", replyTimeoutSlaService.getInvalidShadowHitCount());
            data.put("groupNameMissingCount", replyTimeoutSlaService.getGroupNameMissingCount());
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", data);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("获取无效消息剔除配置失败", e);
            result.put("code", -1);
            result.put("message", "获取无效消息剔除配置失败：" + e.getMessage());
        }
        return result;
    }

    private SysUser requireLogin() {
        SysUser u = SecurityContext.get();
        if (u == null) {
            throw new AuthException(401, "未登录");
        }
        return u;
    }

    private void requireSuperAdmin() {
        if (!UserService.ROLE_SUPER_ADMIN.equals(requireLogin().getRole())) {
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
