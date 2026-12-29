package com.tencent.service.doc;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 多文书模板渲染验证：一套变量池驱动 8 份文书。
 *
 * <p>用真实案例数据（马有明 vs 广河县鹏翔商贸）跑，产出样例 PDF 供人工核对。
 */
class DocMultiTemplateTest {

    private DocTemplateService tpl;

    @BeforeEach
    void setUp() throws Exception {
        tpl = new DocTemplateService();
        Field f = DocTemplateService.class.getDeclaredField("templatePath");
        f.setAccessible(true);
        f.set(tpl, "data/doc-templates.json");
    }

    /** 真实案例的变量池（7 份执行文书共用同一份）。 */
    private Map<String, String> sampleVars() {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("clientName", "马有明");
        v.put("clientInfo", "男，回族，生于1963年4月20日，住甘肃省广河县齐家镇黄家村黄家22号，身份证号622924196304204059");
        v.put("opponentName", "广河县鹏翔商贸有限公司");
        v.put("opponentAddress", "甘肃省广河县齐家镇排子坪村9社");
        v.put("opponentCreditCode", "91622924351393280D");
        v.put("legalRepName", "马色东吉尼");
        v.put("legalRepTitle", "执行董事兼经理");
        v.put("personName", "马色东吉尼");
        v.put("personInfo", "男，回族，生于1968年1月3日，住甘肃省广河县齐家镇排子坪村排子坪145号，身份证号62292419680403501X");
        v.put("caseNo", "(2025)甘2924民初1226号");
        v.put("courtName", "广河县人民法院");
        v.put("cause", "民间借贷纠纷");
        v.put("amount", "185000");
        v.put("fee", "4000");
        v.put("interestFrom", "2025-06-25");
        v.put("annualRate", "3");
        v.put("lprMonth", "2025-06");
        v.put("judgmentText", "一、被告广河县鹏翔商贸有限公司、马色东吉尼在本判决生效之日起十日内偿还原告马有明借款185000元；二、被告广河县鹏翔商贸有限公司、马色东吉尼向原告马有明支付逾期利息，自2025年6月25日起算至还款之日止，按年利率3%计算。案件受理费4000元，由被告马色东吉尼负担。");
        return v;
    }

    /** 调查令案例（段清华 vs 付广华，财付通）。 */
    private Map<String, String> sampleVars2() {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("clientName", "段清华");
        v.put("clientInfo", "男，汉族，1985年6月8日出生，住山西省渭南市临渭区前进路137号，公民身份证号码610502198506081232");
        v.put("opponentName", "付广华");
        v.put("opponentIdCard", "411421198801011234");
        v.put("caseNo", "(2026)豫1424执1141号之一");
        v.put("courtName", "河南省民权县人民法院");
        v.put("cause", "民间借贷纠纷");
        v.put("lawyerName", "赵以琳");
        v.put("lawyerLicense", "11101202110394331");
        v.put("investigateTarget", "财付通支付科技有限公司");
        v.put("investigateFrom", "2024-08-16");
        return v;
    }

    private static final String[] EXEC_KEYS = {
            "JUDICIAL_DETENTION", "DISHONEST_LIST", "JUDICIAL_TALK", "PROPERTY_REPORT",
            "POLICE_JOINT", "REWARD", "RESUME_EXECUTION"
    };

    @Test
    void renderAllExecutionDocs_sharedVarsPool() {
        Map<String, String> vars = sampleVars();
        for (String key : EXEC_KEYS) {
            String html = tpl.render(key, "ixlgg9", vars, null);
            assertNotNull(html, key + " 渲染失败");
            assertTrue(html.contains("马有明"), key + " 缺少申请执行人");
            assertTrue(html.contains("广河县鹏翔商贸有限公司"), key + " 缺少被执行人");
            assertTrue(html.contains("(2025)甘2924民初1226号"), key + " 缺少案号");
            assertTrue(html.contains("广河县人民法院"), key + " 缺少法院");
            assertFalse(html.contains("{{"), key + " 有未替换的占位符");
            assertFalse(html.contains("，，"), key + " 出现了双逗号");
            assertFalse(html.contains("，。"), key + " 逗号后紧跟句号");
        }
    }

    @Test
    void conditionBlockSkippedWhenNoPersonRespondent() {
        Map<String, String> vars = sampleVars();
        vars.remove("personName");
        vars.remove("personInfo");
        String html = tpl.render("JUDICIAL_DETENTION", "ixlgg9", vars, null);
        assertNotNull(html);
        assertFalse(html.contains("被执行人2"), "没有个人被执行人时不应输出该段");
        assertTrue(html.contains("被执行人1"), "公司被执行人仍应保留");
    }

    @Test
    void derivedFieldsBuiltCorrectly() {
        Map<String, String> vars = sampleVars();
        String html = tpl.render("DISHONEST_LIST", "ixlgg9", vars, null);
        assertNotNull(html);
        assertTrue(html.contains("185000元"), "应含本金");
        assertTrue(html.contains("支付案件受理费4000元"), "应含受理费派生文本");
        assertTrue(html.contains("按年利率3%计算"), "应含利率");
        assertTrue(html.contains("2025年6月一年期LPR为准"), "LPR 基准月应转中文日期");
        assertTrue(html.contains("自2025年6月25日起"), "利息起算日应转中文日期");
        assertTrue(html.contains("马色东吉尼"), "应含个人被执行人姓名");
    }

    @Test
    void rewardDocUsesRateAndMonths() {
        Map<String, String> vars = sampleVars();
        vars.put("rewardRate", "5");
        vars.put("rewardMonths", "12");
        String html = tpl.render("REWARD", "ixlgg9", vars, null);
        assertNotNull(html);
        assertTrue(html.contains("5%"), "应使用自定义悬赏比例");
        assertTrue(html.contains("12 个月"), "应使用自定义悬赏期限");
    }

    @Test
    void letterStillWorksWithOldSignature() {
        String html = tpl.renderLetter("ixlgg9", "[2026]湘示例甲函字第001号",
                new DocTemplateService.RenderInput("深圳某某贸易有限公司", "东莞某某五金厂",
                        "330000", "去年3月签合同，6月交货，对方只付5万。", 3, "张三", "2026年12月2日"));
        assertNotNull(html, "律师函渲染失败");
        assertTrue(html.contains("律  师  函"));
        assertTrue(html.contains("[2026]湘示例甲函字第001号"));
        assertTrue(html.contains("叁拾叁万元整"), "金额应转大写");
        assertTrue(html.contains("三个工作日"), "期限应转中文");
        assertFalse(html.contains("{{"), "不应有残留占位符");
    }

    @Test
    void investigationOrderSharesSameVarsPool() {
        Map<String, String> vars = sampleVars();
        vars.put("lawyerName", "赵以琳");
        vars.put("lawyerLicense", "11101202110394331");
        vars.put("opponentIdCard", "411421198801011234");
        vars.put("investigateTarget", "财付通支付科技有限公司");
        vars.put("investigateFrom", "2024-08-16");

        String html = tpl.render("INVESTIGATION_ORDER", "ixlgg9", vars, null);
        assertNotNull(html, "调查令渲染失败");
        assertTrue(html.contains("律师调查令申请书"), "缺申请书标题");
        assertTrue(html.contains("规范使用律师调查令承诺书"), "缺承诺书标题");
        assertTrue(html.contains("赵以琳"), "缺承办律师");
        assertTrue(html.contains("11101202110394331"), "缺执业证号");
        assertTrue(html.contains("财付通支付科技有限公司"), "缺接受调查单位");
        assertTrue(html.contains("自2024年8月16日起至今的"), "调查起始日应转中文");
        assertTrue(html.contains("doc-pagebreak"), "两份文书之间应有分页");
        assertTrue(html.contains("湖南示例甲律师事务所"), "缺律所名");
        assertFalse(html.contains("{{"), "有未替换的占位符");
    }

    @Test
    void letterUsesSharedLawyerField() {
        Map<String, String> vars = sampleVars();
        vars.put("lawyerName", "张三");
        String html = tpl.render("LETTER", "ixlgg9", vars, "[2026]湘示例甲函字第007号");
        assertNotNull(html);
        assertTrue(html.contains("承办律师：张三"), "律师函应共享 lawyerName");
    }

    @Test
    void individualOpponentOmitsLegalRepLine() {
        Map<String, String> vars = sampleVars();
        vars.remove("legalRepName");
        vars.remove("legalRepTitle");
        String html = tpl.render("JUDICIAL_DETENTION", "ixlgg9", vars, null);
        assertNotNull(html);
        assertFalse(html.contains("法定代表人"), "个人对方不应输出法定代表人行");
        assertFalse(html.contains("，，") || html.contains("，。"), "不应出现标点残缺");
    }

    @Test
    void unknownTemplateReturnsNull() {
        assertNull(tpl.render("NOT_EXISTS", "ixlgg9", sampleVars(), null));
    }

    @Test
    void listTemplatesAndRequires() {
        var list = tpl.listTemplates();
        assertTrue(list.size() >= 8, "应至少 8 个模板，实际 " + list.size());
        var req = tpl.requires("RESUME_EXECUTION");
        assertTrue(req.contains("judgmentText"), "恢复执行应依赖判决主文");
        var union = tpl.unionRequires(java.util.List.of("JUDICIAL_DETENTION", "RESUME_EXECUTION"));
        assertTrue(union.contains("judgmentText"));
        assertTrue(union.contains("caseNo"));
    }

    /** 生成样例 PDF，供人工核对排版。 */
    @Test
    void generateSamplePdfs() throws Exception {
        DocPdfService pdf = new DocPdfService();
        Map<String, String> vars = sampleVars();
        Files.createDirectories(Paths.get("target/samples"));

        for (String key : EXEC_KEYS) {
            String html = tpl.render(key, "ixlgg9", vars, null);
            byte[] bytes = pdf.render(html, tpl.templateName(key), tpl.templateCss());
            String file = "target/samples/" + tpl.templateName(key) + ".pdf";
            Files.write(Paths.get(file), bytes);
            System.out.println("[样例] " + file + "  " + bytes.length + " bytes");
            assertTrue(bytes.length > 8000, key + " PDF 过小，中文可能没渲染");
        }

        Map<String, String> inv = sampleVars2();
        String invHtml = tpl.render("INVESTIGATION_ORDER", "ixlgg9", inv, null);
        byte[] invPdf = pdf.render(invHtml, "律师调查令申请书", tpl.templateCss());
        Files.write(Paths.get("target/samples/律师调查令申请书.pdf"), invPdf);
        System.out.println("[样例] target/samples/律师调查令申请书.pdf  " + invPdf.length + " bytes");
    }
}
