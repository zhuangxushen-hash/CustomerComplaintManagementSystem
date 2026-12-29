package com.tencent.controller;

import com.tencent.dto.WeWorkConfigOpsUpdateRequest;
import com.tencent.dto.WeWorkConfigResponse;
import com.tencent.entity.SysUser;
import com.tencent.entity.WeWorkConfig;
import com.tencent.exception.AuthException;
import com.tencent.security.BranchScope;
import com.tencent.security.SecurityContext;
import com.tencent.service.UserService;
import com.tencent.service.WeWorkConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 企业微信配置管理控制器（已接入登录鉴权与分公司隔离）
 */
@Slf4j
@RestController
@RequestMapping("/api/wework/config")
public class WeWorkConfigController {

    @Autowired
    private WeWorkConfigService configService;

    /** 接口层统一脱敏：不向浏览器返回会话存档 / 群信息类 Secret 明文 */
    private static List<WeWorkConfigResponse> withoutSecrets(List<WeWorkConfig> list) {
        return list.stream().map(WeWorkConfigResponse::fromEntity).collect(Collectors.toList());
    }

    @GetMapping("/list")
    public ResponseEntity<Map<String, Object>> getAllConfigs(
            @RequestParam(required = false) String branchId) {
        try {
            List<WeWorkConfig> configs = configsInScope(branchId);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", withoutSecrets(configs));
            result.put("total", configs.size());
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("获取企业微信配置列表失败", e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "获取企业微信配置列表失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    @GetMapping("/enabled")
    public ResponseEntity<Map<String, Object>> getEnabledConfigs() {
        try {
            List<WeWorkConfig> configs = configsInScope(null).stream()
                    .filter(c -> Boolean.TRUE.equals(c.getEnabled()))
                    .collect(Collectors.toList());
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", withoutSecrets(configs));
            result.put("total", configs.size());
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("获取启用的企业微信配置失败", e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "获取启用的企业微信配置失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> getStats(@RequestParam(required = false) String branchId) {
        try {
            Map<String, Object> stats = new HashMap<>();
            List<WeWorkConfig> list = configsInScope(branchId);
            long enabled = list.stream().filter(c -> Boolean.TRUE.equals(c.getEnabled())).count();
            stats.put("total", list.size());
            stats.put("enabled", enabled);
            stats.put("disabled", list.size() - enabled);

            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", stats);
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("获取配置统计信息失败", e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "获取配置统计信息失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getConfigById(@PathVariable String id) {
        try {
            WeWorkConfig config = configService.getConfigById(id);
            if (config == null || !BranchScope.canAccessBranch(currentUser(), config.getBranchId())) {
                Map<String, Object> result = new HashMap<>();
                result.put("code", -1);
                result.put("message", "配置不存在：" + id);
                return ResponseEntity.status(404).body(result);
            }
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", WeWorkConfigResponse.fromEntity(config));
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("获取企业微信配置失败, ID: {}", id, e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "获取企业微信配置失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    @PostMapping("/add")
    public ResponseEntity<Map<String, Object>> addConfig(@RequestBody WeWorkConfig config) {
        try {
            requireSuperAdmin();
            log.info("添加企业微信配置, 名称: {}", config.getName());
            WeWorkConfig savedConfig = configService.addConfig(config);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "添加成功，会话存档定时任务已自动重建（一般无需重启）");
            result.put("data", WeWorkConfigResponse.fromEntity(savedConfig));
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("添加企业微信配置失败", e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "添加企业微信配置失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    @PutMapping("/{id}/ops")
    public ResponseEntity<Map<String, Object>> updateConfigOps(
            @PathVariable String id, @RequestBody WeWorkConfigOpsUpdateRequest body) {
        try {
            log.info("运营更新企业微信配置, ID: {}", id);
            WeWorkConfig updatedConfig = configService.updateConfigOps(id, body);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "更新成功，会话存档定时任务已自动重建（一般无需重启）");
            result.put("data", WeWorkConfigResponse.fromEntity(updatedConfig));
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("运营更新企业微信配置失败, ID: {}", id, e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "更新企业微信配置失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> updateConfig(@PathVariable String id, @RequestBody WeWorkConfig config) {
        try {
            requireSuperAdmin();
            log.info("更新企业微信配置, ID: {}", id);
            WeWorkConfig updatedConfig = configService.updateConfig(id, config);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "更新成功，会话存档定时任务已自动重建（一般无需重启）");
            result.put("data", WeWorkConfigResponse.fromEntity(updatedConfig));
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("更新企业微信配置失败, ID: {}", id, e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "更新企业微信配置失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteConfig(@PathVariable String id) {
        try {
            requireSuperAdmin();
            log.info("删除企业微信配置, ID: {}", id);
            configService.deleteConfig(id);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "删除成功，会话存档定时任务已自动重建（一般无需重启）");
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("删除企业微信配置失败, ID: {}", id, e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "删除企业微信配置失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    @PutMapping("/{id}/toggle")
    public ResponseEntity<Map<String, Object>> toggleConfig(@PathVariable String id, @RequestParam boolean enabled) {
        try {
            requireSuperAdmin();
            log.info("{}企业微信配置, ID: {}", enabled ? "启用" : "禁用", id);
            configService.toggleConfig(id, enabled);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "操作成功，会话存档定时任务已自动重建（一般无需重启）");
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("切换企业微信配置状态失败, ID: {}", id, e);
            Map<String, Object> result = new HashMap<>();
            result.put("code", -1);
            result.put("message", "切换企业微信配置状态失败：" + e.getMessage());
            return ResponseEntity.status(500).body(result);
        }
    }

    // ===== 鉴权 / 隔离辅助 =====

    private SysUser currentUser() {
        SysUser u = SecurityContext.get();
        if (u == null) {
            throw new AuthException(401, "未登录");
        }
        return u;
    }

    private void requireSuperAdmin() {
        if (!UserService.ROLE_SUPER_ADMIN.equals(currentUser().getRole())) {
            throw new AuthException(403, "需要超级管理员权限");
        }
    }

    private List<WeWorkConfig> configsInScope(String branchId) {
        SysUser u = currentUser();
        List<String> allowed = BranchScope.allowedBranchIds(u);
        if (allowed == null) {
            return (branchId == null || branchId.isBlank())
                    ? configService.getAllConfigs()
                    : configService.getConfigsByBranchId(branchId);
        }
        if (branchId != null && !branchId.isBlank()) {
            if (!allowed.contains(branchId.trim())) {
                throw new AuthException(403, "无权访问该分公司");
            }
            return configService.getConfigsByBranchId(branchId.trim());
        }
        return allowed.stream()
                .flatMap(b -> configService.getConfigsByBranchId(b).stream())
                .collect(Collectors.toList());
    }

    private ResponseEntity<Map<String, Object>> unauthorized(AuthException e) {
        Map<String, Object> result = new HashMap<>();
        result.put("code", -1);
        result.put("message", e.getMessage());
        return ResponseEntity.status(e.getHttpStatus()).body(result);
    }
}
