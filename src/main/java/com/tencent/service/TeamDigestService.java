package com.tencent.service;

import com.tencent.config.TeamDigestProperties;
import com.tencent.db.ChatMessageArchiveDbService;
import com.tencent.db.ContactDirectoryDbService;
import com.tencent.db.CustomerGroupDbService;
import com.tencent.db.CustomerGroupRecord;
import com.tencent.db.RoomTeamDbService;
import com.tencent.dto.NotifyRecordView;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.TeamDigestRecipient;
import com.tencent.entity.TeamDigestSnapshot;
import com.tencent.entity.WeWorkConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 团队负责人工作日播报：按「团队维度」和「企微（全局）维度」汇总，企微应用消息正文只留核心数字 + 链接，
 * 完整榜单（群回复率榜 / 群主回复率榜 / 离职群主明细）落盘为快照，H5 页免登录（OAuth）读取。
 *
 * <p>口径（已与需求方确认）：</p>
 * <ul>
 *   <li>今日监控群数 = 所有客户群（customer_group 全表，不按活跃过滤）；</li>
 *   <li>超时未回复群数 = 统计窗口内产生 reply_timeout 且尚未闭环的群（corpid+roomid 去重）；</li>
 *   <li>活跃群数 = 统计周期内有聊天消息的监控群 ∪ 周期内有告警/敏感词记录的群；</li>
 *   <li>回复率 = (活跃群数 − 超时未回复群数) / 活跃群数（活跃群数不可用时回退监控群数）；</li>
 *   <li>违禁词群数 = 统计窗口内产生 sensitive_hit 的群（去重），只报群数；</li>
 *   <li>群回复率 = 该群窗口内已闭环超时告警 / 全部超时告警；无告警记 100%；按高→低排；</li>
 *   <li>群主回复率 = 按群主聚合，1 − 超时群数 / 群数；高→低；</li>
 *   <li>离职群主 = 群主 userid 非空、但不在通讯录 ww_user 中，附其名下群名明细。</li>
 * </ul>
 */
@Slf4j
@Service
public class TeamDigestService {

    private static final DateTimeFormatter SLOT_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter RANGE_DATE_FMT = DateTimeFormatter.ofPattern("MM/dd");
    private static final DateTimeFormatter SNAP_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    private static final int GROUP_RANK_TOP = 10;
    private static final int OWNER_RANK_TOP = 10;
    private static final int LEFT_DETAIL_TOP = 10;
    private static final int LEFT_GROUP_NAMES = 3;

    private final TeamDigestProperties props;
    private final GroupJumpHostResolver groupJumpHostResolver;
    private final TeamDigestRecipientService recipientService;
    private final WeWorkConfigService configService;
    private final BranchCompanyService branchService;
    private final WeWorkExternalContactClient messageClient;
    private final SensitiveHitNotifyRecordService notifyRecordService;
    private final TeamDigestSnapshotService snapshotService;
    private final CustomerGroupDbService groupDb;
    private final ContactDirectoryDbService directoryDb;
    private final RoomTeamDbService roomTeamDb;
    /** archive-db 未启用时 bean 不存在，用 ObjectProvider 取（拿不到则活跃群统计降级回监控群数） */
    private final ObjectProvider<ChatMessageArchiveDbService> chatArchiveProvider;

    public TeamDigestService(TeamDigestProperties props,
                             GroupJumpHostResolver groupJumpHostResolver,
                             TeamDigestRecipientService recipientService,
                             WeWorkConfigService configService,
                             BranchCompanyService branchService,
                             WeWorkExternalContactClient messageClient,
                             SensitiveHitNotifyRecordService notifyRecordService,
                             TeamDigestSnapshotService snapshotService,
                             CustomerGroupDbService groupDb,
                             ContactDirectoryDbService directoryDb,
                             RoomTeamDbService roomTeamDb,
                             ObjectProvider<ChatMessageArchiveDbService> chatArchiveProvider) {
        this.props = props;
        this.groupJumpHostResolver = groupJumpHostResolver;
        this.recipientService = recipientService;
        this.configService = configService;
        this.branchService = branchService;
        this.messageClient = messageClient;
        this.notifyRecordService = notifyRecordService;
        this.snapshotService = snapshotService;
        this.groupDb = groupDb;
        this.directoryDb = directoryDb;
        this.roomTeamDb = roomTeamDb;
        this.chatArchiveProvider = chatArchiveProvider;
    }

    /** 一条待发消息（预览与发送共用）。 */
    public record DigestMessage(String dimension, String corpid, String userid, String text) {}

    private static class Snapshot {
        final List<GroupInfo> groups = new ArrayList<>();
        /** 触发过 reply_timeout 且未闭环的群（旧 timeout 口径） */
        final Set<String> timeoutRooms = new HashSet<>();
        /** 窗口内触发过 reply_timeout 的【全部】群（含已回） */
        final Set<String> alertedRooms = new HashSet<>();
        /** 上述群里已闭环（replied=true）的群 */
        final Set<String> repliedAlertRooms = new HashSet<>();
        final Set<String> sensitiveRooms = new HashSet<>();
        /** 统计周期内活跃群（窗口内有聊天消息的监控群 ∪ 窗口内有告警/敏感词记录的群），key=corpid|roomid */
        final Set<String> activeRoomKeys = new HashSet<>();
        /** corpid|roomid → int[]{告警数, 已闭环数} */
        final Map<String, int[]> roomAlert = new HashMap<>();
    }

    private record GroupInfo(String corpid, String roomId, String groupName, String owner, String ownerName,
                             boolean ownerLeft, Set<String> deptChain) {}

    public void runAndSend(LocalDate from, LocalDate to, String label, LocalDateTime slot) {
        if (!props.isEnabled()) {
            log.info("[团队播报] 总开关关闭，跳过本次播报");
            return;
        }
        snapshotService.prune(props.getSnapshotRetentionDays());
        List<DigestMessage> messages = buildMessages(from, to, label, slot);
        int ok = 0;
        for (DigestMessage m : messages) {
            if (sendOne(m)) ok++;
        }
        log.info("[团队播报] {} 完成：生成 {} 条，发送成功 {} 条（窗口 {} ~ {}）",
                label, messages.size(), ok, from, to);
    }

    /** 预览：构建并落盘快照（链接可点开验证）但不发消息。 */
    public List<DigestMessage> preview(LocalDate from, LocalDate to, String label) {
        return buildMessages(from, to, label, LocalDateTime.now());
    }

    /**
     * 仅生成并落盘快照，不推企微消息（每日凌晨滚动生成周报/月报快照供固定链接查看）。
     */
    public void saveOnly(LocalDate from, LocalDate to, String label) {
        if (!props.isEnabled()) {
            return;
        }
        snapshotService.prune(props.getSnapshotRetentionDays());
        List<DigestMessage> messages = buildMessages(from, to, label, LocalDateTime.now());
        log.info("[团队播报] {} 快照已落盘：{} 份（窗口 {} ~ {}，不推送消息）",
                label, messages.size(), from, to);
    }

    /** 由播报标签推断快照周期类型：DAILY / WEEKLY / MONTHLY。 */
    public static String digestTypeOf(String label) {
        String l = label == null ? "" : label;
        if (l.contains("周报")) return "WEEKLY";
        if (l.contains("月报")) return "MONTHLY";
        return "DAILY";
    }

    /**
     * 手动发送指定企业的日报（不受总开关 enabled 限制，供运营手动补发/验证）。
     * 只发 messageTypes 含 DAILY、且配了专用凭据的企业；返回成功发送的条数。
     */
    public int sendOneCompany(String corpid, LocalDate from, LocalDate to, String label) {
        if (!StringUtils.hasText(corpid)) {
            return 0;
        }
        WeWorkConfig cfg = configService.findEnabledByCorpid(corpid.trim());
        if (cfg == null || !cfg.enabledMessageTypes().contains("DAILY") || !hasDigestCredential(cfg)) {
            log.warn("[团队播报] 手动发送跳过 corpid={}：企业未启用日报或未配专用凭据", corpid);
            return 0;
        }
        List<DigestMessage> messages = buildMessages(from, to, label, LocalDateTime.now());
        int ok = 0;
        for (DigestMessage m : messages) {
            if (corpid.trim().equals(m.corpid()) && sendOne(m)) {
                ok++;
            }
        }
        log.info("[团队播报] 手动发送完成 corpid={} 生成 {} 条 成功 {} 条（窗口 {} ~ {}）",
                corpid, messages.size(), ok, from, to);
        return ok;
    }

    private List<DigestMessage> buildMessages(LocalDate from, LocalDate to, String label, LocalDateTime slot) {
        List<DigestMessage> out = new ArrayList<>();
        Snapshot snap = computeSnapshot(from, to);
        if (snap.groups.isEmpty()) {
            log.warn("[团队播报] 无任何客户群数据，跳过（archive-db 是否启用？）");
            return out;
        }

        // 按企业分组：每位管理层一条，只含其所属企业的群（每个企业用自己的专用应用发）
        Map<String, List<GroupInfo>> groupsByCorp = snap.groups.stream()
                .collect(Collectors.groupingBy(GroupInfo::corpid));

        for (TeamDigestRecipient r : recipientService.listManagers()) {
            Route route = resolveRoute(r);
            if (route == null) {
                log.info("[团队播报] 管理层 userid={} 未命中通讯录/未配专用应用凭据，跳过", r.getUserid());
                continue;
            }
            List<GroupInfo> mine = groupsByCorp.getOrDefault(route.corpid(), java.util.Collections.emptyList());
            if (mine.isEmpty()) {
                log.info("[团队播报] 管理层 userid={} 所属企业 {} 无客户群，跳过", r.getUserid(), route.corpid());
                continue;
            }
            String corpName = StringUtils.hasText(route.cfg().getName()) ? route.cfg().getName() : route.corpid();
            out.add(buildOne("企业", corpName, route, r, "MANAGER",
                    computeMetrics(mine, snap), mine, snap, from, to, label, slot));
        }

        // 团队负责人（OWNER）维度本轮不生成：名单里先不填 OWNER。相关方法保留，后续要开再接回来。
        return out;
    }

    /** 落盘一份快照 + 生成消息正文（含两个跳转链接）。 */
    private DigestMessage buildOne(String dimension, String dimensionName, Route route,
                                   TeamDigestRecipient recipient, String role,
                                   Metrics m, List<GroupInfo> groups, Snapshot dataSnap,
                                   LocalDate from, LocalDate to, String label, LocalDateTime slot) {
        TeamDigestSnapshot snap = new TeamDigestSnapshot();
        snap.setId(snapshotService.newId(route.corpid()));
        snap.setLabel(label);
        snap.setDigestType(digestTypeOf(label));
        snap.setGeneratedAt(LocalDateTime.now().format(SNAP_FMT));
        snap.setFrom(from.toString());
        snap.setTo(to.toString());
        snap.setMonitored(m.monitored());
        snap.setTimeout(m.timeout());
        snap.setReplyRate(m.replyRate());
        snap.setSensitive(m.sensitive());
        snap.setLeftOwnerCount(m.leftOwners());
        snap.setActiveRooms(m.activeRooms());
        snap.setActiveRate(m.monitored() == 0 ? 0d : round1((double) m.activeRooms() * 100d / m.monitored()));
        // 该企业维度的预警/已回群数（从全局集合按本企业 roomId 过滤）
        int alerted = 0, repliedAlert = 0;
        for (GroupInfo g : groups) {
            String key = g.corpid() + "|" + g.roomId();
            if (dataSnap.alertedRooms.contains(key)) alerted++;
            if (dataSnap.repliedAlertRooms.contains(key)) repliedAlert++;
        }
        snap.setAlertedRooms(alerted);
        snap.setRepliedAlertRooms(repliedAlert);
        // 率值分母改用「统计周期内活跃群数」；活跃数据不可用(0)时退回监控群数，避免除零
        int denom = m.activeRooms() > 0 ? m.activeRooms() : m.monitored();
        snap.setAlertRate(denom == 0 ? 0d : round1((double) alerted * 100d / denom));
        snap.setAlertReplyRate(alerted == 0 ? 0d : round1((double) repliedAlert * 100d / alerted));
        snap.setSensitiveRate(denom == 0 ? 0d : round1((double) m.sensitive() * 100d / denom));
        snap.setDimension(dimension);
        snap.setDimensionName(dimensionName);
        // 鉴权用：H5 OAuth 拿到的 userid 必须等于收件人
        snap.setRecipientUserid(recipient.getUserid().trim());
        snap.setRecipientRole(role);
        snap.setCorpid(route.corpid());
        snap.setGroupRanking(buildGroupRanking(groups, dataSnap));
        snap.setOwnerRanking(buildOwnerRanking(m));
        snap.setSensitiveOwnerRanking(buildSensitiveRanking(m));
        snap.setLeftOwners(buildLeftOwners(groups));
        snap.setRoomOwners(buildRoomOwners(groups, dataSnap));
        snapshotService.save(snap);

        String text = render(label, from, to, slot, dimensionName, m, snap.getId(), route.corpid());
        return new DigestMessage(dimension, route.corpid(), recipient.getUserid().trim(), text);
    }

    private List<TeamDigestSnapshot.GroupRank> buildGroupRanking(List<GroupInfo> groups, Snapshot snap) {
        List<TeamDigestSnapshot.GroupRank> list = new ArrayList<>();
        for (GroupInfo g : groups) {
            String key = g.corpid() + "|" + g.roomId();
            int[] stat = snap.roomAlert.getOrDefault(key, new int[]{0, 0});
            TeamDigestSnapshot.GroupRank r = new TeamDigestSnapshot.GroupRank();
            r.setRoomId(g.roomId());
            r.setGroupName(StringUtils.hasText(g.groupName()) ? g.groupName() : "（群名获取受限 " + g.roomId() + "）");
            r.setTimeout(stat[0]);
            r.setSensitive(snap.sensitiveRooms.contains(key) ? 1 : 0);
            r.setReplyRate(stat[0] == 0 ? 100d : round1((double) stat[1] * 100d / stat[0]));
            list.add(r);
        }
        list.sort(Comparator.comparingDouble(TeamDigestSnapshot.GroupRank::getReplyRate).reversed()
                .thenComparing(TeamDigestSnapshot.GroupRank::getTimeout, Comparator.reverseOrder())
                .thenComparing(TeamDigestSnapshot.GroupRank::getGroupName));
        return list;
    }

    /**
     * 回复率榜单：按超时回复率升序（最差在前）；同率按统计周期活跃群数降序；无预警群（alertedGroups=0）排最后。
     * 预警群数=触发过 reply_timeout 的群（含已回），已回复群数=其中 replied=true。
     */
    private List<TeamDigestSnapshot.OwnerRank> buildOwnerRanking(Metrics m) {
        List<TeamDigestSnapshot.OwnerRank> list = new ArrayList<>();
        for (OwnerStat s : m.ranking()) {
            TeamDigestSnapshot.OwnerRank r = new TeamDigestSnapshot.OwnerRank();
            r.setUserid(s.userid);
            r.setName(s.displayName());
            r.setGroupCount(s.total);
            r.setActiveGroups(s.activeGroups);
            r.setTimeout(s.timeout);
            r.setReplyRate(s.replyRate());
            r.setAlertedGroups(s.alertedGroups);
            r.setRepliedAlertGroups(s.repliedAlertGroups);
            r.setAlertReplyRate(s.alertReplyRate());
            list.add(r);
        }
        // 有预警（有率值）在前、无预警（显示「—」）排最后；有值组内按超时回复率升序（最差在前），同率按统计周期活跃群数降序
        list.sort(Comparator
                .comparing((TeamDigestSnapshot.OwnerRank o) -> o.getAlertedGroups() == 0)
                .thenComparingDouble(TeamDigestSnapshot.OwnerRank::getAlertReplyRate)
                .thenComparing(Comparator.comparingInt(TeamDigestSnapshot.OwnerRank::getActiveGroups).reversed()));
        return list;
    }

    /** 敏感词榜单：按敏感词率（触发群÷统计周期活跃群数）降序；无主群归「未交接」。 */
    private List<TeamDigestSnapshot.SensitiveOwnerRank> buildSensitiveRanking(Metrics m) {
        return m.ranking().stream()
                .filter(s -> s.sensitiveRooms > 0)
                .sorted(Comparator.comparingDouble(OwnerStat::sensitiveRate).reversed()
                        .thenComparing(Comparator.comparingInt((OwnerStat s) -> s.activeGroups).reversed()))
                .map(s -> {
                    TeamDigestSnapshot.SensitiveOwnerRank r = new TeamDigestSnapshot.SensitiveOwnerRank();
                    r.setUserid(s.userid);
                    r.setName(s.displayName());
                    r.setSensitiveRooms(s.sensitiveRooms);
                    r.setGroupCount(s.total);
                    r.setActiveGroups(s.activeGroups);
                    r.setSensitiveRate(s.sensitiveRate());
                    return r;
                })
                .collect(Collectors.toList());
    }

    /** 群→群主映射，供明细接口按群主/roomId 过滤；离职或无主群 left=true（前端归「未交接」）。 */
    private List<TeamDigestSnapshot.RoomOwner> buildRoomOwners(List<GroupInfo> groups, Snapshot snap) {
        List<TeamDigestSnapshot.RoomOwner> list = new ArrayList<>();
        for (GroupInfo g : groups) {
            TeamDigestSnapshot.RoomOwner ro = new TeamDigestSnapshot.RoomOwner();
            ro.setRoomId(g.roomId());
            ro.setUserid(StringUtils.hasText(g.owner()) ? g.owner() : "");
            ro.setName(StringUtils.hasText(g.ownerName()) ? g.ownerName() : "");
            ro.setGroupName(StringUtils.hasText(g.groupName()) ? g.groupName() : "");
            // 仅「群主已离职/不在通讯录」算未交接；新建群暂无群主信息，不归入未交接
            ro.setLeft(g.ownerLeft());
            ro.setActive(snap.activeRoomKeys.contains(g.corpid() + "|" + g.roomId()));
            list.add(ro);
        }
        return list;
    }

    private List<TeamDigestSnapshot.LeftOwner> buildLeftOwners(List<GroupInfo> groups) {
        Map<String, TeamDigestSnapshot.LeftOwner> byOwner = new LinkedHashMap<>();
        for (GroupInfo g : groups) {
            if (!g.ownerLeft() || !StringUtils.hasText(g.owner())) {
                continue;
            }
            String key = g.corpid() + "|" + g.owner();
            TeamDigestSnapshot.LeftOwner o = byOwner.computeIfAbsent(key, k -> {
                TeamDigestSnapshot.LeftOwner x = new TeamDigestSnapshot.LeftOwner();
                x.setUserid(g.owner());
                x.setName(StringUtils.hasText(g.ownerName()) ? g.ownerName() : g.owner());
                return x;
            });
            o.setGroupCount(o.getGroupCount() + 1);
            if (o.getGroupNames().size() < LEFT_GROUP_NAMES && StringUtils.hasText(g.groupName())) {
                o.getGroupNames().add(g.groupName());
            }
        }
        return new ArrayList<>(byOwner.values()).stream()
                .sorted(Comparator.comparingInt(TeamDigestSnapshot.LeftOwner::getGroupCount).reversed())
                .collect(Collectors.toList());
    }

    private Route resolveRoute(TeamDigestRecipient r) {
        String uid = r.getUserid() == null ? "" : r.getUserid().trim();
        if (uid.isEmpty()) {
            return null;
        }
        // 名单显式指定 corpid 时只用该企业（跨企业/同名 userid 场景），否则遍历通讯录反查归属
        String pinnedCorp = StringUtils.hasText(r.getCorpid()) ? r.getCorpid().trim() : null;
        for (WeWorkConfig cfg : configService.getEnabledConfigs()) {
            if (!hasDigestCredential(cfg)) {
                continue;
            }
            if (!cfg.enabledMessageTypes().contains("DAILY")) {
                continue;
            }
            if (pinnedCorp != null && !pinnedCorp.equals(cfg.getCorpid())) {
                continue;
            }
            if (directoryDb.loadAllUsers(cfg.getCorpid()).containsKey(uid)) {
                return new Route(cfg.getCorpid(), cfg);
            }
        }
        return null;
    }

    private record Route(String corpid, WeWorkConfig cfg) {}

    /** 播报专用应用凭据：corpid + digestSecret + digestAgentId 三者齐全才发。 */
    private boolean hasDigestCredential(WeWorkConfig cfg) {
        return cfg != null && StringUtils.hasText(cfg.getCorpid())
                && StringUtils.hasText(cfg.getDigestSecret())
                && StringUtils.hasText(cfg.getDigestAgentId());
    }

    private Metrics computeMetrics(Collection<GroupInfo> groups, Snapshot snap) {
        int monitored = groups.size();
        int activeRooms = 0;
        int timeout = 0;
        int sensitive = 0;
        int leftOwners = 0;
        Map<String, OwnerStat> byOwner = new LinkedHashMap<>();
        Set<String> leftOwnerIds = new HashSet<>();

        for (GroupInfo g : groups) {
            String key = g.corpid() + "|" + g.roomId();
            boolean isTimeout = snap.timeoutRooms.contains(key);
            boolean isSensitive = snap.sensitiveRooms.contains(key);
            boolean isActive = snap.activeRoomKeys.contains(key);
            if (isActive) activeRooms++;
            if (isTimeout) timeout++;
            if (isSensitive) sensitive++;
            if (g.ownerLeft()) leftOwnerIds.add(g.corpid() + "|" + g.owner());
            // 新建群（无群主信息、非离职群主）只计入企业总数，不归入按群主聚合的榜单及「未交接」
            if (!StringUtils.hasText(g.owner()) && !g.ownerLeft()) {
                continue;
            }
            // 按群主聚合；离职未变更归入「未交接」桶
            String ownerKey = StringUtils.hasText(g.owner())
                    ? g.corpid() + "|" + g.owner()
                    : g.corpid() + "|__UNASSIGNED__";
            OwnerStat st = byOwner.computeIfAbsent(ownerKey, k -> StringUtils.hasText(g.owner())
                    ? new OwnerStat(g.owner(), g.ownerName(), 0, 0)
                    : new OwnerStat("__UNASSIGNED__", "未交接", 0, 0));
            st.total++;
            if (isActive) st.activeGroups++;
            if (isTimeout) st.timeout++;
            if (snap.alertedRooms.contains(key)) st.alertedGroups++;
            if (snap.repliedAlertRooms.contains(key)) st.repliedAlertGroups++;
            if (isSensitive) st.sensitiveRooms++;
        }
        leftOwners = leftOwnerIds.size();

        List<OwnerStat> ranking = byOwner.values().stream()
                .sorted(Comparator.comparingDouble(OwnerStat::replyRate).reversed()
                        .thenComparing(Comparator.comparingInt((OwnerStat s) -> s.total).reversed()))
                .collect(Collectors.toList());
        // 回复率分母改用统计周期活跃群数；活跃群数为 0 时回退监控群数，避免除零
        int denom = activeRooms > 0 ? activeRooms : monitored;
        double replyRate = denom == 0 ? 0d : round1((double) Math.max(denom - timeout, 0) * 100d / denom);
        return new Metrics(monitored, activeRooms, timeout, replyRate, sensitive, leftOwners, ranking);
    }

    private record Metrics(int monitored, int activeRooms, int timeout, double replyRate, int sensitive,
                           int leftOwners, List<OwnerStat> ranking) {}

    private static class OwnerStat {
        final String userid;
        final String name;
        int total;
        int activeGroups;
        int timeout;
        int sensitiveRooms;
        int alertedGroups;
        int repliedAlertGroups;

        OwnerStat(String userid, String name, int total, int timeout) {
            this.userid = userid;
            this.name = name;
            this.total = total;
            this.activeGroups = 0;
            this.timeout = timeout;
            this.sensitiveRooms = 0;
            this.alertedGroups = 0;
            this.repliedAlertGroups = 0;
        }

        double replyRate() {
            return total == 0 ? 0d : round1((double) (total - timeout) * 100d / total);
        }

        double alertReplyRate() {
            return alertedGroups == 0 ? 0d : round1((double) repliedAlertGroups * 100d / alertedGroups);
        }

        double sensitiveRate() {
            // 分母改为统计周期活跃群数（activeGroups）；为 0 时率值记 0（敏感词群一定来自活跃群）
            return activeGroups == 0 ? 0d : round1((double) sensitiveRooms * 100d / activeGroups);
        }

        String displayName() {
            return StringUtils.hasText(name) ? name : userid;
        }
    }

    /** 消息正文：只留核心数字 + 一个榜单链接（H5 内 tab 切换榜单/离职）。 */
    private String render(String label, LocalDate from, LocalDate to, LocalDateTime slot,
                          String dimensionName, Metrics m, String snapshotId, String corpid) {
        boolean weekly = label.contains("周报");
        boolean monthly = label.contains("月报");
        StringBuilder sb = new StringBuilder();
        sb.append("【").append(dimensionName).append("】").append(label).append(" ");
        if (weekly || monthly) {
            // 周报/月报头部展示统计区间（日期用 /），不带生成时刻
            sb.append(from.format(RANGE_DATE_FMT)).append(" ~ ").append(to.format(RANGE_DATE_FMT));
        } else {
            sb.append(slot.format(SLOT_FMT));
        }
        sb.append("\n");
        String scopeWord;
        if (label.contains("假期")) {
            scopeWord = "假期共监控";
        } else if (weekly) {
            scopeWord = "本周共监控";
        } else if (monthly) {
            scopeWord = "本月共监控";
        } else {
            scopeWord = "今日监控";
        }
        sb.append(scopeWord).append(" ").append(m.monitored()).append(" 个群（活跃群数 ")
                .append(m.activeRooms()).append(" 个），有 ").append(m.timeout())
                .append(" 个群超时未回复，回复率 ").append(fmt(m.replyRate())).append("%；有 ")
                .append(m.sensitive()).append(" 个群产生违禁词");
        // 离职群主为 0 时不展示这行
        if (m.leftOwners() > 0) {
            sb.append("；").append(m.leftOwners()).append(" 个群主离职未变更");
        }
        sb.append("。\n");
        String base = h5Base(corpid);
        if (base != null) {
            // 一个链接，H5 内用 tab 展示榜单和离职明细
            String url = base + "?s=" + snapshotId + "&corp=" + urlEnc(corpid);
            sb.append("榜单明细：<a href=\"").append(url).append("\">点击查看</a>");
        }
        // 未配域名时不追加任何提示文字，正文只保留核心数字
        return sb.toString();
    }

    /**
     * H5 榜单页对外 base URL。
     * 优先取 team-digest.hosts；未配则走 {@link GroupJumpHostResolver}（租户字段 groupJumpHost ＞
     * group-jump.hosts），同一企业同一域名仅路径不同，配置群跳转域名的企业自动获得榜单链接。
     * 都没有返回 null（正文降级纯数字）。
     */
    private String h5Base(String corpid) {
        if (!StringUtils.hasText(corpid)) {
            return null;
        }
        String key = corpid.trim();
        String host = props.getHosts() == null ? null : props.getHosts().get(key);
        if (!StringUtils.hasText(host) && groupJumpHostResolver != null) {
            host = groupJumpHostResolver.resolveHost(key);
        }
        if (!StringUtils.hasText(host)) {
            return null;
        }
        String path = StringUtils.hasText(props.getPagePath()) ? props.getPagePath() : "/team-digest.html";
        return "https://" + host.trim() + (path.startsWith("/") ? path : "/" + path);
    }

    private Snapshot computeSnapshot(LocalDate from, LocalDate to) {
        Snapshot snap = new Snapshot();
        List<WeWorkConfig> configs = new ArrayList<>(configService.getEnabledConfigs());
        Map<String, int[]> roomAlert = new HashMap<>();
        // 活跃群统计周期 = 本次播报窗口：起点 from 00:00，终点 to（当天=此刻；历史=to 23:59:59）
        LocalDateTime activeStart = from.atStartOfDay();
        LocalDateTime activeEnd = to.isBefore(LocalDate.now()) ? to.atTime(23, 59, 59) : LocalDateTime.now();

        for (WeWorkConfig cfg : configs) {
            // 只统计启用日报消息(DAILY)的企业；存量未配 messageTypes 视为两种都开
            if (!cfg.enabledMessageTypes().contains("DAILY")) {
                continue;
            }
            String corpid = cfg.getCorpid().trim();
            try {
                // 监控群总数=统计周期内会话内容存档覆盖账号仍在群内的客户群（人在，不要求有消息）
                List<CustomerGroupRecord> groups = groupDb.loadArchiveCoveredGroupsForDigest(
                        corpid, activeStart, activeEnd);
                if (groups.isEmpty()) continue;
                // 活跃群：统计周期内（from 00:00 → 本次播报时刻）有聊天消息的客户群
                Set<String> activeRoomIds = java.util.Collections.emptySet();
                ChatMessageArchiveDbService archiveDb = chatArchiveProvider.getIfAvailable();
                if (archiveDb != null) {
                    activeRoomIds = archiveDb.findActiveRoomIds(corpid, activeStart, activeEnd);
                }
                Map<String, ContactDirectoryDbService.UserRow> users = directoryDb.loadAllUsers(corpid);
                Map<String, RoomTeamDbService.RoomTeamRow> teams = roomTeamDb.loadAllTeams(corpid);
                Map<String, String> deptParent = loadDeptParent(corpid);

                // 离职群主已不在 ww_user 中，先从离职人员归档表批量取回真名（未交接群展示用）
                Set<String> leftOwnerIds = new HashSet<>();
                for (CustomerGroupRecord g : groups) {
                    String o = g.getOwner() == null ? "" : g.getOwner().trim();
                    if (!o.isEmpty() && !users.containsKey(o)) {
                        leftOwnerIds.add(o);
                    }
                }
                Map<String, ContactDirectoryDbService.UserRow> formerUsers = leftOwnerIds.isEmpty()
                        ? Map.of() : directoryDb.loadFormerUsers(corpid, leftOwnerIds);

                for (CustomerGroupRecord g : groups) {
                    String roomId = g.getChatId();
                    String owner = g.getOwner() == null ? "" : g.getOwner().trim();
                    String ownerName = "";
                    boolean left = false;
                    String deptIds = null;
                    ContactDirectoryDbService.UserRow ownerRow = users.get(owner);
                    if (ownerRow != null) {
                        ownerName = ownerRow.name();
                        deptIds = ownerRow.deptIds();
                    } else if (StringUtils.hasText(owner)) {
                        left = true;
                        ContactDirectoryDbService.UserRow former = formerUsers.get(owner);
                        if (former != null && StringUtils.hasText(former.name())) {
                            ownerName = former.name();
                        }
                    }
                    if (!StringUtils.hasText(deptIds)) {
                        RoomTeamDbService.RoomTeamRow team = teams.get(roomId);
                        if (team != null) {
                            deptIds = team.deptIds();
                            if (!StringUtils.hasText(ownerName)) ownerName = team.userName();
                        }
                    }
                    Set<String> chain = deptChain(deptIds, deptParent);
                    snap.groups.add(new GroupInfo(corpid, roomId, g.getName(), owner, ownerName, left, chain));
                    if (activeRoomIds.contains(roomId)) {
                        snap.activeRoomKeys.add(corpid + "|" + roomId);
                    }
                }
            } catch (Exception e) {
                log.warn("[团队播报] 加载企业数据失败 corpid={}：{}", corpid, e.getMessage());
            }
        }

        List<NotifyRecordView> records = notifyRecordService.readRecords(null, null, null, from, to, null, null);
        for (NotifyRecordView v : records) {
            if (!StringUtils.hasText(v.getCorpid()) || !StringUtils.hasText(v.getRoomId())) continue;
            String key = v.getCorpid().trim() + "|" + v.getRoomId().trim();
            if (SensitiveHitNotifyRecordService.RECORD_TYPE_REPLY_TIMEOUT.equals(v.getRecordType())) {
                int[] stat = roomAlert.computeIfAbsent(key, k -> new int[2]);
                stat[0]++;
                boolean replied = Boolean.TRUE.equals(v.getReplied());
                if (replied) stat[1]++;
                snap.alertedRooms.add(key);
                // 有预警记录也算该周期活跃群（防跨天预警：触发消息在前一日，导致分子>分母）
                snap.activeRoomKeys.add(key);
                if (replied) snap.repliedAlertRooms.add(key);
                if (!replied) snap.timeoutRooms.add(key);
            } else if (SensitiveHitNotifyRecordService.RECORD_TYPE_SENSITIVE_HIT.equals(v.getRecordType())) {
                snap.sensitiveRooms.add(key);
                snap.activeRoomKeys.add(key);
            }
        }
        snap.roomAlert.putAll(roomAlert);
        return snap;
    }

    private Set<String> deptChain(String deptIds, Map<String, String> deptParent) {
        Set<String> chain = new HashSet<>();
        if (!StringUtils.hasText(deptIds)) return chain;
        String cur = deptIds.split(",")[0].trim();
        int guard = 0;
        while (StringUtils.hasText(cur) && !"0".equals(cur) && guard++ < 20 && chain.add(cur)) {
            cur = deptParent.get(cur);
        }
        return chain;
    }

    private Map<String, String> loadDeptParent(String corpid) {
        Map<String, String> parent = new HashMap<>();
        for (ContactDirectoryDbService.DeptRow d : directoryDb.loadDepartments(corpid)) {
            parent.put(d.deptId(), d.parentId());
        }
        return parent;
    }

    private String resolveUserPrimaryDept(String corpid, String userid) {
        ContactDirectoryDbService.UserRow u = directoryDb.loadUsers(corpid, Set.of(userid)).get(userid);
        if (u == null || !StringUtils.hasText(u.deptIds())) return null;
        String first = u.deptIds().split(",")[0].trim();
        return first.isEmpty() ? null : first;
    }

    private String deptPathOf(String corpid, String userid) {
        ContactDirectoryDbService.UserRow u = directoryDb.loadUsers(corpid, Set.of(userid)).get(userid);
        if (u == null || !StringUtils.hasText(u.deptIds())) return "团队";
        String leaf = u.deptIds().split(",")[0].trim();
        Map<String, ContactDirectoryDbService.DeptRow> byId = new HashMap<>();
        for (ContactDirectoryDbService.DeptRow d : directoryDb.loadDepartments(corpid)) byId.put(d.deptId(), d);
        List<String> names = new ArrayList<>();
        String cur = leaf;
        int guard = 0;
        while (StringUtils.hasText(cur) && !"0".equals(cur) && guard++ < 20) {
            ContactDirectoryDbService.DeptRow d = byId.get(cur);
            if (d == null) break;
            if (StringUtils.hasText(d.name())) names.add(0, d.name());
            cur = d.parentId();
        }
        return names.isEmpty() ? "团队" : String.join("/", names);
    }

    private boolean sendOne(DigestMessage m) {
        WeWorkConfig cfg = null;
        for (WeWorkConfig c : configService.getEnabledConfigs()) {
            if (c.getCorpid() != null && c.getCorpid().trim().equals(m.corpid()) && hasDigestCredential(c)) {
                cfg = c;
                break;
            }
        }
        if (cfg == null) {
            log.warn("[团队播报] 企业 corpid={} 未配播报专用应用凭据(digestAgentId/digestSecret)，跳过", m.corpid());
            return false;
        }
        BranchCompany branch = branchService.resolveForHttpRouting(cfg.getBranchId(), cfg.getName());
        if (branch == null) {
            log.warn("[团队播报] 企业 corpid={} 分公司主体不可用，跳过", m.corpid());
            return false;
        }
        return messageClient.sendApplicationTextMessage(branch, cfg.getCorpid(), cfg.getDigestSecret(),
                cfg.getDigestAgentId(), List.of(m.userid()), m.text());
    }

    private static double round1(double v) { return Math.round(v * 10d) / 10d; }

    private static String fmt(double v) {
        return v == Math.rint(v) ? String.format("%.0f", v) : String.format("%.1f", v);
    }

    private static String urlEnc(String s) {
        return s == null ? "" : s.replace("%", "%25").replace("?", "%3F").replace("&", "%26").replace("=", "%3D");
    }
}
