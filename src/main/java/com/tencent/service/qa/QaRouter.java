package com.tencent.service.qa;

import com.tencent.dto.QaConfigView;
import com.tencent.entity.WeWorkConfig;
import com.tencent.service.WeWorkConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 问答路由总入口：L1 关键词命中即返回，否则落到 L3 兜底。
 *
 * <p>两层兜底语义：
 * <ul>
 *   <li>关键词没命中 → 用兜底话术</li>
 *   <li>关键词命中了，但答案里的 {@code {salesPhone}} 等占位符没有可用值
 *       → 视为该条不可用，同样落兜底，绝不发出「电话：」这种半句话</li>
 * </ul></p>
 *
 * <p><b>销售信息取值（2026-11-28 起按团队）：</b>先用「群所属团队」的档案，团队没配或该字段留空时
 * 回落该分公司的默认档案。因此同一分公司下不同团队的群，回复里带的是各自团队的联系人。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
@RequiredArgsConstructor
public class QaRouter {

    /** 联系方式占位符；出现即要求对应字段非空。 */
    private static final Pattern SALES_PLACEHOLDER =
            Pattern.compile("\\{(salesName|salesPhone|salesWechat|salesNote|servicePhone)\\}");

    private final QaEntryCache cache;
    private final WeWorkConfigService weWorkConfigService;
    private final QaConfigService qaConfigService;
    private final QaTeamProfileService teamProfileService;

    /**
     * 渲染用的销售信息快照：团队档案优先，空字段已回落分公司默认。
     *
     * @param teamPath 命中的团队路径；null 表示本次用的是分公司默认档案
     */
    private record SalesProfile(String name, String phone, String wechat, String note,
                                String servicePhone, String teamPath) {}

    /** 按「租户 + 分公司 + 问题」路由，不带群信息（等价于用分公司默认档案）。 */
    public QaAnswer route(String branchId, String corpid, String question, String groupName) {
        return route(branchId, corpid, question, groupName, null, null);
    }

    /** 按群路由：由 roomId 解析团队档案。 */
    public QaAnswer route(String branchId, String corpid, String question, String groupName, String roomId) {
        return route(branchId, corpid, question, groupName, roomId, null);
    }

    /**
     * 完整入口。
     *
     * @param roomId        客户群 id：填了就按群解析团队（与生产链路一致）
     * @param deptIdOverride 指定团队部门 id（在线测试「按团队测」用，仅在 roomId 为空时生效）
     */
    public QaAnswer route(String branchId, String corpid, String question, String groupName,
            String roomId, String deptIdOverride) {
        long start = System.currentTimeMillis();
        WeWorkConfig cfg = weWorkConfigService.findByCorpid(corpid);
        // 懒解析：答案里没有 sales 占位符时，一条 SQL 都不会多跑
        Supplier<SalesProfile> sales = lazySales(corpid, roomId, deptIdOverride, cfg);

        List<CompiledRule> rules = cache.get(branchId, corpid);
        CompiledRule hit = QaKeywordMatcher.match(QaText.prepare(question), rules);
        if (hit != null) {
            String rendered = render(hit.answer(), sales, groupName);
            if (rendered != null) {
                return QaAnswer.l1(rendered, hit, elapsed(start));
            }
            SalesProfile sp = sales.get();
            log.info("[问答库] 命中条目 {} 但占位符缺失，降级兜底 corpid={} team={}",
                    hit.entryId(), corpid, sp.teamPath());
            return fallback(branchId, corpid, sales, groupName,
                    QaAnswer.REASON_PLACEHOLDER_MISSING, start);
        }
        return fallback(branchId, corpid, sales, groupName, QaAnswer.REASON_NO_KEYWORD_HIT, start);
    }

    /** 供触发链路直接取兜底话术（如线程池拒绝、路由异常时）。 */
    public QaAnswer fallback(String branchId, String corpid, String groupName, String reason) {
        return fallback(branchId, corpid, groupName, null, reason);
    }

    /** 兜底话术（带群信息，按团队取值）。 */
    public QaAnswer fallback(String branchId, String corpid, String groupName, String roomId, String reason) {
        WeWorkConfig cfg = weWorkConfigService.findByCorpid(corpid);
        return fallback(branchId, corpid, lazySales(corpid, roomId, null, cfg), groupName, reason,
                System.currentTimeMillis());
    }

    /**
     * 只渲染兜底话术正文（不写日志、不发消息），供历史补发复用。
     *
     * <p>与正常触发走同一个 {@link #resolveFallbackContent}，保证补发内容与实时回复完全一致：
     * 分公司兜底话术 → 全局模板 → 内置默认，占位符按群所属团队渲染。</p>
     */
    public String renderFallback(String branchId, String corpid, String roomId, String groupName) {
        WeWorkConfig cfg = weWorkConfigService.findByCorpid(corpid);
        return resolveFallbackContent(branchId, corpid, lazySales(corpid, roomId, null, cfg), groupName);
    }

    private QaAnswer fallback(String branchId, String corpid, Supplier<SalesProfile> sales, String groupName,
            String reason, long start) {
        return QaAnswer.l3(resolveFallbackContent(branchId, corpid, sales, groupName), reason, elapsed(start));
    }

    /**
     * 兜底话术三级取值：分公司配置 → yml 全局模板 → 内置默认。
     *
     * <p>前一环节渲染失败（含未配联系方式）自动回落到下一级，保证永远有可发的内容。</p>
     */
    private String resolveFallbackContent(String branchId, String corpid, Supplier<SalesProfile> sales,
            String groupName) {
        QaConfigView conf = qaConfigService.getOrDefault(branchId, corpid);

        String tenantTemplate = conf.getFallbackContent();
        if (StringUtils.hasText(tenantTemplate)) {
            String rendered = render(tenantTemplate, sales, groupName);
            if (rendered != null) {
                return rendered;
            }
            log.info("[问答库] 分公司兜底话术占位符缺失，回落全局模板 corpid={} team={}",
                    corpid, sales.get().teamPath());
        }

        String globalTemplate = qaConfigService.globalFallbackTemplate();
        if (StringUtils.hasText(globalTemplate)) {
            String rendered = render(globalTemplate.replace("{minutes}", ""), sales, groupName);
            if (rendered != null) {
                return rendered;
            }
        }
        return QaConfigService.DEFAULT_FALLBACK;
    }

    /** 懒解析包装：同一个模板里多次取用只解析一次；没有占位符时根本不会触发。 */
    private Supplier<SalesProfile> lazySales(String corpid, String roomId, String deptIdOverride,
            WeWorkConfig cfg) {
        SalesProfile base = baseSales(cfg);
        return new Supplier<>() {
            private SalesProfile resolved;

            @Override
            public SalesProfile get() {
                if (resolved == null) {
                    resolved = resolveSales(corpid, roomId, deptIdOverride, base);
                }
                return resolved;
            }
        };
    }

    private static SalesProfile baseSales(WeWorkConfig cfg) {
        return new SalesProfile(
                cfg == null ? null : cfg.getSalesName(),
                cfg == null ? null : cfg.getSalesPhone(),
                cfg == null ? null : cfg.getSalesWechat(),
                cfg == null ? null : cfg.getSalesNote(),
                cfg == null ? null : cfg.getServicePhone(),
                null);
    }

    /**
     * 解析本次渲染用的销售信息：团队档案 → 分公司默认档案（字段级回落）。
     *
     * <p>团队档案里留空的字段用分公司同名字段补，避免「只配了姓名电话」就把整条回复降级掉；
     * 团队完全没配时整份用分公司档案，行为与改造前一致。</p>
     */
    private SalesProfile resolveSales(String corpid, String roomId, String deptIdOverride, SalesProfile base) {
        QaTeamProfileService.ResolvedTeam team = null;
        try {
            // 群优先：填了 roomId 就走生产同一条解析链路，deptId 只在没有群时用于单测团队档案
            if (StringUtils.hasText(roomId)) {
                team = teamProfileService.resolveForRoom(corpid, roomId);
            } else if (StringUtils.hasText(deptIdOverride)) {
                team = teamProfileService.resolveByDept(corpid, deptIdOverride);
            }
        } catch (Exception e) {
            log.warn("[问答库] 团队档案解析失败，按分公司默认档案取值 corpid={} roomId={}：{}",
                    corpid, roomId, e.getMessage());
        }
        if (team == null) {
            return base;
        }
        return new SalesProfile(
                pick(team.salesName(), base.name()),
                pick(team.salesPhone(), base.phone()),
                pick(team.salesWechat(), base.wechat()),
                pick(team.salesNote(), base.note()),
                pick(team.servicePhone(), base.servicePhone()),
                team.deptPath());
    }

    /**
     * 渲染占位符。
     *
     * @return 渲染结果；模板里出现 {@code sales*} 占位符但对应字段为空时返回 {@code null}，
     *         由调用方决定降级到哪一级
     */
    String render(String template, Supplier<SalesProfile> sales, String groupName) {
        if (!StringUtils.hasText(template)) {
            return null;
        }
        Matcher m = SALES_PLACEHOLDER.matcher(template);
        if (!m.find()) {
            // 没有销售信息占位符：不解析团队，直接替换群名
            String plain = template.replace("{groupName}", groupName == null ? "" : groupName).trim();
            return plain.isEmpty() ? null : plain;
        }
        SalesProfile sp = sales.get();
        m.reset();
        while (m.find()) {
            if (!StringUtils.hasText(salesValue(sp, m.group(1)))) {
                return null;
            }
        }
        String s = template
                .replace("{groupName}", groupName == null ? "" : groupName)
                .replace("{salesName}", nvl(salesValue(sp, "salesName")))
                .replace("{salesPhone}", nvl(salesValue(sp, "salesPhone")))
                .replace("{salesWechat}", nvl(salesValue(sp, "salesWechat")))
                .replace("{salesNote}", nvl(salesValue(sp, "salesNote")))
                .replace("{servicePhone}", nvl(salesValue(sp, "servicePhone")))
                .trim();
        return s.isEmpty() ? null : s;
    }

    private static String salesValue(SalesProfile sales, String placeholder) {
        if (sales == null) {
            return null;
        }
        return switch (placeholder) {
            case "salesName" -> sales.name();
            case "salesPhone" -> sales.phone();
            case "salesWechat" -> sales.wechat();
            case "salesNote" -> sales.note();
            case "servicePhone" -> sales.servicePhone();
            default -> null;
        };
    }

    private static String pick(String preferred, String fallback) {
        return StringUtils.hasText(preferred) ? preferred : fallback;
    }

    private static long elapsed(long start) {
        return System.currentTimeMillis() - start;
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
