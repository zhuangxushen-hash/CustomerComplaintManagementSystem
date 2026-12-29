package com.tencent.service.doc;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 文书模板渲染引擎。
 *
 * <p><b>核心设计</b>：一套变量池驱动所有文书。{@code data/doc-templates.json} 里：
 * <ul>
 *   <li>{@code vars} 定义所有字段（标签、分组、是否必填），前端据此渲染表单；</li>
 *   <li>{@code templates.*.blocks} 按顺序声明段落，每段用 {@code {{key}}} 引用变量；</li>
 *   <li>{@code templates.*.requires} 声明该文书依赖哪些字段，决定提交前校验什么。</li>
 * </ul>
 * 加新文书只改 JSON，不改代码。</p>
 *
 * <p><b>派生变量</b>（模板里可直接用，无需业务员填）：
 * {@code amountCn}（金额大写）、{@code daysCn}（三）、{@code partyNames}（、被执行人2姓名）、
 * {@code feeText}（、支付案件受理费X元）、{@code interestText}（违约金整段）、
 * {@code orgName}/{@code judicialBureau}（按分公司取律所文案）、{@code docDate}（默认今天）。</p>
 */
@Slf4j
@Service
public class DocTemplateService {

    /** 模板占位符：{{varName}} */
    private static final java.util.regex.Pattern VAR_PATTERN =
            java.util.regex.Pattern.compile("\\{\\{([a-zA-Z]+)\\}}");

    @Value("${wework.doc.template-path:data/doc-templates.json}")
    private String templatePath;

    /** 租户文案（律所全称、省份简称、司法局名称）。 */
    public record TenantMeta(String orgName, String shortName, String province, String judicialBureau) {}

    /** 律师函渲染入参（保留旧签名，业务侧仍在用）。 */
    public record RenderInput(
            String opponent,
            String clientName,
            String amount,
            String facts,
            int days,
            String lawyer,
            String docDate) {}

    private volatile Map<String, Object> cache;
    private volatile long cacheStamp;

    // ==================== 对外：模板元信息 ====================

    /** 列出所有可用文书（供前端选类型）。 */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> listTemplates() {
        Map<String, Object> cfg = load();
        List<Map<String, Object>> out = new ArrayList<>();
        Object tpls = cfg.get("templates");
        if (!(tpls instanceof Map<?, ?> tm)) {
            return out;
        }
        for (Map.Entry<?, ?> e : tm.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> node)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", String.valueOf(e.getKey()));
            item.put("name", str(node.get("name")));
            item.put("stage", str(node.get("stage")));
            item.put("toCourt", Boolean.TRUE.equals(node.get("toCourt")));
            item.put("requires", node.get("requires"));
            item.put("used", usedVars(node));
            out.add(item);
        }
        return out;
    }

    /** 模板段落（blocks 的 text/cond）里引用的全部变量，供前端区分必填与选填。 */
    private List<String> usedVars(Map<?, ?> node) {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        Object blocks = node.get("blocks");
        if (blocks instanceof List<?> list) {
            for (Object b : list) {
                if (!(b instanceof Map<?, ?> bm)) {
                    continue;
                }
                for (Object v : bm.values()) {
                    if (v instanceof String text) {
                        java.util.regex.Matcher m = VAR_PATTERN.matcher(text);
                        while (m.find()) {
                            set.add(m.group(1));
                        }
                    }
                }
                Object cond = bm.get("cond");
                if (cond instanceof String c && !c.isBlank()) {
                    set.add(c.trim());
                }
            }
        }
        return new ArrayList<>(set);
    }

    /** 字段字典（key → 标签/分组/是否必填/提示），供前端渲染表单。 */
    public Map<String, Object> varDict() {
        Object vars = load().get("vars");
        return vars instanceof Map<?, ?> m ? cast(m) : Map.of();
    }

    /** 某份文书依赖的字段列表。 */
    @SuppressWarnings("unchecked")
    public Set<String> requires(String templateKey) {
        Map<String, Object> tpl = templateNode(load(), templateKey);
        Object r = tpl.get("requires");
        Set<String> out = new LinkedHashSet<>();
        if (r instanceof List<?> list) {
            for (Object o : list) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    /** 批量：多份文书各自需要的字段并集（用于「填一次，多份共用」的校验）。 */
    public Set<String> unionRequires(List<String> templateKeys) {
        Set<String> out = new LinkedHashSet<>();
        if (templateKeys != null) {
            for (String k : templateKeys) {
                out.addAll(requires(k));
            }
        }
        return out;
    }

    public String templateName(String key) {
        return str(templateNode(load(), key).get("name"));
    }

    public boolean exists(String key) {
        return !templateNode(load(), key).isEmpty();
    }

    // ==================== 对外：渲染 ====================

    /**
     * 渲染任意文书为 HTML 片段（不含 {@code <style>}，样式由 {@link DocPdfService} 注入 head）。
     *
     * @param templateKey 模板 key（LETTER / JUDICIAL_DETENTION / …）
     * @param branchId    分公司 id，用于取律所文案；可为 null（通用法院文书不依赖律所名）
     * @param input       变量池（多个文书共用同一份）
     * @param serial      文号，仅律师函使用，可为 null
     * @return HTML；模板不存在返回 null
     */
    public String render(String templateKey, String branchId, Map<String, String> input, String serial) {
        Map<String, Object> tpl = templateNode(load(), templateKey);
        if (tpl.isEmpty()) {
            log.warn("[文书模板] 未知模板 key={}", templateKey);
            return null;
        }
        TenantMeta meta = tenantMeta(branchId);
        Map<String, String> vars = buildVars(input, meta, serial);

        Object blocksObj = tpl.get("blocks");
        if (!(blocksObj instanceof List<?> blocks)) {
            log.warn("[文书模板] 模板缺少 blocks key={}", templateKey);
            return null;
        }

        StringBuilder sb = new StringBuilder("<div class=\"doc-body\">");
        for (Object b : blocks) {
            if (!(b instanceof Map<?, ?> raw)) {
                continue;
            }
            Map<String, Object> blk = cast(raw);
            // 条件段：cond 指向的变量为空则整段跳过（如没有个人被执行人）
            String cond = str(blk.get("cond"));
            if (!cond.isEmpty() && isBlank(vars.get(cond))) {
                continue;
            }
            String type = str(blk.get("t"));
            String text = fill(str(blk.get("text")), vars);
            sb.append(renderBlock(type, text, blk));
        }
        sb.append("</div>");
        return sb.toString();
    }

    /** 律师函渲染（旧签名，内部转通用渲染）。租户未配置时返回 null 供调用方降级。 */
    public String renderLetter(String branchId, String serial, RenderInput in) {
        if (tenantMeta(branchId) == null) {
            log.warn("[文书模板] 分公司未配置律所文案 branchId={}", branchId);
            return null;
        }
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("clientName", in.clientName());
        vars.put("opponentName", in.opponent());
        vars.put("amount", in.amount());
        vars.put("facts", in.facts());
        vars.put("days", String.valueOf(in.days()));
        vars.put("lawyer", in.lawyer());
        vars.put("docDate", in.docDate());
        return render("LETTER", branchId, vars, serial);
    }

    /** 单个段落 → HTML。 */
    private String renderBlock(String type, String text, Map<String, Object> blk) {
        boolean bold = Boolean.TRUE.equals(blk.get("bold"));
        switch (type == null ? "" : type) {
            case "title":
                return "<h1 class=\"doc-title\">" + esc(text) + "</h1>";
            case "serial":
                return "<p class=\"doc-serial\">" + esc(text) + "</p>";
            case "to":
                return "<p class=\"doc-to\">" + esc(text) + "</p>";
            case "party":
                return "<p class=\"doc-party\">" + esc(text) + "</p>";
            case "h":
                return "<p class=\"doc-h\">" + esc(text) + "</p>";
            case "blank":
                // XML 解析器不认 &nbsp; 实体，用数字实体
                return "<p class=\"doc-blank\">&#160;</p>";
            case "closing":
                return "<p class=\"doc-closing\">" + esc(text) + "</p>";
            case "court":
                return "<p class=\"doc-court\">" + esc(text) + "</p>";
            case "sign":
                return "<p class=\"doc-sign\">" + esc(text) + "</p>";
            case "seal":
                return "<div class=\"doc-seal-space\"></div>";
            case "pagebreak":
                return "<div class=\"doc-pagebreak\"></div>";
            default:
                // 普通段落：多行时按行拆段（事实经过常是多段）
                String cls = bold ? " class=\"doc-strong\"" : "";
                if (text.indexOf('\n') >= 0) {
                    StringBuilder sb = new StringBuilder();
                    for (String line : text.split("\\r?\\n")) {
                        if (!line.isBlank()) {
                            sb.append("<p").append(cls).append(">").append(esc(line.trim())).append("</p>");
                        }
                    }
                    return sb.length() == 0 ? "<p>&#160;</p>" : sb.toString();
                }
                return "<p" + cls + ">" + esc(text) + "</p>";
        }
    }

    /** 组装变量：入参 + 租户文案 + 派生值。 */
    private Map<String, String> buildVars(Map<String, String> input, TenantMeta meta, String serial) {
        Map<String, String> v = new LinkedHashMap<>();
        if (input != null) {
            input.forEach((k, val) -> v.put(k, val == null ? "" : val.trim()));
        }
        // 旧版律师函用 opponent 存收函方，统一映射到 opponentName
        if (isBlank(v.get("opponentName")) && !isBlank(v.get("opponent"))) {
            v.put("opponentName", v.get("opponent"));
        }

        if (meta != null) {
            if (isBlank(v.get("orgName"))) {
                v.put("orgName", nz(meta.orgName()));
            }
            if (isBlank(v.get("judicialBureau"))) {
                v.put("judicialBureau", nz(meta.judicialBureau()));
            }
        }
        v.putIfAbsent("orgName", "");
        v.putIfAbsent("judicialBureau", "");
        v.putIfAbsent("serial", nz(serial));

        // 旧版律师函把承办律师存在 lawyer 字段，统一映射到 lawyerName
        if (isBlank(v.get("lawyerName")) && !isBlank(v.get("lawyer"))) {
            v.put("lawyerName", v.get("lawyer"));
        }

        // ---- 派生变量 ----
        String amount = nz(v.get("amount"));
        v.put("amountCn", CnAmountUtil.toCn(amount));
        v.put("daysCn", dayToCn(parseInt(v.get("days"), 3)));

        // 身份信息在文书里紧接姓名，补连接标点：「马有明，男，回族…」
        v.put("clientInfo", joinInfo(v.get("clientInfo")));
        v.put("personInfo", joinInfo(v.get("personInfo")));

        String person = nz(v.get("personName"));
        v.put("partyNames", person.isBlank() ? "" : "、" + person);

        // 事实经过为空时留可见提示：这是草稿预览，让业务员知道哪块还空着。
        // 正式提交前 requires 会校验 facts 必填，所以正式文书不会带这句。
        if (isBlank(v.get("facts"))) {
            v.put("facts", "（待补充事实经过）");
        }

        String fee = nz(v.get("fee"));
        v.put("feeText", fee.isBlank() ? "" : "、支付案件受理费" + fee + "元");

        String from = cnDate(nz(v.get("interestFrom")));
        v.put("interestFrom", from);
        if (!from.isBlank() && !amount.isBlank() && !amount.equals("0")) {
            String rate = nz(v.get("annualRate"));
            if (rate.isBlank()) {
                rate = "3";
            }
            String lpr = cnDate(nz(v.get("lprMonth")));
            v.put("lprMonth", lpr);
            StringBuilder sb = new StringBuilder("及逾期付款违约金（以").append(amount).append("元为基数，自")
                    .append(from).append("起计算至实际还款之日止，按年利率").append(rate).append("%计算");
            if (!lpr.isBlank()) {
                sb.append("，以").append(lpr).append("一年期LPR为准");
            }
            sb.append("）");
            v.put("interestText", sb.toString());
        } else {
            v.put("interestText", "");
        }

        // 调查令：起始日转中文；调查事项留空则填默认的微信账户清单（可按调查对象改填）
        String invFrom = cnDate(nz(v.get("investigateFrom")));
        v.put("investigateFrom", invFrom);
        if (isBlank(v.get("investigateItems"))) {
            String since = invFrom.isBlank() ? "" : "自" + invFrom + "起至今的";
            String flow = invFrom.isBlank()
                    ? "及交易流水明细；"
                    : "及自" + invFrom + "起至今的交易流水明细；";
            v.put("investigateItems", String.join("\n",
                    "1. 微信账户注册信息、账户开户信息、余额信息；",
                    "2. " + since + "交易流水明细；",
                    "3. 微信绑定的所有银行账户信息；",
                    "4. 微信理财资产、保障资产账户余额" + flow,
                    "5. 微信绑定的手机号。"));
        }

        if (isBlank(v.get("docDate"))) {
            v.put("docDate", today());
        }
        if (isBlank(v.get("cause"))) {
            v.put("cause", "民间借贷纠纷");
        }
        return v;
    }

    // ==================== 租户 / 文号 ====================

    /** 按 branchId 取租户文案；未配置时返回 null（调用方需降级）。 */
    public TenantMeta tenantMeta(String branchId) {
        Map<String, Object> cfg = load();
        Object tenants = cfg.get("tenants");
        if (!(tenants instanceof Map<?, ?> map) || branchId == null) {
            return null;
        }
        Object raw = map.get(branchId.trim());
        if (!(raw instanceof Map<?, ?> t)) {
            return null;
        }
        return new TenantMeta(
                str(t.get("orgName")),
                str(t.get("shortName")),
                str(t.get("province")),
                str(t.get("judicialBureau")));
    }

    /** 生成文号：{@code [2026]粤示例乙函字第001号}。 */
    public String serialNo(TenantMeta meta, int year, int seq) {
        if (meta == null) {
            return "";
        }
        return "[" + year + "]" + nz(meta.province()) + nz(meta.shortName())
                + "函字第" + String.format("%03d", seq) + "号";
    }

    /** 1~10 转中文（"三个工作日"）。 */
    static String dayToCn(int d) {
        if (d <= 0) {
            return "三";
        }
        String[] cn = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        return d <= 10 ? cn[d] : String.valueOf(d);
    }

    /**
     * 模板样式（供 PDF 渲染时注入 &lt;head&gt;）。
     * 统一版式：正文 12pt、行距 1.45、标题 17pt，边距由页面设置控制。
     */
    public String templateCss() {
        return """
                .doc-body { font-family: ChineseSerif, "SimSun", serif; font-size: 12pt; line-height: 1.45; color: #000; }
                .doc-title { font-family: ChineseSerif, "SimHei", sans-serif; font-size: 17pt; font-weight: bold;
                             text-align: center; letter-spacing: 0.1em; margin: 0 0 14pt 0; }
                .doc-serial { text-indent: 2.1cm; margin: 0 0 5pt 0; }
                .doc-to { text-indent: 0; font-weight: bold; margin: 0 0 5pt 0; }
                .doc-party { text-indent: 0; font-weight: bold; margin: 0 0 5pt 0; text-align: justify; }
                .doc-h { text-indent: 0; font-weight: bold; margin: 8pt 0 5pt 0; }
                .doc-blank { margin: 0; line-height: 1.45; }
                .doc-closing { text-indent: 2em; margin: 8pt 0 0 0; }
                .doc-court { text-indent: 0; margin: 0 0 10pt 0; }
                .doc-body p { margin: 0 0 5pt 0; text-indent: 2em; text-align: justify; }
                .doc-body .doc-party, .doc-body .doc-h, .doc-body .doc-closing,
                .doc-body .doc-court, .doc-body .doc-sign, .doc-body .doc-serial,
                .doc-body .doc-to, .doc-body .doc-blank { text-indent: 0; }
                .doc-strong { font-weight: bold; }
                .doc-sign-block { page-break-inside: avoid; }
                .doc-pagebreak { page-break-before: always; height: 0; }
                .doc-seal-space { height: 1.2cm; }
                .doc-sign { text-align: right; text-indent: 0; margin: 0 0 5pt 0; }
                .doc-org { text-align: right; text-indent: 0; margin: 0 0 5pt 0; }
                .doc-date { text-align: right; text-indent: 0; }
                """;
    }

    // ==================== 配置读取 ====================

    @SuppressWarnings("unchecked")
    private Map<String, Object> templateNode(Map<String, Object> cfg, String key) {
        Object tpls = cfg.get("templates");
        if (!(tpls instanceof Map<?, ?> tm)) {
            return Map.of();
        }
        Object t = tm.get(key);
        return t instanceof Map<?, ?> tmap ? cast(tmap) : Map.of();
    }

    private Map<String, Object> load() {
        Path p = Paths.get(templatePath);
        try {
            if (!Files.exists(p)) {
                log.warn("[文书模板] 配置文件不存在 {}", p.toAbsolutePath());
                return Map.of();
            }
            long stamp = Files.getLastModifiedTime(p).toMillis();
            if (cache != null && stamp == cacheStamp) {
                return cache;
            }
            String json = Files.readString(p, StandardCharsets.UTF_8);
            JSONObject obj = JSON.parseObject(json);
            Map<String, Object> map = cast(obj);
            cache = map;
            cacheStamp = stamp;
            return map;
        } catch (IOException | RuntimeException e) {
            log.error("[文书模板] 读取配置失败 {}", templatePath, e);
            return cache == null ? Map.of() : cache;
        }
    }

    /** 简单占位替换 {@code {{key}}}。 */
    private static String fill(String tpl, Map<String, String> vars) {
        if (tpl == null || tpl.isEmpty()) {
            return "";
        }
        String out = tpl;
        for (Map.Entry<String, String> e : vars.entrySet()) {
            out = out.replace("{{" + e.getKey() + "}}", e.getValue() == null ? "" : e.getValue());
        }
        // 清掉模板里残留的未定义占位，避免 {{xxx}} 印到正式文书上
        return out.replaceAll("\\{\\{[a-zA-Z0-9_]+}}", "");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    private static int parseInt(String s, int def) {
        try {
            return s == null || s.isBlank() ? def : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** ISO 日期转中文：「2025-06-25」→「2025年6月25日」，「2025-06」→「2025年6月」；已是中文则原样返回。 */
    static String cnDate(String d) {
        if (d == null || d.isBlank()) {
            return "";
        }
        String s = d.trim().replace('/', '-').replace('.', '-');
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(\\d{4})-(\\d{1,2})(?:-(\\d{1,2}))?$").matcher(s);
        if (m.matches()) {
            String y = m.group(1);
            int mo = Integer.parseInt(m.group(2));
            if (m.group(3) == null) {
                return y + "年" + mo + "月";
            }
            return y + "年" + mo + "月" + Integer.parseInt(m.group(3)) + "日";
        }
        return d.trim();
    }

    /** 身份信息前补逗号、末尾补句号：业务员只填「男，回族，生于…」，渲染成「马有明，男，回族…。」 */    private static String joinInfo(String info) {
        if (info == null || info.isBlank()) {
            return "";
        }
        String s = info.trim();
        char c = s.charAt(0);
        if (c != '，' && c != ',' && c != '、' && c != '。' && c != '；' && c != ';') {
            s = "，" + s;
        }
        if (!s.endsWith("。") && !s.endsWith(".")) {
            s = s + "。";
        }
        return s;
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 供上层拼默认日期。 */
    public static String today() {
        LocalDate d = LocalDate.now();
        return d.getYear() + "年" + d.getMonthValue() + "月" + d.getDayOfMonth() + "日";
    }
}
