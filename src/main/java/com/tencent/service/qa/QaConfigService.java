package com.tencent.service.qa;

import com.tencent.db.QaConfigDbService;
import com.tencent.dto.QaConfigView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 分公司问答配置（自动回复开关 + 兜底话术 + 同群频控）。
 *
 * <p>未配置时返回默认值，其中 {@code autoReplyEnabled=false} 是灰度期的安全底线：
 * 代码合入后只要没人打开开关，行为与上线前完全一致。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
@RequiredArgsConstructor
public class QaConfigService {

    /** 兜底话术内置默认：连 yml 都没配时使用，不含任何占位符，保证一定渲染成功。 */
    public static final String DEFAULT_FALLBACK = "收到，我这边确认一下，稍后回复您。";

    private static final int DEFAULT_MIN_HOURS = 24;

    /**
     * 配置缓存时长。@ 触发要在每条外部消息上判一次开关，若每次查库会把会话存档线程拖垮，
     * 因此缓存 60 秒；保存配置时主动失效。
     */
    private static final long CACHE_TTL_MS = 60_000L;

    private final QaConfigDbService qaConfigDbService;

    private record Cached(QaConfigView view, long atMs) {
    }

    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    /** 兼容现有配置：分公司未配兜底话术时回落到这个 yml 全局模板。 */
    @Value("${wework.reply-timeout.group-notice-content:}")
    private String globalFallbackTemplate;

    public QaConfigView getOrDefault(String branchId, String corpid) {
        String key = nvl(branchId) + "|" + nvl(corpid);
        long now = System.currentTimeMillis();
        Cached cached = cache.get(key);
        if (cached != null && now - cached.atMs() < CACHE_TTL_MS) {
            return cached.view();
        }

        QaConfigView v = null;
        try {
            v = qaConfigDbService.find(branchId, corpid);
        } catch (Exception e) {
            log.warn("[问答库] 读取配置失败 branchId={} corpid={}，按未启用处理", branchId, corpid, e);
        }
        QaConfigView result;
        if (v != null) {
            if (v.getFallbackMinHours() == null || v.getFallbackMinHours() <= 0) {
                v.setFallbackMinHours(DEFAULT_MIN_HOURS);
            }
            if (v.getTriggerTimeout() == null) {
                v.setTriggerTimeout(Boolean.TRUE);
            }
            if (v.getTriggerMention() == null) {
                v.setTriggerMention(Boolean.FALSE);
            }
            result = v;
        } else {
            QaConfigView dft = new QaConfigView();
            dft.setBranchId(branchId);
            dft.setCorpid(corpid);
            dft.setAutoReplyEnabled(false);
            dft.setTriggerTimeout(true);
            dft.setTriggerMention(false);
            dft.setFallbackContent("");
            dft.setFallbackMinHours(DEFAULT_MIN_HOURS);
            result = dft;
        }
        cache.put(key, new Cached(result, now));
        return result;
    }

    /** 问答库总开关（超时与 @ 共用）。异常时一律返回 false（宁可不发，不可乱发）。 */
    public boolean enabledFor(String branchId, String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(getOrDefault(branchId, corpid).getAutoReplyEnabled());
        } catch (Exception e) {
            log.warn("[问答库] 判定开关异常，按关闭处理 corpid={}", corpid, e);
            return false;
        }
    }

    /** @ 触发是否对该分公司开启：要求总开关 + @ 触发开关同时为真。 */
    public boolean mentionEnabledFor(String branchId, String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return false;
        }
        try {
            QaConfigView v = getOrDefault(branchId, corpid);
            return Boolean.TRUE.equals(v.getAutoReplyEnabled())
                    && Boolean.TRUE.equals(v.getTriggerMention());
        } catch (Exception e) {
            return false;
        }
    }

    /** 超时触发是否对该分公司开启：要求总开关 + 超时触发开关同时为真。 */
    public boolean timeoutEnabledFor(String branchId, String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return false;
        }
        try {
            QaConfigView v = getOrDefault(branchId, corpid);
            return Boolean.TRUE.equals(v.getAutoReplyEnabled())
                    && Boolean.TRUE.equals(v.getTriggerTimeout());
        } catch (Exception e) {
            return false;
        }
    }

    /** 绕过缓存读一次最新配置（保存前取旧值用，避免缓存滞后把刚改的字段覆盖回去）。 */
    public QaConfigView getFresh(String branchId, String corpid) {
        cache.remove(nvl(branchId) + "|" + nvl(corpid));
        return getOrDefault(branchId, corpid);
    }

    public void save(QaConfigView v) {
        qaConfigDbService.upsert(v);
        cache.remove(nvl(v.getBranchId()) + "|" + nvl(v.getCorpid()));
    }

    public String globalFallbackTemplate() {
        return globalFallbackTemplate;
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
