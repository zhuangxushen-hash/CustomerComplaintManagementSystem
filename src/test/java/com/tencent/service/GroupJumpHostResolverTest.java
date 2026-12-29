package com.tencent.service;

import com.tencent.config.GroupJumpProperties;
import com.tencent.entity.WeWorkConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 跳群可信域名解析：租户字段优先、yml 兜底、输入规整。 */
class GroupJumpHostResolverTest {

    private static WeWorkConfig config(String corpid, String jumpHost) {
        WeWorkConfig c = new WeWorkConfig();
        c.setCorpid(corpid);
        c.setEnabled(true);
        c.setAgentId("1000001");
        c.setGroupJumpHost(jumpHost);
        return c;
    }

    @Test
    void tenantFieldWinsOverYml() {
        WeWorkConfigService configs = mock(WeWorkConfigService.class);
        GroupJumpProperties props = new GroupJumpProperties();
        props.getHosts().put("ww1", "old.example.com");
        when(configs.findEnabledByCorpid("ww1")).thenReturn(config("ww1", "yijunlaw.cn"));

        GroupJumpHostResolver resolver = new GroupJumpHostResolver(configs, props);
        assertEquals("yijunlaw.cn", resolver.resolveHost("ww1"));
    }

    @Test
    void fallsBackToYmlWhenTenantFieldBlank() {
        WeWorkConfigService configs = mock(WeWorkConfigService.class);
        GroupJumpProperties props = new GroupJumpProperties();
        props.getHosts().put("ww1", "old.example.com");
        when(configs.findEnabledByCorpid("ww1")).thenReturn(config("ww1", "  "));

        GroupJumpHostResolver resolver = new GroupJumpHostResolver(configs, props);
        assertEquals("old.example.com", resolver.resolveHost("ww1"));
    }

    @Test
    void returnsNullWhenNeitherConfigured() {
        WeWorkConfigService configs = mock(WeWorkConfigService.class);
        GroupJumpProperties props = new GroupJumpProperties();
        when(configs.findEnabledByCorpid("wwUnknown")).thenReturn(null);

        assertNull(new GroupJumpHostResolver(configs, props).resolveHost("wwUnknown"));
        assertNull(new GroupJumpHostResolver(configs, props).resolveHost(null));
    }

    @Test
    void normalizesSchemePathAndWhitespace() {
        assertEquals("yijunlaw.cn", GroupJumpHostResolver.normalizeHost("  https://yijunlaw.cn/qw/  "));
        assertEquals("yijunlaw.cn", GroupJumpHostResolver.normalizeHost("http://yijunlaw.cn"));
        assertEquals("yijunlaw.cn", GroupJumpHostResolver.normalizeHost("yijunlaw.cn"));
        assertNull(GroupJumpHostResolver.normalizeHost("   "));
        assertNull(GroupJumpHostResolver.normalizeHost(null));
    }
}
