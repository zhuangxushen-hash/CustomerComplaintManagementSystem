package com.tencent.event;

import org.springframework.context.ApplicationEvent;

/**
 * 模型网关健康状态告警事件。
 *
 * <p>由 {@code QaLlmClient} 发布，解耦「检测到故障」与「怎么通知人」：
 * 后续可接企微应用消息 / 内部群 / 日志，发布方不需要知道细节。</p>
 */
public class LlmGatewayAlertEvent extends ApplicationEvent {

    public enum Level { WARN, RECOVERED }

    private final Level level;
    private final String title;
    private final String detail;

    public LlmGatewayAlertEvent(Object source, Level level, String title, String detail) {
        super(source);
        this.level = level;
        this.title = title;
        this.detail = detail;
    }

    public Level level() {
        return level;
    }

    public String title() {
        return title;
    }

    public String detail() {
        return detail;
    }
}
