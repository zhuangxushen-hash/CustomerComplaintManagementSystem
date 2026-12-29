package com.tencent.schedule;

import com.tencent.service.BotOutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 机器人发件箱异步云端确认定时扫描。
 *
 * <p>客户端发完立即 ack(ok=true)，任务置 {@code CONFIRMING}；本定时任务每 5 分钟扫一遍，
 * 用会话存档（FinanceArchiveService 拉到的 INTERNAL 消息）独立判定发送是否成功。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BotOutboxConfirmScheduler {

    private final BotOutboxService botOutboxService;

    /** 每 5 分钟跑一次异步确认。cron: 秒 分 时 日 月 周 */
    @Scheduled(cron = "0 */5 * * * *")
    public void scan() {
        try {
            botOutboxService.confirmOutboxTasks();
        } catch (Exception e) {
            log.error("[机器人发件箱] 异步确认扫描异常", e);
        }
    }
}
