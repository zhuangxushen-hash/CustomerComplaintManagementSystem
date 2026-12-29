package com.tencent.service.qa;

import com.tencent.db.QaRouteLogDbService;
import com.tencent.dto.QaRouteLogRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 路由日志异步写入。
 *
 * <p>独立单线程池：日志写库要走 PolarDB 网络，绝不能拖慢路由主链路或 SLA 扫描。
 * 队列满时静默丢弃并计数——日志丢了不影响发消息，但发消息卡住会影响客户体验。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
public class QaRouteLogService {

    private final QaRouteLogDbService dbService;
    private final ThreadPoolExecutor executor;
    private final AtomicLong droppedCount = new AtomicLong();

    public QaRouteLogService(QaRouteLogDbService dbService) {
        this.dbService = dbService;
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2000),
                r -> {
                    Thread t = new Thread(r, "qa-log");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardPolicy());
    }

    public void log(QaRouteLogRecord record) {
        if (record == null) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    dbService.insertIgnore(record);
                } catch (Exception e) {
                    log.warn("[问答库] 写路由日志失败 corpid={} roomId={} err={}",
                            record.corpid(), record.roomId(), e.getMessage());
                }
            });
        } catch (Exception e) {
            long n = droppedCount.incrementAndGet();
            if (n % 100 == 1) {
                log.warn("[问答库] 日志队列已满，累计丢弃 {} 条", n);
            }
        }
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }
}
