package com.tencent.schedule;

import com.tencent.service.SensitiveHitNotifyRecordService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 按 {@code wework.sensitive-notify.retention-days} 裁剪 {@code *_notify.jsonl}，删除早于保留窗口的归档行。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SensitiveNotifyRecordRetentionScheduler {

    private final SensitiveHitNotifyRecordService sensitiveHitNotifyRecordService;

    /** 每日 01:15 执行；{@link SensitiveHitNotifyRecordService#pruneRecordsOlderThanRetention()} 在 retention-days≤0 时不做事。 */
    @Scheduled(cron = "0 15 1 * * *")
    public void pruneNotifyRecords() {
        try {
            sensitiveHitNotifyRecordService.pruneRecordsOlderThanRetention();
        } catch (Exception e) {
            log.warn("[通知归档] 定时裁剪异常", e);
        }
    }
}
