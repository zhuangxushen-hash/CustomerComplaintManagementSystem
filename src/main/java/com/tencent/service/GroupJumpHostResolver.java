package com.tencent.service;

import com.tencent.config.GroupJumpProperties;
import com.tencent.entity.WeWorkConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 告警「点击进群」与日报榜单 H5 页的可信域名解析。
 *
 * <p>优先级：{@code wework-configs.json} 中该企业的 {@link WeWorkConfig#getGroupJumpHost()} ＞
 * {@code application.yml} 的 {@code wework.group-jump.hosts}。租户字段随 {@code WeWorkConfigsChangedEvent}
 * 热加载，新增企业可在后台直接配置，无需再改 yml 并重启 8866；未配租户字段时老企业继续走 yml 映射，
 * 行为完全兼容。</p>
 */
@Component
@RequiredArgsConstructor
public class GroupJumpHostResolver {

    private final WeWorkConfigService configService;
    private final GroupJumpProperties groupJumpProperties;

    /**
     * 解析某企业的跳群可信域名（仅 host，不含协议与路径）。
     *
     * @return 未配置返回 {@code null}，调用方据此降级为纯文本告警
     */
    public String resolveHost(String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return null;
        }
        String key = corpid.trim();
        WeWorkConfig cfg = configService.findEnabledByCorpid(key);
        String host = cfg == null ? null : normalizeHost(cfg.getGroupJumpHost());
        if (host != null) {
            return host;
        }
        return groupJumpProperties == null ? null : groupJumpProperties.hostFor(key);
    }

    /** 规整输入：剥 {@code https://} / {@code http://} 前缀与路径，空白视为未配置。 */
    public static String normalizeHost(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        String lower = s.toLowerCase();
        if (lower.startsWith("https://")) {
            s = s.substring(8);
        } else if (lower.startsWith("http://")) {
            s = s.substring(7);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        s = s.trim();
        return s.isEmpty() ? null : s;
    }
}
