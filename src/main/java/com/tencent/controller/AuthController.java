package com.tencent.controller;

import com.tencent.dto.CreateUserRequest;
import com.tencent.dto.ResetPasswordRequest;
import com.tencent.dto.UpdateUserRequest;
import com.tencent.dto.LoginRequest;
import com.tencent.entity.SysUser;
import com.tencent.exception.AuthException;
import com.tencent.security.SecurityContext;
import com.tencent.service.AuthService;
import com.tencent.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 登录与用户管理。
 * <p>/api/auth/login 为唯一对外的公开接口；其余均需携带 Authorization: Bearer &lt;token&gt;。
 * 用户管理类接口（users）仅限超级管理员。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final UserService userService;

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody LoginRequest req) {
        String token = authService.login(req.getUsername(), req.getPassword());
        SysUser u = userService.findByUsername(req.getUsername());
        Map<String, Object> data = userData(u);
        data.put("token", token);
        return ok(data);
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(@RequestHeader(value = "Authorization", required = false) String authHeader) {
        authService.logout(extractToken(authHeader));
        return ok(null);
    }

    @GetMapping("/me")
    public Map<String, Object> me() {
        SysUser u = currentUser();
        return ok(userData(u));
    }

    @GetMapping("/users")
    public Map<String, Object> listUsers() {
        requireSuperAdmin();
        List<Map<String, Object>> data = userService.getAll().stream().map(this::userData).toList();
        Map<String, Object> result = ok(data);
        result.put("total", data.size());
        return result;
    }

    @PostMapping("/users")
    public Map<String, Object> createUser(@RequestBody CreateUserRequest req) {
        requireSuperAdmin();
        SysUser created = userService.createUser(
                req.getUsername(), req.getPassword(), req.getDisplayName(), req.getRole(), req.getBranchIds());
        return ok(userData(created));
    }

    @PutMapping("/users/{id}/enable")
    public Map<String, Object> setEnabled(@PathVariable String id, @RequestParam boolean enabled) {
        requireSuperAdmin();
        userService.setEnabled(id, enabled);
        return ok(null);
    }

    @DeleteMapping("/users/{id}")
    public Map<String, Object> deleteUser(@PathVariable String id) {
        requireSuperAdmin();
        userService.deleteUser(id);
        return ok(null);
    }

    @PutMapping("/users/{id}")
    public Map<String, Object> updateUser(@PathVariable String id, @RequestBody UpdateUserRequest req) {
        requireSuperAdmin();
        SysUser updated = userService.updateUser(id, req.getDisplayName(), req.getRole(), req.getBranchIds());
        return ok(userData(updated));
    }

    @PutMapping("/users/{id}/password")
    public Map<String, Object> resetPassword(@PathVariable String id, @RequestBody ResetPasswordRequest req) {
        requireSuperAdmin();
        userService.resetPassword(id, req.getPassword());
        return ok(null);
    }

    private SysUser currentUser() {
        SysUser u = SecurityContext.get();
        if (u == null) {
            throw new AuthException(401, "未登录");
        }
        return u;
    }

    private void requireSuperAdmin() {
        SysUser u = currentUser();
        if (!UserService.ROLE_SUPER_ADMIN.equals(u.getRole())) {
            throw new AuthException(403, "需要超级管理员权限");
        }
    }

    private String extractToken(String authHeader) {
        if (authHeader == null) {
            return null;
        }
        if (authHeader.startsWith("Bearer ")) {
            return authHeader.substring("Bearer ".length()).trim();
        }
        return authHeader.trim();
    }

    private Map<String, Object> userData(SysUser u) {
        Map<String, Object> m = new HashMap<>();
        if (u == null) {
            return m;
        }
        m.put("id", u.getId());
        m.put("username", u.getUsername());
        m.put("displayName", u.getDisplayName());
        m.put("role", u.getRole());
        m.put("branchIds", u.getBranchIds());
        m.put("enabled", u.isEnabled());
        m.put("isSuperAdmin", UserService.ROLE_SUPER_ADMIN.equals(u.getRole()));
        return m;
    }

    private Map<String, Object> ok(Object data) {
        Map<String, Object> r = new HashMap<>();
        r.put("code", 0);
        r.put("message", "ok");
        r.put("data", data);
        return r;
    }
}
