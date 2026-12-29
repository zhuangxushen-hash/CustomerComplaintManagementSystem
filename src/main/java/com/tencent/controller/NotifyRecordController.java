package com.tencent.controller;

import com.tencent.dto.GroupAlertStats;
import com.tencent.dto.NotifyRecordView;
import com.tencent.entity.SysUser;
import com.tencent.entity.WeWorkConfig;
import com.tencent.security.BranchScope;
import com.tencent.security.SecurityContext;
import com.tencent.service.SensitiveHitNotifyRecordService;
import com.tencent.service.WeWorkConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 告警记录查询接口（敏感词命中 / 群内超时未回复）。
 * <p>数据来自本地 JSON Lines 流水（{@code data/sensitive-notify-records/{corpid}_notify.jsonl}），
 * <b>不依赖 archive-db</b>，因此在任何部署形态下都可查询。</p>
 * <p>分公司数据隔离与会话存档、客户群监控保持一致（服务端强制）。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/notify-records")
@RequiredArgsConstructor
public class NotifyRecordController {

    private static final String[] EXPORT_HEADERS = {
            "序号", "时间", "企业", "群名", "群ID", "告警类型", "通知发送", "超时阈值(分钟)", "回复状态",
            "响应时长(分钟)", "超时时长(分钟)", "消息摘要", "命中敏感词", "通知成员"
    };

    /** 按群统计导出表头（口径与「群告警清单」一致）。 */
    private static final String[] GROUP_EXPORT_HEADERS = {
            "序号", "群名", "企业", "超时告警次数", "敏感词命中次数", "合计",
            "首次告警时间", "末次告警时间", "最长超时(分钟)"
    };

    private final SensitiveHitNotifyRecordService notifyRecordService;
    private final WeWorkConfigService weWorkConfigService;

    /**
     * 告警记录分页列表（按时间倒序）。
     *
     * @param recordType {@code sensitive_hit} / {@code reply_timeout}；不传表示全部
     * @param replied    {@code yes} 仅已回复 / {@code no} 仅未回复；不传表示全部（历史无闭环数据的记录带 {@code replied=null}）
     */
    @GetMapping
    public ResponseEntity<Map<String, Object>> query(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String replied,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        Map<String, Object> envelope = new HashMap<>();
        try {
            List<String> corpIds = resolveBranchCorpIds(branchId);
            List<NotifyRecordView> all =
                    notifyRecordService.readRecords(corpIds, corpid, recordType, startDate, endDate, keyword, replied);

            int total = all.size();
            int p = Math.max(1, page);
            int size = Math.min(500, Math.max(1, pageSize));
            int fromIdx = (p - 1) * size;
            List<NotifyRecordView> items = fromIdx >= total
                    ? Collections.emptyList()
                    : all.subList(fromIdx, Math.min(total, fromIdx + size));

            long timeoutCount = all.stream()
                    .filter(v -> SensitiveHitNotifyRecordService.RECORD_TYPE_REPLY_TIMEOUT.equals(v.getRecordType()))
                    .count();
            long sensitiveCount = all.stream()
                    .filter(v -> SensitiveHitNotifyRecordService.RECORD_TYPE_SENSITIVE_HIT.equals(v.getRecordType()))
                    .count();

            Map<String, Object> data = new HashMap<>();
            data.put("items", items);
            data.put("total", total);
            data.put("page", p);
            data.put("pageSize", size);
            data.put("timeoutCount", timeoutCount);
            data.put("sensitiveCount", sensitiveCount);
            data.put("closureStats", buildClosureStats(all));
            data.put("retentionDays", notifyRecordService.getRetentionDays());
            data.put("hasRecordsDir", notifyRecordService.hasRecordsDir());
            envelope.put("code", 0);
            envelope.put("message", "ok");
            envelope.put("data", data);
            return ResponseEntity.ok(envelope);
        } catch (Exception e) {
            log.error("[告警记录] 查询失败", e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "查询异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    /**
     * 超时告警闭环统计。
     * <p>闭环率的分母只算「有闭环数据」的超时告警（{@code replied != null}），
     * 闭环统计上线前的历史记录不参与，避免被算成未回复而拉低指标。</p>
     */
    private static Map<String, Object> buildClosureStats(List<NotifyRecordView> records) {
        long replied = 0;
        long unreplied = 0;
        long noData = 0;
        long sensitiveHit = 0;
        List<Long> latencies = new java.util.ArrayList<>();
        List<Long> overtimes = new java.util.ArrayList<>();
        for (NotifyRecordView v : records) {
            if (SensitiveHitNotifyRecordService.RECORD_TYPE_SENSITIVE_HIT.equals(v.getRecordType())) {
                sensitiveHit++;
                continue;
            }
            if (!SensitiveHitNotifyRecordService.RECORD_TYPE_REPLY_TIMEOUT.equals(v.getRecordType())) {
                continue;
            }
            if (v.getOvertimeMinutes() != null) {
                overtimes.add(v.getOvertimeMinutes());
            }
            if (v.getReplied() == null) {
                noData++;
            } else if (v.getReplied()) {
                replied++;
                if (v.getReplyLatencyMinutes() != null) {
                    latencies.add(v.getReplyLatencyMinutes());
                }
            } else {
                unreplied++;
            }
        }
        long withData = replied + unreplied;
        double closureRate = withData == 0 ? 0d : (double) replied * 100d / withData;

        double avgLatency = latencies.isEmpty() ? 0d
                : latencies.stream().mapToLong(Long::longValue).average().orElse(0d);
        long medianLatency = median(latencies);
        double avgOvertime = overtimes.isEmpty() ? 0d
                : overtimes.stream().mapToLong(Long::longValue).average().orElse(0d);
        long medianOvertime = median(overtimes);

        Map<String, Object> stats = new HashMap<>();
        stats.put("timeoutTotal", replied + unreplied + noData);
        stats.put("repliedCount", replied);
        stats.put("unrepliedCount", unreplied);
        stats.put("noDataCount", noData);
        stats.put("sensitiveHitCount", sensitiveHit);
        stats.put("closureRate", Math.round(closureRate * 10d) / 10d);
        stats.put("avgLatencyMinutes", Math.round(avgLatency * 10d) / 10d);
        stats.put("medianLatencyMinutes", medianLatency);
        stats.put("avgOvertimeMinutes", Math.round(avgOvertime * 10d) / 10d);
        stats.put("medianOvertimeMinutes", medianOvertime);
        return stats;
    }

    /** 中位数（原地排序副本，空集合返回 0）。 */
    private static long median(List<Long> values) {
        if (values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = new java.util.ArrayList<>(values);
        Collections.sort(sorted);
        int mid = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(mid) : (sorted.get(mid - 1) + sorted.get(mid)) / 2;
    }

    /** 导出筛选结果为 xlsx（与会话存档导出一致）。 */
    @GetMapping("/export")
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String replied,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate,
            @RequestParam(defaultValue = "10000") int maxRows) {
        try {
            List<String> corpIds = resolveBranchCorpIds(branchId);
            List<NotifyRecordView> all =
                    notifyRecordService.readRecords(corpIds, corpid, recordType, startDate, endDate, keyword, replied);
            int limit = Math.min(Math.max(1, maxRows), all.size());

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (Workbook wb = new XSSFWorkbook()) {
                Sheet sheet = wb.createSheet("告警记录");
                CellStyle headerStyle = wb.createCellStyle();
                Font headerFont = wb.createFont();
                headerFont.setBold(true);
                headerStyle.setFont(headerFont);

                Row header = sheet.createRow(0);
                for (int i = 0; i < EXPORT_HEADERS.length; i++) {
                    Cell c = header.createCell(i);
                    c.setCellValue(EXPORT_HEADERS[i]);
                    c.setCellStyle(headerStyle);
                }

                for (int i = 0; i < limit; i++) {
                    NotifyRecordView v = all.get(i);
                    Row r = sheet.createRow(i + 1);
                    r.createCell(0).setCellValue(i + 1);
                    r.createCell(1).setCellValue(v.getTime());
                    r.createCell(2).setCellValue(nvl(v.getTenantName()));
                    r.createCell(3).setCellValue(nvl(v.getGroupName()));
                    r.createCell(4).setCellValue(nvl(v.getRoomId()));
                    r.createCell(5).setCellValue(typeText(v.getRecordType()));
                    r.createCell(6).setCellValue(Boolean.TRUE.equals(v.getNotifySendOk()) ? "成功" : "失败");
                    r.createCell(7).setCellValue(v.getReplyTimeoutMinutes() != null
                            ? String.valueOf(v.getReplyTimeoutMinutes()) : "");
                    r.createCell(8).setCellValue(repliedText(v.getReplied()));
                    r.createCell(9).setCellValue(v.getReplyLatencyMinutes() != null
                            ? String.valueOf(v.getReplyLatencyMinutes()) : "");
                    r.createCell(10).setCellValue(v.getOvertimeMinutes() != null
                            ? String.valueOf(v.getOvertimeMinutes()) : "");
                    r.createCell(11).setCellValue(nvl(v.getTextSummary()));
                    r.createCell(12).setCellValue(SensitiveHitNotifyRecordService.hitsToText(v.getHits()));
                    r.createCell(13).setCellValue(v.getNotifyUserIds() == null ? ""
                            : String.join("、", v.getNotifyUserIds().stream()
                            .filter(Objects::nonNull).collect(Collectors.toList())));
                }
                for (int i = 0; i < EXPORT_HEADERS.length; i++) {
                    sheet.setColumnWidth(i, 20 * 256);
                }
                wb.write(baos);
            }

            String fileName = "notify_records_" + LocalDate.now() + ".xlsx";
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(baos.toByteArray());
        } catch (IOException e) {
            log.error("[告警记录] 导出失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 告警记录按群统计（与明细列表共用筛选条件）。
     * <p>按 corpid + roomId 聚合，一行一个群；默认按告警合计倒序、超时次数倒序。</p>
     */
    @GetMapping("/group-stats")
    public ResponseEntity<Map<String, Object>> groupStats(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String replied,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate) {
        Map<String, Object> envelope = new HashMap<>();
        try {
            List<String> corpIds = resolveBranchCorpIds(branchId);
            List<NotifyRecordView> all =
                    notifyRecordService.readRecords(corpIds, corpid, recordType, startDate, endDate, keyword, replied);
            List<GroupAlertStats> items = buildGroupStats(all);

            Map<String, Object> data = new HashMap<>();
            data.put("items", items);
            data.put("total", items.size());
            // 顶部闭环指标卡与明细视图共用同一口径，避免按群统计视图下切换日期后卡片不刷新
            data.put("closureStats", buildClosureStats(all));
            data.put("retentionDays", notifyRecordService.getRetentionDays());
            envelope.put("code", 0);
            envelope.put("message", "ok");
            envelope.put("data", data);
            return ResponseEntity.ok(envelope);
        } catch (Exception e) {
            log.error("[告警记录] 按群统计查询失败", e);
            envelope.put("code", -1);
            envelope.put("message", e.getMessage() != null ? e.getMessage() : "查询异常");
            return ResponseEntity.status(500).body(envelope);
        }
    }

    /**
     * 按群聚合：key = corpid + "|" + roomId。
     * <p>群名取筛选范围内<b>时间最新</b>一条非空群名（群可能改名）；首次/末次告警时间按字符串比较
     * 取最小/最大（时间格式统一为 {@code yyyy-MM-dd HH:mm:ss}，字典序即时间序）。</p>
     */
    private static List<GroupAlertStats> buildGroupStats(List<NotifyRecordView> records) {
        Map<String, GroupAlertStats> byGroup = new LinkedHashMap<>();
        for (NotifyRecordView v : records) {
            String key = nvl(v.getCorpid()) + "|" + nvl(v.getRoomId());
            GroupAlertStats s = byGroup.computeIfAbsent(key, k -> {
                GroupAlertStats g = new GroupAlertStats();
                g.setCorpid(v.getCorpid());
                g.setRoomId(v.getRoomId());
                return g;
            });
            if (isBlank(s.getTenantName()) && !isBlank(v.getTenantName())) {
                s.setTenantName(v.getTenantName());
            }
            if (isBlank(s.getFirstAlertTime())
                    || (v.getTime() != null && v.getTime().compareTo(s.getFirstAlertTime()) < 0)) {
                s.setFirstAlertTime(v.getTime());
            }
            if (isBlank(s.getLastAlertTime())
                    || (v.getTime() != null && v.getTime().compareTo(s.getLastAlertTime()) >= 0)) {
                s.setLastAlertTime(v.getTime());
                if (!isBlank(v.getGroupName())) {
                    s.setGroupName(v.getGroupName());
                }
            }
            if (SensitiveHitNotifyRecordService.RECORD_TYPE_REPLY_TIMEOUT.equals(v.getRecordType())) {
                s.setTimeoutCount(s.getTimeoutCount() + 1);
                if (v.getOvertimeMinutes() != null
                        && (s.getMaxOvertimeMinutes() == null || v.getOvertimeMinutes() > s.getMaxOvertimeMinutes())) {
                    s.setMaxOvertimeMinutes(v.getOvertimeMinutes());
                }
            } else if (SensitiveHitNotifyRecordService.RECORD_TYPE_SENSITIVE_HIT.equals(v.getRecordType())) {
                s.setSensitiveCount(s.getSensitiveCount() + 1);
            }
            s.setTotalCount(s.getTotalCount() + 1);
        }
        // 群名含「客诉」的整群剔除（按最终群名判断，口径与群告警清单导出一致）
        byGroup.values().removeIf(g -> g.getGroupName() != null && g.getGroupName().contains("客诉"));
        return byGroup.values().stream()
                .sorted(java.util.Comparator
                        .comparingLong(GroupAlertStats::getTotalCount).reversed()
                        .thenComparing(java.util.Comparator
                                .comparingLong(GroupAlertStats::getTimeoutCount).reversed())
                        .thenComparing(java.util.Comparator.comparing(
                                GroupAlertStats::getLastAlertTime,
                                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))))
                .collect(Collectors.toList());
    }

    private static boolean isBlank(String s) {
        return s == null || s.isEmpty();
    }

    /** 导出按群统计为 xlsx（与明细导出一致的风格）。 */
    @GetMapping("/group-stats/export")
    public ResponseEntity<byte[]> groupStatsExport(
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String recordType,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String branchId,
            @RequestParam(required = false) String replied,
            @RequestParam(required = false) LocalDate startDate,
            @RequestParam(required = false) LocalDate endDate) {
        try {
            List<String> corpIds = resolveBranchCorpIds(branchId);
            List<NotifyRecordView> all =
                    notifyRecordService.readRecords(corpIds, corpid, recordType, startDate, endDate, keyword, replied);
            List<GroupAlertStats> items = buildGroupStats(all);

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (Workbook wb = new XSSFWorkbook()) {
                Sheet sheet = wb.createSheet("按群统计");
                CellStyle headerStyle = wb.createCellStyle();
                Font headerFont = wb.createFont();
                headerFont.setBold(true);
                headerStyle.setFont(headerFont);

                Row header = sheet.createRow(0);
                for (int i = 0; i < GROUP_EXPORT_HEADERS.length; i++) {
                    Cell c = header.createCell(i);
                    c.setCellValue(GROUP_EXPORT_HEADERS[i]);
                    c.setCellStyle(headerStyle);
                }

                for (int i = 0; i < items.size(); i++) {
                    GroupAlertStats g = items.get(i);
                    Row r = sheet.createRow(i + 1);
                    r.createCell(0).setCellValue(i + 1);
                    r.createCell(1).setCellValue(nvl(g.getGroupName()));
                    r.createCell(2).setCellValue(nvl(g.getTenantName()));
                    r.createCell(3).setCellValue(g.getTimeoutCount());
                    r.createCell(4).setCellValue(g.getSensitiveCount());
                    r.createCell(5).setCellValue(g.getTotalCount());
                    r.createCell(6).setCellValue(nvl(g.getFirstAlertTime()));
                    r.createCell(7).setCellValue(nvl(g.getLastAlertTime()));
                    r.createCell(8).setCellValue(g.getMaxOvertimeMinutes() != null
                            ? String.valueOf(g.getMaxOvertimeMinutes()) : "");
                }
                for (int i = 0; i < GROUP_EXPORT_HEADERS.length; i++) {
                    sheet.setColumnWidth(i, 20 * 256);
                }
                wb.write(baos);
            }

            String fileName = "notify_group_stats_" + LocalDate.now() + ".xlsx";
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(baos.toByteArray());
        } catch (IOException e) {
            log.error("[告警记录] 按群统计导出失败", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    private static String typeText(String recordType) {
        if (SensitiveHitNotifyRecordService.RECORD_TYPE_REPLY_TIMEOUT.equals(recordType)) {
            return "超时未回复";
        }
        if (SensitiveHitNotifyRecordService.RECORD_TYPE_SENSITIVE_HIT.equals(recordType)) {
            return "敏感词命中";
        }
        return recordType == null ? "" : recordType;
    }

    /** 回复状态展示：敏感词记录不参与闭环统计，显示「—」。 */
    private static String repliedText(Boolean replied) {
        if (replied == null) {
            return "—";
        }
        return replied ? "已回复" : "未回复";
    }

    /**
     * 解析当前登录用户可见的企业 corpid 集合（服务端强制隔离）。
     * 与会话存档、客户群监控完全一致：超管未指定分公司时返回 {@code null}（不限制）。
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
