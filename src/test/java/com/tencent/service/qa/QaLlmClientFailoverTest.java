package com.tencent.service.qa;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.event.LlmGatewayAlertEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * QaLlmClient failover 状态机单测（不启动 Spring、不发真实网络请求）。
 */
class QaLlmClientFailoverTest {

    private QaLlmClient client;
    private List<LlmGatewayAlertEvent> events;

    @BeforeEach
    void setUp() throws Exception {
        events = new ArrayList<>();
        ApplicationEventPublisher publisher = event -> {
            if (event instanceof LlmGatewayAlertEvent e) {
                events.add(e);
            }
        };
        client = new QaLlmClient(new ObjectMapper(), publisher);
        set("failoverEnabled", true);
        set("baseUrl", "http://127.0.0.1:18081/v1");
        set("apiKey", "primary-key");
        set("fallbackBaseUrl", "https://api.siliconflow.cn/v1");
        set("fallbackApiKey", "fallback-key");
        set("model", "deepseek-v4-flash");
        set("fallbackModel", "deepseek-ai/DeepSeek-V3.2");
        set("failoverThreshold", 3);
        set("failoverCooldownMinutes", 10);
        set("usageLogDir", ""); // 不落盘
    }

    private void set(String name, Object value) throws Exception {
        Field f = QaLlmClient.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(client, value);
    }

    private Object get(String name) throws Exception {
        Field f = QaLlmClient.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(client);
    }

    @Test
    void fallbackAvailableOnlyWhenEnabledAndConfigured() throws Exception {
        assertTrue(client.failoverAvailable());
        set("failoverEnabled", false);
        assertFalse(client.failoverAvailable());
        set("failoverEnabled", true);
        set("fallbackApiKey", "");
        assertFalse(client.failoverAvailable());
    }

    @Test
    void authErrorDoesNotSwitch() throws Exception {
        var m = QaLlmClient.class.getDeclaredMethod("recordFailure", String.class, boolean.class);
        m.setAccessible(true);
        m.invoke(client, "HTTP 401", true);
        m.invoke(client, "HTTP 401", true);
        m.invoke(client, "HTTP 401", true);
        assertFalse(client.isUsingFallback(), "401 鉴权失败不应切换端点");
        assertEquals("deepseek-v4-flash", client.model(), "鉴权失败不切换，仍用主模型");
        assertFalse(events.isEmpty(), "鉴权失败应该发告警");
        assertTrue(events.get(0).title().contains("鉴权"));
    }

    @Test
    void consecutiveFailuresTriggerSwitch() throws Exception {
        var m = QaLlmClient.class.getDeclaredMethod("recordFailure", String.class, boolean.class);
        m.setAccessible(true);
        m.invoke(client, "timeout", false);
        m.invoke(client, "timeout", false);
        assertFalse(client.isUsingFallback());
        m.invoke(client, "HTTP 502", false);
        assertTrue(client.isUsingFallback(), "连续 3 次失败应切换备用");
        assertEquals("deepseek-ai/DeepSeek-V3.2", client.model(), "切换后应使用备用模型");
        assertFalse(events.isEmpty());
        assertEquals(LlmGatewayAlertEvent.Level.WARN, events.get(0).level());
    }

    @Test
    void switchBackResetsState() throws Exception {
        var m = QaLlmClient.class.getDeclaredMethod("recordFailure", String.class, boolean.class);
        m.setAccessible(true);
        for (int i = 0; i < 3; i++) {
            m.invoke(client, "timeout", false);
        }
        assertTrue(client.isUsingFallback());
        var back = QaLlmClient.class.getDeclaredMethod("switchBackToPrimary");
        back.setAccessible(true);
        back.invoke(client);
        assertFalse(client.isUsingFallback());
        assertEquals("deepseek-v4-flash", client.model());
        assertEquals(0, ((java.util.concurrent.atomic.AtomicInteger) get("consecutiveFailures")).get());
        assertTrue(events.stream().anyMatch(e -> e.level() == LlmGatewayAlertEvent.Level.RECOVERED));
    }

    @Test
    void alertMergeSuppressesDuplicates() throws Exception {
        var publish = QaLlmClient.class.getDeclaredMethod(
                "publishAlert", LlmGatewayAlertEvent.Level.class, String.class, String.class);
        publish.setAccessible(true);
        publish.invoke(client, LlmGatewayAlertEvent.Level.WARN, "t1", "d1");
        publish.invoke(client, LlmGatewayAlertEvent.Level.WARN, "t2", "d2");
        assertEquals(1, events.size(), "10 分钟窗口内同类告警应合并");
    }
}
