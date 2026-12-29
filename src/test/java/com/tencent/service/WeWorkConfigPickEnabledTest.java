package com.tencent.service;

import com.tencent.entity.WeWorkConfig;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 同一 corpid 多条重复配置时的选择规则。
 *
 * <p>真实数据里示例乙 wwdemo0000000001 有三条：首条 enabled=false / agentId=1000010，
 * 后两条 enabled=true / agentId=1000014。盲取第一条会用错 AgentId 导致签名失败。</p>
 */
class WeWorkConfigPickEnabledTest {

    private WeWorkConfig cfg(String corpid, boolean enabled, String agentId) {
        WeWorkConfig c = new WeWorkConfig();
        c.setCorpid(corpid);
        c.setEnabled(enabled);
        c.setAgentId(agentId);
        c.setBranchId("n2iwew");
        return c;
    }

    @Test
    void picksEnabledOneWhenFirstIsDisabled() {
        List<WeWorkConfig> list = List.of(
                cfg("wwdemo0000000001", false, "1000010"),
                cfg("wwdemo0000000001", true, "1000014"),
                cfg("wwdemo0000000001", false, "1000014"));
        WeWorkConfig picked = WeWorkConfigService.pickEnabled(list, "wwdemo0000000001");
        assertNotNull(picked);
        assertEquals("1000014", picked.getAgentId(), "应取启用那条的 agentId");
        assertTrue(Boolean.TRUE.equals(picked.getEnabled()));
    }

    @Test
    void skipsEnabledButMissingAgentId() {
        List<WeWorkConfig> list = List.of(
                cfg("wwx", true, null),
                cfg("wwx", true, "1000099"));
        assertEquals("1000099", WeWorkConfigService.pickEnabled(list, "wwx").getAgentId());
    }

    @Test
    void fallsBackToFirstWhenNoneEnabled() {
        List<WeWorkConfig> list = List.of(
                cfg("wwy", false, "1000001"),
                cfg("wwy", false, "1000002"));
        WeWorkConfig picked = WeWorkConfigService.pickEnabled(list, "wwy");
        assertNotNull(picked, "全未启用时兜底第一条，由上层决定是否拒绝");
        assertEquals("1000001", picked.getAgentId());
    }

    @Test
    void unknownCorpidReturnsNull() {
        List<WeWorkConfig> list = List.of(cfg("wwa", true, "1"));
        assertNull(WeWorkConfigService.pickEnabled(list, "wwb"));
    }
}
