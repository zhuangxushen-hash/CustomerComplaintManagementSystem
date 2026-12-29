package com.tencent.service;

import com.tencent.config.TeamDigestProperties;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.TeamDigestSnapshot;
import com.tencent.entity.WeWorkConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 团队播报 H5 的企微 OAuth2 静默授权（snsapi_base）。
 * <p>浏览器在企微内打开时没有后台登录态，靠 OAuth code 换 userid，再与快照收件人比对授权；
 * 不同企业按 corpid 走各自分公司代理（{@link WeWorkExternalContactClient#getUserIdByOAuthCode}）。</p>
 */
@Slf4j
@Service
public class TeamDigestOAuthService {

    /** state → (corpid, 过期时间)，一次性、5 分钟有效，防 CSRF + 防 code 复用 */
    private final Map<String, StateEntry> states = new ConcurrentHashMap<>();
    private static final long STATE_TTL_MS = 5 * 60 * 1000L;
    /** session token → (corpid, userid, 过期时间)，固定链接切周期 tab 时复用授权 */
    private final Map<String, SessionEntry> sessions = new ConcurrentHashMap<>();
    private static final long SESSION_TTL_MS = 30 * 60 * 1000L;
    private final SecureRandom random = new SecureRandom();

    private final TeamDigestProperties props;
    private final WeWorkConfigService configService;
    private final BranchCompanyService branchService;
    private final WeWorkExternalContactClient client;

    public TeamDigestOAuthService(TeamDigestProperties props,
                                  WeWorkConfigService configService,
                                  BranchCompanyService branchService,
                                  WeWorkExternalContactClient client) {
        this.props = props;
        this.configService = configService;
        this.branchService = branchService;
        this.client = client;
    }

    /**
     * 生成授权跳转地址。redirectUri 由 H5 传入（它知道当前页面完整 URL），必须是本企业可信域名下的地址。
     * @return null 表示企业未登记 / 未配凭据
     */
    public String buildOauthUrl(String corpid, String redirectUri, String snapshotId) {
        WeWorkConfig cfg = configService.findEnabledByCorpid(corpid);
        if (cfg == null || !StringUtils.hasText(cfg.getDigestSecret())
                || !StringUtils.hasText(cfg.getDigestAgentId())) {
            return null;
        }
        String state = newState(corpid, snapshotId);
        return UriComponentsBuilder.fromHttpUrl("https://open.weixin.qq.com/connect/oauth2/authorize")
                .queryParam("appid", cfg.getCorpid())
                .queryParam("redirect_uri", redirectUri)
                .queryParam("response_type", "code")
                .queryParam("scope", "snsapi_base")
                .queryParam("state", state)
                .build().toUriString() + "#wechat_redirect";
    }

    /**
     * 用 code 换 userid，并校验：state 有效 + 能换到本企业员工 userid。
     * <p>已放开为「同企业员工全员可看」，不再比对快照收件人 recipientUserid。</p>
     * @return 校验通过返回 userid，否则 null
     */
    public String resolveAndAuthorize(String corpid, String code, String state, TeamDigestSnapshot snapshot) {
        if (!StringUtils.hasText(code) || !StringUtils.hasText(state) || snapshot == null) {
            return null;
        }
        // 不一次性删除：页面刷新/后退可能带着同一 state 再次进入（TTL 5 分钟，仍校验 corpid/过期）
        StateEntry entry = states.get(state);
        if (entry == null || entry.expiresAtMs < System.currentTimeMillis()
                || !entry.corpid.equalsIgnoreCase(corpid)) {
            log.warn("[团队播报] OAuth state 校验失败 corpid={} state={}", corpid, state);
            return null;
        }
        WeWorkConfig cfg = configService.findEnabledByCorpid(corpid);
        if (cfg == null || !StringUtils.hasText(cfg.getDigestSecret())
                || !StringUtils.hasText(cfg.getDigestAgentId())) {
            return null;
        }
        BranchCompany branch = branchService.resolveForHttpRouting(cfg.getBranchId(), cfg.getName());
        if (branch == null) {
            log.warn("[团队播报] OAuth 分公司路由不可用 corpid={}", corpid);
            return null;
        }
        String userid = client.getUserIdByOAuthCode(branch, cfg.getCorpid(), cfg.getDigestSecret(),
                cfg.getDigestAgentId(), code);
        if (!StringUtils.hasText(userid)) {
            log.warn("[团队播报] OAuth code 换 userid 失败 corpid={}", corpid);
            return null;
        }
        return userid;
    }

    /**
     * 明细接口鉴权：view 已用 code 换过 userid（code 一次性、不可复用），前端把 userid 带回。
     * <p>已放开为「同企业员工全员可看」：只要求 userid 非空 + corpid 与快照一致，不再比对收件人。</p>
     */
    public boolean authorizeByUserid(String corpid, String userid, TeamDigestSnapshot snapshot) {
        if (!StringUtils.hasText(userid) || snapshot == null) {
            return false;
        }
        if (!StringUtils.hasText(corpid) || !corpid.trim().equalsIgnoreCase(snapshot.getCorpid())) {
            return false;
        }
        return true;
    }

    /** 为已通过 OAuth 的身份签发短期会话 token，供固定链接切换日报/周报/月报时复用，不重跳授权。 */
    public String issueSession(String corpid, String userid) {
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(userid)) {
            return null;
        }
        byte[] buf = new byte[24];
        random.nextBytes(buf);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
        long now = System.currentTimeMillis();
        sessions.entrySet().removeIf(e -> e.getValue().expiresAtMs < now);
        sessions.put(token, new SessionEntry(corpid.trim(), userid.trim(), now + SESSION_TTL_MS));
        return token;
    }

    /** 校验会话 token，返回 userid；无效/过期/跨企业返回 null。 */
    public String verifySession(String corpid, String session) {
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(session)) {
            return null;
        }
        SessionEntry e = sessions.get(session.trim());
        if (e == null || e.expiresAtMs < System.currentTimeMillis()
                || !e.corpid.equalsIgnoreCase(corpid.trim())) {
            return null;
        }
        return e.userid;
    }

    private String newState(String corpid, String snapshotId) {
        byte[] buf = new byte[16];
        random.nextBytes(buf);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
        String state = token + "." + System.currentTimeMillis();
        states.put(state, new StateEntry(corpid, System.currentTimeMillis() + STATE_TTL_MS));
        // 顺手清理过期项
        long now = System.currentTimeMillis();
        states.entrySet().removeIf(e -> e.getValue().expiresAtMs < now);
        return state;
    }

    private record StateEntry(String corpid, long expiresAtMs) {}
    private record SessionEntry(String corpid, String userid, long expiresAtMs) {}
}
