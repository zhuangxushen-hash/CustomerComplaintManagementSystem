package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * 告警消息「点击进入客户群」H5 中转页配置。
 *
 * <p>H5 页统一部署在主服务器（nginx /qw/ → 8866），但每个企业要用自己企业微信后台登记的
 * 「可信域名」才能调起 JSSDK。这里按 corpid 配置每家企业对外的 jump 域名（仅域名，不含协议）；
 * 告警正文据此拼出 {@code https://{host}/qw/group-jump.html?corp={corpid}&room={roomid}}。</p>
 *
 * <p>未配置映射的企业不加跳转链接（降级为纯文本告警），避免给出打不开的链接。</p>
 */
@Data
@ConfigurationProperties(prefix = "wework.group-jump")
public class GroupJumpProperties {

    /** 总开关；false 时所有告警正文不加跳转链接。 */
    private boolean enabled = true;

    /** H5 页在 nginx 中的路径（以 / 开头），默认 /qw/group-jump.html。 */
    private String pagePath = "/qw/group-jump.html";

    /** corpid → 可信域名（host，不含 https:// 与路径）。 */
    private Map<String, String> hosts = new HashMap<>();

    /** 取某企业的 jump 域名；未配置返回 null。 */
    public String hostFor(String corpid) {
        if (corpid == null || corpid.isBlank() || hosts.isEmpty()) {
            return null;
        }
        String host = hosts.get(corpid.trim());
        return host == null || host.isBlank() ? null : host.trim();
    }
}
