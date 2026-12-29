package com.tencent.controller;

import com.tencent.dto.QaConfigView;
import com.tencent.dto.QaEntryRequest;
import com.tencent.dto.QaEntryView;
import com.tencent.dto.QaTeamProfile;
import com.tencent.dto.QaTestRequest;
import com.tencent.dto.QaTestResponse;
import com.tencent.entity.SysUser;
import com.tencent.exception.AuthException;
import com.tencent.security.SecurityContext;
import com.tencent.service.UserService;
import com.tencent.service.WeWorkConfigService;
import com.tencent.service.qa.QaAnswer;
import com.tencent.service.qa.QaL2ShadowService;
import com.tencent.service.qa.AfterSaleGuardService;
import com.tencent.service.qa.QaConfigService;
import com.tencent.service.qa.QaEntryService;
import com.tencent.service.qa.QaRouteLogService;
import com.tencent.service.qa.QaBackfillService;
import com.tencent.service.qa.QaRouter;
import com.tencent.service.qa.QaTeamProfileService;
import com.tencent.service.qa.QaText;
import com.tencent.db.QaRouteLogDbService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 问答库后台接口。
 *
 * <p><b>第一期仅超级管理员可用</b>：知识库内容配错会直接影响客户群发言，先由超管试跑。
 * 将来放给运营时，只需放宽 {@link #requireSuperAdmin()}，并补上 {@code BranchScope} 过滤。</p>
 *
 * <p>装配用 {@code @ConditionalOnProperty} 而非 {@code @ConditionalOnBean}——
 * Controller 上标 ConditionalOnBean 会因为 Bean 初始化顺序被跳过，导致接口静默 404。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/qa")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.finance.archive-db", name = "enabled", havingValue = "true")
public class QaController {

    private final QaEntryService qaEntryService;
    private final QaConfigService qaConfigService;
    private final QaRouter qaRouter;
    private final QaRouteLogDbService qaRouteLogDbService;
    private final WeWorkConfigService weWorkConfigService;
    private final QaTeamProfileService qaTeamProfileService;
    private final QaBackfillService qaBackfillService;
    private final AfterSaleGuardService afterSaleGuardService;
    private final com.tencent.db.QaL2DbService qaL2DbService;
    private final QaL2ShadowService qaL2ShadowService;

    // ------------------------------------------------------------------
    // 条目
    // ------------------------------------------------------------------

    @GetMapping("/entries")
    public Map<String, Object> listEntries(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        requireSuperAdmin();
        try {
            // 传了 corpid 时以反查出的租户为准，忽略前端 branchId
            String effectiveBranch = branchId;
            if (StringUtils.hasText(corpid)) {
                String resolved = weWorkConfigService.findBranchIdByCorpid(corpid.trim());
                if (resolved != null) {
                    effectiveBranch = resolved;
                }
            }
            List<QaEntryView> list = qaEntryService.list(effectiveBranch, corpid, scope, keyword, page, size);
            long total = qaEntryService.count(effectiveBranch, corpid, scope, keyword);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", list);
            data.put("total", total);
            data.put("page", page);
            data.put("size", size);
            return ok(data);
        } catch (Exception e) {
            return error("查询失败: " + msg(e));
        }
    }

    @PostMapping("/entries")
    public Map<String, Object> createEntry(@RequestBody QaEntryRequest req) {
        requireSuperAdmin();
        try {
            return ok(qaEntryService.create(req));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Exception e) {
            log.error("[问答库] 新增条目失败", e);
            return error("新增失败: " + msg(e));
        }
    }

    @PutMapping("/entries/{id}")
    public Map<String, Object> updateEntry(@PathVariable long id, @RequestBody QaEntryRequest req) {
        requireSuperAdmin();
        try {
            return ok(qaEntryService.update(id, req));
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Exception e) {
            log.error("[问答库] 修改条目失败 id={}", id, e);
            return error("修改失败: " + msg(e));
        }
    }

    @DeleteMapping("/entries/{id}")
    public Map<String, Object> deleteEntry(@PathVariable long id) {
        requireSuperAdmin();
        try {
            qaEntryService.delete(id);
            return ok(null);
        } catch (Exception e) {
            return error("删除失败: " + msg(e));
        }
    }

    @PostMapping("/entries/{id}/toggle")
    public Map<String, Object> toggleEntry(@PathVariable long id, @RequestParam boolean enabled) {
        requireSuperAdmin();
        try {
            qaEntryService.toggle(id, enabled);
            return ok(null);
        } catch (Exception e) {
            return error("操作失败: " + msg(e));
        }
    }

    /**
     * 在线测试：走完整路由但不写日志、不进发件箱，用于配置后即时验证。
     */
    @PostMapping("/entries/test")
    public Map<String, Object> testRoute(@RequestBody QaTestRequest req) {
        requireSuperAdmin();
        if (req == null || !StringUtils.hasText(req.getCorpid())) {
            return error("请先选择分公司");
        }
        if (!StringUtils.hasText(req.getQuestion())) {
            return error("请输入要测试的客户提问");
        }
        try {
            String corpid = req.getCorpid().trim();
            String branchId = weWorkConfigService.findBranchIdByCorpid(corpid);
            if (branchId == null) {
                return error("分公司不存在: " + corpid);
            }
            String groupName = StringUtils.hasText(req.getGroupName()) ? req.getGroupName().trim() : "测试群";
            String roomId = StringUtils.hasText(req.getRoomId()) ? req.getRoomId().trim() : null;
            String deptId = StringUtils.hasText(req.getDeptId()) ? req.getDeptId().trim() : null;
            if (deptId != null && roomId == null && qaTeamProfileService.deptPath(corpid, deptId) == null) {
                return error("部门不在通讯录副本中（deptId=" + deptId + "），请先同步通讯录");
            }

            QaAnswer answer = qaRouter.route(branchId, corpid, req.getQuestion(), groupName, roomId, deptId);

            // 回显「这个群被认成哪个团队」+「实际取的是谁的档案」，方便运营核对。
            // 群优先：填了群就按真实链路解析，未填群时用指定的团队部门。
            QaTeamProfileService.RoomTeamInfo roomTeam = roomId == null
                    ? null : qaTeamProfileService.describeRoom(corpid, roomId);
            QaTeamProfileService.ResolvedTeam team = roomId != null
                    ? qaTeamProfileService.resolveForRoom(corpid, roomId)
                    : (deptId == null ? null : qaTeamProfileService.resolveByDept(corpid, deptId));

            QaTestResponse resp = new QaTestResponse();
            resp.setLayer(answer.layer());
            resp.setEntryId(answer.entryId());
            resp.setEntryScope(answer.entryScope());
            resp.setMatchedKeyword(answer.matchedKeyword());
            resp.setAnswer(answer.content());
            resp.setDegradedReason(answer.degradedReason());
            resp.setLatencyMs(answer.latencyMs());
            resp.setNormalizedQuestion(QaText.prepare(req.getQuestion()));
            if (roomId != null) {
                resp.setTeamOfRoom(roomTeam == null ? "（未能判定所属团队）" : roomTeam.deptPath());
                resp.setTeamBasis(roomTeam == null ? "群主与群内发言均无法对应到部门" : roomTeam.basis());
            } else if (deptId != null) {
                resp.setTeamOfRoom(qaTeamProfileService.deptPath(corpid, deptId));
                resp.setTeamBasis("指定团队");
            }
            resp.setTeamSource(team == null ? "CORPID_DEFAULT" : "TEAM");
            resp.setTeamProfilePath(team == null ? null
                    : team.deptPath() + (team.inherited() ? "（继承上级）" : ""));
            return ok(resp);
        } catch (Exception e) {
            log.error("[问答库] 测试路由失败", e);
            return error("测试失败: " + msg(e));
        }
    }

    // ------------------------------------------------------------------
    // L2-K 影子
    // ------------------------------------------------------------------

    /**
     * L2 影子运行概览：总量、无答案率、平均时延、每日分布、命中切片 Top20、最近 50 条明细。
     *
     * <p>影子期只用来看数据，不影响任何线上回复。</p>
     */
    @GetMapping("/l2-shadow/stats")
    public Map<String, Object> l2ShadowStats(@RequestParam(defaultValue = "7") int days) {
        requireSuperAdmin();
        return ok(qaL2DbService.stats(days));
    }

    /** 手动触发切片向量化（bge-m3）。只在需要时调用一次，之后新切片要再调。 */
    @PostMapping("/l2-shadow/index")
    public Map<String, Object> l2ShadowIndex() {
        requireSuperAdmin();
        try {
            int n = qaL2ShadowService.indexChunks();
            return ok("已向量化 " + n + " 条切片");
        } catch (Exception e) {
            return error("向量化失败: " + msg(e));
        }
    }

    // ------------------------------------------------------------------
    // 售后升级词（影子模式）
    // ------------------------------------------------------------------

    /**
     * 最近 N 条售后词影子命中，用于观察期核对误报。
     *
     * <p>{@code trigger=SCAN} 是消息落库时的全量扫描（真实命中量）；
     * {@code QA_BLOCKED} 是因为命中而被问答库拦下、没有自动回复的那部分。</p>
     */
    @GetMapping("/aftersale-hits")
    public Map<String, Object> afterSaleHits(
            @RequestParam(required = false) String corpid,
            @RequestParam(defaultValue = "50") int limit) {
        requireSuperAdmin();
        List<Map<String, Object>> records = afterSaleGuardService.recent(corpid, limit);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("corpid", corpid == null ? "" : corpid);
        data.put("size", records.size());
        data.put("words", afterSaleGuardService.words());
        data.put("records", records);
        return ok(data);
    }

    // ------------------------------------------------------------------
    // 团队档案
    // ------------------------------------------------------------------

    /**
     * 团队档案列表 + 部门下拉。
     *
     * <p>部门下拉返回整棵通讯录部门树（带完整路径 + 是否已配），前端一个请求即可渲染选择器。</p>
     */
    @GetMapping("/team-profiles")
    public Map<String, Object> listTeamProfiles(@RequestParam String corpid) {
        requireSuperAdmin();
        if (!StringUtils.hasText(corpid)) {
            return error("请先选择分公司");
        }
        try {
            String cid = corpid.trim();
            if (weWorkConfigService.findBranchIdByCorpid(cid) == null) {
                return error("分公司不存在: " + cid);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", qaTeamProfileService.list(cid));
            data.put("departments", qaTeamProfileService.departments(cid));
            return ok(data);
        } catch (Exception e) {
            log.error("[问答库] 查询团队档案失败 corpid={}", corpid, e);
            return error("查询失败: " + msg(e));
        }
    }

    /** 新增或覆盖某个部门的团队档案（同一部门重复保存即更新）。 */
    @PostMapping("/team-profiles")
    public Map<String, Object> saveTeamProfile(@RequestBody QaTeamProfile req) {
        requireSuperAdmin();
        try {
            QaTeamProfile saved = qaTeamProfileService.save(req);
            return ok(saved);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Exception e) {
            log.error("[问答库] 保存团队档案失败", e);
            return error("保存失败: " + msg(e));
        }
    }

    @DeleteMapping("/team-profiles/{id}")
    public Map<String, Object> deleteTeamProfile(@PathVariable long id) {
        requireSuperAdmin();
        try {
            boolean removed = qaTeamProfileService.delete(id);
            return removed ? ok(null) : error("该团队档案已不存在，请刷新后重试");
        } catch (Exception e) {
            log.error("[问答库] 删除团队档案失败 id={}", id, e);
            return error("删除失败: " + msg(e));
        }
    }

    // ------------------------------------------------------------------
    // 配置
    // ------------------------------------------------------------------

    @GetMapping("/config")
    public Map<String, Object> getConfig(@RequestParam String corpid) {
        requireSuperAdmin();
        try {
            String branchId = weWorkConfigService.findBranchIdByCorpid(corpid.trim());
            if (branchId == null) {
                return error("分公司不存在: " + corpid);
            }
            QaConfigView view = qaConfigService.getOrDefault(branchId, corpid.trim());
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("branchId", branchId);
            extra.put("globalFallbackTemplate", qaConfigService.globalFallbackTemplate());
            return ok(view, extra);
        } catch (Exception e) {
            return error("查询失败: " + msg(e));
        }
    }

    @PutMapping("/config")
    public Map<String, Object> saveConfig(@RequestBody QaConfigView req) {
        requireSuperAdmin();
        if (req == null || !StringUtils.hasText(req.getCorpid())) {
            return error("分公司 corpid 不能为空");
        }
        try {
            String corpid = req.getCorpid().trim();
            String branchId = weWorkConfigService.findBranchIdByCorpid(corpid);
            if (branchId == null) {
                return error("分公司不存在: " + corpid);
            }
            // 未传的字段保留原值：前端只改部分开关时，不能把其他字段覆盖成 null/false
            QaConfigView existing = qaConfigService.getFresh(branchId, corpid);
            req.setBranchId(branchId);
            req.setCorpid(corpid);
            if (req.getAutoReplyEnabled() == null) {
                req.setAutoReplyEnabled(existing.getAutoReplyEnabled());
            }
            if (req.getTriggerTimeout() == null) {
                req.setTriggerTimeout(existing.getTriggerTimeout());
            }
            if (req.getTriggerMention() == null) {
                req.setTriggerMention(existing.getTriggerMention());
            }
            if (req.getFallbackContent() == null) {
                req.setFallbackContent(existing.getFallbackContent());
            }
            if (req.getFallbackMinHours() == null || req.getFallbackMinHours() <= 0) {
                req.setFallbackMinHours(existing.getFallbackMinHours());
            }
            qaConfigService.save(req);
            log.info("[问答库] 保存分公司配置 corpid={} autoReply={} timeout={} mention={}",
                    corpid, req.getAutoReplyEnabled(), req.getTriggerTimeout(), req.getTriggerMention());
            return ok(null);
        } catch (Exception e) {
            log.error("[问答库] 保存配置失败", e);
            return error("保存失败: " + msg(e));
        }
    }

    // ------------------------------------------------------------------
    // 日志
    // ------------------------------------------------------------------

    @GetMapping("/logs")
    public Map<String, Object> listLogs(
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String layer,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        requireSuperAdmin();
        try {
            int safeSize = Math.min(Math.max(size, 1), 200);
            int safePage = Math.max(page, 1);
            List<Map<String, Object>> list = qaRouteLogDbService.query(branchId, corpid, layer, start, end,
                    (safePage - 1) * safeSize, safeSize);
            long total = qaRouteLogDbService.count(branchId, corpid, layer, start, end);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("list", list);
            data.put("total", total);
            data.put("page", safePage);
            data.put("size", safeSize);
            return ok(data);
        } catch (Exception e) {
            return error("查询失败: " + msg(e));
        }
    }

    // ------------------------------------------------------------------
    // 历史超时补发
    // ------------------------------------------------------------------

    /**
     * 一次性补发：把最近 {@code days} 天里「客户最后一句之后没人回」的群补一条安抚话术。
     *
     * <p>{@code dryRun=true}（默认）只算不发，返回每个群的处置结果供人工核对；
     * 确认后再传 {@code dryRun=false} 真正入队。只发命中团队档案的群，与灰度门槛同口径。</p>
     */
    @PostMapping("/backfill")
    public Map<String, Object> backfill(@RequestParam String corpid,
            @RequestParam(defaultValue = "15") int days,
            @RequestParam(defaultValue = "true") boolean dryRun) {
        requireSuperAdmin();
        try {
            QaBackfillService.BackfillResult r = qaBackfillService.backfill(corpid, days, dryRun);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("corpid", r.corpid());
            data.put("days", r.days());
            data.put("dryRun", r.dryRun());
            data.put("candidates", r.candidates());
            data.put("sendable", r.sendable());
            data.put("blockedByTeam", r.blockedByTeam());
            data.put("alreadyHandled", r.alreadyHandled());
            data.put("noGroupName", r.noGroupName());
            data.put("teamProfileCount", r.teamProfileCount());
            data.put("enqueued", r.enqueued());
            data.put("items", r.items());
            return ok(data);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Exception e) {
            log.error("[问答库][补发] 执行失败 corpid={}", corpid, e);
            return error("补发失败: " + msg(e));
        }
    }

    // ------------------------------------------------------------------

    private void requireSuperAdmin() {
        SysUser u = SecurityContext.get();
        if (u == null || !UserService.ROLE_SUPER_ADMIN.equals(u.getRole())) {
            throw new AuthException(403, "问答库暂仅超级管理员可用");
        }
    }

    private static Map<String, Object> ok(Object data) {
        Map<String, Object> m = new HashMap<>();
        m.put("code", 0);
        m.put("message", "ok");
        m.put("data", data);
        return m;
    }

    private static Map<String, Object> ok(Object data, Map<String, Object> extra) {
        Map<String, Object> m = ok(data);
        m.putAll(extra);
        return m;
    }

    private static Map<String, Object> error(String message) {
        Map<String, Object> m = new HashMap<>();
        m.put("code", -1);
        m.put("message", message == null ? "操作失败" : message);
        m.put("data", null);
        return m;
    }

    private static String msg(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
