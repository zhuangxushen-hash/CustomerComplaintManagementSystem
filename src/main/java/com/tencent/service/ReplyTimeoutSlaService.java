package com.tencent.service;

import com.tencent.db.ChatMessage;
import com.tencent.db.ChatMessageArchiveDbService;
import com.tencent.db.CustomerGroupDbService;
import com.tencent.db.LocalDbService;
import com.tencent.db.ReplyTimeoutSlaRoom;
import com.tencent.db.ReplyTimeoutSlaState;
import com.tencent.dto.finance.FinanceArchiveDecryptedItem;
import com.tencent.entity.BotOutboxTask;
import com.tencent.entity.BranchCompany;
import com.tencent.service.finance.SessionArchiveMessageMeta;
import com.tencent.service.finance.SessionArchiveTextExtractor;
import com.tencent.service.qa.QaAutoReplyService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 客户群「最后一条客户发言后」在 {@code replyTimeoutMinutes} 内是否有员工跟进的 SLA；到期则发应用消息并归档。
 */
@Slf4j
@Service
public class ReplyTimeoutSlaService {

    private static final ZoneId LOG_ZONE = ZoneId.systemDefault();

    /** 告警正文中的时间展示（与敏感词告警等一致）。 */
    private static final DateTimeFormatter REPLY_TIMEOUT_BODY_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy年MM月dd日  HH:mm:ss").withZone(LOG_ZONE);

    private final LocalDbService localDbService;
    private final WeWorkExternalContactClient weWorkExternalContactClient;
    private final WeWorkNotifyService weWorkNotifyService;
    private final InvalidCustomerMsgService invalidCustomerMsgService;
    private final SensitiveHitNotifyRecordService notifyRecordService;
    private final BotOutboxService botOutboxService;
    /** 归档库/客户群服务为条件 Bean（未开启会话存档库时不存在），用 Provider 惰性获取。 */
    private final ObjectProvider<ChatMessageArchiveDbService> chatMessageArchiveDbProvider;
    private final ObjectProvider<CustomerGroupDbService> customerGroupDbProvider;
    private final AlertReceiverResolver alertReceiverResolver;

    /**
     * 问答库编排（可选）：未开启会话存档库时该 Bean 不存在，{@link #enqueueTimeoutNotice} 自动走原有固定话术。
     */
    private final ObjectProvider<QaAutoReplyService> qaAutoReplyProvider;

    private final boolean enabled;
    private final boolean notifyWithoutGroupName;
    /** 超时预警联动：是否同时把安抚话术写入机器人发件箱，由客户端发到客户群。 */
    private final boolean groupNoticeEnabled;
    /** 超时预警联动的正文模板，支持 {groupName} / {minutes} 占位符。 */
    private final String groupNoticeContent;
    private final Path stateBaseDir;
    /** 启动回溯窗口（毫秒）：只处理「当前时刻 - N 分钟」之内有客户消息的群；更早的直接清掉，避免启动后补报历史超时。 */
    private final long retroactiveWindowMs;

    /** 无效消息已实际剔除（不刷新计时）次数；关闭与影子模式不累计。 */
    private final AtomicLong invalidSuppressedCount = new AtomicLong();
    /** 影子模式命中次数（本应剔除，但行为未变，仅记录）。 */
    private final AtomicLong invalidShadowHitCount = new AtomicLong();
    /** 群名获取失败（含 60011 权限盲区）导致该轮跳过/降级的次数。 */
    private final AtomicLong groupNameMissingCount = new AtomicLong();

    private final ConcurrentHashMap<String, Object> corpidStateLocks = new ConcurrentHashMap<>();

    public ReplyTimeoutSlaService(LocalDbService localDbService, WeWorkExternalContactClient weWorkExternalContactClient, WeWorkNotifyService weWorkNotifyService,
            InvalidCustomerMsgService invalidCustomerMsgService, SensitiveHitNotifyRecordService notifyRecordService,
            BotOutboxService botOutboxService,
            ObjectProvider<ChatMessageArchiveDbService> chatMessageArchiveDbProvider,
            ObjectProvider<CustomerGroupDbService> customerGroupDbProvider,
            AlertReceiverResolver alertReceiverResolver,
            ObjectProvider<QaAutoReplyService> qaAutoReplyProvider,
            @Value("${wework.reply-timeout.enabled:true}") boolean enabled,
            @Value("${wework.reply-timeout.state-dir:data/reply-timeout-sla}") String stateDir,
            @Value("${wework.reply-timeout.notify-without-group-name:false}") boolean notifyWithoutGroupName,
            @Value("${wework.reply-timeout.group-notice-enabled:false}") boolean groupNoticeEnabled,
            @Value("${wework.reply-timeout.group-notice-content:}") String groupNoticeContent,
            @Value("${wework.reply-timeout.retroactive-window-minutes:1440}") int retroactiveWindowMinutes) {
        this.localDbService = localDbService;
        this.weWorkExternalContactClient = weWorkExternalContactClient;
        this.weWorkNotifyService = weWorkNotifyService;
        this.invalidCustomerMsgService = invalidCustomerMsgService;
        this.notifyRecordService = notifyRecordService;
        this.botOutboxService = botOutboxService;
        this.chatMessageArchiveDbProvider = chatMessageArchiveDbProvider;
        this.customerGroupDbProvider = customerGroupDbProvider;
        this.alertReceiverResolver = alertReceiverResolver;
        this.qaAutoReplyProvider = qaAutoReplyProvider;
        this.enabled = enabled;
        this.notifyWithoutGroupName = notifyWithoutGroupName;
        this.groupNoticeEnabled = groupNoticeEnabled;
        this.groupNoticeContent = groupNoticeContent;
        this.stateBaseDir = Path.of(stateDir);
        this.retroactiveWindowMs = Math.max(1, retroactiveWindowMinutes) * 60_000L;
    }

    public long getInvalidSuppressedCount() {
        return invalidSuppressedCount.get();
    }

    public long getInvalidShadowHitCount() {
        return invalidShadowHitCount.get();
    }

    public long getGroupNameMissingCount() {
        return groupNameMissingCount.get();
    }

    /**
     * 无新消息时仍根据当前时间检查已挂起的超时（避免长期无拉取导致永不告警）。
     */
    public void flushDueDeadlinesOnly(
            BranchCompany branch,
            String tenantName,
            String corpid,
            String groupInfoSecret,
            String agentId,
            int replyTimeoutMinutes,
            List<String> notifyUserIds,
            boolean replyTimeoutNotifyEnabled) {
        if (!enabled) {
            return;
        }
        int minutes = normalizeReplyMinutes(replyTimeoutMinutes);
        String stateKey = stateKeyForCorpid(corpid);
        synchronized (corpidLock(stateKey)) {
            StateLoad load = loadState(stateKey);
            long nowMs = Instant.now().toEpochMilli();
            if (replyTimeoutNotifyEnabled) {
                evaluateAndNotify(branch, tenantName, corpid, groupInfoSecret, agentId, notifyUserIds, minutes, load.state(), nowMs, new LinkedHashMap<>());
            }
            if (!load.readFailed()) {
                saveState(stateKey, load.state());
            } else {
                log.warn("[回复SLA] 本次跳过写入状态文件（读取状态失败）corpid={}", corpid);
            }
        }
    }

    /**
     * 将本批解密消息按时间排序应用 SLA 状态，并在批末结合 {@link Instant#now()} 触发到期告警。
     *
     * @param groupNameCache 可为空；若某 room 需要群名且不在 map 中，会按需拉取并写入 map 供后续条目共用
     */
    public void ingestBatchAndFlush(
            BranchCompany branch,
            String tenantName,
            String corpid,
            String groupInfoSecret,
            String agentId,
            int replyTimeoutMinutes,
            List<String> notifyUserIds,
            boolean replyTimeoutNotifyEnabled,
            List<FinanceArchiveDecryptedItem> items,
            Map<String, String> groupNameCache) {
        if (!enabled) {
            return;
        }
        int minutes = normalizeReplyMinutes(replyTimeoutMinutes);
        Map<String, String> names = groupNameCache != null ? groupNameCache : new LinkedHashMap<>();
        String stateKey = stateKeyForCorpid(corpid);
        synchronized (corpidLock(stateKey)) {
            StateLoad load = loadState(stateKey);
            ReplyTimeoutSlaState state = load.state();
            // 启动回溯窗口过滤：把「pending 客户消息时间 > 启动回溯窗口」的老状态清掉
            // 场景：后端重启后，状态文件里有几天前的 pending，不应再补报超时预警
            long nowMs = Instant.now().toEpochMilli();
            long retroactiveDeadline = nowMs - retroactiveWindowMs;
            List<String> staleRooms = new ArrayList<>();
            for (Map.Entry<String, ReplyTimeoutSlaRoom> e : state.rooms.entrySet()) {
                ReplyTimeoutSlaRoom r = e.getValue();
                if (r.pendingCustomerMsgTimeMs > 0 && r.pendingCustomerMsgTimeMs < retroactiveDeadline) {
                    staleRooms.add(e.getKey());
                }
            }
            for (String roomId : staleRooms) {
                log.info("[回复SLA] 回溯窗口过滤：roomId={} 的 pending 客户消息距现在已超过 {} 分钟，清掉不补报",
                        roomId, retroactiveWindowMs / 60_000L);
                state.rooms.remove(roomId);
            }
            List<FinanceArchiveDecryptedItem> batch = new ArrayList<>();
            if (items != null) {
                for (FinanceArchiveDecryptedItem it : items) {
                    if (it != null && it.decryptError() == null) {
                        batch.add(it);
                    }
                }
            }
            record ItemWithMeta(FinanceArchiveDecryptedItem item, SessionArchiveMessageMeta.Parsed meta) {}
            List<ItemWithMeta> sorted = new ArrayList<>();
            for (FinanceArchiveDecryptedItem item : batch) {
                SessionArchiveMessageMeta.parse(item.plaintextJson(), item.msgid()).ifPresent(p -> sorted.add(new ItemWithMeta(item, p)));
            }
            sorted.sort(
                    Comparator.comparingLong((ItemWithMeta w) -> w.meta().msgTimeEpochMs())

                            .thenComparingLong(w -> w.item().seq()));
            for (ItemWithMeta row : sorted) {
                FinanceArchiveDecryptedItem item = row.item();
                SessionArchiveMessageMeta.Parsed p = row.meta();
                ReplyTimeoutSlaRoom r = state.rooms.computeIfAbsent(p.roomId(), k -> new ReplyTimeoutSlaRoom());
                switch (p.senderRole()) {
                    case EXTERNAL -> {
                        // 无效客户消息剔除：影子模式只记录；剔除模式不刷新计时、不重置已告警标记（决策 A）
                        boolean suppressRefresh = false;
                        if (invalidCustomerMsgService.isSuppressionActive() || invalidCustomerMsgService.isShadowActive()) {
                            boolean invalid = invalidCustomerMsgService.isInvalidMessage(p.msgType(), item.plaintextJson());
                            if (invalid) {
                                if (invalidCustomerMsgService.isSuppressionActive()) {
                                    invalidSuppressedCount.incrementAndGet();
                                    suppressRefresh = true;
                                    log.info("[超时SLA][剔除] 无效客户消息不刷新计时 corpid={} roomid={} msgtype={}", corpid, p.roomId(), p.msgType());
                                } else {
                                    invalidShadowHitCount.incrementAndGet();
                                    log.info("[超时SLA][shadow] 无效客户消息（影子记录，行为未变） corpid={} roomid={} msgtype={} 片段={}",
                                            corpid, p.roomId(), p.msgType(), abbreviateForNotify(buildCustomerLastContentPreview(item.plaintextJson()), 120));
                                }
                            }
                        }
                        if (!suppressRefresh) {
                            archiveUnclosedAlert(r);
                            r.pendingCustomerMsgTimeMs = p.msgTimeEpochMs();
                            r.pendingCustomerMsgid = item.msgid() != null ? item.msgid() : p.msgid();
                            r.pendingCustomerSeq = item.seq();
                            r.pendingCustomerContentPreview = buildCustomerLastContentPreview(item.plaintextJson());
                            r.slaNotified = false;
                        }
                    }
                    case INTERNAL -> {
                        // 排除名单里的 userid 发的 INTERNAL 消息不算跟进（比如 bot-agent 自己发的安抚话术）
                        Set<String> excluded = botOutboxService.getExcludedUserIds(corpid);
                        if (!excluded.isEmpty() && excluded.contains(p.senderUserId())) {
                            log.debug("[回复SLA] 跳过排除名单 userid={} 的 INTERNAL 消息 roomId={}", p.senderUserId(), p.roomId());
                            break;
                        }
                        if (r.pendingCustomerMsgTimeMs > 0 && p.msgTimeEpochMs() > r.pendingCustomerMsgTimeMs) {
                            // 已告警过的 pending 被员工发言消除 → 记一条闭环事件
                            // 响应时长按「告警发出 → 员工回复」计；客户末条 → 告警的差额即超时时长
                            if (r.slaNotified) {
                                notifyRecordService.appendReplyClosed(tenantName, corpid, p.roomId(),
                                        r.pendingCustomerMsgTimeMs, r.slaNotifiedAtMs, p.msgTimeEpochMs());
                            }
                            // 客户在回复前又发过消息、把更早的已告警 pending 顶掉的，这里一并补闭环，
                            // 否则那些告警会永久停在「未闭环」，导出侧显示成「未回复」
                            closeUnclosedAlerts(tenantName, corpid, p.roomId(), r, p.msgTimeEpochMs());
                            // 业务员已跟进 → 取消发件箱里同 roomId 的 PENDING TIMEOUT_NOTICE
                            // 否则客户端还会把安抚话术发进客户群，造成二次骚扰
                            try {
                                botOutboxService.cancelPendingTimeoutNotice(
                                        corpid, p.roomId(), r.pendingCustomerMsgid);
                            } catch (Exception e) {
                                log.warn("[回复SLA] 取消发件箱 TIMEOUT_NOTICE 失败 roomId={} err={}",
                                        p.roomId(), e.getMessage());
                            }
                            state.rooms.remove(p.roomId());
                        }
                    }
                    default -> {
                    }
                }
            }
            // nowMs 已在上方回溯窗口过滤处声明，直接复用
            if (replyTimeoutNotifyEnabled) {
                evaluateAndNotify(branch, tenantName, corpid, groupInfoSecret, agentId, notifyUserIds, minutes, state, nowMs, names);
            }
            if (!load.readFailed()) {
                saveState(stateKey, state);
            } else {
                log.warn("[回复SLA] 本次跳过写入状态文件（读取状态失败）corpid={}", corpid);
            }
        }
    }

    private void evaluateAndNotify(
            BranchCompany branch,
            String tenantName,
            String corpid,
            String groupInfoSecret,
            String agentId,
            List<String> notifyUserIds,
            int replyTimeoutMinutes,
            ReplyTimeoutSlaState state,
            long nowMs,
            Map<String, String> groupNameCache) {

        if (!StringUtils.hasText(groupInfoSecret) || !StringUtils.hasText(agentId)) {
            return;
        }
        long windowMs = replyTimeoutMinutes * 60_000L;

        for (Map.Entry<String, ReplyTimeoutSlaRoom> e : new ArrayList<>(state.rooms.entrySet())) {
            String roomId = e.getKey();
            ReplyTimeoutSlaRoom r = e.getValue();
            if (r.pendingCustomerMsgTimeMs <= 0 || r.slaNotified) {
                continue;
            }
            if (nowMs < r.pendingCustomerMsgTimeMs + windowMs) {
                continue;
            }
            // B 类假未回复防护：内存状态机可能漏看员工发言（解密失败 / 批次过滤 / 拉取竞态），
            // 发告警前回查归档库确认「客户末条之后是否真的没人回复」；命中则撤回本次告警。
            // 回查异常按 fail-open 处理（照常告警），避免数据库抖动把告警整体静音。
            Long replyAtMs = findInternalReplyAfterPending(corpid, roomId, r.pendingCustomerMsgTimeMs);
            if (replyAtMs != null) {
                log.info("[超时SLA][B类拦截] 客户末条之后库中已有员工发言，撤回本次告警 corpid={} roomid={} pending={}",
                        corpid, roomId, r.pendingCustomerMsgTimeMs);
                // 被撤回的这条告警没发出去，但它之前可能还有已发未闭环的告警 —— 既然员工已回复，一并补闭环
                closeUnclosedAlerts(tenantName, corpid, roomId, r, replyAtMs);
                state.rooms.remove(roomId);
                continue;
            }
            String groupTitle = resolveGroupTitle(branch, corpid, groupInfoSecret, agentId, roomId, groupNameCache);

            // 群名是否真实解析成功：联动发客户群必须靠群名定位，降级占位名不能用于发送
            boolean groupNameResolved = StringUtils.hasText(groupTitle);

            if (!groupNameResolved) {
                // 群名拉取失败（含 60011 权限盲区）：计数并按配置决定静默跳过或降级告警
                groupNameMissingCount.incrementAndGet();
                if (!notifyWithoutGroupName) {
                    // info 级：降级开关未开时这里是漏报现场，必须可查（2026-12-01 从 debug 提升）
                    log.info("[超时SLA] 群名获取失败，本轮跳过告警 corpid={} roomid={}", corpid, roomId);
                    continue;
                }
                groupTitle = "（群名获取受限 roomid=" + roomId + "）";
            }

            long deadlineMs = r.pendingCustomerMsgTimeMs + windowMs;
            String preview = StringUtils.hasText(r.pendingCustomerContentPreview)
                    ? r.pendingCustomerContentPreview
                    : "（暂无存档明文）";
            String body = formatReplyTimeoutNotifyBody(groupTitle, replyTimeoutMinutes, r.pendingCustomerMsgTimeMs, deadlineMs, preview);
            // 收件人 = 名单全员 + 群成员线（灰度开启时），并集去重；开关关闭时等价原名单
            List<String> receivers = alertReceiverResolver.resolve(corpid, roomId, notifyUserIds);
            if (receivers == null || receivers.isEmpty()) {
                continue;
            }
            boolean sent = weWorkNotifyService.sendReplyTimeout(
                    branch,
                    corpid,
                    groupInfoSecret,
                    agentId,
                    new WeWorkNotifyService.ReplyTimeoutPayload(
                            tenantName,
                            corpid,
                            roomId,
                            groupTitle,
                            replyTimeoutMinutes,
                            r.pendingCustomerMsgTimeMs,
                            r.pendingCustomerMsgid,
                            r.pendingCustomerSeq,
                            preview,
                            receivers,
                            body));
            if (sent) {
                r.slaNotified = true;
                r.slaNotifiedAtMs = nowMs;
                log.info(
                        "[超时未回复] 已向配置成员发送应用消息 企业={} roomid={} 阈值={}min",
                        tenantName,
                        roomId,
                        replyTimeoutMinutes);
                // 超时预警联动：应用消息发成功后，再把同一条客户末条对应的安抚话术交给客户端发进客户群
                if (groupNameResolved) {
                    enqueueTimeoutNotice(branch.getId(), corpid, roomId, groupTitle,
                            r.pendingCustomerMsgid, replyTimeoutMinutes, r.pendingCustomerContentPreview);
                }
            } else {
                log.warn(
                        "[超时未回复] 应用消息发送失败，未写入流水且未标记已通知 企业={} roomid={}",
                        tenantName,
                        roomId);
            }
        }
    }

    /**
     * 超时预警联动：把一条客户群安抚话术写入机器人发件箱，由 Mac / Windows 客户端发送。
     *
     * <p>同一个客户末条消息只发一次：以 {@code sourceMsgId} 作为幂等键，
     * {@link BotOutboxService#enqueue} 命中重复时直接返回已有任务。
     * 开关关闭、机器人未启用或话术为空时静默跳过，不影响既有的应用消息告警。</p>
     *
     * <p>问答库接入后：该分公司开关打开时改走三层路由（关键词 → 兜底），
     * 路由在独立线程池异步执行，不阻塞 SLA 扫描；任何环节失败都会自动退回下面这段固定话术。</p>
     */
    private void enqueueTimeoutNotice(String branchId, String corpid, String roomId, String groupTitle,
            String sourceMsgId, int replyTimeoutMinutes, String customerQuestion) {
        if (!groupNoticeEnabled || !botOutboxService.isEnabled()) {
            return;
        }
        if (!StringUtils.hasText(groupNoticeContent)) {
            return;
        }
        String content = groupNoticeContent
                .replace("{groupName}", groupTitle)
                .replace("{minutes}", String.valueOf(replyTimeoutMinutes))
                .trim();
        if (!StringUtils.hasText(content)) {
            return;
        }

        // 问答库：已启用问答库的分公司，由「超时未回复触发」开关真正决定发不发；
        // 未启用问答库的分公司维持原有固定话术（向后兼容）。
        QaAutoReplyService qaAutoReply = qaAutoReplyProvider.getIfAvailable();
        if (qaAutoReply != null && qaAutoReply.enabledFor(branchId, corpid)) {
            if (qaAutoReply.timeoutEnabledFor(branchId, corpid)) {
                qaAutoReply.submitTimeoutReply(qaAutoReply.newTimeoutTask(
                        branchId, corpid, roomId, groupTitle, sourceMsgId, customerQuestion, content));
            } else {
                // 注意：这里必须 return，否则会落到下面的固定话术分支，
                // 表现为「关了开关客户端还在发」——2026-11-27 踩过。
                log.info("[超时未回复] 分公司已关闭「超时未回复触发」，不向客户群发送 corpid={} roomid={}",
                        corpid, roomId);
            }
            return;
        }

        // 灰度门槛：问答库总开关关闭时走的是这段老逻辑固定话术，不经过 QaAutoReplyService.submitReply，
        // 必须在这里也判一次团队档案，否则「没配团队不发」会被这条路径绕过。
        if (qaAutoReply != null && !qaAutoReply.passTeamGateForLegacy(
                branchId, corpid, roomId, groupTitle, sourceMsgId, customerQuestion, content)) {
            return;
        }

        try {
            BotOutboxTask task = botOutboxService.enqueue(corpid, roomId, groupTitle, content,
                    BotOutboxTask.KIND_TIMEOUT_NOTICE, sourceMsgId);
            log.info("[超时未回复] 已登记客户群安抚话术 企业={} roomid={} 任务={}", corpid, roomId, task.getId());
        } catch (IOException e) {
            log.warn("[超时未回复] 登记客户群安抚话术失败 企业={} roomid={}", corpid, roomId, e);
        }
    }

    /**
     * B 类假未回复防护：回查归档库，取「客户末条消息之后」最早一条员工（INTERNAL）发言时间。
     *
     * <p>只认库中已落库的消息（比内存状态机更新），且排除机器人发件箱的 userid，
     * 否则我们自己发出的安抚话术会被误判成「员工已回复」。
     * 返回 null 表示没有员工回复或查询失败 → 调用方照常告警（fail-open）。</p>
     */
    private Long findInternalReplyAfterPending(String corpid, String roomId, long pendingMsgTimeMs) {
        ChatMessageArchiveDbService db = chatMessageArchiveDbProvider.getIfAvailable();
        if (db == null) {
            return null;
        }
        try {
            LocalDateTime start = LocalDateTime.ofInstant(Instant.ofEpochMilli(pendingMsgTimeMs), LOG_ZONE);
            LocalDateTime end = LocalDateTime.now(LOG_ZONE).plusMinutes(1);
            List<ChatMessage> rows = db.query(corpid, roomId, null, start, end, 1, 50);
            if (rows == null || rows.isEmpty()) {
                return null;
            }
            Set<String> excluded = botOutboxService.getExcludedUserIds(corpid);
            Long earliest = null;
            for (ChatMessage m : rows) {
                if (m == null || m.getMsgTime() == null) {
                    continue;
                }
                if (!"INTERNAL".equalsIgnoreCase(m.getSenderRole())) {
                    continue;
                }
                long t = m.getMsgTime().atZone(LOG_ZONE).toInstant().toEpochMilli();
                if (t <= pendingMsgTimeMs) {
                    continue;
                }
                if (excluded != null && !excluded.isEmpty() && excluded.contains(m.getSenderId())) {
                    continue;
                }
                if (earliest == null || t < earliest) {
                    earliest = t;
                }
            }
            return earliest;
        } catch (Exception e) {
            log.warn("[超时SLA][B类拦截] 回查员工回复失败，按原逻辑照常告警 corpid={} roomid={} err={}",
                    corpid, roomId, e.getMessage());
            return null;
        }
    }

    /** 单群待补闭环列表上限：保留最近 N 条已告警未闭环的客户末条，防止状态文件无限膨胀。 */
    private static final int MAX_UNCLOSED_ALERTS = 20;

    /**
     * 客户新消息要顶掉 pending 时调用：若旧 pending 已经发过告警，把它记入待补闭环列表。
     *
     * <p>单群只有一个 pending 槽，客户在自己被回复前又发消息会把已告警的 pending 顶掉；
     * 不记下来的话，那条已发出的告警永远等不到 reply_closed，导出侧会一直显示「未回复」。</p>
     */
    private void archiveUnclosedAlert(ReplyTimeoutSlaRoom r) {
        if (r == null || !r.slaNotified || r.pendingCustomerMsgTimeMs <= 0) {
            return;
        }
        List<ReplyTimeoutSlaRoom.UnclosedAlert> list = r.unclosedAlertsOrCreate();
        for (ReplyTimeoutSlaRoom.UnclosedAlert a : list) {
            if (a != null && a.customerMsgTimeMs == r.pendingCustomerMsgTimeMs) {
                return; // 幂等：同一条客户末条只记一次
            }
        }
        list.add(new ReplyTimeoutSlaRoom.UnclosedAlert(r.pendingCustomerMsgTimeMs, r.slaNotifiedAtMs));
        while (list.size() > MAX_UNCLOSED_ALERTS) {
            list.remove(0);
        }
    }

    /**
     * 员工回复到达时：把待补闭环列表里早于该回复的告警统一补写 {@code reply_closed}。
     *
     * <p>响应时长按「该条告警发出 → 本次员工回复」计，与正常闭环口径一致。</p>
     */
    private void closeUnclosedAlerts(String tenantName, String corpid, String roomId,
            ReplyTimeoutSlaRoom r, long replyAtMs) {
        if (r == null || r.unclosedAlerts == null || r.unclosedAlerts.isEmpty()) {
            return;
        }
        List<ReplyTimeoutSlaRoom.UnclosedAlert> keep = new ArrayList<>();
        for (ReplyTimeoutSlaRoom.UnclosedAlert a : r.unclosedAlerts) {
            if (a == null || a.customerMsgTimeMs <= 0) {
                continue;
            }
            if (a.customerMsgTimeMs < replyAtMs) {
                notifyRecordService.appendReplyClosed(tenantName, corpid, roomId,
                        a.customerMsgTimeMs, a.notifiedAtMs, replyAtMs);
                log.info("[超时SLA][补闭环] 被新客户消息顶掉的告警补写闭环 corpid={} roomid={} customerMsg={} replyAt={}",
                        corpid, roomId, a.customerMsgTimeMs, replyAtMs);
            } else {
                keep.add(a);
            }
        }
        // 空列表置 null：状态文件 JsonInclude.NON_NULL，避免写入无用空数组
        r.unclosedAlerts = keep.isEmpty() ? null : keep;
    }

    private String resolveGroupTitle(
            BranchCompany branch,
            String corpid,
            String groupInfoSecret,
            String agentId,
            String roomId,
            Map<String, String> cache) {
        if (cache.containsKey(roomId)) {
            return cache.get(roomId);
        }
        String groupChatName =
                weWorkExternalContactClient.getCustomerGroupChatName(branch, corpid, groupInfoSecret, agentId, roomId);
        if (!StringUtils.hasText(groupChatName)) {
            // 历史群名映射兜底（2026-12-01）：groupchat/get 失败多为 60011 权限盲区（群主不在客户联系应用
            // 可见范围），约 50% 的盲区群在每日扫描快照里留有历史群名，18% 在会话存档回填里有，命中即可正常告警。
            CustomerGroupDbService cgDb = customerGroupDbProvider.getIfAvailable();
            if (cgDb != null) {
                String hist = cgDb.findGroupNameByChatId(corpid, roomId);
                if (StringUtils.hasText(hist)) {
                    log.info("[超时SLA] 群名接口失败，使用客户群扫描历史群名 corpid={} roomid={} name={}", corpid, roomId, hist);
                    cache.put(roomId, hist);
                    return hist;
                }
            }
            ChatMessageArchiveDbService cmDb = chatMessageArchiveDbProvider.getIfAvailable();
            if (cmDb != null) {
                String hist = cmDb.findLatestRoomName(roomId);
                if (StringUtils.hasText(hist)) {
                    log.info("[超时SLA] 群名接口失败，使用会话存档历史群名 corpid={} roomid={} name={}", corpid, roomId, hist);
                    cache.put(roomId, hist);
                    return hist;
                }
            }
            // 提升到 info：这是 T5/T2 漏报的关键现场，debug 级别在保活日志覆盖下永远查不到
            log.info("[超时SLA] 群名获取失败且无历史群名可映射 corpid={} roomid={}", corpid, roomId);
        }
        cache.put(roomId, groupChatName);
        return groupChatName;
    }

    private static String formatReplyTimeoutInstant(long epochMs) {
        return REPLY_TIMEOUT_BODY_TIME_FMT.format(Instant.ofEpochMilli(epochMs));
    }

    /**
     * 超时未跟进应用消息正文：群名称、阈值、末条原文（文本类）或「非文本」、末条时间与截止时刻。
     */
    private static String formatReplyTimeoutNotifyBody(String groupTitle, int replyTimeoutMinutes, long pendingCustomerMsgTimeMs, long deadlineMs,
            String customerLastPreview) {
        String safePreview = customerLastPreview != null ? customerLastPreview : "（暂无存档明文）";
        StringBuilder b = new StringBuilder(320 + Math.min(safePreview.length(), 800));
        b.append("【会话存档·超时未回复提醒】\n");
        b.append("客户发出末条消息后，在设定时限内未见员工群内跟进，请关注并及时处理。\n\n");
        b.append("群名称：").append(groupTitle != null ? groupTitle : "").append('\n');
        b.append("超时阈值：").append(replyTimeoutMinutes).append(" 分钟\n");
        b.append("客户末条原文：").append(safePreview).append('\n');
        b.append("客户末条时间：").append(formatReplyTimeoutInstant(pendingCustomerMsgTimeMs)).append('\n');
        b.append("最迟跟进截止：").append(formatReplyTimeoutInstant(deadlineMs));

        return b.toString();
    }

    /**
     * 从会话存档解密 JSON 抽取可用于告警的「末条」展示：仅文本（text / markdown / mixed 内文本）；否则返回「非文本」。
     */
    static String buildCustomerLastContentPreview(String plaintextJson) {
        if (!StringUtils.hasText(plaintextJson)) {
            return "非文本";
        }
        List<String> segments = SessionArchiveTextExtractor.extractTextSegments(plaintextJson);
        if (segments.isEmpty()) {
            return "非文本";
        }
        String joined = String.join("\n", segments).trim();
        if (!StringUtils.hasText(joined)) {
            return "非文本";
        }
        return abbreviateForNotify(joined, 600);
    }

    private static String abbreviateForNotify(String s, int maxChars) {
        String t = s.replace('\r', ' ');
        if (t.length() <= maxChars) {
            return t;
        }
        return t.substring(0, maxChars) + "...";
    }

    private static int normalizeReplyMinutes(int minutes) {
        if (minutes < 1) {
            return 120;
        }
        return Math.min(minutes, 8760 * 60);
    }

    /** 与状态文件名 {@code {corpid}_sla.json} 对应的锁粒度。 */
    private Object corpidLock(String corpidSanitizedKey) {
        String id = corpidSanitizedKey == null || corpidSanitizedKey.isBlank() ? "unknown" : corpidSanitizedKey;
        return corpidStateLocks.computeIfAbsent(id, k -> new Object());
    }

    private static String stateKeyForCorpid(String corpid) {
        String s = sanitizeCorpidSegment(corpid);
        return s.isEmpty() ? "unknown" : s;
    }

    private static String sanitizeCorpidSegment(String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return "";
        }
        return corpid.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private Path statePath(String corpidSanitizedKey) {
        String safe = corpidSanitizedKey == null || corpidSanitizedKey.isBlank() ? "unknown" : corpidSanitizedKey.replaceAll("[^a-zA-Z0-9._-]", "_");
        return stateBaseDir.resolve(safe + "_sla.json");
    }

    private record StateLoad(ReplyTimeoutSlaState state, boolean readFailed) {}

    private StateLoad loadState(String corpidSanitizedKey) {
        Path path = statePath(corpidSanitizedKey);
        LocalDbService.ReplyTimeoutSlaLoadResult r = localDbService.loadReplyTimeoutSlaState(path);
        return new StateLoad(r.state(), r.readFailed());
    }

    private void saveState(String corpidSanitizedKey, ReplyTimeoutSlaState state) {
        Path path = statePath(corpidSanitizedKey);
        try {
            localDbService.saveReplyTimeoutSlaState(stateBaseDir, path, state);
        } catch (IOException e) {
            log.warn("[回复SLA] 写入状态失败 path={}", path.toAbsolutePath(), e);
        }
    }
}
