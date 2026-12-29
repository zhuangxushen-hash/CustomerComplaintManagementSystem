package com.tencent.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 告警收件人解析测试：
 * - 灰度开关关闭时行为与原名单完全一致（默认关的安全性）
 * - 开启时名单 + 群成员并集去重
 * - 数据库不可用时安全降级为名单，不漏发
 */
class AlertReceiverResolverTest {

    private static ObjectProvider emptyProvider() {
        return new ObjectProvider() {
            public Object getObject(Object... args) { return null; }
            public Object getIfAvailable() { return null; }
            public Object getIfUnique() { return null; }
        };
    }

    @Test
    void 开关关闭时原样返回名单() {
        AlertReceiverResolver r = new AlertReceiverResolver(
                emptyProvider(), emptyProvider(), false, 1440, 60, 5);
        List<String> cfg = Arrays.asList("alice", "bob", " alice ", "");
        List<String> out = r.resolve("corp1", "room1", cfg);
        // 开关关闭：仍去空白/去重（与发送端 distinct 一致），但不加任何群成员
        assertEquals(2, out.size());
        assertTrue(out.contains("alice"));
        assertTrue(out.contains("bob"));
    }

    @Test
    void 开关关闭时名单为空则收件人为空() {
        AlertReceiverResolver r = new AlertReceiverResolver(
                emptyProvider(), emptyProvider(), false, 1440, 60, 5);
        assertTrue(r.resolve("corp1", "room1", null).isEmpty());
        assertTrue(r.resolve("corp1", "room1", Arrays.asList()).isEmpty());
    }

    @Test
    void 数据库不可用时降级为名单() {
        // 开关开启，但两个 provider 都拿不到 Bean（未启用会话存档库）
        AlertReceiverResolver r = new AlertReceiverResolver(
                emptyProvider(), emptyProvider(), true, 1440, 60, 5);
        List<String> out = r.resolve("corp1", "room1", Arrays.asList("alice", "bob"));
        assertEquals(2, out.size());
        assertTrue(out.contains("alice"));
        assertTrue(out.contains("bob"));
    }

    @Test
    void 无roomid时不加群成员() {
        AlertReceiverResolver r = new AlertReceiverResolver(
                emptyProvider(), emptyProvider(), true, 1440, 60, 5);
        List<String> out = r.resolve("corp1", null, Arrays.asList("alice"));
        assertEquals(1, out.size());
        assertEquals("alice", out.get(0));
    }
}
