package com.tencent.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.entity.SysUser;
import com.tencent.exception.AuthException;
import com.tencent.security.PasswordHasher;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 后台用户存储（{@code data/users.json}）。与现有 WeWorkConfig / BranchCompany 一致的「本地文件表」方式。
 * <p>启动时不依赖任何数据库；首次启动若无超管则按环境变量（或随机生成）创建。</p>
 */
@Slf4j
@Service
public class UserService {

    public static final String ROLE_SUPER_ADMIN = "SUPER_ADMIN";
    public static final String ROLE_BRANCH_USER = "BRANCH_USER";

    private final ObjectMapper objectMapper;
    private final Path storePath;
    private final Object lock = new Object();
    private List<SysUser> users = new ArrayList<>();

    public UserService(ObjectMapper objectMapper,
                       @Value("${app.auth.store-path:data/users.json}") String storePathStr) {
        this.objectMapper = objectMapper;
        this.storePath = Path.of(storePathStr);
    }

    @PostConstruct
    public void init() {
        synchronized (lock) {
            try {
                Files.createDirectories(storePath.getParent());
                if (Files.exists(storePath)) {
                    byte[] bytes = Files.readAllBytes(storePath);
                    if (bytes.length > 0) {
                        List<SysUser> list = objectMapper.readValue(bytes, new TypeReference<>() {});
                        users = list != null ? new ArrayList<>(list) : new ArrayList<>();
                    }
                } else {
                    users = new ArrayList<>();
                    persistLocked();
                }
            } catch (IOException e) {
                throw new IllegalStateException("加载用户存储失败: " + storePath, e);
            }
        }
        bootstrapAdmin();
    }

    /** 启动时确保存在一个超管账号。 */
    private void bootstrapAdmin() {
        boolean hasSuper = users.stream()
                .anyMatch(u -> ROLE_SUPER_ADMIN.equals(u.getRole()) && u.isEnabled());
        if (hasSuper) {
            return;
        }
        String user = System.getenv("APP_BOOTSTRAP_ADMIN_USER");
        String pw = System.getenv("APP_BOOTSTRAP_ADMIN_PASSWORD");
        if (user == null || user.isBlank()) {
            user = "admin";
        }
        String generated = null;
        if (pw == null || pw.isBlank()) {
            generated = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            pw = generated;
        }
        SysUser admin = new SysUser();
        admin.setId(UUID.randomUUID().toString());
        admin.setUsername(user);
        admin.setPasswordHash(PasswordHasher.hash(pw));
        admin.setDisplayName("超级管理员");
        admin.setRole(ROLE_SUPER_ADMIN);
        admin.setBranchIds(new ArrayList<>());
        admin.setEnabled(true);
        admin.setCreateTime(LocalDateTime.now());
        admin.setUpdateTime(LocalDateTime.now());
        synchronized (lock) {
            users.add(admin);
            persistLocked();
        }
        if (generated != null) {
            log.warn("==================================================================");
            log.warn("首次启动已生成初始超级管理员 -> 用户名: {}, 密码: {}", user, generated);
            log.warn("请尽快登录后在「用户管理」中修改。此密码仅打印一次，不写入任何文件/日志外位置。");
            log.warn("==================================================================");
        } else {
            log.info("已使用环境变量 APP_BOOTSTRAP_ADMIN_USER/PASSWORD 确保超级管理员存在");
        }
    }

    /** 校验账号密码，成功返回用户（含完整信息），失败返回 null。 */
    public SysUser authenticate(String username, String password) {
        if (username == null || password == null) {
            return null;
        }
        SysUser u;
        synchronized (lock) {
            u = users.stream()
                    .filter(x -> x.getUsername().equals(username) && x.isEnabled())
                    .findFirst().orElse(null);
        }
        if (u == null) {
            return null;
        }
        if (!PasswordHasher.verify(password, u.getPasswordHash())) {
            return null;
        }
        return u;
    }

    public SysUser findByUsername(String username) {
        synchronized (lock) {
            return users.stream()
                    .filter(x -> x.getUsername().equals(username))
                    .findFirst().map(this::copy).orElse(null);
        }
    }

    public SysUser getById(String id) {
        synchronized (lock) {
            return users.stream().filter(x -> Objects.equals(x.getId(), id)).findFirst().map(this::copy).orElse(null);
        }
    }

    public List<SysUser> getAll() {
        synchronized (lock) {
            return users.stream().map(this::copy).collect(Collectors.toList());
        }
    }

    /** 超管创建用户。 */
    public SysUser createUser(String username, String password, String displayName,
                              String role, List<String> branchIds) {
        if (username == null || username.isBlank()) {
            throw new AuthException(400, "用户名不能为空");
        }
        if (password == null || password.length() < 6) {
            throw new AuthException(400, "密码至少 6 位");
        }
        if (!ROLE_SUPER_ADMIN.equals(role) && !ROLE_BRANCH_USER.equals(role)) {
            throw new AuthException(400, "角色非法");
        }
        if (ROLE_BRANCH_USER.equals(role) && (branchIds == null || branchIds.isEmpty())) {
            throw new AuthException(400, "分公司用户必须分配至少一个分公司");
        }
        synchronized (lock) {
            if (users.stream().anyMatch(x -> x.getUsername().equals(username))) {
                throw new AuthException(400, "用户名已存在");
            }
            SysUser u = new SysUser();
            u.setId(UUID.randomUUID().toString());
            u.setUsername(username);
            u.setPasswordHash(PasswordHasher.hash(password));
            u.setDisplayName(displayName == null || displayName.isBlank() ? username : displayName);
            u.setRole(role);
            u.setBranchIds(branchIds == null ? new ArrayList<>() : new ArrayList<>(branchIds));
            u.setEnabled(true);
            u.setCreateTime(LocalDateTime.now());
            u.setUpdateTime(LocalDateTime.now());
            users.add(u);
            persistLocked();
            return copy(u);
        }
    }

    public void setEnabled(String id, boolean enabled) {
        synchronized (lock) {
            SysUser u = users.stream().filter(x -> Objects.equals(x.getId(), id))
                    .findFirst().orElseThrow(() -> new AuthException(404, "用户不存在"));
            u.setEnabled(enabled);
            u.setUpdateTime(LocalDateTime.now());
            persistLocked();
        }
    }

    /** 超管编辑用户（显示名 / 角色 / 分公司）。传 null 的字段保持不变。 */
    public SysUser updateUser(String id, String displayName, String role, List<String> branchIds) {
        if (role != null && !ROLE_SUPER_ADMIN.equals(role) && !ROLE_BRANCH_USER.equals(role)) {
            throw new AuthException(400, "角色非法");
        }
        if (ROLE_BRANCH_USER.equals(role) && (branchIds == null || branchIds.isEmpty())) {
            throw new AuthException(400, "分公司用户必须分配至少一个分公司");
        }
        synchronized (lock) {
            SysUser u = users.stream().filter(x -> Objects.equals(x.getId(), id))
                    .findFirst().orElseThrow(() -> new AuthException(404, "用户不存在"));
            if (displayName != null && !displayName.isBlank()) {
                u.setDisplayName(displayName);
            }
            if (role != null) {
                u.setRole(role);
                if (ROLE_SUPER_ADMIN.equals(role)) {
                    u.setBranchIds(new ArrayList<>());
                }
            }
            if (branchIds != null) {
                u.setBranchIds(new ArrayList<>(branchIds));
            }
            u.setUpdateTime(LocalDateTime.now());
            persistLocked();
            return copy(u);
        }
    }

    /** 超管重置用户密码。 */
    public void resetPassword(String id, String newPassword) {
        if (newPassword == null || newPassword.length() < 6) {
            throw new AuthException(400, "密码至少 6 位");
        }
        synchronized (lock) {
            SysUser u = users.stream().filter(x -> Objects.equals(x.getId(), id))
                    .findFirst().orElseThrow(() -> new AuthException(404, "用户不存在"));
            u.setPasswordHash(PasswordHasher.hash(newPassword));
            u.setUpdateTime(LocalDateTime.now());
            persistLocked();
        }
    }

    public void deleteUser(String id) {
        synchronized (lock) {
            if (!users.removeIf(x -> Objects.equals(x.getId(), id))) {
                throw new AuthException(404, "用户不存在");
            }
            persistLocked();
        }
    }

    private void persistLocked() {
        try {
            Files.createDirectories(storePath.getParent());
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(storePath.toFile(), users);
        } catch (IOException e) {
            throw new IllegalStateException("写用户存储失败: " + storePath, e);
        }
    }

    /** 复制并脱敏（不携带 passwordHash）。 */
    private SysUser copy(SysUser src) {
        SysUser c = new SysUser();
        c.setId(src.getId());
        c.setUsername(src.getUsername());
        c.setPasswordHash(null);
        c.setDisplayName(src.getDisplayName());
        c.setRole(src.getRole());
        c.setBranchIds(src.getBranchIds() == null ? new ArrayList<>() : new ArrayList<>(src.getBranchIds()));
        c.setEnabled(src.isEnabled());
        c.setCreateTime(src.getCreateTime());
        c.setUpdateTime(src.getUpdateTime());
        return c;
    }
}
