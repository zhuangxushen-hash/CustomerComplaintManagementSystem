package com.tencent.service;

import com.tencent.db.LocalDbService;
import com.tencent.dto.NotifyRecordView;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 企微应用消息通知的本地流水（敏感词 / 超时未回复等）：在配置目录下按企业 {@code corpid} 各一个 JSON Lines 文件追加（{@code {corpid}_notify.jsonl}）。
 */
@Slf4j
@Service
public class SensitiveHitNotifyRecordService {

    private static final String NOTIFY_JSONL_SUFFIX = "_notify.jsonl";
    /** {@code recordType} 取值：敏感词告警 */
    public static final String RECORD_TYPE_SENSITIVE_HIT = "sensitive_hit";

    /** {@code recordType} 取值：客户群超时未跟 */
    public static final String RECORD_TYPE_REPLY_TIMEOUT = "reply_timeout";

    /**
     * {@code recordType} 取值：超时告警闭环事件（员工首次回复）。
     * <p>与告警行同文件追加，通过 {@code roomId + customerLastMsgEpochMs} 关联；
     * 查询时会被聚合成告警记录的「已回复/响应时长」字段，不单独出现在列表里。</p>
     */
    public static final String RECORD_TYPE_REPLY_CLOSED = "reply_closed";

    /** 归档行 {@code time} 字段所用的时区。 */
    private static final ZoneId STORAGE_ZONE = ZoneId.systemDefault();

    private static final DateTimeFormatter RECORD_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 超时时长计算上限（7 天），超出视为时钟异常或脏数据，不做标注。 */
    private static final long MAX_OVERTIME_MS = 7L * 24 * 60 * 60 * 1000;

    private final ObjectMapper objectMapper;

    /** 相对于进程工作目录，默认 {@code data/sensitive-notify-records} */
    private final Path recordsBaseDir;

    /** {@code <=0} 时不做按天裁剪 */
    private final int retentionDays;

    private final LocalDbService localDbService;

    /** 闭环统计生效起始日（含），早于该日的超时告警视为「无闭环数据」。 */
    private final String closureSinceDate;

    public SensitiveHitNotifyRecordService(
            ObjectMapper objectMapper,
            LocalDbService localDbService,
            @Value("${wework.sensitive-notify.records-dir:data/sensitive-notify-records}") String recordsDir,
            @Value("${wework.sensitive-notify.retention-days:1}") int retentionDays,
            @Value("${wework.sensitive-notify.closure-since:2026-11-24}") String closureSinceDate) {
        this.objectMapper = objectMapper;
        this.localDbService = localDbService;
        this.recordsBaseDir = Path.of(recordsDir);
        this.retentionDays = retentionDays;
        this.closureSinceDate = closureSinceDate == null ? "" : closureSinceDate.trim();
    }

    /**
     * 删除早于「当前时刻 − retentionDays」的归档行（依据每行 JSON 字段 {@code time}：{@code yyyy-MM-dd HH:mm:ss}，进程默认时区解析）。
     */
    public void pruneRecordsOlderThanRetention() {
        if (retentionDays <= 0) {
            return;
        }
        if (!Files.isDirectory(recordsBaseDir)) {
            return;
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));
        try (Stream<Path> stream = Files.list(recordsBaseDir)) {
            stream.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(NOTIFY_JSONL_SUFFIX))
                    .forEach(path -> pruneOneFile(path.getFileName().toString(), cutoff));
        } catch (IOException e) {
            log.warn("[通知归档] 扫描流水目录失败 dir={}", recordsBaseDir.toAbsolutePath(), e);
        }
    }

    private void pruneOneFile(String fileName, Instant cutoff) {
        Path path = recordsBaseDir.resolve(fileName);
        List<String> lines;
        try {
            lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("[通知归档] 读取流水文件失败 path={}", path.toAbsolutePath(), e);
            return;
        }
        if (lines.isEmpty()) {
            return;
        }
        List<String> kept = new ArrayList<>(lines.size());
        int dropped = 0;
        for (String line : lines) {
            if (line == null || line.isBlank()) {
                continue;
            }
            if (keepLine(line, cutoff)) {
                kept.add(line);
            } else {
                dropped++;
            }
        }
        if (dropped == 0) {
            return;
        }
        try {
            localDbService.rewriteJsonl(recordsBaseDir, fileName, kept);
            log.info("[通知归档] 已按保留 {} 天裁剪文件 {} 删除{}行", retentionDays, fileName, dropped);
        } catch (IOException e) {
            log.warn("[通知归档] 重写流水文件失败 path={}", path.toAbsolutePath(), e);
        }
    }

    private boolean keepLine(String jsonLine, Instant cutoff) {
        try {
            JsonNode root = objectMapper.readTree(jsonLine);
            if (root == null || !root.hasNonNull("time")) {
                return true;
            }
            String timeStr = root.get("time").asText();
            if (timeStr == null || timeStr.isBlank()) {
                return true;
            }
            LocalDateTime ldt = LocalDateTime.parse(timeStr.trim(), RECORD_TIME_FMT);
            Instant recordInstant = ldt.atZone(STORAGE_ZONE).toInstant();
            return !recordInstant.isBefore(cutoff);
        } catch (JsonProcessingException | DateTimeParseException e) {
            log.debug("[通知归档] 无法解析行日期，保留该行：{}", e.getMessage());
            return true;
        }
    }

    /**
     * 在一次「发送应用消息」调用完成之后追加一行记录（仅成功时写入；失败不落库）。
     */
    public void appendAfterNotifyAttempt(String tenantName, String corpid, String roomId, String groupName, List<String> hits,
                                         String textSummary, long seq, String msgid, List<String> notifyUserIds, boolean notifySendOk) {
        if (!notifySendOk) {
            return;
        }
        try {
            String line = buildLineJson(RECORD_TYPE_SENSITIVE_HIT, tenantName, corpid, roomId, groupName, hits, textSummary, seq,
                            msgid, notifyUserIds, notifySendOk, 0, 0L);
            appendLineToCorpFile(corpid, line);
        } catch (Exception e) {
            log.warn("[通知归档] 写入失败 企业={} roomid={} 路径前缀={}", tenantName, roomId, recordsBaseDir, e);
        }
    }

    /** 超时未回复提醒一次「发送应用消息」成功后的归档行（失败不写）。 */
    public void appendReplyTimeoutNotify(String tenantName, String corpid, String roomId, String groupName, int replyTimeoutMinutes,
                                         long customerLastMsgEpochMs, String customerMsgid, long customerSeq, String customerLastContentPreview,
                                         List<String> notifyUserIds, boolean notifySendOk) {
        if (!notifySendOk) {
            return;
        }
        try {
            String line = buildLineJson(RECORD_TYPE_REPLY_TIMEOUT, tenantName, corpid, roomId, groupName, List.of(),
                            customerLastContentPreview != null ? customerLastContentPreview : "",
                            customerSeq, customerMsgid, notifyUserIds, notifySendOk, replyTimeoutMinutes, customerLastMsgEpochMs);

            appendLineToCorpFile(corpid, line);
        } catch (Exception e) {
            log.warn("[通知归档][reply_timeout] 写入失败 企业={} roomid={} 路径前缀={}", tenantName, roomId, recordsBaseDir, e);
        }
    }

    /**
     * 超时告警闭环事件：员工首次在群内发言。
     * <p>与告警行同文件追加（{@code reply_closed}），查询时按 {@code roomId + customerLastMsgEpochMs} 关联。</p>
     *
     * @param customerLastMsgEpochMs 客户末条消息时间（关联键，来自告警时的 pending 状态）
     * @param alertEpochMs           告警发出时间；{@code <=0} 表示旧状态未记录，响应时长回退为「客户末条 → 回复」
     * @param repliedAtEpochMs       员工回复消息时间
     */
    public void appendReplyClosed(String tenantName, String corpid, String roomId, long customerLastMsgEpochMs,
                                  long alertEpochMs, long repliedAtEpochMs) {
        if (roomId == null || roomId.isBlank() || customerLastMsgEpochMs <= 0 || repliedAtEpochMs <= 0) {
            return;
        }
        try {
            // 响应时长：优先从告警发出算起（业务口径）；旧状态无告警时间时回退到客户末条
            long latencyBaseMs = alertEpochMs > 0 ? alertEpochMs : customerLastMsgEpochMs;
            ObjectNode root = objectMapper.createObjectNode();
            root.put("recordType", RECORD_TYPE_REPLY_CLOSED);
            root.put("time", ZonedDateTime.now(STORAGE_ZONE).format(RECORD_TIME_FMT));
            root.put("tenantName", nullToEmpty(tenantName));
            root.put("corpid", nullToEmpty(corpid));
            root.put("roomId", roomId.trim());
            root.put("customerLastMsgEpochMs", customerLastMsgEpochMs);
            root.put("alertEpochMs", Math.max(0L, alertEpochMs));
            root.put("repliedAtEpochMs", repliedAtEpochMs);
            root.put("replyLatencyMinutes", Math.max(0L, (repliedAtEpochMs - latencyBaseMs) / 60000L));
            if (alertEpochMs > 0) {
                // 告警时已超时时长：客户末条 → 告警发出（应约等于 SLA 阈值 + 检测周期漂移）
                root.put("overtimeMinutes", Math.max(0L, (alertEpochMs - customerLastMsgEpochMs) / 60000L));
            }
            appendLineToCorpFile(corpid, objectMapper.writeValueAsString(root));
        } catch (Exception e) {
            log.warn("[通知归档][reply_closed] 写入失败 企业={} roomid={} 路径前缀={}", tenantName, roomId, recordsBaseDir, e);
        }
    }

    private String buildLineJson(String recordType, String tenantName, String corpid, String roomId, String groupName, List<String> hits,
                                 String textSummary, long seq, String msgid, List<String> notifyUserIds, boolean notifySendOk,
                                 int replyTimeoutMinutes, long customerLastMsgEpochMs) throws JsonProcessingException {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("recordType", recordType);
        root.put("time", ZonedDateTime.now(STORAGE_ZONE).format(RECORD_TIME_FMT));
        root.put("tenantName", nullToEmpty(tenantName));
        root.put("corpid", nullToEmpty(corpid));
        root.put("roomId", nullToEmpty(roomId));
        root.put("groupName", nullToEmpty(groupName));
        root.put("seq", seq);
        root.put("msgid", nullToEmpty(msgid));
        root.put("notifySendOk", notifySendOk);
        root.put("textSummary", nullToEmpty(textSummary));
        if (RECORD_TYPE_REPLY_TIMEOUT.equals(recordType)) {
            root.put("replyTimeoutMinutes", replyTimeoutMinutes);
            root.put("customerLastMsgEpochMs", customerLastMsgEpochMs);
        }

        ArrayNode hitArr = root.putArray("hits");
        if (hits != null) {
            for (String h : hits) {
                if (h != null && !h.isBlank()) {
                    hitArr.add(h.trim());
                }
            }
        }
        ArrayNode userArr = root.putArray("notifyUserIds");
        if (notifyUserIds != null) {
            for (String u : notifyUserIds) {
                if (u != null && !u.isBlank()) {
                    userArr.add(u.trim());
                }
            }
        }
        return objectMapper.writeValueAsString(root);
    }

    private void appendLineToCorpFile(String corpid, String jsonLine) throws IOException {
        localDbService.appendJsonl(recordsBaseDir, corpNotifyFilename(corpid), jsonLine);
    }

    /** 文件名：{@code <corpid>_notify.jsonl}，路径非法字符剔除。 */
    private static String corpNotifyFilename(String corpid) {
        String safe = sanitizeFileSegment(corpid);
        return (safe.isEmpty() ? "unknown" : safe) + "_notify.jsonl";
    }

    private static String sanitizeFileSegment(String id) {
        if (id == null || id.isBlank()) {
            return "";
        }
        return id.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    // ==================== 查询（供「告警记录」页面 / 导出使用） ====================

    /**
     * 读取告警流水并按需过滤，按时间倒序返回。
     * <p>数据来自本地 JSON Lines 文件（按 corpid 分文件），不是数据库；
     * 因此不依赖 archive-db，任何部署形态下都可查。</p>
     *
     * @param corpIds   分公司隔离后的可见 corpid 集合；{@code null} 表示不限制（超管）
     * @param corpid    指定单个企业（可选）
     * @param recordType 记录类型：{@code sensitive_hit} / {@code reply_timeout}；为空表示全部
     * @param from      起始日期（含），为空不限
     * @param to        结束日期（含），为空不限
     * @param keyword   群名关键字（忽略大小写），为空不限
     * @param repliedFilter 闭环筛选：{@code "yes"} 仅已回复 / {@code "no"} 仅未回复 / 其他或空表示不限；
     *                      历史无闭环数据的记录在任一筛选下都不返回
     */
    public List<NotifyRecordView> readRecords(List<String> corpIds, String corpid, String recordType,
                                              LocalDate from, LocalDate to, String keyword, String repliedFilter) {
        List<NotifyRecordView> result = new ArrayList<>();
        if (!Files.isDirectory(recordsBaseDir)) {
            return result;
        }
        Map<String, NotifyRecordView> closures = new HashMap<>();
        List<Path> files;
        try (Stream<Path> stream = Files.list(recordsBaseDir)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(NOTIFY_JSONL_SUFFIX))
                    .filter(p -> corpIdAllowed(corpIds, corpid, corpidOfFile(p.getFileName().toString())))
                    .collect(Collectors.toList());
        } catch (IOException e) {
            log.warn("[通知归档] 扫描流水目录失败 dir={}", recordsBaseDir.toAbsolutePath(), e);
            return result;
        }

        String fromTime = from != null ? from + " 00:00:00" : null;
        String toTime = to != null ? to + " 23:59:59" : null;
        String kw = keyword == null || keyword.isBlank() ? null : keyword.trim().toLowerCase(Locale.ROOT);

        for (Path path : files) {
            List<String> lines;
            try {
                lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            } catch (IOException e) {
                log.warn("[通知归档] 读取流水失败 path={}", path.toAbsolutePath(), e);
                continue;
            }
            for (String line : lines) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                NotifyRecordView view;
                try {
                    view = objectMapper.readValue(line, NotifyRecordView.class);
                } catch (IOException e) {
                    continue; // 跳过损坏行，不影响整体查询
                }
                if (view == null || view.getTime() == null) {
                    continue;
                }
                // 纵深防御：行内 corpid 也必须命中分公司白名单（防止脏数据内容 corpid 与文件名不一致时越权）
                if (corpIds != null
                        && corpIds.stream().noneMatch(c -> c != null && c.equalsIgnoreCase(view.getCorpid()))) {
                    continue;
                }
                if (corpid != null && !corpid.isBlank() && !corpid.equalsIgnoreCase(view.getCorpid())) {
                    continue;
                }
                // 闭环事件行（reply_closed）：收集后与告警行聚合，不单独出现在列表里
                if (RECORD_TYPE_REPLY_CLOSED.equals(view.getRecordType())) {
                    if (view.getRoomId() != null && view.getCustomerLastMsgEpochMs() != null) {
                        closures.put(closureKey(view.getRoomId(), view.getCustomerLastMsgEpochMs()), view);
                    }
                    continue;
                }
                if (recordType != null && !recordType.isBlank() && !recordType.equals(view.getRecordType())) {
                    continue;
                }
                if (fromTime != null && view.getTime().compareTo(fromTime) < 0) {
                    continue;
                }
                if (toTime != null && view.getTime().compareTo(toTime) > 0) {
                    continue;
                }
                if (kw != null) {
                    String gn = view.getGroupName() == null ? "" : view.getGroupName().toLowerCase(Locale.ROOT);
                    if (!gn.contains(kw)) {
                        continue;
                    }
                }
                result.add(view);
            }
        }
        applyClosures(result, closures);
        if (repliedFilter != null && !repliedFilter.isBlank()) {
            Boolean want = "yes".equalsIgnoreCase(repliedFilter.trim()) ? Boolean.TRUE
                    : "no".equalsIgnoreCase(repliedFilter.trim()) ? Boolean.FALSE : null;
            if (want != null) {
                List<NotifyRecordView> filtered = new ArrayList<>(result.size());
                for (NotifyRecordView v : result) {
                    if (want.equals(v.getReplied())) {
                        filtered.add(v);
                    }
                }
                result = filtered;
            }
        }
        // time 为 "yyyy-MM-dd HH:mm:ss"，字典序即时间序，倒序排列即可
        result.sort(Comparator.comparing(NotifyRecordView::getTime).reversed());
        return result;
    }

    /**
     * 把闭环事件聚合到超时告警记录上。
     * <p>覆盖起始日之前的记录保留 {@code replied=null}（历史无闭环数据，页面显示「—」），
     * 避免历史数据被误算成「未回复」拉低闭环率。</p>
     */
    private void applyClosures(List<NotifyRecordView> records, Map<String, NotifyRecordView> closures) {
        for (NotifyRecordView view : records) {
            if (!RECORD_TYPE_REPLY_TIMEOUT.equals(view.getRecordType()) || view.getCustomerLastMsgEpochMs() == null) {
                continue;
            }
            // 超时时长：告警行 time 即告警发出时刻，与客户末条之差 = 告警时已超时多久（未回复的记录同样标注）
            long alertMsFromRow = parseRecordTimeMs(view.getTime());
            long overtimeMs = alertMsFromRow - view.getCustomerLastMsgEpochMs();
            // 上限 7 天：防止时钟异常或脏数据算出失真数值
            if (overtimeMs > 0 && overtimeMs <= MAX_OVERTIME_MS) {
                view.setOvertimeMinutes(overtimeMs / 60000L);
                view.setAlertTime(view.getTime());
            }

            NotifyRecordView closure = closures.get(closureKey(view.getRoomId(), view.getCustomerLastMsgEpochMs()));
            if (closure == null) {
                if (hasClosureCoverage(view.getTime())) {
                    view.setReplied(false);
                }
                continue;
            }
            view.setReplied(true);
            if (closure.getRepliedAtEpochMs() != null) {
                view.setRepliedAt(Instant.ofEpochMilli(closure.getRepliedAtEpochMs())
                        .atZone(STORAGE_ZONE).format(RECORD_TIME_FMT));
            } else {
                view.setRepliedAt(closure.getRepliedAt());
            }
            if (closure.getAlertEpochMs() != null && closure.getAlertEpochMs() > 0) {
                view.setAlertTime(Instant.ofEpochMilli(closure.getAlertEpochMs())
                        .atZone(STORAGE_ZONE).format(RECORD_TIME_FMT));
                view.setOvertimeMinutes(Math.max(0L, (closure.getAlertEpochMs() - view.getCustomerLastMsgEpochMs()) / 60000L));
            }
            view.setReplyLatencyMinutes(closure.getReplyLatencyMinutes());
        }
    }

    private static long parseRecordTimeMs(String recordTime) {
        if (recordTime == null || recordTime.isBlank()) {
            return 0L;
        }
        try {
            return LocalDateTime.parse(recordTime.trim(), RECORD_TIME_FMT)
                    .atZone(STORAGE_ZONE).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            return 0L;
        }
    }

    /** 记录时间是否落在闭环统计生效期（{@code closure-since} 当日 00:00 起）。 */
    private boolean hasClosureCoverage(String recordTime) {
        if (closureSinceDate.isBlank()) {
            return true;
        }
        return recordTime != null && recordTime.compareTo(closureSinceDate + " 00:00:00") >= 0;
    }

    private static String closureKey(String roomId, Long customerLastMsgEpochMs) {
        return (roomId == null ? "" : roomId) + "@" + customerLastMsgEpochMs;
    }

    /** 文件名 {@code <corpid>_notify.jsonl} → corpid。 */
    private static String corpidOfFile(String fileName) {
        return fileName.substring(0, fileName.length() - NOTIFY_JSONL_SUFFIX.length());
    }

    /**
     * 判断该文件所属企业是否在可见范围内（服务端强制隔离，前端参数不可绕过）。
     * <p>
     * <b>顺序很关键</b>：先校验分公司白名单 {@code corpIds}，再用请求 corpid 做白名单内的进一步精确筛选。
     * 旧实现把 corpid 放在最前面直接 return，导致前端传任意 corpid 即可跳过分公司隔离（越权）。
     * </p>
     * <ul>
     *   <li>{@code corpIds == null}：超管、未限制分公司，此时 corpid 参数可自由精确筛选。</li>
     *   <li>{@code corpIds != null}：文件 corpid 必须命中白名单；否则无论 corpid 参数是什么都拒绝。</li>
     * </ul>
     */
    private static boolean corpIdAllowed(List<String> corpIds, String corpid, String fileCorpid) {
        // 第一层（强制）：分公司可见白名单。corpIds 为空集合 = 严格无可见企业，直接拒绝所有文件。
        if (corpIds != null
                && corpIds.stream().noneMatch(c -> c != null && c.equalsIgnoreCase(fileCorpid))) {
            return false;
        }
        // 第二层（可选）：在白名单范围内按指定 corpid 精确筛选。
        if (corpid != null && !corpid.isBlank()) {
            return corpid.equalsIgnoreCase(fileCorpid);
        }
        return true;
    }

    /** 该流水目录是否存在（供前端提示「暂无数据」时区分目录缺失）。 */
    public boolean hasRecordsDir() {
        return Files.isDirectory(recordsBaseDir);
    }

    /** 保留天数配置（供页面提示）。 */
    public int getRetentionDays() {
        return retentionDays;
    }

    /** 命中敏感词列表转展示文本。 */
    public static String hitsToText(List<String> hits) {
        if (hits == null || hits.isEmpty()) {
            return "";
        }
        return String.join("、", hits.stream().filter(Objects::nonNull).collect(Collectors.toList()));
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
