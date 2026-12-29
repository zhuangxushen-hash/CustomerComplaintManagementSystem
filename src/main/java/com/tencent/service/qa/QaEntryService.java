package com.tencent.service.qa;

import com.tencent.db.QaDbService;
import com.tencent.dto.QaEntryRequest;
import com.tencent.dto.QaEntryView;
import com.tencent.entity.WeWorkConfig;
import com.tencent.service.WeWorkConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 问答条目业务编排：校验、租户反查、写库、缓存失效。
 *
 * <p><b>租户 ID 一律由后端按 corpid 反查</b>，请求体里的 branchId 不被采信——
 * 这是防越权的第一道闸门。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
@RequiredArgsConstructor
public class QaEntryService {

    private final QaDbService qaDbService;
    private final QaEntryCache cache;
    private final WeWorkConfigService weWorkConfigService;

    public QaEntryView create(QaEntryRequest req) {
        QaEntryView v = toView(req, null);
        long id = qaDbService.insertEntry(v);
        v.setId(id);
        qaDbService.replaceKeywords(id, v.getBranchId(), v.getKeywords());
        cache.invalidateAll();
        log.info("[问答库] 新增条目 id={} scope={} branchId={} corpid={}",
                id, v.getScope(), v.getBranchId(), v.getCorpid());
        return qaDbService.findEntry(id);
    }

    public QaEntryView update(long id, QaEntryRequest req) {
        QaEntryView existing = qaDbService.findEntry(id);
        if (existing == null) {
            throw new IllegalArgumentException("条目不存在: " + id);
        }
        // branchId 不允许通过接口修改：租户归属以 corpid 反查为准
        QaEntryView v = toView(req, existing);
        v.setId(id);
        qaDbService.updateEntry(v);
        qaDbService.replaceKeywords(id, v.getBranchId(), v.getKeywords());
        cache.invalidateAll();
        log.info("[问答库] 修改条目 id={} scope={}", id, v.getScope());
        return qaDbService.findEntry(id);
    }

    public void delete(long id) {
        qaDbService.deleteEntry(id);
        cache.invalidateAll();
        log.info("[问答库] 删除条目 id={}", id);
    }

    public void toggle(long id, boolean enabled) {
        qaDbService.updateEnabled(id, enabled);
        cache.invalidateAll();
    }

    public QaEntryView find(long id) {
        return qaDbService.findEntry(id);
    }

    public List<QaEntryView> list(String branchId, String corpid, String scope, String keyword,
            int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 200);
        int safePage = Math.max(page, 1);
        return qaDbService.queryEntries(branchId, corpid, scope, keyword,
                (safePage - 1) * safeSize, safeSize);
    }

    public long count(String branchId, String corpid, String scope, String keyword) {
        return qaDbService.countEntries(branchId, corpid, scope, keyword);
    }

    // ------------------------------------------------------------------

    /**
     * 把请求转成待写库的视图，并完成作用域归一化与租户反查。
     *
     * @param existing 编辑时的原记录；新增传 null
     */
    private QaEntryView toView(QaEntryRequest req, QaEntryView existing) {
        if (req == null || !StringUtils.hasText(req.getQuestion())) {
            throw new IllegalArgumentException("标准问法不能为空");
        }
        if (!StringUtils.hasText(req.getAnswer())) {
            throw new IllegalArgumentException("答案不能为空");
        }

        QaScope scope = QaScope.from(req.getScope(), QaScope.CORPID);
        String branchId;
        String corpid;

        if (scope == QaScope.GLOBAL) {
            branchId = "";
            corpid = "";
        } else {
            String contextCorpid = req.getCorpid();
            if (!StringUtils.hasText(contextCorpid) && existing != null) {
                // 编辑租户级条目时前端可能不回传 corpid，回退用原记录
                contextCorpid = existing.getCorpid();
            }
            if (!StringUtils.hasText(contextCorpid)) {
                throw new IllegalArgumentException("分公司 corpid 不能为空");
            }
            WeWorkConfig cfg = weWorkConfigService.findByCorpid(contextCorpid.trim());
            if (cfg == null) {
                throw new IllegalArgumentException("分公司不存在: " + contextCorpid);
            }
            branchId = cfg.getBranchId() == null ? "" : cfg.getBranchId();
            corpid = scope == QaScope.CORPID ? cfg.getCorpid() : "";
        }

        QaEntryView v = new QaEntryView();
        v.setBranchId(branchId);
        v.setCorpid(corpid);
        v.setScope(scope.name());
        v.setCategory(req.getCategory() == null ? "" : req.getCategory().trim());
        v.setQuestion(req.getQuestion().trim());
        v.setAnswer(req.getAnswer());
        v.setPriority(req.getPriority() == null ? 100 : req.getPriority());
        v.setEnabled(req.getEnabled() == null ? Boolean.TRUE : req.getEnabled());

        List<QaEntryView.Keyword> keywords = new ArrayList<>();
        if (req.getKeywords() != null) {
            for (QaEntryRequest.Keyword k : req.getKeywords()) {
                if (k == null || !StringUtils.hasText(k.getKeyword())) {
                    continue;
                }
                QaEntryView.Keyword kv = new QaEntryView.Keyword();
                kv.setKeyword(k.getKeyword().trim());
                kv.setMatchType(StringUtils.hasText(k.getMatchType()) ? k.getMatchType().trim() : "CONTAINS");
                kv.setExcludeKeywords(k.getExcludeKeywords() == null ? "" : k.getExcludeKeywords().trim());
                keywords.add(kv);
            }
        }
        if (keywords.isEmpty()) {
            throw new IllegalArgumentException("至少配置一个关键词");
        }
        v.setKeywords(keywords);
        return v;
    }
}
