package com.tencent.service.doc;

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 文书助手：把律师审定后的 HTML 正文渲染成 PDF。
 *
 * <p>字体随应用打包，避免服务器上没有中文字体导致方块字。查找顺序：
 * classpath:/fonts/ → 工作目录 fonts/ → 系统可用字体（仅开发环境兜底）。</p>
 */
@Slf4j
@Service
public class DocPdfService {

    /**
     * 优先使用的中文字体（classpath 或工作目录 fonts/ 下的文件名）。
     * 必须是单文件 OTF/TTF；TTC 集合不被 openhtmltopdf 支持。
     * 部署时把思源宋体（NotoSerifCJKsc-Regular.otf）放进 src/main/resources/fonts/ 即可启用。
     */
    private static final String[] FONT_CANDIDATES = {
            "STSongti-SC-Regular.ttf",
            "NotoSerifCJKsc-Regular.otf",
            "SourceHanSerifSC-Regular.otf",
            "simsun.ttf"
    };

    /**
     * 把 HTML 片段渲染为 PDF 字节。
     *
     * @param bodyHtml 律师审定后的正文 HTML（不含 html/head/body 外层也可）
     * @param title    文书标题，用于 PDF 元数据
     * @return PDF 字节数组
     */
    public byte[] render(String bodyHtml, String title) throws IOException {
        return render(bodyHtml, title, "");
    }

    /**
     * 带自定义样式的渲染。
     *
     * <p>自定义 CSS 必须注入 {@code <head>}，放在 body 内的 {@code <style>} 会被当正文印出来。</p>
     */
    public byte[] render(String bodyHtml, String title, String extraCss) throws IOException {
        String html = wrap(bodyHtml == null ? "" : bodyHtml, title == null ? "文书" : title,
                extraCss == null ? "" : extraCss);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PdfRendererBuilder builder = new PdfRendererBuilder();
        // 不用 fast mode：它会强制子集化字体，TTC 子字体无独立 RandomAccessFile 会报错。
        builder.withHtmlContent(html, null);
        builder.toStream(out);

        // fontDoc 必须活到渲染结束：PDType0Font 的资源挂在这个 document 上。
        org.apache.pdfbox.pdmodel.PDDocument fontDoc = new org.apache.pdfbox.pdmodel.PDDocument();
        try {
            String font = resolveFont();
            if (font != null) {
                org.apache.pdfbox.pdmodel.font.PDFont pdfFont = loadPdfFont(fontDoc, font);
                builder.useFont(new com.openhtmltopdf.pdfboxout.PDFontSupplier(pdfFont), "ChineseSerif");
                log.debug("[文书PDF] 注册字体 {}（{}）", font, pdfFont.getName());
            } else {
                log.info("[文书PDF] 未打包字体，使用 PDFBox 默认中文字体映射");
            }
            builder.run();
        } catch (Exception e) {
            log.error("[文书PDF] 渲染失败 title={}", title, e);
            throw new IOException("PDF 渲染失败: " + e.getMessage(), e);
        } finally {
            try {
                fontDoc.close();
            } catch (IOException ignore) {
                // 关闭失败不影响已生成的字节
            }
        }
        return out.toByteArray();
    }

    /** 加载单文件 TTF/OTF 字体为 PDFBox PDFont（TTC 集合不支持，必须提前提取成单文件）。 */
    private org.apache.pdfbox.pdmodel.font.PDFont loadPdfFont(
            org.apache.pdfbox.pdmodel.PDDocument doc, String name) throws IOException {
        byte[] bytes = openFontBytes(name);
        return org.apache.pdfbox.pdmodel.font.PDType0Font.load(doc,
                new java.io.ByteArrayInputStream(bytes), true);
    }

    private byte[] openFontBytes(String name) throws IOException {
        InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream("fonts/" + name);
        if (in != null) {
            try (InputStream stream = in) {
                return stream.readAllBytes();
            }
        }
        Path[] candidates = {
                Paths.get("fonts", name),
                Paths.get("/System/Library/Fonts/Supplemental", name),
                Paths.get("/System/Library/Fonts", name),
                Paths.get("/usr/share/fonts/truetype", name)
        };
        for (Path p : candidates) {
            if (Files.exists(p)) {
                return Files.readAllBytes(p);
            }
        }
        throw new IOException("字体文件不可用: " + name);
    }

    private String resolveFont() {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        for (String name : FONT_CANDIDATES) {
            if (cl.getResource("fonts/" + name) != null
                    || Files.exists(Paths.get("fonts", name))
                    || Files.exists(Paths.get("/System/Library/Fonts/Supplemental", name))
                    || Files.exists(Paths.get("/System/Library/Fonts", name))) {
                return name;
            }
        }
        return null;
    }

    /** 包一层完整 XHTML：A4 页面、宋体正文、黑体标题。 */
    private String wrap(String body, String title, String extraCss) {
        // CSS 用 serif/sans-serif 通用族；若注册了 ChineseSerif 字体，openhtmltopdf 会按族名匹配。
        // 没注册时不写这个族名，避免 "Font is null"。
        String family = resolveFont() != null ? "ChineseSerif, serif" : "serif";
        String css = """
                @page { size: A4; margin: 25.4mm 31.7mm; }
                body { font-family: @@FAMILY@@; font-size: 12pt; line-height: 1.47; color: #111; }
                h1 { font-family: @@FAMILY@@; font-size: 17pt; text-align: center; letter-spacing: 0.6em; margin: 0 0 18pt; }
                h2 { font-family: @@FAMILY@@; font-size: 18pt; text-align: center; letter-spacing: 4px; margin: 0 0 24pt; }
                p { margin: 0 0 6pt; text-indent: 2em; }
                .sign { text-align: right; text-indent: 0; margin-top: 32pt; }
                .mark { background: #fff8c0; }
                """.replace("@@FAMILY@@", family);
        String safeTitle = escape(title);
        // openhtmltopdf 走 XML 解析，所有标签必须严格闭合（meta/br 等不能有裸标签）。
        String xhtmlBody = body.replace("<br>", "<br/>").replace("<br />", "<br/>");
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\"/>"
                + "<title>" + safeTitle + "</title><style>" + css + "\n" + extraCss
                + "</style></head><body>"
                + xhtmlBody + "</body></html>";
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** 供最小验证版使用的示例正文。 */
    public static String sampleBody() {
        return "<h2>律 师 函</h2>"
                + "<p>致：李某</p>"
                + "<p>本律所接受王某某的委托，就货款纠纷事宜郑重致函。</p>"
                + "<p>根据委托人陈述，2026年3月15日双方签订供货合同，委托人依约于2026年6月1日完成货物交付，"
                + "但贵方至今未支付货款共计人民币380,000元。</p>"
                + "<p>贵方的行为已构成违约，严重损害委托人合法权益。现正式函告贵方：请于收到本函之日起10日内付清上述欠款。</p>"
                + "<p>逾期未履行的，委托人将依法提起诉讼，追究贵方的全部法律责任。</p>"
                + "<p class=\"sign\">××律师事务所<br>承办律师：×××<br>2026年11月30日</p>";
    }

    /** 把 UTF-8 字符串按字节数返回，供 wx.previewFile 的 size 参数使用。 */
    public static long utf8Bytes(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }
}
