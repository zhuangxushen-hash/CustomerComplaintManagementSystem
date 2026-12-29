package com.tencent.service;

import com.tencent.db.LocalDbService;
import com.tencent.dto.WeWorkConfigOpsUpdateRequest;
import com.tencent.entity.WeWorkConfig;
import com.tencent.entity.BranchCompany;
import com.tencent.event.WeWorkConfigsChangedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
public class WeWorkConfigService {

    private static final int DEFAULT_REPLY_TIMEOUT_MINUTES = 120;
    private static final int MAX_REPLY_TIMEOUT_MINUTES = 8760 * 60;

    private final LocalDbService localDbService;
    private final Path storePath;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final BranchCompanyService branchCompanyService;
    private final Object lock = new Object();
    private List<WeWorkConfig> configs = new ArrayList<>();

    /** 已与应用内存对齐的 {@link #storePath} 修改时间；用于检测外部直接改 JSON 时的热加载 */
    private long appliedStoreMtimeMs = Long.MIN_VALUE;

    public WeWorkConfigService(
            LocalDbService localDbService,
            @Value("${wework.config.store-path:data/wework-configs.json}") String storePathStr,
            ApplicationEventPublisher applicationEventPublisher,
            BranchCompanyService branchCompanyService) {
        this.localDbService = localDbService;
        this.storePath = Path.of(storePathStr);
        this.applicationEventPublisher = applicationEventPublisher;
        this.branchCompanyService = branchCompanyService;
    }

    /**
     * 在 {@link BranchCompanyService#init()} 之后调用：加载企微配置并将无 branchId 的条目挂到默认「示例甲公司」。
     */
    public void initAfterBranches() throws IOException {
        synchronized (lock) {
            Files.createDirectories(storePath.getParent());
            if (Files.exists(storePath)) {
                configs = localDbService.readWeWorkConfigs(storePath);
                boolean migratePersist = migrateLoadedConfigsInPlace(configs);
                migratePersist |= assignDefaultBranchIdIfMissing(configs);
                if (migratePersist && !configs.isEmpty()) {
                    persistLocked();
                } else {
                    captureStoreMtimeLocked();
                }
            } else {
                configs = new ArrayList<>();
                persistLocked();
            }
        }
    }

    /**
     * 检测 {@code wework-configs.json} 是否在本进程外被修改；若是则重新读盘并替换内存列表。
     * 通过 API 保存时会同步更新 {@link #appliedStoreMtimeMs}，正常调用不会产生额外读盘。
     *
     * @return 是否完成了一次重载
     */
    public boolean reloadFromDiskIfChanged() {
        long mtime;
        try {
            if (!Files.exists(storePath)) {
                return false;
            }
            mtime = Files.getLastModifiedTime(storePath).toMillis();
        } catch (IOException e) {
            log.warn("[WeWorkConfig] 读取配置文件修改时间失败 path={}", storePath.toAbsolutePath().normalize(), e);
            return false;
        }
        if (mtime == appliedStoreMtimeMs) {
            return false;
        }
        synchronized (lock) {
            try {
                long mtime2 = Files.getLastModifiedTime(storePath).toMillis();
                if (mtime2 == appliedStoreMtimeMs) {
                    return false;
                }
                List<WeWorkConfig> next = localDbService.readWeWorkConfigs(storePath);
                boolean migratePersist = migrateLoadedConfigsInPlace(next);
                migratePersist |= assignDefaultBranchIdIfMissing(next);
                configs = next;
                if (migratePersist && !configs.isEmpty()) {
                    persistLocked();
                } else {
                    captureStoreMtimeLocked();
                }
                log.info("[WeWorkConfig] 已从磁盘重载企业微信配置 path={} 条数={}", storePath.toAbsolutePath().normalize(), configs.size());
                return true;
            } catch (IOException e) {
                log.warn("[WeWorkConfig] 重载配置文件失败 path={}", storePath.toAbsolutePath().normalize(), e);
                return false;
            }
        }
    }

    /** 与 {@link #init()} / {@link #reloadFromDiskIfChanged()} 共用：就地补齐默认值并判断是否需要写回。 */
    private boolean migrateLoadedConfigsInPlace(List<WeWorkConfig> list) {
        boolean migratePersist = false;
        for (WeWorkConfig c : list) {
            boolean hadLegacyHours = c.getLegacyReplyTimeoutHours() != null;
            if (c.getEnabled() == null) {
                c.setEnabled(Boolean.TRUE);
            }
            if (hadLegacyHours
                    || c.getReplyTimeoutMinutes() == null
                    || c.getNotifyUserIds() == null
                    || c.getReplyTimeoutNotifyEnabled() == null) {
                migratePersist = true;
            }
            migrateReplyAndNotifyDefaults(c);
        }
        return migratePersist;
    }

    /** 无 branchId 的配置挂到默认「示例甲公司」。 */
    private boolean assignDefaultBranchIdIfMissing(List<WeWorkConfig> list) {
        String defaultBranchId = branchCompanyService.ensureDefaultBranchId();
        boolean changed = false;
        for (WeWorkConfig c : list) {
            if (c.getBranchId() == null || c.getBranchId().isBlank()) {
                c.setBranchId(defaultBranchId);
                changed = true;
            }
        }
        return changed;
    }

    private void captureStoreMtimeLocked() {
        try {
            if (Files.exists(storePath)) {
                appliedStoreMtimeMs = Files.getLastModifiedTime(storePath).toMillis();
            }
        } catch (IOException e) {
            log.warn("[WeWorkConfig] 无法读取配置文件修改时间 path={}", storePath.toAbsolutePath().normalize(), e);
        }
    }

    private void persistLocked() {
        try {
            localDbService.writeWeWorkConfigs(storePath, configs);
            captureStoreMtimeLocked();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public List<WeWorkConfig> getAllConfigs() {
        synchronized (lock) {
            return configs.stream().map(this::copy).collect(Collectors.toList());
        }
    }

    /**
     * 按 corpid 查分公司配置（问答库渲染占位符、反查租户 ID 时使用）。
     *
     * <p>历史上同一 corpid 可能存在多条重复配置（如示例乙 e322c1），此处取第一条即可——
     * 它们的 branchId 相同，不影响租户归属与联系人取值。</p>
     *
     * @return 未找到返回 {@code null}
     */
    public WeWorkConfig findByCorpid(String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return null;
        }
        String target = corpid.trim();
        synchronized (lock) {
            for (WeWorkConfig c : configs) {
                if (target.equals(c.getCorpid())) {
                    return copy(c);
                }
            }
            return null;
        }
    }

    /**
     * 按 corpid 查「启用中」的分公司配置，用于签名 / 发消息等必须有正确 agentId 的场景。
     *
     * <p>与 {@link #findByCorpid} 的区别：历史数据里同一 corpid 可能存在多条重复配置，
     * 且<strong>第一条未必是启用的</strong>（如示例乙 wwdemo0000000001 首条 enabled=false 且 agentId 不同）。
     * 本方法优先返回 enabled=true 且 agentId 非空的那条，全部未启用时才兜底返回第一条。</p>
     *
     * @return 未找到返回 {@code null}
     */
    public WeWorkConfig findEnabledByCorpid(String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return null;
        }
        synchronized (lock) {
            WeWorkConfig picked = pickEnabled(configs, corpid.trim());
            return picked == null ? null : copy(picked);
        }
    }

    /**
     * 从配置列表中按 corpid 选「启用且有 agentId」的那条；都没有时兜底第一条。
     *
     * <p>抽成静态纯函数便于单测：历史数据里同一 corpid 可能有多条（如示例乙 e322c1 三条，
     * 首条 enabled=false 且 agentId 不同），不能盲取第一条。</p>
     */
    static WeWorkConfig pickEnabled(java.util.List<WeWorkConfig> list, String corpid) {
        if (list == null || corpid == null || corpid.isBlank()) {
            return null;
        }
        WeWorkConfig fallback = null;
        for (WeWorkConfig c : list) {
            if (!corpid.equals(c.getCorpid())) {
                continue;
            }
            if (fallback == null) {
                fallback = c;
            }
            boolean enabled = Boolean.TRUE.equals(c.getEnabled());
            boolean hasAgent = c.getAgentId() != null && !c.getAgentId().isBlank();
            if (enabled && hasAgent) {
                return c;
            }
        }
        return fallback;
    }

    /**
     * 反查 corpid 所属的租户 ID（{@code BranchCompany.id}）。
     *
     * <p>这是租户维度的唯一真源：不接受前端传值，避免伪造他租户 ID 越权读取知识库。</p>
     *
     * @return 未找到返回 {@code null}
     */
    public String findBranchIdByCorpid(String corpid) {
        WeWorkConfig c = findByCorpid(corpid);
        return c == null ? null : c.getBranchId();
    }

    public List<WeWorkConfig> getConfigsByBranchId(String branchId) {
        if (branchId == null || branchId.isBlank()) {
            return getAllConfigs();
        }
        String bid = branchId.trim();
        synchronized (lock) {
            return configs.stream()
                    .filter(c -> Objects.equals(c.getBranchId(), bid))
                    .map(this::copy)
                    .collect(Collectors.toList());
        }
    }

    public int countByBranchId(String branchId) {
        if (branchId == null || branchId.isBlank()) {
            return 0;
        }
        synchronized (lock) {
            return (int) configs.stream().filter(c -> Objects.equals(c.getBranchId(), branchId.trim())).count();
        }
    }

    public List<WeWorkConfig> getEnabledConfigs() {
        synchronized (lock) {
            return configs.stream()
                    .filter(c -> Boolean.TRUE.equals(c.getEnabled()))
                    .filter(this::isBranchSchedulableForConfig)
                    .map(this::copy)
                    .collect(Collectors.toList());
        }
    }

    private boolean isBranchSchedulableForConfig(WeWorkConfig c) {
        String bid = c.getBranchId();
        if (bid == null || bid.isBlank()) {
            bid = branchCompanyService.ensureDefaultBranchId();
        }
        BranchCompany branch = branchCompanyService.getById(bid.trim());
        return branch != null && Boolean.TRUE.equals(branch.getEnabled());
    }

    public WeWorkConfig getConfigById(String id) {
        synchronized (lock) {
            return configs.stream().filter(c -> Objects.equals(c.getId(), id))
                    .findFirst().map(this::copy).orElse(null);
        }
    }

    public WeWorkConfig addConfig(WeWorkConfig config) {
        Objects.requireNonNull(config, "config");
        if (config.getCorpid() == null || config.getCorpid().isBlank()) {
            throw new IllegalArgumentException("corpid 不能为空");
        }
        if (config.getBranchId() == null || config.getBranchId().isBlank()) {
            throw new IllegalArgumentException("branchId 不能为空");
        }
        branchCompanyService.requireEnabled(config.getBranchId().trim());
        WeWorkConfig result;
        synchronized (lock) {
            if (config.getId() == null || config.getId().isBlank()) {
                config.setId(UUID.randomUUID().toString());
            } else if (configs.stream().anyMatch(c -> Objects.equals(c.getId(), config.getId()))) {
                throw new IllegalArgumentException("配置 ID 已存在: " + config.getId());
            }
            if (config.getEnabled() == null) {
                config.setEnabled(Boolean.TRUE);
            }
            normalizePrivateKeyFields(config);
            normalizeSecrets(config);
            config.setGroupJumpHost(GroupJumpHostResolver.normalizeHost(config.getGroupJumpHost()));
            normalizeReplyAndNotify(config);
            if (config.getSessionArchiveSecret() == null || config.getSessionArchiveSecret().isBlank()) {
                throw new IllegalArgumentException("sessionArchiveSecret（会话存档秘钥）不能为空");
            }
            LocalDateTime now = LocalDateTime.now();
            config.setCreateTime(now);
            config.setUpdateTime(now);
            configs.add(copy(config));
            persistLocked();
            result = copy(config);
        }
        applicationEventPublisher.publishEvent(new WeWorkConfigsChangedEvent());
        return result;
    }

    public WeWorkConfig updateConfig(String id, WeWorkConfig patch) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(patch, "patch");
        WeWorkConfig result;
        synchronized (lock) {
            WeWorkConfig existing = configs.stream()
                    .filter(c -> Objects.equals(c.getId(), id))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("配置不存在: " + id));
            if (patch.getName() != null) {
                existing.setName(patch.getName());
            }
            if (patch.getCorpid() != null && !patch.getCorpid().isBlank()) {
                existing.setCorpid(patch.getCorpid());
            }
            if (patch.getBranchId() != null && !patch.getBranchId().isBlank()) {
                branchCompanyService.requireEnabled(patch.getBranchId().trim());
                existing.setBranchId(patch.getBranchId().trim());
            }
            if (patch.getSessionArchiveSecret() != null && !patch.getSessionArchiveSecret().isBlank()) {
                existing.setSessionArchiveSecret(patch.getSessionArchiveSecret().trim());
            }
            existing.setTimeout(patch.getTimeout());
            existing.setLimit(patch.getLimit());
            if (patch.getEnabled() != null) {
                existing.setEnabled(patch.getEnabled());
            }
            if (patch.getPrivateKeyPem() != null) {
                String pem = patch.getPrivateKeyPem().trim();
                existing.setPrivateKeyPem(pem.isEmpty() ? null : pem);
            }
            if (patch.getGroupInfoSecret() != null) {
                String gs = patch.getGroupInfoSecret().trim();
                existing.setGroupInfoSecret(gs.isEmpty() ? null : gs);
            }
            if (patch.getAgentId() != null) {
                String aid = patch.getAgentId().trim();
                existing.setAgentId(aid.isEmpty() ? null : aid);
            }
            // 跳群可信域名：null=不修改，空串=清除（清除后回退 application.yml 映射）
            if (patch.getGroupJumpHost() != null) {
                existing.setGroupJumpHost(GroupJumpHostResolver.normalizeHost(patch.getGroupJumpHost()));
            }
            // 播报专用应用凭据：AgentId 留空=清除，Secret 留空=不修改（与群信息秘钥一致）
            if (patch.getDigestAgentId() != null) {
                String did = patch.getDigestAgentId().trim();
                existing.setDigestAgentId(did.isEmpty() ? null : did);
            }
            if (patch.getDigestSecret() != null && !patch.getDigestSecret().isBlank()) {
                existing.setDigestSecret(patch.getDigestSecret().trim());
            }
            if (patch.getReplyTimeoutMinutes() != null) {
                int m = patch.getReplyTimeoutMinutes();
                if (m < 1) {
                    throw new IllegalArgumentException("replyTimeoutMinutes（超时回复时间）须 ≥ 1 分钟");
                }
                existing.setReplyTimeoutMinutes(Math.min(m, MAX_REPLY_TIMEOUT_MINUTES));
            } else if (patch.getLegacyReplyTimeoutHours() != null) {
                int h = patch.getLegacyReplyTimeoutHours();
                if (h < 1) {
                    throw new IllegalArgumentException("replyTimeoutHours（超时回复时间）须 ≥ 1 小时");
                }
                existing.setReplyTimeoutMinutes(Math.min(h * 60, MAX_REPLY_TIMEOUT_MINUTES));
            }
            if (patch.getNotifyUserIds() != null) {
                existing.setNotifyUserIds(normalizeUserIdList(patch.getNotifyUserIds()));
            }
            if (patch.getReplyTimeoutNotifyEnabled() != null) {
                existing.setReplyTimeoutNotifyEnabled(patch.getReplyTimeoutNotifyEnabled());
            }
            if (patch.getMessageTypes() != null) {
                existing.setMessageTypes(normalizeMessageTypes(patch.getMessageTypes()));
            }
            existing.setUpdateTime(LocalDateTime.now());
            persistLocked();
            result = copy(existing);
        }
        applicationEventPublisher.publishEvent(new WeWorkConfigsChangedEvent());
        return result;
    }

    /**
     * 运营侧仅更新名称、回复超时、通知人员（不影响 corpid、秘钥、拉取参数等）。
     */
    public WeWorkConfig updateConfigOps(String id, WeWorkConfigOpsUpdateRequest req) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(req, "req");
        WeWorkConfig result;
        synchronized (lock) {
            WeWorkConfig existing = configs.stream()
                    .filter(c -> Objects.equals(c.getId(), id))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("配置不存在: " + id));
            if (req.getName() != null) {
                String n = req.getName().trim();
                if (n.isEmpty()) {
                    throw new IllegalArgumentException("显示名称不能为空");
                }
                existing.setName(n);
            }
            if (req.getReplyTimeoutMinutes() != null) {
                int m = req.getReplyTimeoutMinutes();
                if (m < 1) {
                    throw new IllegalArgumentException("replyTimeoutMinutes（超时回复时间）须 ≥ 1 分钟");
                }
                existing.setReplyTimeoutMinutes(Math.min(m, MAX_REPLY_TIMEOUT_MINUTES));
            }
            if (req.getNotifyUserIds() != null) {
                existing.setNotifyUserIds(normalizeUserIdList(req.getNotifyUserIds()));
            }
            if (req.getReplyTimeoutNotifyEnabled() != null) {
                existing.setReplyTimeoutNotifyEnabled(req.getReplyTimeoutNotifyEnabled());
            }
            // 销售负责人联系方式：null 表示不修改，空串表示清空（问答库会据此降级到兜底话术）
            if (req.getSalesName() != null) {
                existing.setSalesName(blankToNull(req.getSalesName()));
            }
            if (req.getSalesPhone() != null) {
                existing.setSalesPhone(blankToNull(req.getSalesPhone()));
            }
            if (req.getSalesWechat() != null) {
                existing.setSalesWechat(blankToNull(req.getSalesWechat()));
            }
            if (req.getSalesNote() != null) {
                existing.setSalesNote(blankToNull(req.getSalesNote()));
            }
            if (req.getServicePhone() != null) {
                existing.setServicePhone(blankToNull(req.getServicePhone()));
            }
            if (req.getMessageTypes() != null) {
                existing.setMessageTypes(normalizeMessageTypes(req.getMessageTypes()));
            }
            existing.setUpdateTime(LocalDateTime.now());
            persistLocked();
            result = copy(existing);
        }
        applicationEventPublisher.publishEvent(new WeWorkConfigsChangedEvent());
        return result;
    }

    public void deleteConfig(String id) {
        synchronized (lock) {
            boolean removed = configs.removeIf(c -> Objects.equals(c.getId(), id));
            if (!removed) {
                throw new IllegalArgumentException("配置不存在: " + id);
            }
            persistLocked();
        }
        applicationEventPublisher.publishEvent(new WeWorkConfigsChangedEvent());
    }

    public void toggleConfig(String id, boolean enabled) {
        synchronized (lock) {
            WeWorkConfig existing = configs.stream()
                    .filter(c -> Objects.equals(c.getId(), id))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("配置不存在: " + id));
            existing.setEnabled(Boolean.valueOf(enabled));
            existing.setUpdateTime(LocalDateTime.now());
            persistLocked();
        }
        applicationEventPublisher.publishEvent(new WeWorkConfigsChangedEvent());
    }

    public int getConfigCount() {
        synchronized (lock) {
            return configs.size();
        }
    }

    public int getEnabledConfigCount() {
        synchronized (lock) {
            return (int) configs.stream().filter(c -> Boolean.TRUE.equals(c.getEnabled())).count();
        }
    }

    private WeWorkConfig copy(WeWorkConfig src) {
        WeWorkConfig c = new WeWorkConfig();
        c.setId(src.getId());
        c.setName(src.getName());
        c.setBranchId(src.getBranchId());
        c.setCorpid(src.getCorpid());
        c.setSessionArchiveSecret(src.getSessionArchiveSecret());
        c.setGroupInfoSecret(src.getGroupInfoSecret());
        c.setAgentId(src.getAgentId());
        c.setGroupJumpHost(src.getGroupJumpHost());
        c.setDigestAgentId(src.getDigestAgentId());
        c.setDigestSecret(src.getDigestSecret());
        c.setReplyTimeoutMinutes(effectiveReplyTimeoutMinutes(src.getReplyTimeoutMinutes()));
        c.setReplyTimeoutNotifyEnabled(
                src.getReplyTimeoutNotifyEnabled() != null ? src.getReplyTimeoutNotifyEnabled() : Boolean.TRUE);
        c.setNotifyUserIds(
                src.getNotifyUserIds() == null ? new ArrayList<>() : new ArrayList<>(src.getNotifyUserIds()));
        c.setSalesName(src.getSalesName());
        c.setSalesPhone(src.getSalesPhone());
        c.setSalesWechat(src.getSalesWechat());
        c.setSalesNote(src.getSalesNote());
        c.setServicePhone(src.getServicePhone());
        c.setMessageTypes(src.getMessageTypes());
        c.setTimeout(src.getTimeout());
        c.setLimit(src.getLimit());
        c.setPrivateKeyPem(src.getPrivateKeyPem());
        c.setEnabled(src.getEnabled() != null ? src.getEnabled() : Boolean.TRUE);
        c.setCreateTime(src.getCreateTime());
        c.setUpdateTime(src.getUpdateTime());
        return c;
    }

    /** 空白字符串视为「未配置」，统一存 null：问答库据此把含占位符的条目降级到兜底话术。 */
    private static String blankToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /** 归一化 messageTypes：只保留 ALERT/DAILY，去空白/大写/去重/固定顺序。空则返回空串（=两种都开）。 */
    private static String normalizeMessageTypes(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        java.util.Set<String> types = new java.util.LinkedHashSet<>();
        for (String s : raw.split(",")) {
            String v = s == null ? "" : s.trim().toUpperCase();
            if ("ALERT".equals(v) || "DAILY".equals(v)) {
                types.add(v);
            }
        }
        // 固定顺序 ALERT,DAILY 便于比较
        java.util.List<String> ordered = new java.util.ArrayList<>();
        if (types.contains("ALERT")) ordered.add("ALERT");
        if (types.contains("DAILY")) ordered.add("DAILY");
        return String.join(",", ordered);
    }

    /** 入库前规整：空白视为未配置 */
    private static void normalizePrivateKeyFields(WeWorkConfig c) {
        if (c == null) {
            return;
        }
        if (c.getPrivateKeyPem() != null) {
            String pem = c.getPrivateKeyPem().trim();
            c.setPrivateKeyPem(pem.isEmpty() ? null : pem);
        }
    }

    private static void normalizeSecrets(WeWorkConfig c) {
        if (c == null) {
            return;
        }
        if (c.getSessionArchiveSecret() != null) {
            String s = c.getSessionArchiveSecret().trim();
            c.setSessionArchiveSecret(s.isEmpty() ? null : s);
        }
        if (c.getGroupInfoSecret() != null) {
            String g = c.getGroupInfoSecret().trim();
            c.setGroupInfoSecret(g.isEmpty() ? null : g);
        }
        if (c.getAgentId() != null) {
            String a = c.getAgentId().trim();
            c.setAgentId(a.isEmpty() ? null : a);
        }
    }

    private static void migrateReplyAndNotifyDefaults(WeWorkConfig c) {
        if (c == null) {
            return;
        }
        consolidateReplyTimeoutFromLegacy(c);
        c.setReplyTimeoutMinutes(effectiveReplyTimeoutMinutes(c.getReplyTimeoutMinutes()));
        if (c.getReplyTimeoutNotifyEnabled() == null) {
            c.setReplyTimeoutNotifyEnabled(Boolean.TRUE);
        }
        if (c.getNotifyUserIds() == null) {
            c.setNotifyUserIds(new ArrayList<>());
        }
    }

    private static void normalizeReplyAndNotify(WeWorkConfig c) {
        if (c == null) {
            return;
        }
        consolidateReplyTimeoutFromLegacy(c);
        c.setReplyTimeoutMinutes(effectiveReplyTimeoutMinutes(c.getReplyTimeoutMinutes()));
        if (c.getReplyTimeoutNotifyEnabled() == null) {
            c.setReplyTimeoutNotifyEnabled(Boolean.TRUE);
        }
        c.setNotifyUserIds(normalizeUserIdList(c.getNotifyUserIds()));
    }

    /** 将旧版小时字段迁入分钟，并清除 legacy，避免再次落盘。 */
    private static void consolidateReplyTimeoutFromLegacy(WeWorkConfig c) {
        if (c == null) {
            return;
        }
        if (c.getLegacyReplyTimeoutHours() != null) {
            int h = c.getLegacyReplyTimeoutHours();
            if (h >= 1 && c.getReplyTimeoutMinutes() == null) {
                c.setReplyTimeoutMinutes(Math.min(h * 60, MAX_REPLY_TIMEOUT_MINUTES));
            }
        }
        c.setLegacyReplyTimeoutHours(null);
    }

    private static int effectiveReplyTimeoutMinutes(Integer minutes) {
        if (minutes == null || minutes < 1) {
            return DEFAULT_REPLY_TIMEOUT_MINUTES;
        }
        return Math.min(minutes, MAX_REPLY_TIMEOUT_MINUTES);
    }

    private static List<String> normalizeUserIdList(List<String> raw) {
        if (raw == null) {
            return new ArrayList<>();
        }
        return raw.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .collect(Collectors.toCollection(ArrayList::new));
    }
}
