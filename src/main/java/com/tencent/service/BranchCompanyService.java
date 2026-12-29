package com.tencent.service;

import com.tencent.db.LocalDbService;
import com.tencent.entity.BranchCompany;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

@Slf4j
@Service
public class BranchCompanyService {

    public static final String DEFAULT_BRANCH_NAME = "示例甲公司";

    private static final String ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final LocalDbService localDbService;
    private final Path storePath;
    private final Object lock = new Object();
    private List<BranchCompany> branches = new ArrayList<>();
    private long appliedStoreMtimeMs = Long.MIN_VALUE;

    public BranchCompanyService(
            LocalDbService localDbService,
            @Value("${wework.branch.store-path:data/branch-companies.json}") String storePathStr) {
        this.localDbService = localDbService;
        this.storePath = Path.of(storePathStr);
    }

    public void init() throws IOException {
        synchronized (lock) {
            Files.createDirectories(storePath.getParent());
            if (Files.exists(storePath)) {
                branches = localDbService.readBranchCompanies(storePath);
                normalizeAllInPlace(branches);
            } else {
                branches = new ArrayList<>();
                BranchCompany defaultBranch = newDefaultBranch(DEFAULT_BRANCH_NAME, null, null, 443);
                branches.add(defaultBranch);
                persistLocked();
                log.info("[分公司] 已创建默认主体 name={} id={}（domain 空，直连腾讯）", defaultBranch.getName(), defaultBranch.getId());
            }
            captureStoreMtimeLocked();
        }
    }

    /**
     * 确保存在默认「示例甲公司」并返回其 id；若文件为空则写入默认条目。
     */
    public String ensureDefaultBranchId() {
        synchronized (lock) {
            BranchCompany existing = branches.stream()
                    .filter(b -> DEFAULT_BRANCH_NAME.equals(b.getName()))
                    .findFirst()
                    .orElse(null);
            if (existing != null) {
                return existing.getId();
            }
            if (branches.isEmpty()) {
                BranchCompany defaultBranch = newDefaultBranch(DEFAULT_BRANCH_NAME, null, null, 443);
                branches.add(defaultBranch);
                persistLocked();
                return defaultBranch.getId();
            }
            return branches.get(0).getId();
        }
    }

    public List<BranchCompany> getAllBranches() {
        synchronized (lock) {
            return branches.stream().map(this::copy).collect(Collectors.toList());
        }
    }

    public BranchCompany getById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        synchronized (lock) {
            return branches.stream()
                    .filter(b -> Objects.equals(b.getId(), id.trim()))
                    .findFirst()
                    .map(this::copy)
                    .orElse(null);
        }
    }

    public BranchCompany requireEnabled(String id) {
        BranchCompany b = getById(id);
        if (b == null) {
            throw new IllegalArgumentException("分公司主体不存在: " + id);
        }
        if (!Boolean.TRUE.equals(b.getEnabled())) {
            throw new IllegalArgumentException("分公司主体已禁用: " + id);
        }
        return b;
    }

    public BranchCompany resolveForHttpRouting(String branchId, String tenantLabel) {
        String effectiveId = branchId;
        if (effectiveId == null || effectiveId.isBlank()) {
            effectiveId = ensureDefaultBranchId();
            log.warn("[分公司路由] 企微={} branchId 为空，回退默认主体 id={}", tenantLabel, effectiveId);
        }
        BranchCompany branch = getById(effectiveId.trim());
        if (branch == null) {
            log.error(
                    "[分公司路由] 企微={} branchId={} 对应主体不存在，跳过 HTTP 调用（禁止回退直连腾讯）",
                    tenantLabel,
                    effectiveId);
            return null;
        }
        if (!Boolean.TRUE.equals(branch.getEnabled())) {
            log.warn("[分公司路由] 企微={} branchId={} 主体已禁用，跳过 HTTP 调用", tenantLabel, effectiveId);
            return null;
        }
        return branch;
    }

    /**
     * 所属分公司存在且启用时，才允许注册存档定时任务。
     */
    public boolean isBranchSchedulable(String branchId, String tenantLabel) {
        String effectiveId = branchId;
        if (effectiveId == null || effectiveId.isBlank()) {
            effectiveId = ensureDefaultBranchId();
        }
        BranchCompany branch = getById(effectiveId.trim());
        if (branch == null) {
            log.error(
                    "[分公司路由] 跳过定时任务注册：企微={} branchId={} 对应主体不存在",
                    tenantLabel,
                    effectiveId);
            return false;
        }
        if (!Boolean.TRUE.equals(branch.getEnabled())) {
            log.warn("[分公司路由] 跳过定时任务注册：企微={} branchId={} 主体已禁用", tenantLabel, effectiveId);
            return false;
        }
        return true;
    }

    /** 去掉协议、路径与尾部斜杠，仅保留 hostname。空白返回 null。 */
    public static String normalizeDomain(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        if (s.regionMatches(true, 0, "https://", 0, 8)) {
            s = s.substring(8);
        } else if (s.regionMatches(true, 0, "http://", 0, 7)) {
            s = s.substring(7);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        s = s.replaceAll("/+$", "").trim();
        return s.isEmpty() ? null : s;
    }

    public BranchCompany addBranch(BranchCompany input) {
        Objects.requireNonNull(input, "branch");
        if (input.getName() == null || input.getName().isBlank()) {
            throw new IllegalArgumentException("主体公司名称不能为空");
        }
        BranchCompany result;
        synchronized (lock) {
            BranchCompany b = new BranchCompany();
            b.setId(generateUniqueId());
            b.setName(input.getName().trim());
            applyRoutingFields(b, input);
            b.setEnabled(input.getEnabled() != null ? input.getEnabled() : Boolean.TRUE);
            LocalDateTime now = LocalDateTime.now();
            b.setCreateTime(now);
            b.setUpdateTime(now);
            branches.add(copy(b));
            persistLocked();
            result = copy(b);
        }
        return result;
    }

    public BranchCompany updateBranch(String id, BranchCompany patch) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(patch, "patch");
        BranchCompany result;
        synchronized (lock) {
            BranchCompany existing = branches.stream()
                    .filter(b -> Objects.equals(b.getId(), id))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("分公司主体不存在: " + id));
            if (patch.getName() != null && !patch.getName().isBlank()) {
                existing.setName(patch.getName().trim());
            }
            if (patch.getDomain() != null) {
                existing.setDomain(patch.getDomain().isBlank() ? null : normalizeDomain(patch.getDomain()));
            }
            if (patch.getIp() != null) {
                existing.setIp(patch.getIp().isBlank() ? null : patch.getIp().trim());
            }
            if (patch.getPort() != null) {
                existing.setPort(patch.getPort() > 0 ? patch.getPort() : 80);
            }
            if (patch.getProxyUser() != null) {
                existing.setProxyUser(patch.getProxyUser().isBlank() ? null : patch.getProxyUser().trim());
            }
            if (patch.getProxyPassword() != null) {
                existing.setProxyPassword(patch.getProxyPassword().isBlank() ? null : patch.getProxyPassword());
            }
            if (patch.getEnabled() != null) {
                existing.setEnabled(patch.getEnabled());
            }
            existing.setUpdateTime(LocalDateTime.now());
            persistLocked();
            result = copy(existing);
        }
        return result;
    }

    public void deleteBranch(String id) {
        synchronized (lock) {
            boolean removed = branches.removeIf(b -> Objects.equals(b.getId(), id));
            if (!removed) {
                throw new IllegalArgumentException("分公司主体不存在: " + id);
            }
            if (branches.isEmpty()) {
                throw new IllegalArgumentException("至少保留一个分公司主体");
            }
            persistLocked();
        }
    }

    private BranchCompany newDefaultBranch(String name, String domain, String ip, int port) {
        BranchCompany b = new BranchCompany();
        b.setId(generateUniqueId());
        b.setName(name);
        b.setDomain(domain);
        b.setIp(ip);
        b.setPort(port);
        b.setEnabled(Boolean.TRUE);
        LocalDateTime now = LocalDateTime.now();
        b.setCreateTime(now);
        b.setUpdateTime(now);
        return b;
    }

    private void applyRoutingFields(BranchCompany target, BranchCompany source) {
        if (source.getDomain() != null && !source.getDomain().isBlank()) {
            target.setDomain(normalizeDomain(source.getDomain()));
        } else {
            target.setDomain(null);
        }
        if (source.getIp() != null && !source.getIp().isBlank()) {
            target.setIp(source.getIp().trim());
        }
        target.setPort(source.getPort() != null && source.getPort() > 0 ? source.getPort() : 80);
    }

    private void normalizeAllInPlace(List<BranchCompany> list) {
        for (BranchCompany b : list) {
            if (b.getEnabled() == null) {
                b.setEnabled(Boolean.TRUE);
            }
            if (b.getPort() == null || b.getPort() <= 0) {
                b.setPort(80);
            }
            if (b.getDomain() != null && !b.getDomain().isBlank()) {
                b.setDomain(normalizeDomain(b.getDomain()));
            }
        }
    }

    private String generateUniqueId() {
        for (int attempt = 0; attempt < 100; attempt++) {
            String id = randomId6();
            boolean clash = branches.stream().anyMatch(b -> Objects.equals(b.getId(), id));
            if (!clash) {
                return id;
            }
        }
        throw new IllegalStateException("无法生成唯一 6 位分公司 id");
    }

    private static String randomId6() {
        StringBuilder sb = new StringBuilder(6);
        for (int i = 0; i < 6; i++) {
            sb.append(ID_ALPHABET.charAt(RANDOM.nextInt(ID_ALPHABET.length())));
        }
        return sb.toString();
    }

    private BranchCompany copy(BranchCompany src) {
        BranchCompany c = new BranchCompany();
        c.setId(src.getId());
        c.setName(src.getName());
        c.setDomain(src.getDomain());
        c.setIp(src.getIp());
        c.setPort(src.getPort());
        c.setProxyUser(src.getProxyUser());
        c.setProxyPassword(src.getProxyPassword());
        c.setEnabled(src.getEnabled());
        c.setCreateTime(src.getCreateTime());
        c.setUpdateTime(src.getUpdateTime());
        return c;
    }

    private void persistLocked() {
        try {
            localDbService.writeBranchCompanies(storePath, branches);
            captureStoreMtimeLocked();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void captureStoreMtimeLocked() {
        try {
            if (Files.exists(storePath)) {
                appliedStoreMtimeMs = Files.getLastModifiedTime(storePath).toMillis();
            }
        } catch (IOException e) {
            log.warn("[分公司] 无法读取配置文件修改时间 path={}", storePath.toAbsolutePath().normalize(), e);
        }
    }
}
