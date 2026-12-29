package com.tencent.perf;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 告警类任务的异步派发器。
 *
 * <p><strong>解决什么问题</strong>：{@code ReplyTimeoutSlaService.flushDueDeadlinesOnly} 内部会
 * 直接调用企微接口发应用消息（{@code RestTemplate} 同步 HTTP）。这段原先<strong>跑在会话存档拉取线程里</strong>，
 * 一条消息的往返（数百毫秒到数秒）就把整条拉取链路卡住。</p>
 *
 * <p><strong>顺序保证</strong>：按业务键（corpid）哈希到固定数量的单线程通道，<strong>同一租户的任务严格串行</strong>，
 * 不同租户互不阻塞。SLA 状态本身在 {@code ReplyTimeoutSlaService} 内已按 corpid 加锁，二者叠加可保证
 * 状态机不会被并发打乱。</p>
 *
 * <p><strong>背压策略</strong>：有界队列 + {@link ThreadPoolExecutor.CallerRunsPolicy}。队列满时回退到
 * 调用线程执行——宁可慢，不丢告警。</p>
 */
@Slf4j
@Component
public class NotifyDispatcher {

    private final ExecutorService[] lanes;
    private final boolean enabled;

    /** 影子期观测：提交数应等于执行数；CallerRuns 大于 0 说明队列已满、回退到拉取线程执行 */
    private final java.util.concurrent.atomic.AtomicLong submittedCount =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong executedCount =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong callerRunsCount =
            new java.util.concurrent.atomic.AtomicLong();

    public NotifyDispatcher(
            @Value("${wework.notify.async.enabled:true}") boolean enabled,
            @Value("${wework.notify.async.threads:4}") int threads,
            @Value("${wework.notify.async.queue-capacity:1000}") int queueCapacity) {
        this.enabled = enabled;
        int laneCount = Math.max(1, threads);
        this.lanes = new ExecutorService[laneCount];
        for (int i = 0; i < laneCount; i++) {
            final int lane = i;
            ThreadFactory factory = new ThreadFactory() {
                private final AtomicInteger seq = new AtomicInteger();

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "notify-async-" + lane + "-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }
            };
            lanes[i] = new ThreadPoolExecutor(
                    1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(Math.max(16, queueCapacity)),
                    factory,
                    // 队列满时回退调用线程执行（宁可慢，不丢告警），同时计数便于影子期观测
                    (r, executor) -> {
                        callerRunsCount.incrementAndGet();
                        r.run();
                    });
        }
        log.info("[告警异步] enabled={} 通道数={} 单通道队列容量={}", enabled, laneCount, queueCapacity);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 提交一个告警任务。未启用时直接在当前线程执行（行为与改造前一致）。
     *
     * @param key 业务键（通常为 corpid），决定串行通道
     */
    public void submit(String key, String scene, Runnable task) {
        if (task == null) {
            return;
        }
        if (!enabled) {
            task.run();
            return;
        }
        int lane = Math.floorMod(key == null ? 0 : key.hashCode(), lanes.length);
        submittedCount.incrementAndGet();
        Runnable wrapped = () -> {
            try {
                task.run();
            } finally {
                executedCount.incrementAndGet();
            }
        };
        try {
            lanes[lane].execute(wrapped);
        } catch (Exception e) {
            log.warn("[告警异步] 提交失败，回退同步执行 scene={} key={}：{}", scene, key, e.getMessage());
            wrapped.run();
        }
    }

    /**
     * 影子期健康度：提交数 = 执行数说明无丢任务；CallerRuns 大于 0 说明队列曾满、
     * 部分告警回退到拉取线程执行（会拖慢拉取，需要调大队列或减少告警量）。
     */
    public String stats() {
        return "submitted=" + submittedCount.get()
                + " executed=" + executedCount.get()
                + " pending=" + (submittedCount.get() - executedCount.get())
                + " callerRuns=" + callerRunsCount.get();
    }

    @PreDestroy
    public void shutdown() {
        for (ExecutorService lane : lanes) {
            lane.shutdown();
        }
        for (ExecutorService lane : lanes) {
            try {
                if (!lane.awaitTermination(5, TimeUnit.SECONDS)) {
                    lane.shutdownNow();
                }
            } catch (InterruptedException e) {
                lane.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        log.info("[告警异步] 已关闭");
    }
}
