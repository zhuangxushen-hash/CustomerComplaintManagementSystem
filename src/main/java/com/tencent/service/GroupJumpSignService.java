package com.tencent.service;

import com.tencent.entity.BranchCompany;
import com.tencent.entity.WeWorkConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * 告警「点击进群」H5 页的 JS-SDK 应用身份签名。
 *
 * <p>签名只用应用自己 Secret 换的 access_token 与 agent_config ticket（复用现有
 * {@link WeWorkExternalContactClient}，不新增密钥、不落盘任何凭据）。仅对
 * {@link WeWorkConfigService} 中已登记的 corpid 签名，避免接口被当作任意企业的签名机。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GroupJumpSignService {

    private final WeWorkConfigService weWorkConfigService;
    private final BranchCompanyService branchCompanyService;
    private final WeWorkExternalContactClient externalContactClient;

    /** 签名结果：直接对应 wx.agentConfig 所需字段。 */
    public record SignatureResult(String corpid, String agentid, long timestamp, String nonceStr, String signature) {}

    /**
     * 为指定企业与页面 URL 生成应用身份签名。
     *
     * @return 签名结果；corpid 未登记 / 配置不全 / ticket 获取失败时返回 null
     */
    public SignatureResult sign(String corpid, String url) {
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(url)) {
            return null;
        }
        String cid = corpid.trim();
        WeWorkConfig cfg = weWorkConfigService.getAllConfigs().stream()
                .filter(c -> cid.equals(c.getCorpid()))
                .findFirst()
                .orElse(null);
        if (cfg == null) {
            log.warn("[跳群签名] corpid 未在配置中登记，拒绝签名 corpid={}", cid);
            return null;
        }
        String secret = cfg.getGroupInfoSecret();
        String agentId = cfg.getAgentId();
        if (!StringUtils.hasText(secret) || !StringUtils.hasText(agentId)) {
            log.warn("[跳群签名] 企业未配置 groupInfoSecret/agentId corpid={}", cid);
            return null;
        }
        BranchCompany branch = branchCompanyService.resolveForHttpRouting(cfg.getBranchId(), cfg.getName());
        if (branch == null) {
            log.warn("[跳群签名] 分公司路由不可用 corpid={} branchId={}", cid, cfg.getBranchId());
            return null;
        }
        String ticket = externalContactClient.getAppJsapiTicket(branch, cid, secret, agentId);
        if (!StringUtils.hasText(ticket)) {
            log.warn("[跳群签名] jsapi_ticket 获取失败 corpid={}", cid);
            return null;
        }
        long timestamp = System.currentTimeMillis() / 1000L;
        String nonceStr = java.util.UUID.randomUUID().toString().replace("-", "");
        String raw = "jsapi_ticket=" + ticket + "&noncestr=" + nonceStr + "&timestamp=" + timestamp + "&url=" + url;
        String signature = sha1(raw);
        return new SignatureResult(cid, agentId.trim(), timestamp, nonceStr, signature);
    }

    private static String sha1(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 算法不可用", e);
        }
    }
}
