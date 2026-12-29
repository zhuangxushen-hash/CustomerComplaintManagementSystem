package com.tencent.service.doc;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DocPdfServiceTest {

    private final DocPdfService service = new DocPdfService();

    /**
     * 验证 PDF 生成链路可用（合法 %PDF 文件、可写出、字节数合理）。
     *
     * <p>注意：中文字体需把单文件 OTF/TTF 放进 src/main/resources/fonts/ 才会嵌入；
     * 没有字体时 PDF 仍是合法文件，但中文可能不显示。测试只验证渲染链路，不强制中文字体。</p>
     */
    @Test
    void rendersValidPdf() throws IOException {
        byte[] pdf = service.render(DocPdfService.sampleBody(), "律师函");

        assertNotNull(pdf);
        assertTrue(pdf.length > 500, "PDF 不应为空，实际 " + pdf.length + " bytes");
        assertEquals("%PDF", new String(pdf, 0, 4, StandardCharsets.US_ASCII));

        Path out = Path.of("target", "doc-pdf-smoke.pdf");
        Files.write(out, pdf);
        System.out.println("[DocPdfServiceTest] PDF 字节数=" + pdf.length + " 输出=" + out.toAbsolutePath());
    }
}
