package com.tencent.service.qa;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 模型网关健康探测：仅在 QaLlmClient 已切到备用端点时，定期探测主端点是否恢复。
 *
 * <p>探测本身由 {@link QaLlmClient#probePrimary()} 完成（含冷却期判断、自动切回与恢复告警），
 * 这里只负责定时触发。主端点正常时探测是空操作，不产生任何网络请求。</p>
 */
@Slf4j
@Component
public class LlmGatewayHealthChecker {

    private final QaLlmClient llm;

    @Value("${wework.qa.l2-shadow.failover-probe-interval-ms:60000}")
    private long probeIntervalMs;

    public LlmGatewayHealthChecker(QaLlmClient llm) {
        this.llm = llm;
    }

    /** 每 60 秒探测一次；只有处于备用状态且过了冷却期才会真正发请求。 */
    @Scheduled(fixedDelayString = "${wework.qa.l2-shadow.failover-probe-interval-ms:60000}")
    public void probe() {
        if (llm == null || !llm.failoverAvailable() || !llm.isUsingFallback()) {
            return;
        }
        try {
            llm.probePrimary();
        } catch (Exception e) {
            log.debug("[L2影子] 网关健康探测异常：{}", e.getMessage());
        }
    }
}
