package com.tencent.event;

/**
 * {@link com.tencent.service.WeWorkConfigService} 持久化变更后发布，
 * 用于驱动「按企业注册的会话存档定时任务」动态重建。
 */
public record WeWorkConfigsChangedEvent() {}
