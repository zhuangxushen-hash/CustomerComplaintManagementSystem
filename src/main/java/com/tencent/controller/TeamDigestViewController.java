package com.tencent.controller;

import com.tencent.dto.NotifyRecordView;
import com.tencent.entity.TeamDigestSnapshot;
import com.tencent.service.SensitiveHitNotifyRecordService;
import com.tencent.service.TeamDigestOAuthService;
import com.tencent.service.TeamDigestSnapshotService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 团队播报榜单 H5 的免登录接口（企微内置浏览器打开，无后台 token）。
 *
 * <p>前缀用根路径 {@code /digest-api/**}（不在 /api/** 下，天然绕过登录拦截器），
 * 与点击进群的 {@code /jump-api/**} 同一套路；安全性靠 OAuth code 换 userid 且必须与快照收件人一致。</p>
 *
 * <p>部署：不同企业用各自可信域名 + nginx 反代到本机 8866（与 group-jump 一致）。</p>
 */
@Slf4j
@RestController
@RequestMapping("/digest-api")
public class TeamDigestViewController {

    private final TeamDigestSnapshotService snapshotService;
    private final TeamDigestOAuthService oauthService;
    private final SensitiveHitNotifyRecordService notifyRecordService;

    public TeamDigestViewController(TeamDigestSnapshotService snapshotService,
                                    TeamDigestOAuthService oauthService,
                                    SensitiveHitNotifyRecordService notifyRecordService) {
        this.snapshotService = snapshotService;
        this.oauthService = oauthService;
        this.notifyRecordService = notifyRecordService;
    }

    /** 生成 OAuth 静默授权跳转地址（redirect_uri 由 H5 传当前页 URL）。 */
    @GetMapping("/oauth-url")
    public ResponseEntity<Map<String, Object>> oauthUrl(
            @RequestParam(required = false) String corp,
            @RequestParam(required = false) String redirect,
            @RequestParam(required = false) String s) {
        Map<String, Object> body = new HashMap<>();
        if (!StringUtils.hasText(corp) || !StringUtils.hasText(redirect)) {
            body.put("code", -1);
            body.put("message", "corp 与 redirect 必填");
            return ResponseEntity.badRequest().body(body);
        }
        String url = oauthService.buildOauthUrl(corp.trim(), redirect, s);
        if (url == null) {
            body.put("code", -1);
            body.put("message", "企业未登记或未配置应用消息凭据");
            return ResponseEntity.status(403).body(body);
        }
        body.put("code", 0);
        body.put("url", url);
        return ResponseEntity.ok(body);
    }

    /**
     * 校验 OAuth code + 读取榜单快照。首次进入（无 code）由 H5 先走 oauth-url；
     * 回调带 code/state 后调本接口，后端换 userid 并与快照收件人比对，通过才返回数据。
     */
    @GetMapping("/view")
    public ResponseEntity<Map<String, Object>> view(
            @RequestParam(required = false) String corp,
            @RequestParam(required = false) String s,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String session) {
        Map<String, Object> body = new HashMap<>();
        TeamDigestSnapshot snapshot;
        if ("latest".equalsIgnoreCase(s == null ? "" : s.trim())) {
            if (!StringUtils.hasText(corp)) {
                body.put("code", -1);
                body.put("message", "corp 必填");
                return ResponseEntity.badRequest().body(body);
            }
            String wantType = normalizeType(type);
            snapshot = wantType == null
                    ? snapshotService.loadLatest(corp.trim())
                    : snapshotService.loadLatestByType(corp.trim(), wantType);
            if (snapshot == null) {
                body.put("code", -1);
                body.put("message", "本期尚未生成");
                body.put("emptyPeriod", true);
                return ResponseEntity.status(404).body(body);
            }
        } else {
            snapshot = snapshotService.load(s);
        }
        if (snapshot == null) {
            body.put("code", -1);
            body.put("message", "快照不存在或已过期，请查看最新播报消息");
            return ResponseEntity.status(404).body(body);
        }
        if (!StringUtils.hasText(corp) || !corp.trim().equalsIgnoreCase(snapshot.getCorpid())) {
            body.put("code", -1);
            body.put("message", "企业不匹配");
            return ResponseEntity.status(403).body(body);
        }
        String userid;
        String sessionToken = null;
        if (StringUtils.hasText(code)) {
            userid = oauthService.resolveAndAuthorize(corp.trim(), code, state, snapshot);
            if (userid != null) {
                sessionToken = oauthService.issueSession(corp.trim(), userid);
            }
        } else {
            // 固定链接内切周期 tab：复用已授权会话，不重走企微 OAuth
            userid = oauthService.verifySession(corp.trim(), session);
        }
        if (userid == null) {
            body.put("code", -1);
            body.put("message", "请在本企业微信内打开（仅本企业成员可查看）");
            return ResponseEntity.status(403).body(body);
        }
        body.put("code", 0);
        body.put("userid", userid);
        if (sessionToken != null) {
            body.put("session", sessionToken);
        }
        body.put("data", snapshot);
        return ResponseEntity.ok(body);
    }

    private static String normalizeType(String type) {
        if (!StringUtils.hasText(type)) {
            return null;
        }
        String t = type.trim().toUpperCase(java.util.Locale.ROOT);
        return "DAILY".equals(t) || "WEEKLY".equals(t) || "MONTHLY".equals(t) ? t : null;
    }

    /**
     * 下沉明细：按群主（或单个群 roomId）看该快照窗口内的超时+敏感词逐条明细，合并时间线按时间倒序。
     * 鉴权复用 view 已解析的 userid（code 一次性不可复用），仅快照收件人可看。
     *
     * @param owner  群主 userid；__UNASSIGNED__ 表示「未交接」（无主/离职群）
     * @param roomId 单个群 roomId（未交接群 tab 里点单个群名时用），优先于 owner
     */
    @GetMapping("/detail")
    public ResponseEntity<Map<String, Object>> detail(
            @RequestParam(required = false) String corp,
            @RequestParam(required = false) String s,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String owner,
            @RequestParam(required = false) String roomId,
            @RequestParam(required = false) String userid) {
        Map<String, Object> body = new HashMap<>();
        TeamDigestSnapshot snapshot;
        if ("latest".equalsIgnoreCase(s == null ? "" : s.trim())) {
            if (!StringUtils.hasText(corp)) {
                body.put("code", -1);
                body.put("message", "corp 必填");
                return ResponseEntity.badRequest().body(body);
            }
            String wantType = normalizeType(type);
            snapshot = wantType == null
                    ? snapshotService.loadLatest(corp.trim())
                    : snapshotService.loadLatestByType(corp.trim(), wantType);
            if (snapshot == null) {
                body.put("code", -1);
                body.put("message", "暂无播报数据");
                return ResponseEntity.status(404).body(body);
            }
        } else {
            snapshot = snapshotService.load(s);
        }
        if (snapshot == null) {
            body.put("code", -1);
            body.put("message", "快照不存在或已过期，请查看最新播报");
            return ResponseEntity.status(404).body(body);
        }
        if (!StringUtils.hasText(corp) || !corp.trim().equalsIgnoreCase(snapshot.getCorpid())) {
            body.put("code", -1);
            body.put("message", "企业不匹配");
            return ResponseEntity.status(403).body(body);
        }
        if (!oauthService.authorizeByUserid(corp, userid, snapshot)) {
            body.put("code", -1);
            body.put("message", "请在本企业微信内打开（仅本企业成员可查看）");
            return ResponseEntity.status(403).body(body);
        }
        if (snapshot.getRoomOwners() == null || snapshot.getRoomOwners().isEmpty()) {
            body.put("code", -1);
            body.put("message", "该快照不支持明细，请查看最新播报");
            return ResponseEntity.ok(body);
        }
        boolean byRoom = StringUtils.hasText(roomId);
        boolean byOwner = StringUtils.hasText(owner);
        if (!byRoom && !byOwner) {
            body.put("code", -1);
            body.put("message", "缺少 owner 或 roomId 参数");
            return ResponseEntity.badRequest().body(body);
        }

        // 目标 roomId 集合
        Set<String> targetRooms;
        if (byRoom) {
            targetRooms = java.util.Collections.singleton(roomId.trim());
        } else {
            boolean unassigned = "__UNASSIGNED__".equals(owner);
            targetRooms = snapshot.getRoomOwners().stream()
                    .filter(ro -> unassigned
                            ? ro.isLeft() || !StringUtils.hasText(ro.getUserid())
                            : owner.trim().equalsIgnoreCase(ro.getUserid()))
                    .map(TeamDigestSnapshot.RoomOwner::getRoomId)
                    .collect(Collectors.toSet());
        }

        // 快照窗口：from/to 为 yyyy-MM-dd，按日期含首尾读流水
        LocalDate from;
        LocalDate to;
        try {
            from = LocalDate.parse(snapshot.getFrom());
            to = LocalDate.parse(snapshot.getTo());
        } catch (DateTimeParseException e) {
            body.put("code", -1);
            body.put("message", "快照窗口格式异常");
            return ResponseEntity.ok(body);
        }
        List<NotifyRecordView> records = notifyRecordService.readRecords(null, corp.trim(), null, from, to, null, null);
        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> alertedRoomIds = new java.util.HashSet<>();
        Set<String> repliedRoomIds = new java.util.HashSet<>();
        Set<String> sensitiveRoomIds = new java.util.HashSet<>();
        for (NotifyRecordView v : records) {
            if (!StringUtils.hasText(v.getRoomId()) || !targetRooms.contains(v.getRoomId().trim())) continue;
            String recordType = v.getRecordType();
            boolean sens = SensitiveHitNotifyRecordService.RECORD_TYPE_SENSITIVE_HIT.equals(recordType);
            boolean timeout = SensitiveHitNotifyRecordService.RECORD_TYPE_REPLY_TIMEOUT.equals(recordType);
            if (!sens && !timeout) continue;
            String rid = v.getRoomId().trim();
            if (timeout) {
                alertedRoomIds.add(rid);
                if (Boolean.TRUE.equals(v.getReplied())) repliedRoomIds.add(rid);
            }
            if (sens) sensitiveRoomIds.add(rid);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", sens ? "s" : "t");
            item.put("time", v.getTime());
            item.put("groupName", StringUtils.hasText(v.getGroupName()) ? v.getGroupName() : v.getRoomId());
            String txt = v.getTextSummary() == null ? "" : v.getTextSummary();
            item.put("textSummary", txt.length() > 80 ? txt.substring(0, 80) : txt);
            item.put("hits", sens ? v.getHits() : null);
            item.put("replyTimeoutMinutes", timeout ? v.getReplyTimeoutMinutes() : null);
            item.put("replied", timeout ? Boolean.TRUE.equals(v.getReplied()) : null);
            items.add(item);
        }
        items.sort(Comparator.comparing((Map<String, Object> it) -> String.valueOf(it.get("time"))).reversed());

        // 展示名：按群主取第一个匹配的名字；未交接固定名；单群取群名
        String ownerName;
        if (byRoom) {
            ownerName = items.isEmpty() ? "群明细" : String.valueOf(items.get(0).get("groupName"));
        } else if ("__UNASSIGNED__".equals(owner)) {
            ownerName = "未交接";
        } else {
            ownerName = snapshot.getRoomOwners().stream()
                    .filter(ro -> owner.trim().equalsIgnoreCase(ro.getUserid()) && StringUtils.hasText(ro.getName()))
                    .map(TeamDigestSnapshot.RoomOwner::getName)
                    .findFirst().orElse(owner);
        }
        // 活跃群数：目标群中统计周期内活跃的群（与顶部 4 格同口径，作率值分母）
        int activeRooms = 0;
        for (TeamDigestSnapshot.RoomOwner ro : snapshot.getRoomOwners()) {
            if (ro.isActive() && targetRooms.contains(ro.getRoomId())) activeRooms++;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ownerName", ownerName);
        data.put("window", snapshot.getFrom() + " ~ " + snapshot.getTo());
        data.put("items", items);
        data.put("stats", buildDetailStats(targetRooms.size(), activeRooms, alertedRoomIds.size(),
                repliedRoomIds.size(), sensitiveRoomIds.size()));
        body.put("code", 0);
        body.put("data", data);
        return ResponseEntity.ok(body);
    }

    /** 明细顶部 4 格：当前群主（或未交接/当前单群）维度的数字，统一由本次流水汇总。 */
    private Map<String, Object> buildDetailStats(int monitored, int activeRooms, int alerted, int replied,
                                                 int sensitive) {
        int denom = activeRooms > 0 ? activeRooms : monitored;
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("monitored", monitored);
        stats.put("activeRooms", activeRooms);
        stats.put("activeRate", monitored > 0 ? round1(activeRooms * 100d / monitored) : 0d);
        stats.put("alertedRooms", alerted);
        stats.put("repliedAlertRooms", replied);
        stats.put("alertRate", denom > 0 ? round1(alerted * 100d / denom) : 0d);
        stats.put("alertReplyRate", alerted > 0 ? round1(replied * 100d / alerted) : 0d);
        stats.put("sensitive", sensitive);
        stats.put("sensitiveRate", denom > 0 ? round1(sensitive * 100d / denom) : 0d);
        return stats;
    }

    private static double round1(double v) {
        return Math.round(v * 10d) / 10d;
    }
}
