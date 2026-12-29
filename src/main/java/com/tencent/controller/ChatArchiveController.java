package com.tencent.controller;

import com.tencent.db.ChatMessage;
import com.tencent.db.ChatMessageArchiveDbService;
import com.tencent.service.ChatMessageExcelService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.tencent.entity.SysUser;
import com.tencent.entity.WeWorkConfig;
import com.tencent.security.BranchScope;
import com.tencent.security.SecurityContext;
import com.tencent.service.ContactDirectoryService;
import com.tencent.service.WeWorkConfigService;
import java.util.Collections;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 会话内容：分页查询接口与 Excel 导出。
 * <p>仅在会话存档入库（{@code wework.finance.archive-db.enabled=true}）启用时存在；
 * 未启用时这些接口不注册，不影响现有管理页其它功能。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/archive")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.finance.archive-db", name = "enabled", havingValue = "true")
public class ChatArchiveController {

    private final ChatMessageArchiveDbService archiveDbService;
    private final ChatMessageExcelService excelService;
    private final WeWorkConfigService weWorkConfigService;
    private final ContactDirectoryService contactDirectoryService;

    /**
     * 分页查询会话消息。
     *
     * @param corpidKey 企业 ID 模糊
     * @param roomid    群 ID 精确（下钻详情页用）
     * @param groupName 群名模糊（先解析成 roomid 集合，再按群过滤该群全部历史消息）
     * @param keyword   正文关键词
     * @param startDate 开始日期（含当天 00:00:00）
     * @param endDate   结束日期（含当天 23:59:59）
     * @param page      页码，从 1 开始
     * @param pageSize  每页条数
     */
    @GetMapping("/messages")
    public ResponseEntity<Map<String, Object>> query(
            @RequestParam(required = false) String corpidKey,
            @RequestParam(required = false) String roomid,
            @RequestParam(required = false) String groupName,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        // 分公司范围隔离（服务端强制，基于登录用户）：无可见企业时返回空，避免越权查看全量
        List<String> corpIds = resolveBranchCorpIds(branchId);
        Map<String, Object> envelope = new HashMap<>();
        try {
            LocalDateTime start = startDate != null ? startDate.atStartOfDay() : null;
            LocalDateTime end = endDate != null ? endDate.atTime(LocalTime.MAX) : null;
            Set<String> roomIds = resolveGroupRoomIds(groupName, corpIds);
            List<ChatMessage> list = archiveDbService.query(corpidKey, roomid, keyword, start, end, page, pageSize, corpIds, roomIds);
            long total = archiveDbService.count(corpidKey, roomid, keyword, start, end, corpIds, roomIds);
            // 发送人姓名 / 所属团队（群主部门完整路径）来自本地通讯录副本，批量查，不调企微接口
            contactDirectoryService.enrich(list);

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
            log.error("[会话存档] 会话消息查询失败", e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "查询异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    /**
     * 会话查询「按群汇总」：按 corpid + roomid 聚合消息数/客户数/首末时间，
     * 并批量补齐「所属团队」（口径与明细视图一致：群主优先、发言最多员工兜底）。
     * <p>筛选条件与 /messages 完全一致，前端「明细/按群汇总」切换时口径相同。</p>
     */
    @GetMapping("/group-stats")
    public ResponseEntity<Map<String, Object>> groupStats(
            @RequestParam(required = false) String corpidKey,
            @RequestParam(required = false) String roomid,
            @RequestParam(required = false) String groupName,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate) {
        List<String> corpIds = resolveBranchCorpIds(branchId);
        Map<String, Object> envelope = new HashMap<>();
        try {
            LocalDateTime start = startDate != null ? startDate.atStartOfDay() : null;
            LocalDateTime end = endDate != null ? endDate.atTime(LocalTime.MAX) : null;
            Set<String> roomIds = resolveGroupRoomIds(groupName, corpIds);
            List<Map<String, Object>> rows = archiveDbService.groupStats(
                    corpidKey, roomid, keyword, start, end, corpIds, roomIds);

            // 按 corpid 分组批量补团队（避免逐群 N+1）
            Map<String, List<String>> roomsByCorp = new HashMap<>();
            for (Map<String, Object> row : rows) {
                String cid = str(row.get("corpid"));
                String rid = str(row.get("roomid"));
                if (!cid.isBlank() && !rid.isBlank()) {
                    roomsByCorp.computeIfAbsent(cid, k -> new ArrayList<>()).add(rid);
                }
            }
            Map<String, Map<String, ContactDirectoryService.TeamDept>> teamsByCorp = new HashMap<>();
            Map<String, Map<String, String>> namesByCorp = new HashMap<>();
            for (Map.Entry<String, List<String>> e : roomsByCorp.entrySet()) {
                teamsByCorp.put(e.getKey(), contactDirectoryService.resolveGroupTeams(e.getKey(), e.getValue()));
                namesByCorp.put(e.getKey(), contactDirectoryService.resolveGroupNames(e.getKey(), e.getValue()));
            }

            List<com.tencent.entity.ChatGroupStats> items = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                com.tencent.entity.ChatGroupStats s = new com.tencent.entity.ChatGroupStats();
                s.setCorpid(str(row.get("corpid")));
                s.setTenantName(str(row.get("tenant_name")));
                s.setRoomId(str(row.get("roomid")));
                s.setGroupName(str(row.get("group_name")));
                // 存档报文 room_name 常为空（60011 盲区），用 customer_group 注册表兜底，口径与明细一致
                if (s.getGroupName().isBlank()) {
                    s.setGroupName(namesByCorp
                            .getOrDefault(s.getCorpid(), java.util.Collections.emptyMap())
                            .getOrDefault(s.getRoomId(), ""));
                }
                s.setMessageCount(num(row.get("message_count")));
                s.setCustomerMessageCount(num(row.get("customer_message_count")));
                s.setStaffMessageCount(num(row.get("staff_message_count")));
                s.setCustomerCount(num(row.get("customer_count")));
                s.setFirstMessageTime(str(row.get("first_message_time")));
                s.setLastMessageTime(str(row.get("last_message_time")));
                ContactDirectoryService.TeamDept team = teamsByCorp
                        .getOrDefault(s.getCorpid(), java.util.Collections.emptyMap())
                        .get(s.getRoomId());
                if (team != null) {
                    s.setOwnerDeptPath(team.deptPath());
                    s.setTeamBasis(team.basis());
                }
                items.add(s);
            }

            Map<String, Object> data = new HashMap<>();
            data.put("items", items);
            data.put("total", items.size());
            // 顶部口径卡：命中群数 / 消息总数 / 涉及客户数（与明细视图口径一致）
            long totalMessages = items.stream().mapToLong(com.tencent.entity.ChatGroupStats::getMessageCount).sum();
            long totalCustomers = items.stream().mapToLong(com.tencent.entity.ChatGroupStats::getCustomerCount).sum();
            data.put("groupCount", items.size());
            data.put("messageTotal", totalMessages);
            data.put("customerTotal", totalCustomers);
            envelope.put("code", 0);
            envelope.put("message", "ok");
            envelope.put("data", data);
            return ResponseEntity.ok(envelope);
        } catch (Exception e) {
            log.error("[会话存档] 按群汇总查询失败", e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "查询异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    /**
     * 导出会话消息为 Excel（.xlsx）。
     */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false) String corpidKey,
            @RequestParam(required = false) String roomid,
            @RequestParam(required = false) String groupName,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(defaultValue = "10000") int maxRows) {
        // 分公司范围隔离（服务端强制，基于登录用户）：无可见企业时导出空表
        List<String> corpIds = resolveBranchCorpIds(branchId);
        try {
            LocalDateTime start = startDate != null ? startDate.atStartOfDay() : null;
            LocalDateTime end = endDate != null ? endDate.atTime(LocalTime.MAX) : null;
            Set<String> roomIds = resolveGroupRoomIds(groupName, corpIds);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            excelService.exportToExcel(corpidKey, roomid, keyword, start, end, maxRows, corpIds, roomIds, baos);

            String fileName = "chat_archive_" + LocalDate.now() + ".xlsx";
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(baos.toByteArray());
        } catch (Exception e) {
            log.error("[会话存档] 会话消息导出失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 群名模糊 → roomid 集合。未传群名时返回 {@code null}（不按群过滤）；
     * 传了但没匹配到任何群时返回空集合（查询层据此返回空结果）。
     */
    private Set<String> resolveGroupRoomIds(String groupName, List<String> corpIds) {
        if (groupName == null || groupName.isBlank()) {
            return null;
        }
        return archiveDbService.resolveRoomIdsByGroupName(groupName, corpIds);
    }

    /**
     * 解析当前登录用户可见的企业 corpid 集合（服务端强制隔离）。
     * <ul>
     *   <li>超管：未指定分公司时返回 {@code null}（不限制，查全部）；指定时取该分公司。</li>
     *   <li>分公司用户：未指定时取「自己可见范围内全部分公司」的并集；指定且越权时由 BranchScope 抛 403。</li>
     * </ul>
     * 返回空集合表示「严格无可见企业」，查询层据此返回无数据。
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