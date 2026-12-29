package com.tencent.service.doc;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模板渲染与文号生成校验（用真实 data/doc-templates.json）。
 */
class DocTemplateServiceTest {

    private DocTemplateService service;

    @BeforeEach
    void setUp() throws Exception {
        service = new DocTemplateService();
        java.lang.reflect.Field f = DocTemplateService.class.getDeclaredField("templatePath");
        f.setAccessible(true);
        f.set(service, "data/doc-templates.json");
    }

    @Test
    void loadsTenantMetaByBranch() {
        DocTemplateService.TenantMeta gk = service.tenantMeta("n2iwew");
        assertNotNull(gk);
        assertEquals("广东示例乙律师事务所", gk.orgName());
        assertEquals("粤", gk.province());
        assertEquals("广东省司法厅", gk.judicialBureau());

        DocTemplateService.TenantMeta bk = service.tenantMeta("ixlgg9");
        assertNotNull(bk);
        assertEquals("湘", bk.province(), "示例甲在湖南，简称应为湘");
        assertEquals("湖南省司法厅", bk.judicialBureau());

        DocTemplateService.TenantMeta ha = service.tenantMeta("renu25");
        assertEquals("京", ha.province());
        // 北京是直辖市，是「司法局」不是「司法厅」
        assertEquals("北京市司法局", ha.judicialBureau());
    }

    @Test
    void unknownBranchReturnsNull() {
        assertNull(service.tenantMeta("not_exist"));
        assertNull(service.tenantMeta(null));
        assertNull(service.tenantMeta(""));
    }

    @Test
    void serialNoFormat() {
        DocTemplateService.TenantMeta gk = service.tenantMeta("n2iwew");
        assertEquals("[2026]粤示例乙函字第007号", service.serialNo(gk, 2026, 7));
        assertEquals("[2026]粤示例乙函字第001号", service.serialNo(gk, 2026, 1));

        DocTemplateService.TenantMeta bk = service.tenantMeta("ixlgg9");
        assertEquals("[2026]湘示例甲函字第012号", service.serialNo(bk, 2026, 12));
    }

    @Test
    void rendersLetterWithAllSlots() {
        String html = service.renderLetter("n2iwew", "[2026]粤示例乙函字第001号",
                new DocTemplateService.RenderInput(
                        "深圳市某某贸易有限公司",
                        "王某某",
                        "380000",
                        "2026年3月15日双方签订供货合同。\n2026年6月1日委托人完成货物交付。",
                        3,
                        "张三",
                        "2026年12月2日"));

        assertNotNull(html);
        // 标题与文号
        assertTrue(html.contains("律  师  函"), "缺标题");
        assertTrue(html.contains("[2026]粤示例乙函字第001号"), "缺文号");
        // 收函方与委托人
        assertTrue(html.contains("致：深圳市某某贸易有限公司"), "缺收函方");
        assertTrue(html.contains("现接受王某某"), "缺委托人");
        // 律所名与司法局
        assertTrue(html.contains("广东示例乙律师事务所系经广东省司法厅依法批准设立"), "缺律所资质段");
        // 金额：小写 + 自动大写
        assertTrue(html.contains("人民币380000元"), "缺金额小写");
        assertTrue(html.contains("大写：叁拾捌万元整"), "金额大写未正确转换");
        // 期限
        assertTrue(html.contains("于三个工作日内"), "缺付款期限");
        // 事实段按行拆段
        assertTrue(html.contains("签订供货合同"), "缺事实第一段");
        assertTrue(html.contains("完成货物交付"), "缺事实第二段");
        // 落款
        assertTrue(html.contains("承办律师：张三"), "缺承办律师");
        assertTrue(html.contains("广东示例乙律师事务所（盖章）"), "缺盖章落款");
        assertTrue(html.contains("2026年12月2日"), "缺日期");
        // 盖章留白（用户选定「预留空白」方案）
        assertTrue(html.contains("doc-seal-space"), "缺盖章留白区域");
    }

    @Test
    void rendersForEachTenantWithOwnOrgName() {
        String bk = service.renderLetter("ixlgg9", "[2026]湘示例甲函字第001号",
                new DocTemplateService.RenderInput("对方", "委托人", "10000", "事实", 3, "李四", "2026年12月2日"));
        assertNotNull(bk);
        assertTrue(bk.contains("湖南示例甲律师事务所系经湖南省司法厅"), "示例甲律所名/司法局不对");

        String ha = service.renderLetter("renu25", "[2026]京示例丙函字第001号",
                new DocTemplateService.RenderInput("对方", "委托人", "10000", "事实", 3, "王五", "2026年12月2日"));
        assertNotNull(ha);
        assertTrue(ha.contains("北京市示例丙律师事务所系经北京市司法局"), "示例丙律所名/司法局不对");
    }

    @Test
    void unknownTenantReturnsNull() {
        assertNull(service.renderLetter("not_exist", "x",
                new DocTemplateService.RenderInput("a", "b", "1", "c", 3, "d", "e")));
    }

    @Test
    void missingFactsShowsPlaceholder() {
        String html = service.renderLetter("n2iwew", "s",
                new DocTemplateService.RenderInput("对方", "委托人", "1000", "", 3, "张三", "2026年12月2日"));
        assertNotNull(html);
        assertTrue(html.contains("待补充事实经过"));
    }

    @Test
    void dayToCn() {
        assertEquals("三", DocTemplateService.dayToCn(3));
        assertEquals("五", DocTemplateService.dayToCn(5));
        assertEquals("十", DocTemplateService.dayToCn(10));
        assertEquals("三", DocTemplateService.dayToCn(0), "非法值默认三天");
    }
}
