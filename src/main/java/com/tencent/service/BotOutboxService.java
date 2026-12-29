package com.tencent.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.config.BotAgentProperties;
import com.tencent.entity.BotOutboxTask;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 客户端机器人发件箱：后端登记待发消息，Mac 端通过 {@code /api/bot/outbox} 轮询取走并回执。
 *
 * <p>落盘单文件 {@code data/bot-outbox/outbox.json}，进程内加锁；任务被取走后有租约，
 * 租约到期未回执自动退回待发，避免 Mac 掉线导致消息丢失。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BotOutboxService {

    private static final String FILE_NAME = "outbox.json";

    /** 单个任务最多被取走次数，超过视为投递失败，避免毒任务无限重试。 */
    private static final int MAX_ATTEMPTS = 5;

    /**
     * 各 kind 的业务硬过期（分钟）。
     *
     * <p>常规 TIMEOUT_NOTICE 时效性极强，超过 30 分钟发出去是骚扰，保持不放宽；
     * 历史补发（BACKFILL_NOTICE）是一次性动作、要跑完一批历史群，单独给 12 小时。</p>
     */
    private static final Map<String, Integer> KIND_HARD_EXPIRE_MIN = Map.of(
            "TIMEOUT_NOTICE", 30,
            "AUTO_REPLY", 30,
            "BACKFILL_NOTICE", 12 * 60
    );

    private final ObjectMapper objectMapper;
    private final BotAgentProperties properties;
    /** 机器人账号登记表：把客户端上报的 userid 落盘，供问答库 @ 判定使用（重启不丢）。 */
    private final com.tencent.service.qa.BotExecutorRegistry executorRegistry;

    private final ReentrantLock lock = new ReentrantLock();

    /**
     * per-corpid 的"排除跟进判定"员工 userid 集合。
     * 由客户端 poll 时通过 query param 上报，ReplyTimeoutSlaService 判定 INTERNAL 消息时跳过这些 userid。
     * 场景：bot-agent 自己发的 TIMEOUT_NOTICE 安抚话术不应被算成"业务员已跟进"。
     */
    private final ConcurrentHashMap<String, Set<String>> excludedUserIdsByCorpid = new ConcurrentHashMap<>();

    /** 客户端 poll 时上报本 corpid 要排除的员工 userid（逗号分隔），同步更新到共享 Map。 */
    public void registerExcludedUserIds(String corpid, String csv) {
        if (corpid == null || corpid.isBlank() || csv == null || csv.isBlank()) {
            return;
        }
        Set<String> set = new LinkedHashSet<>();
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) {
                set.add(t);
            }
        }
        excludedUserIdsByCorpid.put(corpid, set);
        // 同步落盘：@ 触发判定要用这些账号的姓名，且重启后不能等客户端下次轮询才恢复
        executorRegistry.register(corpid, csv);
    }

    /** 查询某 corpid 的排除 userid 集合；没注册过返回空集合（NOT NULL，方便调用方直接 for-each）。 */
    public Set<String> getExcludedUserIds(String corpid) {
        return excludedUserIdsByCorpid.getOrDefault(corpid, Set.of());
    }

    /** 最近被 FinanceArchiveService 拉到的 INTERNAL 消息：roomId → msgTimeMs，用于 CONFIRMING 任务的即时确认。 */
    private final ConcurrentHashMap<String, Long> recentInternalSeen = new ConcurrentHashMap<>();

    /** FinanceArchiveService 拉到 INTERNAL 消息时调用，更新"某 roomId 最近见过内部消息"的时间戳。 */
    public void markInternalSeen(String corpid, String roomId, long msgTimeMs) {
        if (corpid == null || roomId == null) {
            return;
        }
        // 用 corpid+roomId 作 key，避免多租户同群名冲突
        recentInternalSeen.put(corpid + "::" + roomId, msgTimeMs);
        // 顺便清掉 10 分钟前的旧记录，防止 Map 无限膨胀
        long cutoff = System.currentTimeMillis() - 600_000L;
        recentInternalSeen.entrySet().removeIf(e -> e.getValue() < cutoff);
    }

    /**
     * 异步云端确认定时扫描：默认每 5 分钟跑一次。
     *
     * <p>扫所有 CONFIRMING 状态的任务：
     * <ul>
     *   <li>如果 {@link #recentInternalSeen} 里有 roomId 对应的 INTERNAL 消息，且时间戳晚于 sentAtMs（客户端声称发送成功时间），
     *       视为会话存档已收到 → 置 SENT + confirmedAtMs，confirmAttempts 清零</li>
     *   <li>否则 confirmAttempts+1；≥ 3 次仍无证据 → FAILED + abnormalReason，标记为异常待人工排查</li>
     * </ul>
     */
    public void confirmOutboxTasks() throws IOException {
        lock.lock();
        try {
            Path path = outboxPath();
            List<BotOutboxTask> tasks = load(path);
            long now = System.currentTimeMillis();
            int confirmed = 0, retried = 0, aborted = 0;
            for (BotOutboxTask task : tasks) {
                if (!BotOutboxTask.STATUS_CONFIRMING.equals(task.getStatus())) {
                    continue;
                }
                String key = (task.getCorpid() != null ? task.getCorpid() : "") + "::" + task.getRoomId();
                Long lastInternalMs = recentInternalSeen.get(key);
                long sentAtMs = task.getSentAtMs();
                // 成功条件：最近一次 INTERNAL 消息在客户端声称发送之后（且差距 ≤ 10 分钟，防止很久以前的消息误命中）
                if (lastInternalMs != null && sentAtMs > 0
                        && lastInternalMs >= sentAtMs && lastInternalMs - sentAtMs < 600_000L) {
                    task.setStatus(BotOutboxTask.STATUS_SENT);
                    task.setConfirmedAtMs(now);
                    task.setConfirmAttempts(0);
                    task.setLastError(null);
                    task.setAbnormalReason(null);
                    task.setUpdateTimeMs(now);
                    confirmed++;
                } else {
                    // 还没看到证据 → attempts+1，达到上限则 FAILED
                    int next = task.getConfirmAttempts() + 1;
                    task.setConfirmAttempts(next);
                    if (next >= BotAgentProperties.DEFAULT_MAX_CONFIRM_ATTEMPTS) {
                        task.setStatus(BotOutboxTask.STATUS_FAILED);
                        task.setAbnormalReason("云端确认连续" + BotAgentProperties.DEFAULT_MAX_CONFIRM_ATTEMPTS
                                + "次未通过，最后一次客户端声称成功于 " + sentAtMs);
                        task.setUpdateTimeMs(now);
                        aborted++;
                    } else {
                        task.setUpdateTimeMs(now);
                        retried++;
                    }
                }
            }
            if (confirmed > 0 || retried > 0 || aborted > 0) {
                save(path, tasks);
                log.info("[机器人发件箱] 异步确认: 成功={} 重试={} 异常={}", confirmed, retried, aborted);
            }
        } finally {
            lock.unlock();
        }
    }

    public boolean isEnabled() {
        return properties.isEnabled();
    }

    /**
     * 校验 Mac 端共享 token。未启用、未配置 token 或请求头缺失时一律拒绝。
     */
    public boolean verifyToken(String token) {
        String expected = properties.getToken();
        if (!properties.isEnabled() || !StringUtils.hasText(expected) || !StringUtils.hasText(token)) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.trim().getBytes(StandardCharsets.UTF_8),
                token.trim().getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 登记一条待发任务。
     *
     * @param sourceMsgId 来源消息 msgid；有值时按 {@code sourceMsgId + kind} 去重，重复入箱直接返回已有任务
     */
    public BotOutboxTask enqueue(String corpid, String roomId, String groupName, String content, String kind, String sourceMsgId)
            throws IOException {
        return enqueue(corpid, roomId, groupName, content, kind, sourceMsgId, null);
    }

    /**
     * 登记一条待发任务，并标记答案来源（{@code L1}/{@code L3}/{@code TEMPLATE}），便于排查与统计。
     */
    public BotOutboxTask enqueue(String corpid, String roomId, String groupName, String content, String kind,
            String sourceMsgId, String answerSource) throws IOException {
        lock.lock();
        try {
            Path path = outboxPath();
            List<BotOutboxTask> tasks = load(path);
            long now = System.currentTimeMillis();
            prune(tasks, now);
            expirePending(tasks, now);

            if (StringUtils.hasText(sourceMsgId)) {
                for (BotOutboxTask existing : tasks) {
                    if (sourceMsgId.equals(existing.getSourceMsgId())
                            && kind != null
                            && kind.equals(existing.getKind())) {
                        log.info("[机器人发件箱] 命中来源消息去重，不再重复登记 sourceMsgId={} kind={}", sourceMsgId, kind);
                        return existing;
                    }
                }
            }

            BotOutboxTask task = new BotOutboxTask();
            task.setId(UUID.randomUUID().toString());
            task.setCorpid(corpid);
            task.setRoomId(roomId);
            task.setGroupName(groupName);
            task.setContent(content);
            task.setKind(kind);
            task.setStatus(BotOutboxTask.STATUS_PENDING);
            task.setAttempts(0);
            task.setCreateTimeMs(now);
            task.setUpdateTimeMs(now);
            task.setSourceMsgId(sourceMsgId);
            task.setAnswerSource(answerSource);
            tasks.add(task);
            save(path, tasks);
            log.info("[机器人发件箱] 已登记任务 id={} corpid={} roomId={} kind={} source={}", task.getId(), corpid, roomId, kind, answerSource);
            return task;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 取任务：按最早创建顺序把 {@code PENDING} 标记为 {@code CLAIMED} 并返回。
     * 若已有任务的租约过期，会先退回待发再参与本次领取。
     *
     * <p>下发前做双层限流：跨群/同群最小间隔、每分钟与每小时总量上限。
     * 未通过限流时返回空列表，任务保持待发，不会丢失。</p>
     *
     * @param corpid 若非空，只下发该租户的任务；为空则下发所有租户的任务。
     */
    public List<BotOutboxTask> poll(int limit, String corpid) throws IOException {
        int size = Math.min(Math.max(1, limit), Math.max(1, properties.getMaxBatchSize()));
        lock.lock();
        try {
            Path path = outboxPath();
            List<BotOutboxTask> tasks = load(path);
            long now = System.currentTimeMillis();
            prune(tasks, now);
            reclaimExpired(tasks, now);
            expirePending(tasks, now);

            if (!passGlobalRateLimit(tasks, now)) {
                return new ArrayList<>();
            }

            List<BotOutboxTask> pending = new ArrayList<>();
            for (BotOutboxTask task : tasks) {
                if (!BotOutboxTask.STATUS_PENDING.equals(task.getStatus())) {
                    continue;
                }
                // 客户端指定了 corpid 时，只下发该租户的任务
                if (StringUtils.hasText(corpid) && !corpid.equals(task.getCorpid())) {
                    continue;
                }
                pending.add(task);
            }
            pending.sort(Comparator.comparingLong(BotOutboxTask::getCreateTimeMs));

            List<BotOutboxTask> claimed = new ArrayList<>();
            for (BotOutboxTask task : pending) {
                if (claimed.size() >= size) {
                    break;
                }
                if (!passRoomInterval(tasks, task.getRoomId(), now)) {
                    continue;
                }
                task.setStatus(BotOutboxTask.STATUS_CLAIMED);
                task.setAttempts(task.getAttempts() + 1);
                task.setClaimedAtMs(now);
                task.setUpdateTimeMs(now);
                claimed.add(task);
            }
            if (!claimed.isEmpty()) {
                save(path, tasks);
                log.info("[机器人发件箱] 已下发任务 {} 条 {}", claimed.size(),
                        StringUtils.hasText(corpid) ? ("(corpid=" + corpid + ")") : "(全部租户)");
            }
            return claimed;
        } finally {
            lock.unlock();
        }
    }

    /** 兼容旧签名，等价于 {@code poll(limit, null)} 下发全部租户。 */
    public List<BotOutboxTask> poll(int limit) throws IOException {
        return poll(limit, null);
    }

    /** 全局限流：分钟/小时总量 + 跨群最小间隔。 */
    private boolean passGlobalRateLimit(List<BotOutboxTask> tasks, long now) {
        long minuteAgo = now - 60_000L;
        long hourAgo = now - 3_600_000L;
        int minuteCount = 0;
        int hourCount = 0;
        long lastDispatchMs = 0L;
        for (BotOutboxTask task : tasks) {
            long dispatchMs = dispatchTime(task);
            if (dispatchMs <= 0) {
                continue;
            }
            if (dispatchMs > minuteAgo) {
                minuteCount++;
            }
            if (dispatchMs > hourAgo) {
                hourCount++;
            }
            if (dispatchMs > lastDispatchMs) {
                lastDispatchMs = dispatchMs;
            }
        }

        int maxPerMinute = properties.getMaxPerMinute();
        if (maxPerMinute > 0 && minuteCount >= maxPerMinute) {
            log.warn("[机器人发件箱] 触发分钟限流，本分钟已发 {} 条，暂停下发", minuteCount);
            return false;
        }
        int maxPerHour = properties.getMaxPerHour();
        if (maxPerHour > 0 && hourCount >= maxPerHour) {
            log.warn("[机器人发件箱] 触发小时限流，本小时已发 {} 条，暂停下发", hourCount);
            return false;
        }
        int crossSeconds = properties.getMinIntervalCrossRoomSeconds();
        if (crossSeconds > 0 && lastDispatchMs > 0 && now - lastDispatchMs < crossSeconds * 1000L) {
            log.debug("[机器人发件箱] 跨群间隔未到，暂不下发");
            return false;
        }
        return true;
    }

    /** 同群最小间隔：避免同一客户群连续刷屏。 */
    private boolean passRoomInterval(List<BotOutboxTask> tasks, String roomId, long now) {
        int sameSeconds = properties.getMinIntervalSameRoomSeconds();
        if (sameSeconds <= 0) {
            return true;
        }
        for (BotOutboxTask task : tasks) {
            if (!java.util.Objects.equals(roomId, task.getRoomId())) {
                continue;
            }
            long dispatchMs = dispatchTime(task);
            if (dispatchMs > 0 && now - dispatchMs < sameSeconds * 1000L) {
                log.debug("[机器人发件箱] 同群间隔未到，跳过 roomId={}", roomId);
                return false;
            }
        }
        return true;
    }

    /** 按 id 查询任务详情；不存在返回 null。客户端发送延迟确认时调用。 */
    public BotOutboxTask findById(String id) throws IOException {
        if (id == null || id.isBlank()) {
            return null;
        }
        lock.lock();
        try {
            List<BotOutboxTask> tasks = load(outboxPath());
            long now = System.currentTimeMillis();
            prune(tasks, now);
            expirePending(tasks, now);
            for (BotOutboxTask t : tasks) {
                if (id.equals(t.getId())) {
                    return t;
                }
            }
            return null;
        } finally {
            lock.unlock();
        }
    }

    private long dispatchTime(BotOutboxTask task) {
        if (task.getClaimedAtMs() > 0) {
            return task.getClaimedAtMs();
        }
        return task.getSentAtMs();
    }

    /**
     * 按 roomId 取消 PENDING 的 TIMEOUT_NOTICE 任务：业务员已在客户群回复后，
     * 对应超时安抚话术不应再发进群里骚扰客户。
     *
     * @param sourceMsgId 若非空，只取消匹配该来源消息的任务；否则取消该 roomId 下所有 PENDING
     * @return 被取消的条数（CLAIMED 不动，避免丢任务）
     */
    public int cancelPendingTimeoutNotice(String corpid, String roomId, String sourceMsgId) throws IOException {
        if (roomId == null || roomId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            Path path = outboxPath();
            List<BotOutboxTask> tasks = load(path);
            long now = System.currentTimeMillis();
            int cancelled = 0;
            for (BotOutboxTask task : tasks) {
                if (!BotOutboxTask.STATUS_PENDING.equals(task.getStatus())) {
                    continue;
                }
                if (!"TIMEOUT_NOTICE".equals(task.getKind())
                        && !BotOutboxTask.KIND_BACKFILL_NOTICE.equals(task.getKind())) {
                    continue;
                }
                if (StringUtils.hasText(corpid) && !corpid.equals(task.getCorpid())) {
                    continue;
                }
                if (!roomId.equals(task.getRoomId())) {
                    continue;
                }
                if (StringUtils.hasText(sourceMsgId) && !sourceMsgId.equals(task.getSourceMsgId())) {
                    continue;
                }
                task.setStatus(BotOutboxTask.STATUS_FAILED);
                task.setLastError("业务员已跟进，超时安抚话术作废");
                task.setUpdateTimeMs(now);
                cancelled++;
            }
            if (cancelled > 0) {
                save(path, tasks);
                log.info("[机器人发件箱] 业务员已跟进，取消 roomId={} 的 PENDING 任务 {} 条", roomId, cancelled);
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 客户端回执：成功置 {@code CONFIRMING}（等待云端二次确认），失败置 {@code FAILED} 并记录原因。
     *
     * <p>异步确认流程：
     * 客户端发完立即 ack(ok=true) → 任务状态变为 CONFIRMING → 后台 {@link #confirmOutboxTasks()}
     * 定时扫描（默认每 5 分钟）用会话存档独立判定 → 成功置 SENT + confirmedAtMs；
     * 失败则 confirmAttempts+1，连续 {@link BotAgentProperties#DEFAULT_MAX_CONFIRM_ATTEMPTS} 次后
     * 置 FAILED + abnormalReason 标记为异常。</p>
     *
     * @return 任务不存在时返回 false；已处理过也返回 true（幂等）
     */
    public boolean ack(String id, boolean ok, String error) throws IOException {
        lock.lock();
        try {
            Path path = outboxPath();
            List<BotOutboxTask> tasks = load(path);
            long now = System.currentTimeMillis();
            for (BotOutboxTask task : tasks) {
                if (!task.getId().equals(id)) {
                    continue;
                }
                // 幂等：已经在 CONFIRMING / SENT / FAILED 就不再处理
                String status = task.getStatus();
                if (BotOutboxTask.STATUS_CONFIRMING.equals(status)
                        || BotOutboxTask.STATUS_SENT.equals(status)
                        || BotOutboxTask.STATUS_FAILED.equals(status)) {
                    return true;
                }
                if (ok) {
                    // 客户端说发成功了 → 置 CONFIRMING，等云端异步二次确认
                    task.setStatus(BotOutboxTask.STATUS_CONFIRMING);
                    task.setSentAtMs(now);
                    task.setLastError(null);
                    task.setConfirmAttempts(0);
                    task.setAbnormalReason(null);
                } else {
                    task.setStatus(BotOutboxTask.STATUS_FAILED);
                    task.setSentAtMs(now);
                    task.setLastError(error == null ? "未提供失败原因" : error);
                }
                task.setUpdateTimeMs(now);
                save(path, tasks);
                log.info("[机器人发件箱] 回执 id={} ok={} error={} → 状态={}", id, ok, error, task.getStatus());
                return true;
            }
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** 查看最近任务（倒序），仅用于排查与测试。 */
    public List<BotOutboxTask> listRecent(int limit) throws IOException {
        int size = Math.min(200, Math.max(1, limit));
        lock.lock();
        try {
            List<BotOutboxTask> tasks = load(outboxPath());
            tasks.sort(Comparator.comparingLong(BotOutboxTask::getCreateTimeMs).reversed());
            return new ArrayList<>(tasks.subList(0, Math.min(size, tasks.size())));
        } finally {
            lock.unlock();
        }
    }

    /** 租约过期的 CLAIMED 任务退回 PENDING；多次领取仍未回执的直接置 FAILED。 */
    private void reclaimExpired(List<BotOutboxTask> tasks, long now) {
        long leaseMs = Math.max(10, properties.getClaimLeaseSeconds()) * 1000L;
        for (BotOutboxTask task : tasks) {
            if (!BotOutboxTask.STATUS_CLAIMED.equals(task.getStatus())) {
                continue;
            }
            if (task.getClaimedAtMs() > 0 && now - task.getClaimedAtMs() < leaseMs) {
                continue;
            }
            if (task.getAttempts() >= MAX_ATTEMPTS) {
                task.setStatus(BotOutboxTask.STATUS_FAILED);
                task.setLastError("多次领取后未回执，已终止");
            } else {
                task.setStatus(BotOutboxTask.STATUS_PENDING);
            }
            task.setUpdateTimeMs(now);
        }
    }

    /**
     * PENDING 状态的过期清理：从入箱起超过 kind 硬过期阈值（如 TIMEOUT_NOTICE 30 分钟），
     * 或超过全局兜底过期（默认 4 小时）仍未被客户端领走，置 FAILED 避免发件箱无限膨胀。
     *
     * <p>触发场景：corpid 对不上、客户端没启动/掉线、客户群早已被员工跟进（此时再发
     * TIMEOUT_NOTICE 安抚话术反而变成骚扰）。</p>
     */
    private void expirePending(List<BotOutboxTask> tasks, long now) {
        int globalExpireMin = properties.getPendingExpireMinutes();
        long globalDeadline = globalExpireMin > 0 ? now - globalExpireMin * 60_000L : 0L;
        int expired = 0;
        for (BotOutboxTask task : tasks) {
            if (!BotOutboxTask.STATUS_PENDING.equals(task.getStatus())) {
                continue;
            }
            long createMs = task.getCreateTimeMs();
            if (createMs <= 0) {
                continue;
            }
            // kind 级硬过期优先（更严格）
            String kind = task.getKind();
            Integer kindExpireMin = KIND_HARD_EXPIRE_MIN.get(kind);
            if (kindExpireMin != null && now - createMs >= kindExpireMin * 60_000L) {
                task.setStatus(BotOutboxTask.STATUS_FAILED);
                task.setLastError("PENDING 超过 kind 硬过期(" + kindExpireMin + "分钟)，自动作废");
                task.setUpdateTimeMs(now);
                expired++;
                continue;
            }
            // 兜底全局过期
            if (globalDeadline > 0 && createMs < globalDeadline) {
                task.setStatus(BotOutboxTask.STATUS_FAILED);
                task.setLastError("PENDING 超过兜底过期(" + globalExpireMin + "分钟)，自动作废");
                task.setUpdateTimeMs(now);
                expired++;
            }
        }
        if (expired > 0) {
            log.warn("[机器人发件箱] PENDING 过期作废 {} 条", expired);
        }
    }

    /** 清理超过保留期的已完成任务，避免文件无限增长。 */
    private void prune(List<BotOutboxTask> tasks, long now) {
        int retentionDays = properties.getRetentionDays();
        if (retentionDays <= 0) {
            return;
        }
        long deadline = now - retentionDays * 24L * 60L * 60L * 1000L;
        tasks.removeIf(task -> {
            boolean finished = BotOutboxTask.STATUS_SENT.equals(task.getStatus())
                    || BotOutboxTask.STATUS_FAILED.equals(task.getStatus());
            return finished && task.getUpdateTimeMs() > 0 && task.getUpdateTimeMs() < deadline;
        });
    }

    private Path outboxPath() {
        return Path.of(properties.getOutboxDir()).resolve(FILE_NAME);
    }

    private List<BotOutboxTask> load(Path path) throws IOException {
        if (!Files.exists(path)) {
            return new ArrayList<>();
        }
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length == 0) {
            return new ArrayList<>();
        }
        List<BotOutboxTask> tasks = objectMapper.readValue(bytes, new TypeReference<>() {});
        return tasks != null ? new ArrayList<>(tasks) : new ArrayList<>();
    }

    /** 先写临时文件再原子替换，避免 Mac 轮询时读到半个文件。 */
    private void save(Path path, List<BotOutboxTask> tasks) throws IOException {
        Path dir = path.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        Path tmp = path.resolveSibling(FILE_NAME + ".tmp");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), tasks);
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
