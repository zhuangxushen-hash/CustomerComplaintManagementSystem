package com.tencent.service.qa;

import com.tencent.db.ContactDirectoryDbService;
import com.tencent.db.QaTeamProfileDbService;
import com.tencent.dto.QaTeamProfile;
import com.tencent.service.ContactDirectoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 问答库「团队档案」：按团队（通讯录部门）配销售负责人，供占位符渲染取值。
 *
 * <p>取值顺序（用户 2026-11-28 确认）：<b>团队档案 → 分公司档案 → 兜底话术</b>。
 * 团队档案里留空的字段回落分公司默认档案，避免「只配了姓名电话」导致整条回复被降级。</p>
 *
 * <p>群 → 团队的判定与会话查询「所属团队」列同一口径（群主部门优先，退到群内发言最多员工），
 * 见 {@link ContactDirectoryService#resolveTeamDept}。部门带继承：某部门没配档案时逐级向上找，
 * 只用第一个配了的祖先部门，因此只配到「业务中心」即可覆盖其下所有分部。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
@RequiredArgsConstructor
public class QaTeamProfileService {

    /** 档案缓存时长。自动回复每条外部消息都可能取值，不能每条都查库；保存/删除时主动失效。 */
    private static final long CACHE_TTL_MS = 60_000L;

    private final QaTeamProfileDbService db;
    private final ContactDirectoryService directory;
    private final ContactDirectoryDbService directoryDb;

    /**
     * 解析出的团队档案（字段可能为空，空表示「沿用分公司默认」）。
     *
     * @param matchedDeptId 实际命中档案的部门 id（可能与群所在叶子部门不同，即继承而来）
     * @param deptPath      命中部门完整路径
     * @param inherited     true = 由上级部门继承，false = 就是群所在部门本身
     * @param basis         群→部门的判定依据，如「群主 张砚修」
     */
    public record ResolvedTeam(String matchedDeptId, String deptPath, boolean inherited,
                               String salesName, String salesPhone, String salesWechat, String salesNote,
                               String servicePhone, String basis) {}

    /** 部门下拉项：{@code configured} 表示该部门已配档案。 */
    public record DeptOption(String deptId, String name, String path, boolean configured) {}

    /** 群所属团队（不论有没有配档案），用于在线测试回显「这个群被认成哪个团队」。 */
    public record RoomTeamInfo(String deptId, String deptPath, String basis) {}

    private record Cached(Map<String, QaTeamProfile> byDept, long atMs) {}

    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    /** 列表：补部门路径，按路径排序（父部门自然排在子部门前）。 */
    public List<QaTeamProfile> list(String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return List.of();
        }
        String cid = corpid.trim();
        List<QaTeamProfile> rows = new ArrayList<>(db.findAll(cid));
        for (QaTeamProfile p : rows) {
            p.setDeptPath(directory.resolveDeptPath(cid, p.getDeptId()));
        }
        rows.sort(Comparator.comparing(p -> p.getDeptPath() == null ? "" : p.getDeptPath()));
        return rows;
    }

    /** 部门下拉：整棵部门树（带完整路径），并标出哪些已配档案。 */
    public List<DeptOption> departments(String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return List.of();
        }
        String cid = corpid.trim();
        Map<String, QaTeamProfile> byDept = loadProfiles(cid);
        List<DeptOption> out = new ArrayList<>();
        for (ContactDirectoryDbService.DeptRow d : directoryDb.loadDepartments(cid)) {
            String path = directory.resolveDeptPath(cid, d.deptId());
            out.add(new DeptOption(d.deptId(), d.name(), path == null ? d.name() : path,
                    byDept.containsKey(d.deptId())));
        }
        out.sort(Comparator.comparing(DeptOption::path));
        return out;
    }

    /**
     * 新增/覆盖团队档案。
     *
     * @throws IllegalArgumentException 部门不存在于通讯录副本、或姓名与电话都为空
     */
    public QaTeamProfile save(QaTeamProfile req) {
        if (req == null || !StringUtils.hasText(req.getCorpid())) {
            throw new IllegalArgumentException("企业 corpid 不能为空");
        }
        String cid = req.getCorpid().trim();
        if (!StringUtils.hasText(req.getDeptId())) {
            throw new IllegalArgumentException("请选择团队（部门）");
        }
        String deptId = req.getDeptId().trim();
        if (!StringUtils.hasText(req.getSalesName()) && !StringUtils.hasText(req.getSalesPhone())
                && !StringUtils.hasText(req.getServicePhone())) {
            throw new IllegalArgumentException("姓名、电话、客服电话至少填一项（否则该团队无法回话）");
        }
        ContactDirectoryService.TeamDept dept = directory.deptOf(cid, deptId);
        if (dept == null) {
            throw new IllegalArgumentException("部门不在通讯录副本中，请先在通讯录同步后再配置（deptId=" + deptId + "）");
        }

        trim(req);
        req.setCorpid(cid);
        req.setDeptId(dept.deptId());
        db.upsert(req);
        cache.remove(cid);

        QaTeamProfile saved = db.findByDept(cid, dept.deptId());
        QaTeamProfile view = saved != null ? saved : req;
        view.setDeptPath(dept.deptPath());
        log.info("[问答库] 保存团队档案 corpid={} dept={}({}) name={} phone={} servicePhone={}",
                cid, dept.deptPath(), dept.deptId(), req.getSalesName(), req.getSalesPhone(),
                req.getServicePhone());
        return view;
    }

    /** 删除（按主键）；返回是否真的删掉了。 */
    public boolean delete(long id) {
        int n = db.deleteById(id);
        cache.clear();
        return n > 0;
    }

    /** 只看「这个群被认成哪个团队」，不要求该团队配了档案（在线测试回显用）。 */
    public RoomTeamInfo describeRoom(String corpid, String roomId) {
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(roomId)) {
            return null;
        }
        ContactDirectoryService.TeamDept dept = directory.resolveTeamDept(corpid.trim(), roomId.trim());
        return dept == null ? null : new RoomTeamInfo(dept.deptId(), dept.deptPath(), dept.basis());
    }

    /** 按群解析团队档案：群 → 部门 → 逐级向上找第一个配了档案的部门。 */
    public ResolvedTeam resolveForRoom(String corpid, String roomId) {
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(roomId)) {
            return null;
        }
        ContactDirectoryService.TeamDept dept = directory.resolveTeamDept(corpid.trim(), roomId.trim());
        if (dept == null) {
            return null;
        }
        return matchByChain(corpid.trim(), dept.deptId(), dept.basis());
    }

    /** 直接指定部门解析（在线测试/排障用；同样带上级继承）。 */    public ResolvedTeam resolveByDept(String corpid, String deptId) {
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(deptId)) {
            return null;
        }
        ContactDirectoryService.TeamDept dept = directory.deptOf(corpid.trim(), deptId.trim());
        if (dept == null) {
            return null;
        }
        return matchByChain(corpid.trim(), dept.deptId(), "指定部门 " + dept.deptPath());
    }

    /** 单个部门的完整路径（页面回显）。 */
    public String deptPath(String corpid, String deptId) {
        return directory.resolveDeptPath(corpid, deptId);
    }

    /** 清缓存（通讯录同步完成后调用，避免部门改名/移动后路径陈旧）。 */
    public void clearCache() {
        cache.clear();
    }

    private ResolvedTeam matchByChain(String corpid, String leafDeptId, String basis) {
        Map<String, QaTeamProfile> byDept = loadProfiles(corpid);
        for (String id : directory.deptIdChain(corpid, leafDeptId)) {
            QaTeamProfile p = byDept.get(id);
            if (p != null) {
                String path = directory.resolveDeptPath(corpid, id);
                return new ResolvedTeam(id, path, !id.equals(leafDeptId),
                        p.getSalesName(), p.getSalesPhone(), p.getSalesWechat(), p.getSalesNote(),
                        p.getServicePhone(), basis);
            }
        }
        return null;
    }

    private Map<String, QaTeamProfile> loadProfiles(String corpid) {
        long now = System.currentTimeMillis();
        Cached cached = cache.get(corpid);
        if (cached != null && now - cached.atMs() < CACHE_TTL_MS) {
            return cached.byDept();
        }
        Map<String, QaTeamProfile> map = new HashMap<>();
        try {
            for (QaTeamProfile p : db.findAll(corpid)) {
                map.put(p.getDeptId(), p);
            }
        } catch (Exception e) {
            log.warn("[问答库] 读取团队档案失败 corpid={}，本次按未配置处理：{}", corpid, e.getMessage());
        }
        cache.put(corpid, new Cached(map, now));
        return map;
    }

    private static void trim(QaTeamProfile p) {
        p.setSalesName(trimToNull(p.getSalesName()));
        p.setSalesPhone(trimToNull(p.getSalesPhone()));
        p.setSalesWechat(trimToNull(p.getSalesWechat()));
        p.setSalesNote(trimToNull(p.getSalesNote()));
        p.setServicePhone(trimToNull(p.getServicePhone()));
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
