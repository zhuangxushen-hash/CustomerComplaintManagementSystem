package com.tencent.service;

import com.tencent.config.WeWorkHttpProperties;
import com.tencent.entity.BranchCompany;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 多企微 / 多分公司代理路由校验。
 *
 * <p>核心诉求：不同 corpid 归属不同分公司主体，各走自己的正向代理；
 * 示例甲无代理（直连），示例乙/示例丙/示例丁各走各的代理 IP，互不串用。</p>
 */
class BranchRoutingByCorpidTest {

    private BranchCompany branch(String id, String name, String ip, int port) {
        BranchCompany b = new BranchCompany();
        b.setId(id);
        b.setName(name);
        b.setIp(ip);
        b.setPort(port);
        b.setEnabled(true);
        return b;
    }

    private WeWorkHttpProperties props() {
        WeWorkHttpProperties p = new WeWorkHttpProperties();
        p.setDirectApiBase("https://qyapi.weixin.qq.com");
        p.setProxyScheme("http");
        p.setDefaultPort(80);
        return p;
    }

    @Test
    void eachBranchUsesItsOwnProxy() {
        WeWorkHttpProperties p = props();
        BranchCompany bk = branch("ixlgg9", "示例甲公司", null, 443);
        BranchCompany gk = branch("n2iwew", "示例乙公司", "192.0.2.11", 8001);
        BranchCompany ha = branch("renu25", "示例丙律所", "192.0.2.12", 8001);
        BranchCompany jg = branch("woavfg", "示例丁律所", "192.0.2.13", 8001);

        String bkProxy = BranchApiRouting.describeForwardProxy(bk, p);
        String gkProxy = BranchApiRouting.describeForwardProxy(gk, p);
        String haProxy = BranchApiRouting.describeForwardProxy(ha, p);
        String jgProxy = BranchApiRouting.describeForwardProxy(jg, p);

        assertTrue(bkProxy.contains("直连"), "示例甲应直连，实际：" + bkProxy);
        assertTrue(gkProxy.contains("192.0.2.11"), "示例乙代理错误：" + gkProxy);
        assertTrue(haProxy.contains("192.0.2.12"), "示例丙代理错误：" + haProxy);
        assertTrue(jgProxy.contains("192.0.2.13"), "示例丁代理错误：" + jgProxy);

        // 三个代理必须互不相同，否则多企微会串
        assertNotEquals(gkProxy, haProxy);
        assertNotEquals(gkProxy, jgProxy);
        assertNotEquals(haProxy, jgProxy);
    }

    @Test
    void apiBaseAlwaysOfficialDomain() {
        WeWorkHttpProperties p = props();
        BranchCompany gk = branch("n2iwew", "示例乙公司", "192.0.2.11", 8001);
        // 代理只影响出口，API 地址仍是官方域名
        assertEquals("https://qyapi.weixin.qq.com", BranchApiRouting.resolveApiBase(gk, p));
    }
}
