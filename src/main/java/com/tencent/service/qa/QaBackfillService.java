package com.tencent.service.qa;

import com.tencent.db.ContactDirectoryDbService;
import com.tencent.dto.QaConfigView;
import com.tencent.dto.QaTeamProfile;
import com.tencent.entity.BotOutboxTask;
import com.tencent.service.BotOutboxService;
import com.tencent.service.WeWorkConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 历史超时「补发」：把最近 N 天里<b>欠客户回复</b>的群，一次性补一条安抚话术。
 *
 * <p>解决的是这么一种情况：机器人客户端长期没开，超时任务在发件箱里 30 分钟就过期作废，
 * 而这些群的 SLA 已经标记 {@code slaNotified=true}，不会再触发——等于客户问了没人理、机器人也没出声。</p>
 *
 * <p>口径（用户 2026-11-30 确认）：</p>
 * <ol>
 *   <li><b>剔除业务员已回复过的</b>：只看「该群最后一条消息是客户发的」——客户最后一句之后
 *       没有任何内部员工发言，才算真的欠回复；</li>
 *   <li><b>只看命中团队档案的群</b>：与灰度门槛同一口径（{@link QaTeamProfileService#resolveForRoom}），
 *       没配团队档案的群不发，避免绕过灰度；</li>
 *   <li>内容用该分公司的兜底话术，{@code {servicePhone}} 等占位符按团队渲染；</li>
 *   <li>只做这一次，不常驻、不自动重复（任务类型 {@code BACKFILL_NOTICE}，12 小时过期）。</li>
 * </ol>
 *
 * <p>另外：同一个群半个月内可能触发过多次超时，按<b>群</b>去重，一个群最多补一条；
 * 发件箱里已有 PENDING/CLAIMED/CONFIRMING/SENT 任务的群直接跳过，避免重复骚扰。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
@RequiredArgsConstructor
public class QaBackfillService {

    /** 单次补发上限，防止误操作一次性灌爆发件箱。 */
    private static final int MAX_BATCH = 500;

    private final JdbcTemplate archiveJdbcTemplate;
    private final WeWorkConfigService weWorkConfigService;
    private final QaConfigService qaConfigService;
    private final QaTeamProfileService teamProfileService;
    private final QaRouter qaRouter;
    private final BotOutboxService outboxService;
    private final ContactDirectoryDbService directoryDb;

    /** 一条补发计划（dryRun 也返回，供人工核对）。 */
    public record BackfillItem(String roomId, String groupName, String deptPath, String content,
                               String skipReason) {
        public boolean sendable() {
            return skipReason == null;
        }
    }

    /** 补发结果。{@code teamProfileCount} 用于前端提示「这个分公司还没配团队档案」。 */
    public record BackfillResult(String corpid, int days, boolean dryRun, int candidates,
                                 int sendable, int blockedByTeam, int alreadyHandled, int noGroupName,
                                 int teamProfileCount, List<BackfillItem> items, int enqueued) {}

    /**
     * 执行补发（{@code dryRun=true} 只算不发）。
     *
     * @param days 回溯天数，如 15
     */
    public BackfillResult backfill(String corpid, int days, boolean dryRun) {
        if (!StringUtils.hasText(corpid)) {
            throw new IllegalArgumentException("corpid 不能为空");
        }
        String cid = corpid.trim();
        int d = Math.min(Math.max(days, 1), 90);
        String branchId = weWorkConfigService.findBranchIdByCorpid(cid);
        if (branchId == null) {
            throw new IllegalArgumentException("分公司不存在: " + cid);
        }

        // 兜底话术（分公司级）；渲染时再按团队补 servicePhone 等字段
        QaConfigView conf = qaConfigService.getOrDefault(branchId, cid);
        String template = conf.getFallbackContent();
        if (!StringUtils.hasText(template)) {
            throw new IllegalArgumentException("该分公司的问答库兜底话术为空，补发没有内容可发；请先在「问答库 → 分公司配置」填写兜底话术");
        }

        // 1) 近 N 天每个群的最后一条消息，只留「最后一条是客户」的群
        List<Map<String, Object>> rows = archiveJdbcTemplate.queryForList(
                "SELECT cm.roomid AS roomid, cm.sender_role AS role, cm.msg_time AS mt " +
                        "FROM chat_message cm JOIN (" +
                        "  SELECT roomid, MAX(msg_time) AS mt FROM chat_message" +
                        "  WHERE corpid = ? AND roomid IS NOT NULL AND roomid <> ''" +
                        "    AND msg_time >= DATE_SUB(NOW(), INTERVAL ? DAY)" +
                        "  GROUP BY roomid" +
                        ") x ON x.roomid = cm.roomid AND x.mt = cm.msg_time " +
                        "WHERE cm.corpid = ?",
                cid, d, cid);

        // 同一群同一时刻可能有多条（客户+员工同秒），只要出现过 INTERNAL 就算已跟进
        Map<String, Boolean> lastIsCustomer = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String rid = str(r.get("roomid"));
            if (rid.isEmpty()) {
                continue;
            }
            boolean internal = "INTERNAL".equalsIgnoreCase(str(r.get("role")));
            lastIsCustomer.merge(rid, !internal, (a, b) -> a && b);
        }
        List<String> candidates = new ArrayList<>();
        for (Map.Entry<String, Boolean> e : lastIsCustomer.entrySet()) {
            if (Boolean.TRUE.equals(e.getValue())) {
                candidates.add(e.getKey());
            }
        }

        // 2) 排除发件箱里还在途/已成功的群，避免重复骚扰
        Map<String, String> busy = loadBusyRooms(cid);

        int blocked = 0;
        int handled = 0;
        int noGroupName = 0;
        List<BackfillItem> items = new ArrayList<>();
        List<BackfillItem> sendableItems = new ArrayList<>();

        for (String rid : candidates) {
            if (items.size() >= MAX_BATCH) {
                break;
            }
            String gname = resolveGroupName(cid, rid);
            if (!StringUtils.hasText(gname)) {
                // 没有群名 → 客户端无法定位群，入队也是注定失败，直接跳过
                noGroupName++;
                items.add(new BackfillItem(rid, "", null, null, "两处都取不到群名（customer_group 与存档 room_name 均为空）"));
                continue;
            }
            if (busy.containsKey(rid)) {
                handled++;
                items.add(new BackfillItem(rid, gname, null, null, "发件箱已有在途/已发送任务（" + busy.get(rid) + "）"));
                continue;
            }
            QaTeamProfileService.ResolvedTeam team;
            try {
                team = teamProfileService.resolveForRoom(cid, rid);
            } catch (Exception e) {
                team = null;
            }
            if (team == null) {
                blocked++;
                items.add(new BackfillItem(rid, gname, null, null, "群所属团队未配团队档案（灰度拦截）"));
                continue;
            }
            // 3) 渲染：复用灰度门槛同一套取值，占位符按团队填
            String content;
            try {
                content = qaRouter.renderFallback(branchId, cid, rid, gname);
            } catch (Exception e) {
                content = null;
            }
            if (!StringUtils.hasText(content)) {
                items.add(new BackfillItem(rid, gname, team.deptPath(), null,
                        "兜底话术渲染失败（占位符无值）"));
                continue;
            }
            BackfillItem it = new BackfillItem(rid, gname, team.deptPath(), content, null);
            items.add(it);
            sendableItems.add(it);
        }

        int enqueued = 0;
        if (!dryRun) {
            for (BackfillItem it : sendableItems) {
                try {
                    outboxService.enqueue(cid, it.roomId(), it.groupName(), it.content(),
                            BotOutboxTask.KIND_BACKFILL_NOTICE, null);
                    enqueued++;
                } catch (Exception e) {
                    log.warn("[问答库][补发] 入队失败 corpid={} roomId={}：{}", cid, it.roomId(), e.getMessage());
                }
            }
            log.info("[问答库][补发] corpid={} 回溯{}天 候选={} 可发={} 灰度拦={} 已在途={} 无群名跳过={} 入队={}",
                    cid, d, candidates.size(), sendableItems.size(), blocked, handled, noGroupName, enqueued);
        } else {
            log.info("[问答库][补发] 预演 corpid={} 回溯{}天 候选={} 可发={} 灰度拦={} 已在途={} 无群名跳过={}",
                    cid, d, candidates.size(), sendableItems.size(), blocked, handled, noGroupName);
        }

        return new BackfillResult(cid, d, dryRun, candidates.size(), sendableItems.size(),
                blocked, handled, noGroupName, teamProfileService.list(cid).size(), items, enqueued);
    }

    /** 发件箱里 PENDING/CLAIMED/CONFIRMING/SENT 的群 → 状态（这些群不再补发）。 */
    private Map<String, String> loadBusyRooms(String corpid) {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            for (BotOutboxTask t : outboxService.listRecent(5000)) {
                if (!corpid.equals(t.getCorpid())) {
                    continue;
                }
                String st = t.getStatus();
                if (BotOutboxTask.STATUS_PENDING.equals(st) || BotOutboxTask.STATUS_CLAIMED.equals(st)
                        || BotOutboxTask.STATUS_CONFIRMING.equals(st) || BotOutboxTask.STATUS_SENT.equals(st)) {
                    out.putIfAbsent(t.getRoomId(), st);
                }
            }
        } catch (Exception e) {
            log.warn("[问答库][补发] 读取发件箱失败，跳过重复校验：{}", e.getMessage());
        }
        return out;
    }

    /**
     * 群名取值（客户端靠群名定位群，没有群名就发不出去）。
     *
     * <p>两路兜底：</p>
     * <ol>
     *   <li>{@code customer_group.name} —— 来自 {@code groupchat/get}，最权威；
     *       但群主不在自建应用可见范围时该接口返回 60011，表里就没有这条记录（a68 有 666 个这样的群）；</li>
     *   <li>{@code chat_message.room_name} —— 会话存档报文自带的群名。存档按<b>员工</b>维度采集，
     *       与「群详情接口有没有权限」无关，所以恰好能覆盖 60011 那批群。</li>
     * </ol>
     *
     * <p>两边都取不到才是真的没有群名，由调用方跳过不入队。</p>
     */
    private String resolveGroupName(String corpid, String roomId) {
        try {
            Map<String, String> names = directoryDb.loadGroupNames(corpid, List.of(roomId));
            String n = names.get(roomId);
            if (StringUtils.hasText(n)) {
                return n.trim();
            }
        } catch (Exception e) {
            log.debug("[问答库][补发] 查 customer_group 群名失败 roomId={}：{}", roomId, e.getMessage());
        }
        try {
            List<String> fromArchive = archiveJdbcTemplate.queryForList(
                    "SELECT room_name FROM chat_message WHERE corpid = ? AND roomid = ? " +
                            "AND room_name IS NOT NULL AND room_name <> '' " +
                            "ORDER BY msg_time DESC LIMIT 1",
                    String.class, corpid, roomId);
            if (!fromArchive.isEmpty() && StringUtils.hasText(fromArchive.get(0))) {
                return fromArchive.get(0).trim();
            }
        } catch (Exception e) {
            log.debug("[问答库][补发] 查存档群名失败 roomId={}：{}", roomId, e.getMessage());
        }
        return "";
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
