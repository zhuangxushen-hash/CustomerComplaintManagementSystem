package com.tencent.service.doc;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端：模板渲染 → PDF 输出。产出文件供人工核对排版。
 */
class DocLetterPdfTest {

    @Test
    void rendersLetterToPdf() throws Exception {
        DocTemplateService tpl = new DocTemplateService();
        java.lang.reflect.Field f = DocTemplateService.class.getDeclaredField("templatePath");
        f.setAccessible(true);
        f.set(tpl, "data/doc-templates.json");

        String html = tpl.renderLetter("n2iwew", "[2026]粤示例乙函字第001号",
                new DocTemplateService.RenderInput(
                        "深圳市前海某某贸易有限公司",
                        "王某某",
                        "380000",
                        "2026年3月15日，委托人与你方签订《供货合同》，约定由委托人向你方供应建材一批，"
                                + "合同总价款人民币380000元，付款期限为货物交付后30日内。\n"
                                + "2026年6月1日，委托人依约完成全部货物交付，你方现场签收并出具收货确认单。\n"
                                + "截至本函出具之日，你方仅支付定金50000元，剩余款项经委托人多次催告仍未支付。",
                        3,
                        "张某某",
                        "2026年12月2日"));

        assertNotNull(html);

        DocPdfService pdf = new DocPdfService();
        byte[] bytes = pdf.render(html, "律师函", tpl.templateCss());

        assertTrue(bytes.length > 5000, "PDF 应包含中文字形，实际 " + bytes.length);
        Path out = Path.of("target", "样例-律师函.pdf");
        Files.write(out, bytes);

        String text = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("STSongti"), "字体未嵌入");
        System.out.println("[DocLetterPdfTest] 生成 " + out.toAbsolutePath() + " 共 " + bytes.length + " 字节");
    }
}
