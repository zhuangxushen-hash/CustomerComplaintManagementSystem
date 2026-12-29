package com.tencent.service.qa;

import com.tencent.db.QaDbService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 规则内存缓存，按「租户 + 分公司」缓存已排序的规则集。
 *
 * <p>缓存 key 必须带 branchId：租户级（BRANCH）条目会影响该租户下所有分公司的匹配结果，
 * 只按 corpid 缓存会漏掉这类条目。</p>
 *
 * <p>失效策略：条目增删改时主动 {@link #invalidateAll()}（条目量小，全清最简单可靠），
 * 另有 TTL 兜底应对多实例或直连改库。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
@RequiredArgsConstructor
public class QaEntryCache {

    private final QaDbService qaDbService;

    @Value("${wework.qa.rule-cache-ttl-seconds:600}")
    private long ttlSeconds;

    private record Key(String branchId, String corpid) {
    }

    private record Cached(List<CompiledRule> rules, long loadedAtMs) {
    }

    private final ConcurrentHashMap<Key, Cached> cache = new ConcurrentHashMap<>();

    public List<CompiledRule> get(String branchId, String corpid) {
        Key key = new Key(nvl(branchId), nvl(corpid));
        long now = System.currentTimeMillis();
        long ttlMs = Math.max(1, ttlSeconds) * 1000L;

        Cached cached = cache.get(key);
        if (cached != null && now - cached.loadedAtMs() < ttlMs) {
            return cached.rules();
        }

        List<CompiledRule> sorted;
        try {
            sorted = QaKeywordMatcher.sort(qaDbService.loadRules(branchId, corpid));
        } catch (Exception e) {
            // 数据库抖动时宁可返回空规则集走兜底，也不让异常冒到 SLA 线程
            log.warn("[问答库] 加载规则失败 branchId={} corpid={}，本轮降级兜底", branchId, corpid, e);
            sorted = List.of();
        }
        cache.put(key, new Cached(sorted, now));
        return sorted;
    }

    /** 条目或关键词变更后调用：规则集整体重建，条目量小，不做精细失效。 */
    public void invalidateAll() {
        cache.clear();
        log.info("[问答库] 规则缓存已清空");
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }
}
