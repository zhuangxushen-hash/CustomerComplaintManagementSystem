package com.tencent.service;

import com.tencent.config.WeWorkHttpProperties;
import com.tencent.entity.BranchCompany;
import org.junit.jupiter.api.Test;

import java.net.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BranchCompanyRoutingTest {

    @Test
    void normalizeDomain_stripsProtocolAndTrailingSlash() {
        assertEquals("a.com", BranchCompanyService.normalizeDomain("https://a.com"));
        assertEquals("a.com", BranchCompanyService.normalizeDomain("http://a.com/"));
        assertEquals("hn.example.com", BranchCompanyService.normalizeDomain("https://hn.example.com/path"));
        assertNull(BranchCompanyService.normalizeDomain("   "));
    }

    @Test
    void resolveApiBase_rejectsNullBranch() {
        WeWorkHttpProperties props = new WeWorkHttpProperties();
        assertThrows(NullPointerException.class, () -> BranchApiRouting.resolveApiBase(null, props));
    }

    @Test
    void resolveApiBase_alwaysOfficialUrlForProxyBranch() {
        WeWorkHttpProperties props = new WeWorkHttpProperties();
        props.setDirectApiBase("https://qyapi.weixin.qq.com");
        BranchCompany branch = new BranchCompany();
        branch.setDomain("www.gdwkls.com");
        branch.setIp("192.0.2.10");
        branch.setPort(8001);
        assertEquals("https://qyapi.weixin.qq.com", BranchApiRouting.resolveApiBase(branch, props));
    }

    @Test
    void resolveApiBase_directTencentUsesOfficialBase() {
        WeWorkHttpProperties props = new WeWorkHttpProperties();
        props.setDirectApiBase("https://qyapi.weixin.qq.com");
        BranchCompany branch = new BranchCompany();
        branch.setDomain(null);
        assertEquals("https://qyapi.weixin.qq.com", BranchApiRouting.resolveApiBase(branch, props));
    }

    @Test
    void buildFinanceGetChatDataLogUrl_usesOfficialHost() {
        WeWorkHttpProperties props = new WeWorkHttpProperties();
        BranchCompany branch = new BranchCompany();
        branch.setDomain("www.gdwkls.com");
        branch.setIp("192.0.2.10");
        branch.setPort(8001);
        assertEquals(
                "https://qyapi.weixin.qq.com/cgi-bin/msgaudit/get_chatdata?seq=100&limit=50",
                BranchApiRouting.buildFinanceGetChatDataLogUrl(branch, props, 100, 50));
    }

    @Test
    void resolveFinanceJniProxy_prefersIpOverDomain() {
        WeWorkHttpProperties props = new WeWorkHttpProperties();
        BranchCompany branch = new BranchCompany();
        branch.setDomain("www.gdwkls.com");
        branch.setIp("192.0.2.10");
        branch.setPort(8001);
        assertEquals("http://192.0.2.10:8001", BranchApiRouting.resolveFinanceJniProxy(branch, props));
    }

    @Test
    void resolveFinanceJniProxy_directBranchReturnsEmpty() {
        WeWorkHttpProperties props = new WeWorkHttpProperties();
        BranchCompany branch = new BranchCompany();
        assertEquals("", BranchApiRouting.resolveFinanceJniProxy(branch, props));
    }

    @Test
    void resolveFinanceJniProxyPasswd_formatsUserPass() {
        BranchCompany branch = new BranchCompany();
        branch.setDomain("proxy.test");
        branch.setProxyUser("user");
        branch.setProxyPassword("secret");
        assertEquals("user:secret", BranchApiRouting.resolveFinanceJniProxyPasswd(branch));
    }

    @Test
    void isDirectTencent_requiresBothDomainAndIpEmpty() {
        BranchCompany direct = new BranchCompany();
        assertTrue(direct.isDirectTencent());

        BranchCompany ipOnly = new BranchCompany();
        ipOnly.setIp("192.0.2.10");
        ipOnly.setPort(8001);
        assertFalse(ipOnly.isDirectTencent());

        BranchCompany domainOnly = new BranchCompany();
        domainOnly.setDomain("proxy.example.com");
        assertFalse(domainOnly.isDirectTencent());
    }

    @Test
    void ipOnlyBranch_usesOfficialApiUrlAndForwardProxy() {
        WeWorkHttpProperties props = new WeWorkHttpProperties();
        props.setDirectApiBase("https://qyapi.weixin.qq.com");
        BranchCompany branch = new BranchCompany();
        branch.setIp("192.0.2.10");
        branch.setPort(8001);

        assertEquals("https://qyapi.weixin.qq.com", BranchApiRouting.resolveApiBase(branch, props));
        assertEquals("http://192.0.2.10:8001", BranchApiRouting.resolveFinanceJniProxy(branch, props));
        assertFalse(BranchApiRouting.resolveApiBase(branch, props).contains("192.0.2.10"));
        assertFalse(
                BranchApiRouting.buildFinanceGetChatDataLogUrl(branch, props, 0, 10).contains("192.0.2.10"));

        Proxy httpProxy = BranchApiRouting.resolveHttpJavaProxy(branch, props);
        assertNotNull(httpProxy);
    }

    @Test
    void formatFinanceSdkReturnCode_maps10001() {
        assertEquals(
                "10001（网络请求错误，检查 Nginx 正向代理连通/allow/CONNECT 443）",
                BranchApiRouting.formatFinanceSdkReturnCode(10001));
    }
}
