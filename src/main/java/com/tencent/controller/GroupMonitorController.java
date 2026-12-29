package com.tencent.controller;

import com.tencent.db.CustomerGroupDbService;
import com.tencent.db.CustomerGroupMemberRecord;
import com.tencent.db.CustomerGroupRecord;
import com.tencent.entity.SysUser;
import com.tencent.entity.WeWorkConfig;
import com.tencent.schedule.CustomerGroupScanScheduler;
import com.tencent.security.BranchScope;
import com.tencent.security.SecurityContext;
import com.tencent.service.WeWorkConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 客户群监控查询接口（群创建时间 / 成员关系）。
 * <p>仅在 {@code archiveJdbcTemplate} 存在（即 {@code wework.finance.archive-db.enabled=true}）时注册。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/group-monitor")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.finance.archive-db", name = "enabled", havingValue = "true")
public class GroupMonitorController {

    private final CustomerGroupDbService groupDbService;
    private final WeWorkConfigService weWorkConfigService;

    /**
     * 可选依赖：{@code wework.group-monitor.enabled=false} 时扫描器不装配，此处为 null。
     * 查询接口仍可用，仅「立即扫描」不可用（接口会给出明确提示），不拖垮整个控制器。
     */
    @Autowired(required = false)
    private CustomerGroupScanScheduler scanScheduler;

    /**
     * 客户群列表：按企业 / 群名 / 群主 / 创建时间范围分页查询。
     * 返回 create_time（真实建群时间）与 first_seen_at（系统首次发现时间）。
     */
    @GetMapping("/groups")
    public ResponseEntity<Map<String, Object>> queryGroups(
            @RequestParam(required = false) String corpidKey,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String owner,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) LocalDate createStart,
            @RequestParam(required = false) LocalDate createEnd,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        List<String> corpIds = resolveBranchCorpIds(branchId);
        Map<String, Object> envelope = new HashMap<>();
        try {
            LocalDateTime start = createStart != null ? createStart.atStartOfDay() : null;
            LocalDateTime end = createEnd != null ? createEnd.atTime(LocalTime.MAX) : null;
            List<CustomerGroupRecord> list = groupDbService.queryGroups(
                    corpidKey, name, owner, start, end, page, pageSize, corpIds);
            long total = groupDbService.countGroups(corpidKey, name, owner, start, end, corpIds);
            Map<String, Object> data = new HashMap<>();
            data.put("items", list);
            data.put("total", total);
            data.put("page", Math.max(1, page));
            data.put("pageSize", Math.min(500, Math.max(1, pageSize)));
            envelope.put("code", 0);
            envelope.put("message", "ok");
            envelope.put("data", data);
            return ResponseEntity.ok(envelope);
        } catch (Exception e) {
            log.error("[客户群监控] 群列表查询失败", e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "查询异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    /** 某客户群的成员列表（含 userid、加入时间、成员类型）。 */
    @GetMapping("/groups/{chatId}/members")
    public ResponseEntity<Map<String, Object>> queryMembers(
            @PathVariable String chatId) {
        List<String> corpIds = resolveBranchCorpIds(null);
        Map<String, Object> envelope = new HashMap<>();
        try {
            List<CustomerGroupMemberRecord> list = groupDbService.queryMembers(chatId, corpIds);
            Map<String, Object> data = new HashMap<>();
            data.put("chatId", chatId);
            data.put("items", list);
            data.put("total", list.size());
            envelope.put("code", 0);
            envelope.put("message", "ok");
            envelope.put("data", data);
            return ResponseEntity.ok(envelope);
        } catch (Exception e) {
            log.error("[客户群监控] 群成员查询失败 chatId={}", chatId, e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "查询异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    /** 反查：某内部员工 userid 当前所在的所有客户群。 */
    @GetMapping("/accounts/{userId}/groups")
    public ResponseEntity<Map<String, Object>> queryGroupsByUser(
            @PathVariable String userId) {
        List<String> corpIds = resolveBranchCorpIds(null);
        Map<String, Object> envelope = new HashMap<>();
        try {
            List<CustomerGroupRecord> list = groupDbService.queryGroupsByUser(userId, corpIds);
            Map<String, Object> data = new HashMap<>();
            data.put("userId", userId);
            data.put("items", list);
            data.put("total", list.size());
            envelope.put("code", 0);
            envelope.put("message", "ok");
            envelope.put("data", data);
            return ResponseEntity.ok(envelope);
        } catch (Exception e) {
            log.error("[客户群监控] 按员工反查群失败 userId={}", userId, e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "查询异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    /**
     * 覆盖度统计（自洽口径）：总数、已监控、未覆盖、权限盲区。
     * <p>总数 = 已监控 + 未覆盖：已监控取自 {@code customer_group}，未覆盖取自 {@code customer_group_list}
     * 中标记为拉取失败（fetch_status='FAIL'）且尚未成功入库的群（含 60011 权限盲区 / 已解散 / 非外部群）。
     * 三者恒满足 总数 ≥ 已监控，不会再现「已监控 > 总数」的歧义。</p>
     * <p>archiveRef 为会话存档中出现过外部客户发言的群数，仅作参考——它不受「群主必须在应用可见范围」限制，
     * 故通常远小于总数。</p>
     */
    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> stats(@RequestParam(required = false) String branchId) {
        List<String> corpIds = resolveBranchCorpIds(branchId);
        Map<String, Object> envelope = new HashMap<>();
        try {
            long monitored = groupDbService.countGroups(null, null, null, null, null, corpIds);
            long uncovered = groupDbService.countFailGroups(corpIds);
            long permissionBlind = groupDbService.countPermissionBlindGroups(corpIds);
            long total = monitored + uncovered;
            long archiveRef = groupDbService.countArchiveCustomerGroups(corpIds);
            Map<String, Object> data = new HashMap<>();
            data.put("total", total);
            data.put("monitored", monitored);
            data.put("uncovered", uncovered);
            data.put("permissionBlind", permissionBlind);
            data.put("archiveRef", archiveRef);
            envelope.put("code", 0);
            envelope.put("message", "ok");
            envelope.put("data", data);
            return ResponseEntity.ok(envelope);
        } catch (Exception e) {
            log.error("[客户群监控] 覆盖度统计失败", e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "统计异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    /**
     * 立即触发一次全量客户群扫描（异步执行，接口立即返回，不阻塞）。
     * 用于部署后不必等到凌晨定时触发的场景；已有扫描在执行时返回提示而非重复触发。
     */
    @PostMapping("/scan")
    public ResponseEntity<Map<String, Object>> scanNow() {
        Map<String, Object> envelope = new HashMap<>();
        if (scanScheduler == null) {
            envelope.put("code", -1);
            envelope.put("message", "群监控扫描未启用：请确认 wework.group-monitor.enabled=true");
            return ResponseEntity.status(500).body(envelope);
        }
        boolean submitted = scanScheduler.triggerScanNow();
        envelope.put("code", submitted ? 0 : 1);
        envelope.put("message", submitted
                ? "已在后台开始扫描；群量较大时耗时较长，请稍后刷新查看结果"
                : "已有一轮扫描正在执行中，请稍后再试");
        return ResponseEntity.ok(envelope);
    }

    /**
     * 解析当前登录用户可见的企业 corpid 集合（服务端强制隔离，复用与会话存档一致的逻辑）。
     * 返回空集合表示「严格无可见企业」→ 查询层返回无数据。
     */
    private List<String> resolveBranchCorpIds(String requestedBranchId) {
        SysUser user = SecurityContext.get();
        if (user == null) {
            return Collections.emptyList();
        }
        String resolved = BranchScope.resolveRequested(user, requestedBranchId);
        if (resolved == null) {
            List<String> allowed = BranchScope.allowedBranchIds(user);
            if (allowed == null) {
                return null; // 超管：不限制
            }
            return allowed.stream()
                    .flatMap(bid -> weWorkConfigService.getConfigsByBranchId(bid).stream())
                    .map(WeWorkConfig::getCorpid)
                    .filter(Objects::nonNull)
                    .distinct()
                    .collect(Collectors.toList());
        }
        return weWorkConfigService.getConfigsByBranchId(resolved).stream()
                .map(WeWorkConfig::getCorpid)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
    }
}
