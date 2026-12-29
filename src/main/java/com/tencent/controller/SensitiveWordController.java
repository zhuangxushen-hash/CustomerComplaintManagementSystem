package com.tencent.controller;

import com.tencent.entity.SysUser;
import com.tencent.exception.AuthException;
import com.tencent.security.SecurityContext;
import com.tencent.service.SensitiveWordService;
import com.tencent.service.UserService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 敏感词管理控制器（已接入登录鉴权；写操作仅限超级管理员）
 */
@Slf4j
@RestController
@RequestMapping("/api/wework/sensitive-words")
public class SensitiveWordController {

    @Autowired
    private SensitiveWordService sensitiveWordService;

    @GetMapping("/list")
    public Map<String, Object> list() {
        Map<String, Object> result = new HashMap<>();
        try {
            requireLogin();
            List<String> words = sensitiveWordService.getAllSensitiveWords();
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", words);
            result.put("count", words.size());
            log.info("获取敏感词列表成功，共 {} 个", words.size());
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("获取敏感词列表失败", e);
            result.put("code", -1);
            result.put("message", "获取敏感词列表失败：" + e.getMessage());
        }
        return result;
    }

    @PostMapping("/batch-add")
    public Map<String, Object> addBatch(@RequestBody Map<String, List<String>> request) {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            List<String> words = request != null ? request.get("words") : null;
            int count = sensitiveWordService.addSensitiveWords(words);
            Map<String, Object> data = new HashMap<>();
            data.put("added", count);
            result.put("code", 0);
            result.put("message", String.format("成功添加 %d 个敏感词", count));
            result.put("data", data);
            log.info("批量添加敏感词成功，共 {} 个", count);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("批量添加敏感词失败", e);
            result.put("code", -1);
            result.put("message", "批量添加敏感词失败：" + e.getMessage());
        }
        return result;
    }

    @PostMapping("/delete")
    public Map<String, Object> delete(@RequestBody Map<String, String> request) {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            String word = request != null ? request.get("word") : null;
            boolean success = sensitiveWordService.removeSensitiveWord(word);
            if (success) {
                result.put("code", 0);
                result.put("message", "删除敏感词成功");
                log.info("删除敏感词成功: {}", word);
            } else {
                result.put("code", -1);
                result.put("message", "删除敏感词失败，敏感词不存在");
                log.warn("删除敏感词失败: {}", word);
            }
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("删除敏感词失败", e);
            result.put("code", -1);
            result.put("message", "删除敏感词失败：" + e.getMessage());
        }
        return result;
    }

    @PostMapping("/remove-batch")
    public Map<String, Object> removeBatch(@RequestBody List<String> words) {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            int count = sensitiveWordService.removeSensitiveWords(words);
            Map<String, Object> data = new HashMap<>();
            data.put("count", count);
            result.put("code", 0);
            result.put("message", String.format("成功删除 %d 个敏感词", count));
            result.put("data", data);
            log.info("批量删除敏感词成功，共 {} 个", count);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("批量删除敏感词失败", e);
            result.put("code", -1);
            result.put("message", "批量删除敏感词失败：" + e.getMessage());
        }
        return result;
    }

    @PostMapping("/clear")
    public Map<String, Object> clear() {
        Map<String, Object> result = new HashMap<>();
        try {
            requireSuperAdmin();
            boolean success = sensitiveWordService.clearSensitiveWords();
            if (success) {
                result.put("code", 0);
                result.put("message", "清空敏感词成功");
                log.info("清空敏感词成功");
            } else {
                result.put("code", -1);
                result.put("message", "清空敏感词失败");
                log.warn("清空敏感词失败");
            }
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("清空敏感词失败", e);
            result.put("code", -1);
            result.put("message", "清空敏感词失败：" + e.getMessage());
        }
        return result;
    }

    @GetMapping("/config")
    public Map<String, Object> config() {
        Map<String, Object> result = new HashMap<>();
        try {
            requireLogin();
            Map<String, Object> data = new HashMap<>();
            data.put("enabled", sensitiveWordService.isEnabled());
            data.put("filePath", sensitiveWordService.getFilePath());
            data.put("count", sensitiveWordService.getAllSensitiveWords().size());
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", data);
        } catch (AuthException e) {
            return authFail(e);
        } catch (Exception e) {
            log.error("获取敏感词配置失败", e);
            result.put("code", -1);
            result.put("message", "获取敏感词配置失败：" + e.getMessage());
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
