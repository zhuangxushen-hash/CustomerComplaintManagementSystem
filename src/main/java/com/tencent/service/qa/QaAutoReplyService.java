package com.tencent.service.qa;

import com.tencent.db.QaDbService;
import com.tencent.dto.QaConfigView;
import com.tencent.dto.QaRouteLogRecord;
import com.tencent.entity.BotOutboxTask;
import com.tencent.service.BotOutboxService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 自动回复编排：提交路由任务 → 三层匹配 → 写发件箱。
 *
 * <p><b>线程池隔离是硬要求：</b>绝不能复用会话存档池或 {@code gm-scan} 池用过的执行资源——
 * 此前群扫描线程池被会话存档占满导致全量失败的教训还在这里。队列满时直接在调用线程
 * 降级为固定话术，既不丢任务，也不让路由计算跑到 SLA 扫描线程里。</p>
 *
 * <p><b>灰度门槛（2026-11-30）：</b>{@code wework.qa.team-gate.enabled=true}（默认）时，
 * 只有「群所属团队（含继承上级）配了档案」的群才发机器人消息，没配的一律不发，
 * 并在路由日志留一条 {@code TEAM_NOT_CONFIGURED}（content 记本来会回什么），便于灰度期核对。
 * 两个触发口（超时 / @）都经过 {@link #submitReply}，因此统一在此拦截；线程池满的降级路径
 * {@code degradeToTemplate} 也单独判一次，避免绕过门槛。全面推行时把开关改为 false 并重启即可。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
public class QaAutoReplyService {

    private static final String TRIGGER_TIMEOUT = "TIMEOUT";
    private static final String TRIGGER_MENTION = "MENTION";

    private final QaRouter router;
    private final QaConfigService configService;
    private final QaRouteLogService logService;
    private final QaDbService qaDbService;
    private final BotOutboxService outboxService;
    private final QaTeamProfileService teamProfileService;

    /**
     * 灰度门槛开关：默认 true=只发给配了团队档案的群。全面推行时在 yml 里改成 false 并重启。
     *
     * <p>用 {@code @Value} 字段而非构造参数，是为了不动现有手写构造器；Spring 字段注入在构造后完成，
     * 此时任务还没进来，时序安全。</p>
     */
    @Value("${wework.qa.team-gate.enabled:true}")
    private boolean teamGateEnabled;

    /** 售后高风险词（退款/投诉）拦截。独立 Bean，不随归档库开关变化，故用字段注入不动现有构造器。 */
    @Autowired
    private AfterSaleGuardService afterSaleGuard;

    /** L2-K 影子（只记录不发送）。装配失败时为 null，跳过即可。 */
    @Autowired(required = false)
    private QaL2ShadowService l2Shadow;

    /** L2 影子用的前文上下文（只影响影子，不改 L1 关键词匹配）。 */
    @Autowired(required = false)
    private QaContextService qaContext;

    private final ThreadPoolExecutor executor;

    /** 同群兜底频控：key = corpid::roomId，value = 上次发送时间。单实例内存态，重启丢失可接受。 */
    private final ConcurrentHashMap<String, Long> lastFallbackAt = new ConcurrentHashMap<>();

    public QaAutoReplyService(QaRouter router, QaConfigService configService,
            QaRouteLogService logService, QaDbService qaDbService, BotOutboxService outboxService,
            QaTeamProfileService teamProfileService) {
        this.router = router;
        this.configService = configService;
        this.logService = logService;
        this.qaDbService = qaDbService;
        this.outboxService = outboxService;
        this.teamProfileService = teamProfileService;

        this.executor = new ThreadPoolExecutor(4, 8, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(100),
                r -> {
                    Thread t = new Thread(r, "qa-route");
                    t.setDaemon(true);
                    return t;
                },
                (r, pool) -> {
                    // 队列满：在调用线程直接降级，绝不丢任务、绝不在 SLA 线程里跑路由
                    if (r instanceof QaReplyTask task) {
                        log.warn("[问答库] 路由线程池已满，直接降级固定话术 roomId={}", task.roomId);
                        task.degradeToTemplate();
                    }
                });
    }

    public boolean enabledFor(String branchId, String corpid) {
        return configService.enabledFor(branchId, corpid);
    }

    /** 超时触发是否开启（总开关 + 超时开关）。 */
    public boolean timeoutEnabledFor(String branchId, String corpid) {
        return configService.timeoutEnabledFor(branchId, corpid);
    }

    public void submitReply(QaReplyTask task) {
        if (task == null) {
            return;
        }
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            log.warn("[问答库] 提交任务被拒绝，直接降级固定话术 roomId={}", task.roomId);
            task.degradeToTemplate();
        }
    }

    /** 兼容旧调用名（超时触发路径）。 */
    public void submitTimeoutReply(QaReplyTask task) {
        submitReply(task);
    }

    /** 构造一条超时触发任务。调用方（SLA）拿不到内部类构造细节，统一走这个工厂。 */
    public QaReplyTask newTimeoutTask(String branchId, String corpid, String roomId, String groupName,
            String sourceMsgId, String question, String templateContent) {
        return new QaReplyTask(branchId, corpid, roomId, groupName, sourceMsgId, question,
                templateContent, TRIGGER_TIMEOUT);
    }

    /**
     * 供「老逻辑固定话术」路径复用的灰度判定（超时触发在问答库总开关关闭时走 ReplyTimeoutSlaService 直接 enqueue，
     * 不经过本类的 submitReply，必须单独判一次，否则灰度门槛可被绕过）。
     *
     * @return true=允许发送；false=没配团队档案，已写 TEAM_NOT_CONFIGURED 路由日志且本次不发
     */
    public boolean passTeamGateForLegacy(String branchId, String corpid, String roomId, String groupName,
            String sourceMsgId, String question, String templateContent) {
        if (!teamGateEnabled || hasTeamProfile(branchId, corpid, roomId)) {
            return true;
        }
        log.info("[问答库][灰度] 老逻辑固定话术命中未配团队档案的群，本次不发 corpid={} roomId={}",
                corpid, roomId);
        logService.log(new QaRouteLogRecord(branchId, corpid, roomId, sourceMsgId, question,
                TRIGGER_TIMEOUT, QaAnswer.LAYER_L3, null, "", "",
                templateContent, QaAnswer.REASON_TEAM_NOT_CONFIGURED, 0, null, null));
        return false;
    }

    /**
     * 构造一条 @ 触发任务。
     *
     * @param templateContent 兜底话术（线程池被拒等异常路径使用），用分公司配置的兜底而非超时安抚话术
     */
    public QaReplyTask newMentionTask(String branchId, String corpid, String roomId, String groupName,
            String sourceMsgId, String question, String templateContent) {
        return new QaReplyTask(branchId, corpid, roomId, groupName, sourceMsgId, question,
                templateContent, TRIGGER_MENTION);
    }

    /**
     * 灰度判定：这个群能否解析到团队档案（群所属部门，或逐级向上第一个配了档案的部门）。
     *
     * <p>与 {@link QaRouter} 取销售信息用同一套 {@code resolveForRoom}，口径一致；
     * 任何异常按「未配置」处理——灰度期宁可不发，不可误发。</p>
     */
    private boolean hasTeamProfile(String branchId, String corpid, String roomId) {
        try {
            return teamProfileService.resolveForRoom(corpid, roomId) != null;
        } catch (Exception e) {
            log.warn("[问答库][灰度] 团队档案判定异常，按未配置处理 corpid={} roomId={}：{}",
                    corpid, roomId, e.getMessage());
            return false;
        }
    }

    public long getFallbackRateLimitSize() {
        return lastFallbackAt.size();
    }

    private boolean passFallbackRateLimit(String branchId, String corpid, String roomId) {
        QaConfigView conf = configService.getOrDefault(branchId, corpid);
        int hours = conf.getFallbackMinHours() == null ? 24 : conf.getFallbackMinHours();
        if (hours <= 0) {
            return true;
        }
        String key = corpid + "::" + roomId;
        long now = System.currentTimeMillis();
        Long last = lastFallbackAt.get(key);
        if (last != null && now - last < hours * 3_600_000L) {
            return false;
        }
        lastFallbackAt.put(key, now);
        // 顺手清理一天前的旧记录，避免 Map 无限膨胀
        long cutoff = now - 24L * 3_600_000L;
        lastFallbackAt.entrySet().removeIf(e -> e.getValue() < cutoff);
        return true;
    }

    /**
     * 单条自动回复任务。
     */
    public final class QaReplyTask implements Runnable {

        private final String branchId;
        private final String corpid;
        private final String roomId;
        private final String groupName;
        private final String sourceMsgId;
        private final String question;
        /** 现有固定安抚话术，作为问答库任何环节失败时的最终兜底。 */
        private final String templateContent;
        /** TIMEOUT / MENTION，写入路由日志用于区分触发来源 */
        private final String triggerType;

        private QaReplyTask(String branchId, String corpid, String roomId, String groupName,
                String sourceMsgId, String question, String templateContent, String triggerType) {
            this.branchId = branchId;
            this.corpid = corpid;
            this.roomId = roomId;
            this.groupName = groupName;
            this.sourceMsgId = sourceMsgId;
            this.question = question;
            this.templateContent = templateContent;
            this.triggerType = triggerType;
        }

        @Override
        public void run() {
            // 售后高风险（退款/投诉/解约）不自动回复：机器人在这类问题上答错或答慢都会升级冲突，
            // 交给人工受理，安全网是既有的「超时未回复」告警。影子期也先记一条流水便于核对。
            if (afterSaleGuard.shouldBlockReply(question)) {
                List<String> hits = afterSaleGuard.match(question);
                afterSaleGuard.recordShadow(branchId, corpid, roomId, sourceMsgId, triggerType,
                        hits, question, "QA_BLOCKED");
                logService.log(toRecord(QaAnswer.l3("", QaAnswer.REASON_SKIPPED_HIGH_RISK, 0),
                        QaAnswer.REASON_SKIPPED_HIGH_RISK, null));
                log.info("[问答库] 命中售后高风险词 {}，本次不自动回复 corpid={} roomId={}",
                        hits, corpid, roomId);
                return;
            }

            // L2 影子：只记录「如果上线会回什么」，绝不发送。
            // 放在灰度门槛之前提交，才能看到全量覆盖面（含现在被 TEAM_NOT_CONFIGURED 拦掉的群）。
            // 前文上下文只喂给 L2（A/B 实测前3条使命中率 25%→60%），L1 关键词仍用原 question。
            if (l2Shadow != null) {
                String shadowQuestion = qaContext == null ? question
                        : qaContext.withContext(corpid, roomId, question);
                l2Shadow.submit(branchId, corpid, roomId, sourceMsgId, triggerType, shadowQuestion);
            }

            QaAnswer answer;
            try {
                answer = router.route(branchId, corpid, question, groupName, roomId);
            } catch (Exception e) {
                log.warn("[问答库] 路由异常，降级固定话术 corpid={} roomId={}", corpid, roomId, e);
                answer = QaAnswer.l3(templateContent, "ROUTE_ERROR", 0);
            }

            // 灰度门槛：没配团队档案（含继承上级）的群一律不发。两个触发口都走这里，
            // 因此一处拦截即可覆盖超时与 @。日志保留「本来会回什么」供灰度期核对。
            if (teamGateEnabled && !hasTeamProfile(branchId, corpid, roomId)) {
                log.info("[问答库][灰度] 群未配团队档案，本次不发 corpid={} roomId={} trigger={}",
                        corpid, roomId, triggerType);
                logService.log(toRecord(answer, QaAnswer.REASON_TEAM_NOT_CONFIGURED, null));
                return;
            }

            // 兜底 24 小时频控只服务于「超时安抚」：同一个客户群反复收到同一句安抚话术会被识破。
            // @ 触发不走这个限制——否则客户换个问题再问，也会被静音一整天。
            if (QaAnswer.LAYER_L3.equals(answer.layer())
                    && TRIGGER_TIMEOUT.equals(triggerType)
                    && !passFallbackRateLimit(branchId, corpid, roomId)) {
                log.info("[问答库] 同群兜底触发频控，本次不发送 corpid={} roomId={}", corpid, roomId);
                logService.log(toRecord(answer, QaAnswer.REASON_FALLBACK_RATE_LIMITED, null));
                return;
            }

            try {
                String content = answer.content() == null ? templateContent : answer.content();
                BotOutboxTask task = outboxService.enqueue(corpid, roomId, groupName, content,
                        BotOutboxTask.KIND_TIMEOUT_NOTICE, sourceMsgId, answer.layer());
                logService.log(toRecord(answer, answer.degradedReason(), task.getId()));

                if (QaAnswer.LAYER_L1.equals(answer.layer()) && answer.entryId() != null) {
                    try {
                        qaDbService.increaseHitCount(answer.entryId());
                    } catch (Exception e) {
                        log.debug("[问答库] 更新命中次数失败 id={}", answer.entryId(), e);
                    }
                }
                log.info("[问答库] 已登记回复 corpid={} roomId={} layer={} entry={} task={}",
                        corpid, roomId, answer.layer(), answer.entryId(), task.getId());
            } catch (Exception e) {
                log.warn("[问答库] 写入发件箱失败 corpid={} roomId={}", corpid, roomId, e);
            }
        }

        /** 线程池拒绝或路由不可用时的降级路径：直接发固定话术。 */
        public void degradeToTemplate() {
            // 灰度门槛同样适用：降级路径不能成为绕过「没配团队不发」的后门
            if (teamGateEnabled && !hasTeamProfile(branchId, corpid, roomId)) {
                log.info("[问答库][灰度] 降级路径命中未配团队档案的群，本次不发 corpid={} roomId={}",
                        corpid, roomId);
                logService.log(new QaRouteLogRecord(branchId, corpid, roomId, sourceMsgId, question,
                        triggerType, QaAnswer.LAYER_L3, null, "", "",
                        templateContent, QaAnswer.REASON_TEAM_NOT_CONFIGURED, 0, null, null));
                return;
            }
            try {
                BotOutboxTask task = outboxService.enqueue(corpid, roomId, groupName, templateContent,
                        BotOutboxTask.KIND_TIMEOUT_NOTICE, sourceMsgId, "TEMPLATE");
                logService.log(new QaRouteLogRecord(branchId, corpid, roomId, sourceMsgId, question,
                        triggerType, QaAnswer.LAYER_L3, null, "", "",
                        templateContent, "POOL_REJECTED", 0, task.getId(), null));
                log.info("[问答库] 已降级发送固定话术 corpid={} roomId={} task={}", corpid, roomId, task.getId());
            } catch (Exception e) {
                log.warn("[问答库] 降级发送失败 corpid={} roomId={}", corpid, roomId, e);
            }
        }

        private QaRouteLogRecord toRecord(QaAnswer answer, String reason, String outboxTaskId) {
            return new QaRouteLogRecord(branchId, corpid, roomId, sourceMsgId, question,
                    triggerType, answer.layer(), answer.entryId(), answer.entryScope(),
                    answer.matchedKeyword(), answer.content(), reason == null ? "" : reason,
                    (int) answer.latencyMs(), outboxTaskId, null);
        }
    }
}
