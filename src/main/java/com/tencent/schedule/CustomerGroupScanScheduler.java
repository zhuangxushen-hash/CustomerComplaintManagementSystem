package com.tencent.schedule;

import com.tencent.config.GroupMonitorProperties;
import com.tencent.db.CustomerGroupDbService;
import com.tencent.db.CustomerGroupMemberRecord;
import com.tencent.db.CustomerGroupRecord;
import com.tencent.dto.CustomerGroupDetail;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.WeWorkConfig;
import com.tencent.event.WeWorkConfigsChangedEvent;
import com.tencent.service.BranchCompanyService;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.WeWorkExternalContactClient;
import com.tencent.service.WeWorkApiException;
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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 客户群监控定时扫描：每天按配置 Cron 触发，全局只注册「一路」任务，任务内部串行遍历所有启用企业。
 * <p>每轮：{@code groupchat/list} 拉全量客户群 chat_id → 逐个 {@code groupchat/get} 取创建时间与成员 → upsert 群快照 + 全量替换成员关系。</p>
 * <p><b>必须串行 + 限速</b>：企微对 {@code groupchat/get} 高频并发调用会全部拒绝（60011）。
 * 实测并发数万次 0 成功，串行 + 120ms 间隔时成功率约 42.5%，见 {@code scanIntervalMs}。</p>
 * <p>依赖 {@code archiveJdbcTemplate}（即 {@code wework.finance.archive-db.enabled=true}）提供的数据源；
 * 并受 {@code wework.group-monitor.enabled} 总开关控制。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
@ConditionalOnProperty(prefix = "wework.group-monitor", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(GroupMonitorProperties.class)
public class CustomerGroupScanScheduler {

    private final TaskScheduler taskScheduler;
    private final WeWorkConfigService weWorkConfigService;
    private final BranchCompanyService branchCompanyService;
    private final WeWorkExternalContactClient weWorkExternalContactClient;
    private final CustomerGroupDbService customerGroupDbService;
    private final GroupMonitorProperties groupMonitorProperties;

    private final CopyOnWriteArrayList<ScheduledFuture<?>> registeredTasks = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, AtomicBoolean> overlapGuardByCorpidKey = new ConcurrentHashMap<>();
    private final AtomicBoolean ready = new AtomicBoolean(false);

    /** 手动（立即）扫描防重入标记：true 表示已有一轮手动扫描在执行 */
    private final AtomicBoolean manualScanning = new AtomicBoolean(false);

    /**
     * 首条消息自动补群名：进程内已尝试过的 corpid 集合（规范化 key）。
     * 每个企业只尝试一次，避免扫描失败（如 60011 权限盲区）时每条消息都高频空扫把企微接口打死。
     */
    private final Set<String> autoScanAttempted = ConcurrentHashMap.newKeySet();

    /**
     * 群监控专用单线程池。
     * <p>不能复用 Spring 的 {@code taskScheduler}：会话存档 9 路任务每分钟触发、且每路在补群名时
     * 会并发调用企微接口，容易把调度线程池（默认 16）占满，导致本扫描任务提交后一直排队、
     * 「立即扫描」点了毫无反应（实测如此）。独立线程池后扫描即刻执行。</p>
     * 串行扫描本身只需 1 个线程；daemon 线程，不阻止 JVM 退出。
     */
    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "gm-scan");
        t.setDaemon(true);
        return t;
    });

    /**
     * 全局扫描防重入：串行限速模式下，定时任务与「立即扫描」不允许并发执行，
     * 否则又会退化成高频并发、被企微全部拒绝。
     */
    private final AtomicBoolean scanRunning = new AtomicBoolean(false);

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady(ApplicationReadyEvent event) {
        if (event.getApplicationContext().getParent() != null) {
            return;
        }
        if (!ready.compareAndSet(false, true)) {
            return;
        }
        rescheduleAll("ApplicationReadyEvent");
    }

    @EventListener
    public void onWeWorkConfigsChanged(WeWorkConfigsChangedEvent event) {
        rescheduleAll("WeWorkConfigsChangedEvent");
    }

    public synchronized void rescheduleAll(String reason) {
        for (ScheduledFuture<?> f : registeredTasks) {
            if (f != null) {
                f.cancel(false);
            }
        }
        registeredTasks.clear();

        // 只注册「一路」全局任务，任务内部串行遍历全部启用企业。
        // 早期实现按「每企业一路」注册，导致 9 个线程并发高频调用企微接口，实测把请求打死：
        // 并发下数万次调用 100% 失败（errcode=60011），而串行低频下成功率 42.5%。故改为单路串行。
        // 定时触发时只做「提交」，实际扫描交给 scanExecutor；
        // 否则一轮十几分钟的扫描会长期占用调度线程，挤掉会话存档等任务。
        Runnable task = () -> {
            try {
                scanExecutor.submit(this::scanAllTenants);
            } catch (Exception e) {
                log.error("[客户群监控] 提交定时扫描任务失败", e);
            }
        };
        registeredTasks.add(taskScheduler.schedule(task, new CronTrigger(groupMonitorProperties.getCron())));
        log.info("[客户群监控] {}：注册全局串行扫描任务 1 路（cron={}，群间限速 {}ms）",
                reason, groupMonitorProperties.getCron(), groupMonitorProperties.getScanIntervalMs());
    }

    /**
     * 手动触发一次全量扫描：异步提交到调度线程池后立即返回，不阻塞请求线程。
     * 群数量较大时全量扫描耗时较长（每群一次 groupchat/get），故必须异步。
     *
     * @return 是否成功提交；已有手动扫描在执行时返回 false（防重入）
     */
    public boolean triggerScanNow() {
        if (!manualScanning.compareAndSet(false, true)) {
            return false;
        }
        try {
            scanExecutor.submit(() -> {
                try {
                    scanAllTenants();
                } finally {
                    manualScanning.set(false);
                }
            });
            return true;
        } catch (Exception e) {
            manualScanning.set(false);
            log.error("[客户群监控] 提交立即扫描任务失败", e);
            return false;
        }
    }

    /** 是否有手动扫描正在执行（供接口提示，避免重复点击）。 */
    public boolean isManualScanning() {
        return manualScanning.get();
    }

    /**
     * 新企业「首条消息进来后」自动补群名：企业客户群快照为空时，异步触发一次该企业全量扫描。
     * <p>调用方（会话存档拉取主流程）在每条消息落库后调用，本方法内部做两道幂等：
     * ① 进程内 {@code autoScanAttempted} 保证每个 corpid 只尝试一次（即使扫描失败也不重试，避免高频空扫）；
     * ② 触发前查 {@code customer_group} 是否已有该企业的群快照，有则跳过（例如定时扫描已跑过）。
     * 实际扫描提交到 {@code scanExecutor} 单线程池，复用串行限速与防重入，不阻塞拉取线程。</p>
     *
     * @param corpid 企业 ID（来自会话存档消息）
     */
    public void autoScanNewTenantIfEmpty(String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return;
        }
        String key = sanitize(corpid);
        // 进程内每个企业只尝试一次；失败留给 03:07 定时扫描或手动「立即扫描」兜底
        if (!autoScanAttempted.add(key)) {
            return;
        }
        try {
            if (customerGroupDbService.countGroupsByCorpid(corpid) > 0) {
                log.info("[客户群监控][corpid={}] 已有群快照，跳过首条消息自动补群名", key);
                return;
            }
            WeWorkConfig cfg = weWorkConfigService.findEnabledByCorpid(corpid);
            if (cfg == null) {
                log.warn("[客户群监控][corpid={}] 未找到启用配置，跳过首条消息自动补群名", key);
                return;
            }
            scanExecutor.submit(() -> {
                try {
                    log.info("[客户群监控][corpid={}] 首条消息触发自动补群名，开始扫描 {}", key, cfg.getName());
                    runGuarded(key, () -> doScanForTenant(cfg));
                } catch (Exception e) {
                    log.error("[客户群监控][corpid={}] 首条消息自动补群名扫描异常", key, e);
                }
            });
        } catch (Exception e) {
            log.error("[客户群监控][corpid={}] 首条消息自动补群名触发失败", key, e);
        }
    }

    /**
     * 串行扫描全部启用企业：企业之间依次执行，群与群之间按 {@code scanIntervalMs} 限速。
     * <p>全局防重入：定时任务与「立即扫描」不会并发，避免退化成高频并发被企微拒绝。</p>
     */
    private void scanAllTenants() {
        if (!scanRunning.compareAndSet(false, true)) {
            log.warn("[客户群监控] 已有扫描在执行，本轮跳过（串行限速模式不允许并发）");
            return;
        }
        log.info("[客户群监控] 开始扫描（串行，群间限速 {}ms）", groupMonitorProperties.getScanIntervalMs());
        long startedAt = System.currentTimeMillis();
        try {
            List<WeWorkConfig> enabled = weWorkConfigService.getEnabledConfigs();
            Set<String> seenCorpidKeys = new HashSet<>();
            int done = 0;
            for (WeWorkConfig cfg : enabled) {
                if (cfg.getCorpid() == null || cfg.getCorpid().isBlank()) {
                    continue;
                }
                // 同一企业主体可能被重复录入多条配置，只处理一次，避免重复调企微接口
                if (!seenCorpidKeys.add(cfg.getCorpid().trim())) {
                    continue;
                }
                if (!branchCompanyService.isBranchSchedulable(cfg.getBranchId(), cfg.getName())) {
                    continue;
                }
                runGuarded(sanitize(cfg.getCorpid()), () -> doScanForTenant(cfg));
                done++;
            }
            log.info("[客户群监控] 本轮扫描完成：启用配置 {} 条，处理企业 {} 家，耗时 {} 秒",
                    enabled.size(), done, (System.currentTimeMillis() - startedAt) / 1000);
        } finally {
            scanRunning.set(false);
        }
    }

    /** 同一 corpid 同一时刻仅允许一个扫描在执行，避免并发调企微接口 / 并发写库。 */
    private void runGuarded(String corpidKey, Runnable work) {
        AtomicBoolean guard = overlapGuardByCorpidKey.computeIfAbsent(corpidKey, k -> new AtomicBoolean(false));
        if (!guard.compareAndSet(false, true)) {
            log.warn("[客户群监控][corpid={}] 上一轮尚未结束，本轮跳过", corpidKey);
            return;
        }
        try {
            work.run();
        } finally {
            guard.set(false);
        }
    }

    private void doScanForTenant(WeWorkConfig cfg) {
        try {
            BranchCompany branch = branchCompanyService.resolveForHttpRouting(cfg.getBranchId(), cfg.getName());
            if (branch == null) {
                log.warn("[客户群监控][{}] 分公司路由不可用，跳过本轮", cfg.getName());
                return;
            }
            String corpid = cfg.getCorpid().trim();
            String gs = cfg.getGroupInfoSecret();
            String agentId = cfg.getAgentId();
            if (gs == null || gs.isBlank() || agentId == null || agentId.isBlank()) {
                log.warn("[客户群监控][{}] 未配置 groupInfoSecret / agentId，无法调用客户群接口，跳过（请在企微配置中补全）", cfg.getName());
                return;
            }

            List<String> chatIds = weWorkExternalContactClient.listCustomerGroups(branch, corpid, gs, agentId);
            if (chatIds.isEmpty()) {
                log.info("[客户群监控][{}] 无客户群或列表拉取为空", cfg.getName());
                return;
            }

            LocalDateTime now = LocalDateTime.now();
            int ok = 0;
            int fail = 0;
            for (String chatId : chatIds) {
                String status = "OK";
                String errcode = null;
                String errmsg = null;
                try {
                    CustomerGroupDetail detail = weWorkExternalContactClient.getCustomerGroupDetail(branch, corpid, gs, agentId, chatId);
                    if (detail == null) {
                        // 前置条件缺失或 errcode=0 但缺 group_chat：视为失败登记，不抛异常
                        status = "FAIL";
                        errcode = "NODATA";
                        errmsg = "detail 为空（无 group_chat 或前置条件缺失）";
                    } else {
                        CustomerGroupRecord rec = new CustomerGroupRecord();
                        rec.setCorpid(corpid);
                        rec.setBranchId(cfg.getBranchId());
                        rec.setChatId(detail.getChatId());
                        rec.setName(detail.getName());
                        rec.setOwner(detail.getOwner());
                        rec.setCreateTime(epochSecToLocalDateTime(detail.getCreateTime()));
                        rec.setMemberCount(detail.getMembers().size());
                        rec.setFirstSeenAt(now);
                        rec.setLastScanAt(now);
                        rec.setRawJson(null);
                        customerGroupDbService.upsertGroup(rec);

                        List<CustomerGroupMemberRecord> memberRecords = new ArrayList<>();
                        for (CustomerGroupDetail.Member m : detail.getMembers()) {
                            CustomerGroupMemberRecord mr = new CustomerGroupMemberRecord();
                            mr.setCorpid(corpid);
                            mr.setBranchId(cfg.getBranchId());
                            mr.setChatId(detail.getChatId());
                            mr.setUserid(m.getUserid());
                            mr.setType(m.getType());
                            mr.setJoinTime(epochSecToLocalDateTime(m.getJoinTime()));
                            mr.setJoinScene(m.getJoinScene());
                            mr.setInvitorUserid(m.getInvitorUserid());
                            mr.setLastScanAt(now);
                            memberRecords.add(mr);
                        }
                        customerGroupDbService.replaceMembers(corpid, cfg.getBranchId(), detail.getChatId(), memberRecords);
                        ok++;
                    }
                } catch (WeWorkApiException e) {
                    status = "FAIL";
                    errcode = String.valueOf(e.getErrcode());
                    errmsg = e.getErrmsg();
                    fail++;
                } catch (Exception e) {
                    status = "FAIL";
                    errcode = "NETWORK";
                    errmsg = e.getMessage();
                    fail++;
                }
                // 无论成功失败都注册进清单：保证「总数 = 已监控 + 未覆盖」自洽
                customerGroupDbService.upsertGroupList(corpid, cfg.getBranchId(), chatId, status, errcode, errmsg, now);
                // 无论成功失败都限速：企微对高频调用会直接拒绝，不限速则整轮全废
                sleepBetweenGroups();
            }
            log.info("[客户群监控][{}] 扫描完成：清单 {} 个群，成功入库 {} 个，拉取失败 {} 个", cfg.getName(), chatIds.size(), ok, fail);
        } catch (Exception e) {
            log.error("[客户群监控][{}] 扫描流程异常", cfg.getName(), e);
        }
    }

    /**
     * 群与群之间等待，给企微客户群接口限速。
     * 实测：并发高频调用时数千次请求 100% 返回 60011；串行 + 该间隔时成功率约 42.5%。
     */
    private void sleepBetweenGroups() {
        long ms = groupMonitorProperties.getScanIntervalMs();
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 秒级 epoch → LocalDateTime（本地时区）；非法值返回 null。 */
    private static LocalDateTime epochSecToLocalDateTime(long epochSec) {
        if (epochSec <= 0) {
            return null;
        }
        return Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).toLocalDateTime();
    }

    private static String sanitize(String id) {
        if (id == null) {
            return "unknown";
        }
        String t = id.trim();
        if (t.isEmpty()) {
            return "unknown";
        }
        return t.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
