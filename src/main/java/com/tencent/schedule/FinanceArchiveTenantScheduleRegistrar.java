package com.tencent.schedule;

import com.tencent.config.FinanceArchiveProperties;
import com.tencent.dto.finance.FinanceArchiveDecryptedItem;
import com.tencent.dto.finance.FinanceArchivePullResponse;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.WeWorkConfig;
import com.tencent.event.WeWorkConfigsChangedEvent;
import com.tencent.service.ReplyTimeoutSlaService;
import com.tencent.service.SensitiveWordService;
import com.tencent.service.WeWorkNotifyService;
import com.tencent.service.BranchCompanyService;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.WeWorkExternalContactClient;
import com.tencent.db.LocalDbService;
import com.tencent.db.ChatMessage;
import com.tencent.db.ChatMessageArchiveDbService;
import com.tencent.db.ChatMessageParser;
import com.tencent.service.finance.FinanceArchiveService;
import com.tencent.service.finance.SessionArchiveMessageMeta;
import com.tencent.service.finance.SessionArchiveTextExtractor;
import com.tencent.service.qa.QaMentionService;
import com.tencent.service.qa.AfterSaleGuardService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 按「启用」的 {@link WeWorkConfig} 动态注册多路定时任务：每个企业微信租户独占一路，
 * 每分钟触发一次，互相独立的 seq 文件与「上一轮未完成则跳过」防抖（防抖键与 seq/SLA/通知归档一致，均为规范化 {@code corpid}）。
 *
 * <p>调度实现：不使用类上的 {@link org.springframework.scheduling.annotation.Scheduled}，而使用
 * Spring {@link TaskScheduler} + {@link CronTrigger}，便于在配置变更时撤销旧任务并重建，从而实现「新增企业即新增定时任务」。</p>
 *
 * <p>单次 Cron 触发前按配置 {@link WeWorkConfig#getId()} 从 {@link WeWorkConfigService#getConfigById(String)} 取<strong>最新</strong>
 * 快照（超时阈值分钟数、Secret、通知名单等均即时生效），避免闭包持有注册当时的陈旧 {@link WeWorkConfig}。</p>
 *
 * <p>定时线程池：本组件与其它 {@link ScheduledFuture} 共用 Boot 注入的 {@link TaskScheduler}。
 * Spring Boot 默认 {@code spring.task.scheduling.pool.size=1}，多企业在每分钟同一时刻触发时会<strong>排队</strong>，
 * 拉取批次较多的租户会阻塞后续租户；请将线程池调整为不小于启用企业数（见 {@code application.yml}）。</p>
 *
 * <p><strong>与 yml 兜底的关系：</strong>只要 {@code wework-configs.json} 中存在至少一个「启用」企业，
 * 就<strong>仅</strong>为这些企业管理定时任务，<strong>不会</strong>再并行注册 yml 中的 corpid（避免同一进程双拉）。
 * 仅当 JSON 侧无任何启用企业且 {@code fallback-yaml-tenant=true} 时，才使用 yml 单路兜底。</p>
 *
 * <p>启动顺序：{@link ApplicationReadyEvent}（根容器）晚于 {@link org.springframework.boot.ApplicationRunner}，
 * 保证 {@link WeWorkConfigService#init()} 已从磁盘载入 JSON，再注册任务避免首次为空。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.finance", name = "enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(prefix = "wework.finance.schedule", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FinanceArchiveTenantScheduleRegistrar {

    /** 与其它 Spring 定时任务共用调度器（Boot 自动装配） */
    private final TaskScheduler taskScheduler;

    private final WeWorkConfigService weWorkConfigService;
    private final FinanceArchiveService financeArchiveService;
    private final SensitiveWordService sensitiveWordService;
    private final FinanceArchiveProperties financeArchiveProperties;
    private final WeWorkExternalContactClient weWorkExternalContactClient;
    private final WeWorkNotifyService weWorkNotifyService;
    private final LocalDbService localDbService;
    private final ReplyTimeoutSlaService replyTimeoutSlaService;
    private final BranchCompanyService branchCompanyService;
    private final com.tencent.service.BotOutboxService botOutboxService;

    /** 告警类任务异步派发：SLA 判定内部会同步发企微消息，不再阻塞拉取线程 */
    private final com.tencent.perf.NotifyDispatcher notifyDispatcher;

    /** 告警收件人解析（名单 + 群成员双线，灰度开关默认关） */
    private final com.tencent.service.AlertReceiverResolver alertReceiverResolver;

    private final AtomicBoolean applicationReadyHandled = new AtomicBoolean(false);

    /**
     * 会话内容落库服务（可选）。仅在 {@code wework.finance.archive-db.enabled=true} 时才被注入，
     * 未启用时为 null，拉取循环内会安全跳过，不影响现有敏感词 / SLA 逻辑。
     */
    @Autowired(required = false)
    private ChatMessageArchiveDbService chatMessageArchiveDbService;

    /**
     * 问答库 @ 触发（可选）。未开启会话存档库时该 Bean 不存在，此处为 null，拉取循环内安全跳过。
     */
    @Autowired(required = false)
    private QaMentionService qaMentionService;

    /**
     * 售后升级词影子扫描（可选）。只是独立 Bean，理论上一直存在；用可选注入保证极端装配顺序下不影响拉取主流程。
     */
    @Autowired(required = false)
    private AfterSaleGuardService afterSaleGuardService;

    /**
     * 客户群扫描器（可选）。当 {@code wework.group-monitor.enabled=false} 或 archive-db 未启用时该 Bean 不存在，
     * 此时「首条消息自动补群名」能力自动降级跳过，不影响会话存档主流程。
     */
    @Autowired(required = false)
    private CustomerGroupScanScheduler customerGroupScanScheduler;

    /** 每分钟探测配置文件是否被外部修改（不入 {@link #registeredTasks}，避免 {@link #cancelAllRegistered} 误取消） */
    private volatile ScheduledFuture<?> configStorePollFuture;

    /** 当前已注册的周期性任务句柄，撤销时用于 cancel */
    private final CopyOnWriteArrayList<ScheduledFuture<?>> registeredTasks = new CopyOnWriteArrayList<>();

    /** 每个企业微信 {@code corpid} 一把锁（规范化后）；与 seq、SLA、通知落盘的 corpid 键一致，避免同 corpid 多配置并发写串文件 */
    private final ConcurrentHashMap<String, AtomicBoolean> overlapGuardByCorpidKey = new ConcurrentHashMap<>();

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady(ApplicationReadyEvent event) {
        // 仅根 ApplicationContext 注册，避免父子容器各注册一套相同的 Cron
        if (event.getApplicationContext().getParent() != null) {
            return;
        }
        if (!applicationReadyHandled.compareAndSet(false, true)) {
            log.debug("[会话存档调度] ApplicationReadyEvent 重复触发，已忽略重复注册");
            return;
        }
        rescheduleAll("ApplicationReadyEvent");
        configStorePollFuture = taskScheduler.schedule(() -> {
            try {
                if (weWorkConfigService.reloadFromDiskIfChanged()) {
                    rescheduleAll("wework-configs-store-file-changed");
                }
            } catch (Exception e) {
                log.warn("[会话存档调度] 企业微信配置文件轮询异常", e);
            }
        }, new CronTrigger("15 * * * * *"));
    }

    @EventListener
    public void onWeWorkConfigsChanged(WeWorkConfigsChangedEvent event) {
        rescheduleAll("WeWorkConfigsChangedEvent");
    }

    /**
     * 取消全部已注册任务后，按当前启用企业列表重新注册；配置删除 / 停用后对应 Cron 也会消失。
     */
    public synchronized void rescheduleAll(String reason) {
        weWorkConfigService.reloadFromDiskIfChanged();

        cancelAllRegistered(reason);

        List<WeWorkConfig> enabledTenants = weWorkConfigService.getEnabledConfigs();
        if (!enabledTenants.isEmpty()) {
            Set<String> seenCorpidKeys = new HashSet<>();
            int registeredRoutes = 0;
            for (WeWorkConfig tenant : enabledTenants) {
                String corpidKey = sanitizeFileBase(tenant.getCorpid());
                if (!seenCorpidKeys.add(corpidKey)) {
                    log.error("[会话存档调度] 跳过重复 corpid：corpidKey={}（name={} id={}）；同一进程只对每个 corpid 保留一路定时任务，请删除重复条目", corpidKey, tenant.getName(), tenant.getId());
                    continue;
                }
                if (registerCronPerTenant(tenant)) {
                    registeredRoutes++;
                }
            }
            log.info("[会话存档调度] {}：启用企业 {} 家，成功注册定时任务 {} 路（每分钟第0秒触发）；请查看上文 ERROR（秘钥缺失等）或重复 corpid 跳过记录", reason, enabledTenants.size(), registeredRoutes);
            return;
        }
        log.warn("[会话存档调度] {}：JSON 中无启用企业，未配置 corpid/会话存档秘钥，当前无任何存档定时任务", reason);
    }

    private void cancelAllRegistered(String reason) {
        int n = registeredTasks.size();
        for (ScheduledFuture<?> f : registeredTasks) {
            if (f != null) {
                f.cancel(false);
            }
        }
        registeredTasks.clear();
        if (n > 0) {
            log.debug("[会话存档调度] {}：已撤销 {} 个旧定时触发器", reason, n);
        }
    }

    /** @return 是否已向调度器注册一路 Cron */
    private boolean registerCronPerTenant(WeWorkConfig tenant) {
        if (tenant == null) {
            return false;
        }
        if (tenant.getId() == null || tenant.getId().isBlank()) {
            log.error("[会话存档调度] 跳过无效企业：配置 id 为空（展示名={}）", tenant.getName());
            return false;
        }
        if (tenant.getCorpid() == null || tenant.getCorpid().isBlank()
                || tenant.getSessionArchiveSecret() == null || tenant.getSessionArchiveSecret().isBlank()) {
            log.error("[会话存档调度] 跳过无效企业：corpid/会话存档秘钥 为空（id={} name={}）", tenant.getId(), tenant.getName());
            return false;
        }
        if (!branchCompanyService.isBranchSchedulable(tenant.getBranchId(), tenant.getName())) {
            return false;
        }
        final String tenantId = tenant.getId();
        Runnable task = () -> {
                    try {
                        WeWorkConfig cfg = weWorkConfigService.getConfigById(tenantId);
                        if (cfg == null || !Boolean.TRUE.equals(cfg.getEnabled())) {
                            log.debug("[会话存档][id={}] 配置不存在或未启用，跳过本轮定时拉取", tenantId);
                            return;
                        }
                        if (cfg.getCorpid() == null || cfg.getCorpid().isBlank()
                                || cfg.getSessionArchiveSecret() == null || cfg.getSessionArchiveSecret().isBlank()) {
                            log.warn("[会话存档][{}][id={}] corpid 或会话存档秘钥为空，跳过本轮", cfg.getName(), tenantId);
                            return;
                        }
                        String corpidRawLive = cfg.getCorpid().trim();
                        String corpidKeyLive = sanitizeFileBase(corpidRawLive);
                        runOneTenantCycle(corpidKeyLive, cfg.getName(), corpidRawLive, () -> doPullDecryptAndScanForStoreTenant(cfg));
                    } catch (Exception e) {
                        log.error("[会话存档][id={}] 定时周期异常", tenantId, e);
                    }
                };
        ScheduledFuture<?> future = taskScheduler.schedule(task, new CronTrigger("0 * * * * *"));
        registeredTasks.add(future);
        log.info("[会话存档调度] 已注册存档 Cron corpid={} name={} id={}", tenant.getCorpid().trim(), tenant.getName(), tenant.getId());
        return true;
    }

    /**
     * 统一的「重叠跳过」外壳：同一规范化 {@code corpid} 在任意时刻仅允许一个执行体并发（与同 corpid 的 seq/SLA 落盘一致）。
     */
    private void runOneTenantCycle(String corpidKey, String displayName, String corpidForLog, Runnable work) {
        AtomicBoolean guard = overlapGuardByCorpidKey.computeIfAbsent(corpidKey, k -> new AtomicBoolean(false));
        if (!guard.compareAndSet(false, true)) {
            log.warn("[会话存档][{}][corpid={}] 上一轮尚未结束，本轮跳过（避免并发 JNI）", displayName, corpidForLog);
            return;
        }
        try {
            work.run();
        } finally {
            guard.set(false);
        }
    }

    /**
     * JSON 配置的租户：同一调度周期内连续拉取，直到无新消息、单批条数不满 limit，或失败；
     * 批次数上限见 {@link FinanceArchiveProperties.Schedule#getMaxPullBatchesPerTick()}（{@code <= 0} 表示不限）。
     */
    private void doPullDecryptAndScanForStoreTenant(WeWorkConfig tenant) {
        try {
            BranchCompany branch = branchCompanyService.resolveForHttpRouting(tenant.getBranchId(), tenant.getName());
            FinanceArchiveProperties.Schedule sch = financeArchiveProperties.getSchedule();
            String corpid = tenant.getCorpid().trim();
            Path seqPath = Path.of(sch.getSeqStoreDir()).resolve(sanitizeFileBase(corpid) + "_seq.txt");

            long cursorSeq = localDbService.readFinanceSeq(seqPath);
            int limit = normalizePullLimit((int) tenant.getLimit(), sch.getPullLimit());
            int timeoutSec = (int) tenant.getTimeout();
            int configuredCap = sch.getMaxPullBatchesPerTick();
            int maxBatches =
                    configuredCap <= 0 ? Integer.MAX_VALUE : Math.max(1, configuredCap);

            List<String> notifyUserIds = tenant.getNotifyUserIds() != null ? new ArrayList<>(tenant.getNotifyUserIds()) : new ArrayList<>();
            int replyMinutes = normalizeReplyTimeoutMinutes(tenant.getReplyTimeoutMinutes());

            boolean replyTimeoutNotifyEnabled = !Boolean.FALSE.equals(tenant.getReplyTimeoutNotifyEnabled());

            for (int batchIndex = 0; batchIndex < maxBatches; batchIndex++) {
                final long requestSeq = cursorSeq;
                FinanceArchivePullResponse resp = financeArchiveService.pullDecrypt(requestSeq, limit, corpid,
                                tenant.getSessionArchiveSecret(), tenant.getPrivateKeyPem(), timeoutSec, branch);

                if (!resp.ok()) {
                    log.error("[会话存档][{}][{}] 拉取或解密失败（第{}批，seq={}）：{}", tenant.getName(), tenant.getId(), batchIndex, requestSeq, resp.errorMessage());
                    break;
                }

                List<FinanceArchiveDecryptedItem> items = resp.messages();
                if (items == null || items.isEmpty()) {
                    log.info(
                            "[会话存档][{}][{}] 拉取成功，腾讯无新聊天记录（第{}批，seq={}，腾讯原始响应={}）",
                            tenant.getName(),
                            tenant.getId(),
                            batchIndex,
                            requestSeq,
                            abbreviate(resp.rawChatDataSlice(), 800));

                    // 超时判定内部会同步调企微接口发应用消息，改为异步派发（同租户串行，不阻塞拉取线程）
                    notifyDispatcher.submit(corpid, "sla-flush", () ->
                            replyTimeoutSlaService.flushDueDeadlinesOnly(
                                    branch,
                                    tenant.getName(),
                                    corpid,
                                    tenant.getGroupInfoSecret(),
                                    tenant.getAgentId(),
                                    replyMinutes,
                                    notifyUserIds,
                                    replyTimeoutNotifyEnabled));
                    break;
                }

                logPulledChatRecords(tenant.getName(), tenant.getId(), batchIndex, requestSeq, items);

                archiveMessagesIntoDb(tenant, corpid, items);

                // 首条消息进来后自动补群名：新企业 customer_group 为空时异步触发一次该企业全量客户群扫描。
                // 扫描器内部做「进程内每企业一次 + 已有快照跳过」两道幂等；异常内部吞掉，不影响存档主流程。
                if (customerGroupScanScheduler != null && !items.isEmpty()) {
                    try {
                        customerGroupScanScheduler.autoScanNewTenantIfEmpty(corpid);
                    } catch (Exception e) {
                        log.warn("[会话存档][{}] 首条消息自动补群名触发异常（忽略）: {}", tenant.getName(), e.getMessage());
                    }
                }

                long vendorMaxSeq = resp.vendorChatdataMaxSeq();
                if (vendorMaxSeq < 0) {
                    vendorMaxSeq = items.stream().mapToLong(FinanceArchiveDecryptedItem::seq).max().orElse(requestSeq);
                }
                if (vendorMaxSeq > requestSeq) {
                    try {
                        localDbService.writeFinanceSeq(seqPath, vendorMaxSeq);
                        log.info("[会话存档][{}][{}] 第{}批腾讯 chatdata 最大 seq={} 已写入 {}", tenant.getName(), tenant.getId(), batchIndex, vendorMaxSeq, seqPath.toAbsolutePath().normalize());
                    } catch (java.io.IOException e) {
                        log.error("[会话存档][{}][{}] 写入 seq 失败，路径={}", tenant.getName(), tenant.getId(), seqPath, e);
                        break;
                    }
                }

                for (FinanceArchiveDecryptedItem item : items) {
                    if (item.decryptError() != null) {
                        log.debug("[会话存档][{}] seq={} msgid={} 解密失败，跳过敏感词扫描：{}", tenant.getName(), item.seq(), item.msgid(), item.decryptError());
                        continue;
                    }
                    // 拉到 INTERNAL 消息时通知发件箱异步确认（即时扫 CONFIRMING 任务的主路径）
                    SessionArchiveMessageMeta.Parsed parsed = SessionArchiveMessageMeta.parse(item.plaintextJson(), item.msgid()).orElse(null);

                    // 售后词影子扫描：只扫客户消息（员工说"退款"不算），命中只写流水不发应用消息。
                    // 与敏感词告警分开跑，避免"加词"和"发通知"绑死——先观察误报量再决定是否真开。
                    if (parsed != null
                            && SessionArchiveMessageMeta.SenderRole.EXTERNAL.equals(parsed.senderRole())
                            && afterSaleGuardService != null) {
                        List<String> shadowSegments = SessionArchiveTextExtractor.extractTextSegments(item.plaintextJson());
                        if (!shadowSegments.isEmpty()) {
                            String shadowText = String.join("\n", shadowSegments);
                            List<String> shadowHits = afterSaleGuardService.match(shadowText);
                            if (!shadowHits.isEmpty()) {
                                afterSaleGuardService.recordShadow(branch.getId(), corpid, parsed.roomId(),
                                        item.msgid(), "SCAN", shadowHits, shadowText, "OBSERVED");
                            }
                        }
                    }

                    if (parsed != null && SessionArchiveMessageMeta.SenderRole.INTERNAL.equals(parsed.senderRole())) {
                        try {
                            botOutboxService.markInternalSeen(corpid, parsed.roomId(), parsed.msgTimeEpochMs());
                        } catch (Exception e) {
                            log.warn("[会话存档] markInternalSeen 失败（忽略）roomId={}: {}", parsed.roomId(), e.getMessage());
                        }
                    } else if (parsed != null
                            && SessionArchiveMessageMeta.SenderRole.EXTERNAL.equals(parsed.senderRole())
                            && qaMentionService != null) {
                        // 问答库 @ 触发：客户在群里 @ 到机器人账号时自动回复。
                        // 内部已判开关/文本类型/无效消息/@ 匹配/防连发/群名，异常一律吞掉，不影响存档主流程。
                        List<String> segments = SessionArchiveTextExtractor.extractTextSegments(item.plaintextJson());
                        if (!segments.isEmpty()) {
                            qaMentionService.onExternalMessage(
                                    branch.getId(), corpid, parsed.roomId(), parsed.msgType(),
                                    String.join("\n", segments), parsed.msgid());
                        }
                    }

                    scanSensitiveForOneMessage(
                            branch, tenant.getName(), corpid, tenant.getGroupInfoSecret(), tenant.getAgentId(), notifyUserIds, item);
                }

                // 批末 SLA 应用 + 到期告警：同样异步化。同一 corpid 走同一串行通道，
                // 因此批次间的「应用顺序」与改造前一致，状态机不会被乱序打乱。
                notifyDispatcher.submit(corpid, "sla-batch", () ->
                        replyTimeoutSlaService.ingestBatchAndFlush(
                                branch,
                                tenant.getName(),
                                corpid,
                                tenant.getGroupInfoSecret(),
                                tenant.getAgentId(),
                                replyMinutes,
                                notifyUserIds,
                                replyTimeoutNotifyEnabled,
                                items,
                                new LinkedHashMap<>()));

                if (items.size() < limit) {
                    log.debug("[会话存档][{}][{}] 本批{}条 < limit={}，假定无更多积压，结束连续拉取", tenant.getName(), tenant.getId(), items.size(), limit);
                    break;
                }

                if (batchIndex >= maxBatches - 1) {
                    log.info("[会话存档][{}][{}] 已达本轮最大批次数 {}（每批最多{}条），仍可能有积压，下周期继续", tenant.getName(), tenant.getId(), maxBatches, limit);
                    break;
                }

                cursorSeq = vendorMaxSeq >= requestSeq ? vendorMaxSeq : requestSeq;
            }
        } catch (Exception e) {
            log.error("[会话存档][企业:{} id={}] 拉取或扫描流程失败", tenant.getName(), tenant.getId(), e);
        } finally {
            // 影子期健康度：提交数应等于执行数；callerRuns>0 说明队列满、有告警回退到拉取线程执行
            if (notifyDispatcher.isEnabled()) {
                log.info("[告警异步][健康度] tenant={} {}", tenant.getName(), notifyDispatcher.stats());
            }
        }
    }

    /**
     * 解析 pull 条数：企业配置合法则用企业值；否则退回全局 schedule.pull-limit。
     */
    private static int normalizePullLimit(int tenantLimit, int scheduleDefault) {
        if (tenantLimit >= 1 && tenantLimit <= 1000) {
            return tenantLimit;
        }
        return Math.min(1000, Math.max(1, scheduleDefault));
    }

    private static int normalizeReplyTimeoutMinutes(Integer configured) {
        if (configured == null || configured < 1) {
            return 120;
        }
        return Math.min(configured, 8760 * 60);
    }

    /**
     * 会话内容落库（增量接入，不影响现有敏感词 / SLA 扫描）。
     * <p>仅当 {@code wework.finance.archive-db.enabled=true}（{@code chatMessageArchiveDbService} 非空）时执行；
     * 未启用时直接返回。按 (corpid, msgid) 唯一键幂等写入，重拉不会产生重复记录。
     * 落库异常仅记录日志，不影响主流程与敏感词告警。</p>
     */
    private void archiveMessagesIntoDb(WeWorkConfig tenant, String corpid, List<FinanceArchiveDecryptedItem> items) {
        if (chatMessageArchiveDbService == null) {
            return;
        }
        try {
            List<ChatMessage> messages = new ArrayList<>();
            for (FinanceArchiveDecryptedItem item : items) {
                if (item.decryptError() != null) {
                    // 解密失败的消息无法得到明文，不入库
                    continue;
                }
                ChatMessage parsed = ChatMessageParser.parse(
                        corpid, tenant.getName(), item.plaintextJson(), item.msgid(), item.seq());
                if (parsed != null) {
                    messages.add(parsed);
                }
            }
            if (messages.isEmpty()) {
                return;
            }
            int saved = chatMessageArchiveDbService.saveAll(messages);
            log.info("[会话存档][{}][{}] 会话内容落库 {} 条（去重后新增/命中 {} 条）", tenant.getName(), tenant.getId(), messages.size(), saved);
        } catch (Exception e) {
            log.warn("[会话存档][{}][{}] 会话内容落库失败（不影响敏感词与 SLA 流程）", tenant.getName(), tenant.getId(), e);
        }
    }

    private void scanSensitiveForOneMessage(
            BranchCompany branch,
            String tenantName,
            String corpid,
            String groupInfoSecret,
            String agentId,
            List<String> notifyUserIds,
            FinanceArchiveDecryptedItem item) {
        String plain = item.plaintextJson();
        List<String> segments = SessionArchiveTextExtractor.extractTextSegments(plain);
        if (segments.isEmpty()) {
            return;
        }
        String roomId = SessionArchiveTextExtractor.extractRoomId(plain);
        String customerGroupName = null;

        for (String segment : segments) {
            // 传上下文（corpid/msgid/seq）仅供影子模式定位差异来源，不改变匹配结果
            List<String> hits = sensitiveWordService.findMatchedWords(segment, corpid, item.msgid(), item.seq());
            if (hits.isEmpty()) {
                continue;
            }
            if (!StringUtils.hasText(roomId)) {
                continue;
            }

            if (groupInfoSecret != null && !groupInfoSecret.isBlank() && customerGroupName == null) {
                customerGroupName =
                        weWorkExternalContactClient.getCustomerGroupChatName(branch, corpid, groupInfoSecret, agentId, roomId);
            }

            if(!StringUtils.hasText(customerGroupName)){
                continue;
            }

            log.warn("[敏感词命中][社群][企业={}] seq={} msgid={} 命中词={} 文本摘要={}", tenantName, item.seq(), item.msgid(), hits, abbreviate(segment, 200));

            // 发企微应用消息是同步 HTTP，原先直接卡在拉取线程上；改为异步派发，命中判定本身仍是同步纯计算
            final String groupNameForNotify = customerGroupName;
            notifyDispatcher.submit(corpid, "sensitive-hit", () ->
                    notifyConfiguredUsersOnSensitiveGroupHit(
                            branch,
                            tenantName,
                            corpid,
                            groupInfoSecret,
                            agentId,
                            notifyUserIds,
                            item,
                            hits,
                            segment,
                            roomId,
                            groupNameForNotify));
        }
    }

    /**
     * 会话存档社群场景：按企业配置 {@link WeWorkConfig#getNotifyUserIds()} 下发企微应用文本消息
     *（<a href="https://developer.work.weixin.qq.com/document/path/90236">90236</a>），便于运营及时关注群内可能出现的争执。
     */
    private void notifyConfiguredUsersOnSensitiveGroupHit(
            BranchCompany branch,
            String tenantName,
            String corpid,
            String groupInfoSecret,
            String agentId,
            List<String> notifyUserIds,
            FinanceArchiveDecryptedItem item,
            List<String> hits,
            String segment,
            String roomId,
            String customerGroupName) {
        if (!StringUtils.hasText(groupInfoSecret) || !StringUtils.hasText(agentId)) {
            log.debug("[敏感词命中] 未同时配置 groupInfoSecret 与自建应用 AgentId，跳过「发送应用消息」企业={}", tenantName);
            return;
        }
        if (!StringUtils.hasText(customerGroupName)) {
            log.debug("[敏感词命中] 群名未找到跳过");
            return;
        }
        // 收件人 = 名单全员 + 群成员线（灰度开启时），并集去重；开关关闭时等价原名单
        List<String> receivers = alertReceiverResolver.resolve(corpid, roomId, notifyUserIds);
        if (receivers == null || receivers.isEmpty()) {
            return;
        }

        String textSummary = abbreviate(segment, 500);
        String sendTimeText = SessionArchiveMessageMeta.extractMsgTimeMillis(item.plaintextJson())
                        .map(FinanceArchiveTenantScheduleRegistrar::formatSensitiveHitSendTime).orElse("（未能解析发送时间）");
        String body = "【会话存档·敏感词告警】\n" + "客户社群内命中敏感词，请关注群内是否存在争吵或情绪激动等情况。\n\n"
                        + "群名称：" + customerGroupName + "\n"
                        + "命中词：" + String.join("、", hits) + "\n"
                        + "原始文案：" + segment + "\n"
                        + "发送时间：" + sendTimeText;
        boolean sent = weWorkNotifyService.sendSensitiveHit(
                branch,
                corpid,
                groupInfoSecret,
                agentId,
                new WeWorkNotifyService.SensitiveHitPayload(
                        tenantName,
                        corpid,
                        roomId,
                        customerGroupName,
                        hits,
                        textSummary,
                        item.seq(),
                        item.msgid(),
                        receivers,
                        body));
        if (sent) {
            log.info("[敏感词命中] 已发送应用消息告警 企业={} roomid={} 收件人数={}", tenantName, roomId, receivers.size());
        }
    }

    /** 每条 JVM 进程的默认时区格式化（与归档等模块一致）。 */
    private static final DateTimeFormatter SENSITIVE_HIT_SEND_TIME_FMT = DateTimeFormatter.ofPattern("yyyy年MM月dd日  HH:mm:ss").withZone(ZoneId.systemDefault());

    /** 会话存档告警正文中的发送时间展示。 */
    private static String formatSensitiveHitSendTime(long epochMs) {
        return SENSITIVE_HIT_SEND_TIME_FMT.format(Instant.ofEpochMilli(epochMs));
    }

    /** 诊断用：将腾讯拉取并解密后的聊天记录逐条打印到 INFO 日志。 */
    private void logPulledChatRecords(
            String tenantName,
            String tenantId,
            int batchIndex,
            long requestSeq,
            List<FinanceArchiveDecryptedItem> items) {
        int okCount = 0;
        int failCount = 0;
        for (FinanceArchiveDecryptedItem item : items) {
            if (item.decryptError() != null) {
                failCount++;
                log.info(
                        "[会话存档][{}][{}] 拉取记录 第{}批 seq={} msgid={} 解密失败：{}",
                        tenantName,
                        tenantId,
                        batchIndex,
                        item.seq(),
                        item.msgid(),
                        item.decryptError());
            } else {
                okCount++;
                log.debug(
                        "[会话存档][{}][{}] 拉取记录 第{}批 seq={} msgid={} 明文={}",
                        tenantName,
                        tenantId,
                        batchIndex,
                        item.seq(),
                        item.msgid(),
                        item.plaintextJson());
            }
        }
        log.info(
                "[会话存档][{}][{}] 拉取成功 第{}批 requestSeq={} 共{}条（解密成功{}条，失败{}条）",
                tenantName,
                tenantId,
                batchIndex,
                requestSeq,
                items.size(),
                okCount,
                failCount);
    }

    private static String abbreviate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\n', ' ').trim();
        if (t.length() <= maxLen) {
            return t;
        }
        return t.substring(0, maxLen) + "...";
    }

    /** 与同 corpid 的 {@code *_notify.jsonl} / {@code *_sla.json} / {@code *_seq.txt} 文件名规则一致：trim 后仅保留安全字符。 */
    private static String sanitizeFileBase(String id) {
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
