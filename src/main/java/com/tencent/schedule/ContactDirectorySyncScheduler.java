package com.tencent.schedule;

import com.tencent.config.ContactDirectoryProperties;
import com.tencent.db.ContactDirectoryDbService;
import com.tencent.db.RoomTeamDbService;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.WeWorkConfig;
import com.tencent.event.WeWorkConfigsChangedEvent;
import com.tencent.service.BranchCompanyService;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.WeWorkExternalContactClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 企微通讯录同步：每天按配置 Cron 触发一次，全局注册一路任务，内部串行遍历所有启用企业。
 * <p>每个企业只需两次调用：{@code department/list} 拉部门树、{@code user/simplelist} 拉成员，
 * 调用量远小于客户群扫描，无需限速。</p>
 * <p>同步结果写入 {@code ww_department} / {@code ww_user}，供会话查询展示「发送人姓名」与「所属团队」。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
@ConditionalOnProperty(prefix = "wework.contact-directory", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(ContactDirectoryProperties.class)
public class ContactDirectorySyncScheduler {

    private final TaskScheduler taskScheduler;
    private final WeWorkConfigService weWorkConfigService;
    private final BranchCompanyService branchCompanyService;
    private final WeWorkExternalContactClient weWorkExternalContactClient;
    private final ContactDirectoryDbService contactDirectoryDbService;
    private final RoomTeamDbService roomTeamDbService;
    private final ContactDirectoryProperties properties;

    private final CopyOnWriteArrayList<ScheduledFuture<?>> registeredTasks = new CopyOnWriteArrayList<>();
    private final AtomicBoolean ready = new AtomicBoolean(false);
    private final AtomicBoolean syncRunning = new AtomicBoolean(false);

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady(ApplicationReadyEvent event) {
        if (event.getApplicationContext().getParent() != null) {
            return;
        }
        if (!ready.compareAndSet(false, true)) {
            return;
        }
        registerCron("ApplicationReadyEvent");
        if (properties.isSyncOnStartupIfEmpty()) {
            long delay = Math.max(1, properties.getStartupDelaySeconds());
            long rows = contactDirectoryDbService.countAll();
            if (rows == 0) {
                // 通讯录为空：整轮同步（末尾会顺带重算群归属团队）
                taskScheduler.schedule(this::syncAllTenants, Instant.now().plusSeconds(delay));
                log.info("[通讯录同步] 本地副本为空，已安排 {} 秒后补一次同步", delay);
            } else if (roomTeamDbService.count() == 0) {
                // 通讯录已有、但群归属团队还没算过（如本次新部署）：只补算团队
                taskScheduler.schedule(() -> {
                    try {
                        roomTeamDbService.refreshAll();
                    } catch (Exception e) {
                        log.error("[群归属团队] 启动补算异常", e);
                    }
                }, Instant.now().plusSeconds(delay));
                log.info("[群归属团队] 表为空，已安排 {} 秒后补算一次", delay);
            }
        }
    }

    @EventListener
    public void onWeWorkConfigsChanged(WeWorkConfigsChangedEvent event) {
        registerCron("WeWorkConfigsChangedEvent");
    }

    private synchronized void registerCron(String reason) {
        for (ScheduledFuture<?> f : registeredTasks) {
            if (f != null) {
                f.cancel(false);
            }
        }
        registeredTasks.clear();
        registeredTasks.add(taskScheduler.schedule(
                () -> {
                    try {
                        syncAllTenants();
                    } catch (Exception e) {
                        log.error("[通讯录同步] 定时周期异常", e);
                    }
                },
                new CronTrigger(properties.getCron())));
        log.info("[通讯录同步] {}：注册全局同步任务 1 路（cron={}）", reason, properties.getCron());
    }

    /** 手动触发一次全量同步（供运维排查；已有同步在执行时返回 false）。 */
    public boolean triggerSyncNow() {
        if (!syncRunning.compareAndSet(false, true)) {
            return false;
        }
        try {
            taskScheduler.schedule(() -> {
                try {
                    syncAllTenants();
                } finally {
                    syncRunning.set(false);
                }
            }, Instant.now());
            return true;
        } catch (Exception e) {
            syncRunning.set(false);
            log.error("[通讯录同步] 提交立即同步任务失败", e);
            return false;
        }
    }

    /** 串行同步全部启用企业（同一 corpid 只处理一次，避免重复配置导致重复调用）。 */
    private void syncAllTenants() {
        if (!syncRunning.compareAndSet(false, true)) {
            log.warn("[通讯录同步] 已有同步在执行，本轮跳过");
            return;
        }
        long startedAt = System.currentTimeMillis();
        try {
            List<WeWorkConfig> enabled = weWorkConfigService.getEnabledConfigs();
            Set<String> seen = new HashSet<>();
            int done = 0;
            for (WeWorkConfig cfg : enabled) {
                if (cfg.getCorpid() == null || cfg.getCorpid().isBlank()) {
                    continue;
                }
                if (!seen.add(cfg.getCorpid().trim())) {
                    continue;
                }
                if (!branchCompanyService.isBranchSchedulable(cfg.getBranchId(), cfg.getName())) {
                    continue;
                }
                doSyncTenant(cfg);
                done++;
            }
            log.info("[通讯录同步] 本轮完成：启用配置 {} 条，处理企业 {} 家，耗时 {} 秒",
                    enabled.size(), done, (System.currentTimeMillis() - startedAt) / 1000);
            // 通讯录同步完再重算群归属团队（依赖 ww_user），保证部门名是最新的
            roomTeamDbService.refreshAll();
        } finally {
            syncRunning.set(false);
        }
    }

    private void doSyncTenant(WeWorkConfig cfg) {
        try {
            BranchCompany branch = branchCompanyService.resolveForHttpRouting(cfg.getBranchId(), cfg.getName());
            if (branch == null) {
                log.warn("[通讯录同步][{}] 分公司路由不可用，跳过", cfg.getName());
                return;
            }
            String corpid = cfg.getCorpid().trim();
            String gs = cfg.getGroupInfoSecret();
            String agentId = cfg.getAgentId();
            if (gs == null || gs.isBlank()) {
                log.warn("[通讯录同步][{}] 未配置 groupInfoSecret，跳过", cfg.getName());
                return;
            }

            List<ContactDirectoryDbService.DeptRow> depts =
                    weWorkExternalContactClient.listDepartments(branch, corpid, gs, agentId);
            if (depts.isEmpty()) {
                log.warn("[通讯录同步][{}] 部门列表为空（接口失败或该企业无部门），本轮不覆盖本地副本", cfg.getName());
                return;
            }
            int deptCount = contactDirectoryDbService.replaceDepartments(corpid, cfg.getBranchId(), depts);

            String rootDeptId = resolveRootDeptId(depts);
            List<ContactDirectoryDbService.UserRow> users =
                    weWorkExternalContactClient.listUsers(branch, corpid, gs, agentId, rootDeptId);
            if (users.isEmpty()) {
                log.warn("[通讯录同步][{}] 成员列表为空，本轮不覆盖本地副本", cfg.getName());
                return;
            }
            Set<String> currentUserids = new HashSet<>();
            for (ContactDirectoryDbService.UserRow u : users) {
                if (u.userid() != null && !u.userid().isBlank()) {
                    currentUserids.add(u.userid().trim());
                }
            }
            // 替换 ww_user 之前先比对：上次在、本次不在的成员 = 离职，归档到离职表（供未交接群取群主姓名）
            int departedCount = contactDirectoryDbService.archiveDepartedUsers(corpid, cfg.getBranchId(), currentUserids);
            int userCount = contactDirectoryDbService.replaceUsers(corpid, cfg.getBranchId(), users);
            log.info("[通讯录同步][{}] 完成：部门 {} 个，成员 {} 人，离职归档 {} 人",
                    cfg.getName(), deptCount, userCount, departedCount);
        } catch (Exception e) {
            log.error("[通讯录同步][{}] 同步异常", cfg.getName(), e);
        }
    }

    /**
     * 取根部门 id（parentid 为 0 的那条），用于 {@code user/simplelist} 的 fetch_child 起点。
     * 找不到时退回排序最靠前的部门，保证仍能拉到成员。
     */
    private static String resolveRootDeptId(List<ContactDirectoryDbService.DeptRow> depts) {
        for (ContactDirectoryDbService.DeptRow d : depts) {
            String p = d.parentId();
            if (p == null || p.isBlank() || "0".equals(p.trim())) {
                return d.deptId();
            }
        }
        return depts.get(0).deptId();
    }
}
