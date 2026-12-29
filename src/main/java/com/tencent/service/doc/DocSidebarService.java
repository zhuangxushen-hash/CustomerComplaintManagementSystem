package com.tencent.service.doc;

import com.tencent.entity.BranchCompany;
import com.tencent.entity.WeWorkConfig;
import com.tencent.service.BranchApiRouting;
import com.tencent.service.BranchCompanyService;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.WeWorkExternalContactClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * 文书助手侧边栏：JS-SDK 双签名 + OAuth2 code 换 userid。
 *
 * <p><b>多企微路由</b>：每个 corpid 归属不同分公司主体（branchId），而各分公司用不同的正向代理
 * 访问 {@code qyapi.weixin.qq.com}。所有企微 API 调用都必须按 corpid → branchId → 分公司代理 走，
 * 不能有"默认企业"兜底，否则会签错企业或用错代理。corpid 由侧边栏 URL 参数显式传入。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocSidebarService {

    private final WeWorkConfigService weWorkConfigService;
    private final BranchCompanyService branchCompanyService;
    private final WeWorkExternalContactClient externalContactClient;
    private final com.tencent.config.WeWorkHttpProperties httpProperties;

    public record AgentSign(String corpid, String agentid, long timestamp, String nonceStr, String signature) {}
    public record CorpSign(String corpid, long timestamp, String nonceStr, String signature) {}

    /** 解析结果：配置 + 分公司路由，供调用方复用。 */
    private record Resolved(WeWorkConfig cfg, BranchCompany branch) {}

    /**
     * 按 corpid 解析配置与分公司路由。
     *
     * @return 配置不存在 / secret 缺失 / 分公司不存在或禁用 时返回 null（禁止回退直连）
     */
    private Resolved resolve(String corpid) {
        if (!StringUtils.hasText(corpid)) {
            log.warn("[文书侧边栏] corpid 为空，拒绝处理（多企微下不允许默认企业兜底）");
            return null;
        }
        WeWorkConfig cfg = weWorkConfigService.findEnabledByCorpid(corpid.trim());
        if (cfg == null) {
            log.warn("[文书侧边栏] corpid 未在配置中登记 corpid={}", corpid);
            return null;
        }
        if (!StringUtils.hasText(cfg.getGroupInfoSecret()) || !StringUtils.hasText(cfg.getAgentId())) {
            log.warn("[文书侧边栏] 企业未配置 groupInfoSecret/agentId corpid={} agentId={}",
                    corpid, cfg.getAgentId());
            return null;
        }
        BranchCompany branch = branchCompanyService.resolveForHttpRouting(cfg.getBranchId(), cfg.getName());
        if (branch == null) {
            log.warn("[文书侧边栏] 分公司路由不可用（主体不存在或已禁用）corpid={} branchId={}",
                    corpid, cfg.getBranchId());
            return null;
        }
        return new Resolved(cfg, branch);
    }

    /** wx.agentConfig 签名（应用身份 agent_config ticket）。 */
    public AgentSign agentSign(String corpid, String url) {
        Resolved r = resolve(corpid);
        if (r == null || !StringUtils.hasText(url)) {
            return null;
        }
        String ticket = externalContactClient.getAppJsapiTicket(
                r.branch(), r.cfg().getCorpid(), r.cfg().getGroupInfoSecret(), r.cfg().getAgentId());
        if (!StringUtils.hasText(ticket)) {
            log.warn("[文书侧边栏] agent_config ticket 获取失败 corpid={} branchId={}", corpid, r.cfg().getBranchId());
            return null;
        }
        long ts = System.currentTimeMillis() / 1000L;
        String nonce = UUID.randomUUID().toString().replace("-", "");
        return new AgentSign(r.cfg().getCorpid(), r.cfg().getAgentId().trim(), ts, nonce,
                sha1(signRaw(ticket, nonce, ts, url)));
    }

    /** wx.config 签名（企业身份 corp ticket）。 */
    public CorpSign corpSign(String corpid, String url) {
        Resolved r = resolve(corpid);
        if (r == null || !StringUtils.hasText(url)) {
            return null;
        }
        String ticket = externalContactClient.getCorpJsapiTicket(
                r.branch(), r.cfg().getCorpid(), r.cfg().getGroupInfoSecret(), r.cfg().getAgentId());
        if (!StringUtils.hasText(ticket)) {
            log.warn("[文书侧边栏] corp ticket 获取失败 corpid={} branchId={}", corpid, r.cfg().getBranchId());
            return null;
        }
        long ts = System.currentTimeMillis() / 1000L;
        String nonce = UUID.randomUUID().toString().replace("-", "");
        return new CorpSign(r.cfg().getCorpid(), ts, nonce, sha1(signRaw(ticket, nonce, ts, url)));
    }

    /** OAuth2 code 换 userid。 */
    public String resolveUserid(String corpid, String code) {
        if (!StringUtils.hasText(code)) {
            return null;
        }
        Resolved r = resolve(corpid);
        if (r == null) {
            return null;
        }
        String userid = externalContactClient.getUserIdByOAuthCode(
                r.branch(), r.cfg().getCorpid(), r.cfg().getGroupInfoSecret(), r.cfg().getAgentId(), code);
        if (userid == null) {
            log.warn("[文书侧边栏] getuserinfo 未拿到 userid corpid={} branchId={}", corpid, r.cfg().getBranchId());
        }
        return userid;
    }

    /** 拼 OAuth2 静默授权跳转地址。 */
    public String oauthUrl(String corpid, String redirectUri, String state) {
        Resolved r = resolve(corpid);
        if (r == null || !StringUtils.hasText(redirectUri)) {
            return null;
        }
        return UriComponentsBuilder.fromHttpUrl("https://open.weixin.qq.com/connect/oauth2/authorize")
                .queryParam("appid", r.cfg().getCorpid())
                .queryParam("redirect_uri", redirectUri)
                .queryParam("response_type", "code")
                .queryParam("scope", "snsapi_base")
                .queryParam("state", StringUtils.hasText(state) ? state : "doc")
                .build()
                .toUriString() + "#wechat_redirect";
    }

    /** 诊断信息：当前 corpid 走哪个 API 地址、哪个代理。用于多企微分公司的线上排查。 */
    public String describeRouting(String corpid) {
        Resolved r = resolve(corpid);
        if (r == null) {
            return "corpid=" + corpid + " 未解析成功";
        }
        return "corpid=" + r.cfg().getCorpid()
                + " name=" + r.cfg().getName()
                + " branchId=" + r.cfg().getBranchId()
                + " apiBase=" + BranchApiRouting.resolveApiBase(r.branch(), httpProperties)
                + " proxy=" + BranchApiRouting.describeForwardProxy(r.branch(), httpProperties);
    }

    public static String signRaw(String ticket, String nonceStr, long timestamp, String url) {
        return "jsapi_ticket=" + ticket + "&noncestr=" + nonceStr + "&timestamp=" + timestamp + "&url=" + url;
    }

    private static String sha1(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 算法不可用", e);
        }
    }
}
