package com.tencent.controller;

import com.tencent.config.WeWorkHttpProperties;
import com.tencent.dto.BranchCompanyResponse;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.SysUser;
import com.tencent.exception.AuthException;
import com.tencent.security.BranchScope;
import com.tencent.security.SecurityContext;
import com.tencent.service.BranchCompanyService;
import com.tencent.service.UserService;
import com.tencent.service.WeWorkConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RestController
@RequestMapping("/api/branches")
@RequiredArgsConstructor
public class BranchCompanyController {

    private final BranchCompanyService branchCompanyService;
    private final WeWorkConfigService weWorkConfigService;
    private final WeWorkHttpProperties httpProperties;

    @GetMapping("/list")
    public ResponseEntity<Map<String, Object>> list() {
        try {
            SysUser u = currentUser();
            List<BranchCompany> all = branchCompanyService.getAllBranches();
            List<BranchCompany> visible = BranchScope.allowedBranchIds(u) == null
                    ? all
                    : all.stream().filter(b -> BranchScope.canAccessBranch(u, b.getId())).collect(Collectors.toList());
            List<BranchCompanyResponse> data = visible.stream()
                    .map(b -> BranchCompanyResponse.fromEntity(
                            b, weWorkConfigService.countByBranchId(b.getId()), httpProperties))
                    .collect(Collectors.toList());
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", data);
            result.put("total", data.size());
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("获取分公司列表失败", e);
            return error500("获取分公司列表失败：" + e.getMessage());
        }
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getById(@PathVariable String id) {
        try {
            SysUser u = currentUser();
            if (!BranchScope.canAccessBranch(u, id)) {
                return notFound("分公司主体不存在：" + id);
            }
            BranchCompany b = branchCompanyService.getById(id);
            if (b == null) {
                return notFound("分公司主体不存在：" + id);
            }
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "成功");
            result.put("data", BranchCompanyResponse.fromEntity(b, weWorkConfigService.countByBranchId(id), httpProperties));
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("获取分公司失败 id={}", id, e);
            return error500("获取分公司失败：" + e.getMessage());
        }
    }

    @PostMapping("/add")
    public ResponseEntity<Map<String, Object>> add(@RequestBody BranchCompany body) {
        try {
            requireSuperAdmin();
            BranchCompany saved = branchCompanyService.addBranch(body);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "添加成功");
            result.put("data", BranchCompanyResponse.fromEntity(saved, 0, httpProperties));
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("添加分公司失败", e);
            return error500("添加分公司失败：" + e.getMessage());
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable String id, @RequestBody BranchCompany body) {
        try {
            requireSuperAdmin();
            BranchCompany updated = branchCompanyService.updateBranch(id, body);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "更新成功");
            result.put("data", BranchCompanyResponse.fromEntity(updated, weWorkConfigService.countByBranchId(id), httpProperties));
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("更新分公司失败 id={}", id, e);
            return error500("更新分公司失败：" + e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        try {
            requireSuperAdmin();
            int weworkCount = weWorkConfigService.countByBranchId(id);
            if (weworkCount > 0) {
                Map<String, Object> result = new HashMap<>();
                result.put("code", -1);
                result.put("message", "该主体下仍有 " + weworkCount + " 个企微配置，请先删除或迁移后再删主体");
                return ResponseEntity.badRequest().body(result);
            }
            branchCompanyService.deleteBranch(id);
            Map<String, Object> result = new HashMap<>();
            result.put("code", 0);
            result.put("message", "删除成功");
            return ResponseEntity.ok(result);
        } catch (AuthException e) {
            return unauthorized(e);
        } catch (Exception e) {
            log.error("删除分公司失败 id={}", id, e);
            return error500("删除分公司失败：" + e.getMessage());
        }
    }

    // ===== 鉴权辅助 =====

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

    private static ResponseEntity<Map<String, Object>> notFound(String message) {
        Map<String, Object> result = new HashMap<>();
        result.put("code", -1);
        result.put("message", message);
        return ResponseEntity.status(404).body(result);
    }

    private static ResponseEntity<Map<String, Object>> error500(String message) {
        Map<String, Object> result = new HashMap<>();
        result.put("code", -1);
        result.put("message", message);
        return ResponseEntity.status(500).body(result);
    }

    private static ResponseEntity<Map<String, Object>> unauthorized(AuthException e) {
        Map<String, Object> result = new HashMap<>();
        result.put("code", -1);
        result.put("message", e.getMessage());
        return ResponseEntity.status(e.getHttpStatus()).body(result);
    }
}
