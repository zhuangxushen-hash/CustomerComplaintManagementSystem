package com.tencent.service;

import com.tencent.db.ChatMessage;
import com.tencent.db.ContactDirectoryDbService;
import com.tencent.db.RoomTeamDbService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 会话列表的「人 / 团队」翻译层：把 {@code sender_id} 翻成姓名、把群翻成群主所属部门的完整路径。
 * <p>全部查本地副本（{@code ww_user} / {@code ww_department} / {@code customer_group}），
 * 按企业批量查询，不在列表渲染时调用企微接口。</p>
 * <p>口径：所属团队 = <b>群主所在部门</b>（完整路径）；群主拿不到时回退到
 * <b>群内发言最多的员工</b>所在部门。群主来自企微 {@code groupchat/get}，实测大面积 60011，
 * 因此后者是当前的主要来源（覆盖 93% 的群）。两者都拿不到时该字段为 null，前端留空。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnBean(name = "archiveJdbcTemplate")
public class ContactDirectoryService {

    private final ContactDirectoryDbService directoryDb;
    private final RoomTeamDbService roomTeamDb;

    /** 部门树缓存有效期：10 分钟。部门变动极少，避免每次翻页都查库。 */
    private static final long DEPT_CACHE_TTL_MS = 10 * 60 * 1000L;

    /** 拼接部门路径时的最大层级，防止脏数据造成死循环。 */
    private static final int MAX_DEPTH = 20;

    private record DeptCache(Map<String, ContactDirectoryDbService.DeptRow> tree, long expiresAtMillis) {}

    private final ConcurrentHashMap<String, DeptCache> deptCacheByCorpid = new ConcurrentHashMap<>();

    /**
     * 就地填充一批消息的 {@code senderName} 与 {@code ownerDeptPath}。
     * 每个企业只做 2~3 次批量查询，与消息条数无关。
     */
    public void enrich(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        Map<String, List<ChatMessage>> byCorpid = messages.stream()
                .filter(m -> m != null && m.getCorpid() != null && !m.getCorpid().isBlank())
                .collect(Collectors.groupingBy(m -> m.getCorpid().trim()));

        for (Map.Entry<String, List<ChatMessage>> e : byCorpid.entrySet()) {
            String corpid = e.getKey();
            List<ChatMessage> list = e.getValue();
            try {
                Set<String> roomIds = list.stream()
                        .map(ChatMessage::getRoomid)
                        .filter(s -> s != null && !s.isBlank())
                        .collect(Collectors.toSet());
                // 群主（企微客户群接口，可能被 60011 挡住）与本地推算结果都取出来，前者优先
                Map<String, String> owners = directoryDb.loadGroupOwners(corpid, roomIds);
                Map<String, String> groupNames = directoryDb.loadGroupNames(corpid, roomIds);
                // 60011 盲区群在客户群监控表里没有记录，用存档报文自带群名兜底
                Map<String, String> roomNames = directoryDb.loadRoomNames(corpid, roomIds);
                Map<String, RoomTeamDbService.RoomTeamRow> teams = roomTeamDb.loadTeams(corpid, roomIds);

                Set<String> userIds = new HashSet<>();
                for (ChatMessage m : list) {
                    if (m.getSenderId() != null && !m.getSenderId().isBlank()) {
                        userIds.add(m.getSenderId().trim());
                    }
                }
                userIds.addAll(owners.values());
                for (RoomTeamDbService.RoomTeamRow t : teams.values()) {
                    if (t.userid() != null && !t.userid().isBlank()) {
                        userIds.add(t.userid());
                    }
                }

                Map<String, ContactDirectoryDbService.UserRow> users = directoryDb.loadUsers(corpid, userIds);

                for (ChatMessage m : list) {
                    ContactDirectoryDbService.UserRow sender = m.getSenderId() == null
                            ? null : users.get(m.getSenderId().trim());
                    if (sender != null && !sender.name().isBlank()) {
                        m.setSenderName(sender.name());
                    }
                    if (m.getRoomid() != null && !m.getRoomid().isBlank()) {
                        String rid = m.getRoomid().trim();
                        String gname = groupNames.get(rid);
                        if (gname == null || gname.isBlank()) {
                            gname = roomNames.get(rid);
                        }
                        if (gname != null && !gname.isBlank()) {
                            m.setGroupName(gname);
                        }
                    }
                    resolveTeam(m, corpid, owners, teams, users);
                }
            } catch (Exception ex) {
                // 翻译失败不影响消息本身：姓名与团队留空即可
                log.warn("[通讯录翻译][corpid={}] 填充失败，本页姓名/团队留空：{}", corpid, ex.getMessage());
            }
        }
    }

    /**
     * 判定单个群所属团队：<b>群主优先，拿不到时回退到「群内发言最多的员工」</b>。
     * <p>群主来自企微 {@code groupchat/get}，实测大面积 60011（群主不在应用可见范围），
     * 因此本地推算结果是当前的主要数据来源。</p>
     */
    private void resolveTeam(ChatMessage m, String corpid,
                             Map<String, String> owners,
                             Map<String, RoomTeamDbService.RoomTeamRow> teams,
                             Map<String, ContactDirectoryDbService.UserRow> users) {
        if (m.getRoomid() == null || m.getRoomid().isBlank()) {
            return;
        }
        String roomId = m.getRoomid();

        String owner = owners.get(roomId);
        if (owner != null) {
            ContactDirectoryDbService.UserRow ownerRow = users.get(owner);
            if (ownerRow != null) {
                String path = resolveDeptPath(corpid, ownerRow.deptIds());
                if (path != null) {
                    m.setOwnerDeptPath(path);
                    m.setTeamBasis("群主 " + (ownerRow.name().isBlank() ? owner : ownerRow.name()));
                    return;
                }
            }
        }

        RoomTeamDbService.RoomTeamRow team = teams.get(roomId);
        if (team != null) {
            String path = resolveDeptPath(corpid, team.deptIds());
            if (path != null) {
                m.setOwnerDeptPath(path);
                m.setTeamBasis("发言最多 "
                        + (team.userName().isBlank() ? team.userid() : team.userName())
                        + "（" + team.msgCount() + " 条）");
            }
        }
    }

    /**
     * 单个群所属部门的解析结果。
     *
     * @param deptId   叶子部门 id（用于再向上找团队档案）
     * @param deptPath 完整路径名，如「示例甲/业务中心/诉讼二部」
     * @param basis    判定依据，如「群主 张砚修」「发言最多 朱部长（870 条）」
     */
    public record TeamDept(String deptId, String deptPath, String basis) {}

    /**
     * 解析单个群所属的部门（问答库「按团队回话」的入口）。
     *
     * <p>口径与会话查询「所属团队」列完全一致：<b>群主所在部门优先</b>，
     * 群主拿不到（{@code groupchat/get} 大面积 60011）时回退到
     * <b>群内发言最多员工</b>的部门。两者都拿不到返回 {@code null}。</p>
     */
    public TeamDept resolveTeamDept(String corpid, String roomId) {
        if (corpid == null || corpid.isBlank() || roomId == null || roomId.isBlank()) {
            return null;
        }
        String cid = corpid.trim();
        String rid = roomId.trim();
        try {
            Set<String> rooms = Set.of(rid);
            Map<String, String> owners = directoryDb.loadGroupOwners(cid, rooms);
            Map<String, RoomTeamDbService.RoomTeamRow> teams = roomTeamDb.loadTeams(cid, rooms);
            RoomTeamDbService.RoomTeamRow teamRow = teams.get(rid);

            Set<String> userIds = new HashSet<>(owners.values());
            if (teamRow != null && teamRow.userid() != null && !teamRow.userid().isBlank()) {
                userIds.add(teamRow.userid());
            }
            Map<String, ContactDirectoryDbService.UserRow> users = directoryDb.loadUsers(cid, userIds);

            String owner = owners.get(rid);
            if (owner != null) {
                ContactDirectoryDbService.UserRow u = users.get(owner);
                if (u != null) {
                    String leaf = firstDeptId(u.deptIds());
                    if (leaf != null) {
                        return new TeamDept(leaf, resolveDeptPath(cid, u.deptIds()),
                                "群主 " + (u.name().isBlank() ? owner : u.name()));
                    }
                }
            }
            if (teamRow != null) {
                String leaf = firstDeptId(teamRow.deptIds());
                if (leaf != null) {
                    return new TeamDept(leaf, resolveDeptPath(cid, teamRow.deptIds()),
                            "发言最多 " + (teamRow.userName().isBlank() ? teamRow.userid() : teamRow.userName())
                                    + "（" + teamRow.msgCount() + " 条）");
                }
            }
        } catch (Exception e) {
            log.warn("[群归属团队] 解析失败 corpid={} roomId={}：{}", corpid, roomId, e.getMessage());
        }
        return null;
    }

    /**
     * 批量解析多个群名（会话查询「按群汇总」用）。
     * <p>口径与 {@link #enrich} 完全一致：优先 {@code customer_group.name}（企微客户群注册表），
     * 60011 盲区群兜底 {@code chat_message.room_name}（存档报文自带群名）。</p>
     *
     * @return roomid → 群名（只含非空群名）
     */
    public Map<String, String> resolveGroupNames(String corpid, java.util.Collection<String> roomIds) {
        Map<String, String> out = new HashMap<>();
        if (corpid == null || corpid.isBlank() || roomIds == null || roomIds.isEmpty()) {
            return out;
        }
        String cid = corpid.trim();
        try {
            Map<String, String> groupNames = directoryDb.loadGroupNames(cid, roomIds);
            Map<String, String> roomNames = directoryDb.loadRoomNames(cid, roomIds);
            for (String rid : roomIds) {
                if (rid == null || rid.isBlank()) {
                    continue;
                }
                String g = groupNames.get(rid);
                if (g == null || g.isBlank()) {
                    g = roomNames.get(rid);
                }
                if (g != null && !g.isBlank()) {
                    out.put(rid, g);
                }
            }
        } catch (Exception e) {
            log.warn("[群名翻译] 批量解析失败 corpid={}：{}", corpid, e.getMessage());
        }
        return out;
    }

    /**
     * 批量解析多个群所属部门（会话查询「按群汇总」用）。
     * <p>口径与 {@link #resolveTeamDept} 完全一致：群主优先、发言最多员工兜底。
     * 但按企业一次性批量查询（owners / teams / users），避免逐群 N+1。</p>
     *
     * @return roomid → TeamDept（deptPath 为 null 的群不放入 map）
     */
    public Map<String, TeamDept> resolveGroupTeams(String corpid, java.util.Collection<String> roomIds) {
        Map<String, TeamDept> out = new HashMap<>();
        if (corpid == null || corpid.isBlank() || roomIds == null || roomIds.isEmpty()) {
            return out;
        }
        String cid = corpid.trim();
        try {
            Map<String, String> owners = directoryDb.loadGroupOwners(cid, roomIds);
            Map<String, RoomTeamDbService.RoomTeamRow> teams = roomTeamDb.loadTeams(cid, roomIds);
            Set<String> userIds = new HashSet<>(owners.values());
            for (RoomTeamDbService.RoomTeamRow t : teams.values()) {
                if (t.userid() != null && !t.userid().isBlank()) {
                    userIds.add(t.userid());
                }
            }
            Map<String, ContactDirectoryDbService.UserRow> users = directoryDb.loadUsers(cid, userIds);

            for (String rid : roomIds) {
                if (rid == null || rid.isBlank()) {
                    continue;
                }
                String owner = owners.get(rid);
                if (owner != null) {
                    ContactDirectoryDbService.UserRow u = users.get(owner);
                    if (u != null && firstDeptId(u.deptIds()) != null) {
                        out.put(rid, new TeamDept(firstDeptId(u.deptIds()), resolveDeptPath(cid, u.deptIds()),
                                "群主 " + (u.name().isBlank() ? owner : u.name())));
                        continue;
                    }
                }
                RoomTeamDbService.RoomTeamRow t = teams.get(rid);
                if (t != null && firstDeptId(t.deptIds()) != null) {
                    out.put(rid, new TeamDept(firstDeptId(t.deptIds()), resolveDeptPath(cid, t.deptIds()),
                            "发言最多 " + (t.userName().isBlank() ? t.userid() : t.userName())
                                    + "（" + t.msgCount() + " 条）"));
                }
            }
        } catch (Exception e) {
            log.warn("[群归属团队] 批量解析失败 corpid={}：{}", corpid, e.getMessage());
        }
        return out;
    }

    /**
     * 部门向上链路：<b>叶子在前、根在后</b>，供「本部门没配档案就用上级部门」的继承查找。
     *
     * @param deptIdOrIds 单个部门 id，或成员的 {@code dept_ids}（逗号分隔）；只取第一个（主部门）
     */
    public List<String> deptIdChain(String corpid, String deptIdOrIds) {
        String leaf = firstDeptId(deptIdOrIds);
        if (corpid == null || corpid.isBlank() || leaf == null) {
            return List.of();
        }
        Map<String, ContactDirectoryDbService.DeptRow> tree = loadDeptTree(corpid.trim());
        List<String> chain = new ArrayList<>();
        String cur = leaf;
        int guard = 0;
        while (cur != null && !cur.isBlank() && !"0".equals(cur) && guard++ < MAX_DEPTH) {
            ContactDirectoryDbService.DeptRow d = tree.get(cur);
            if (d == null) {
                break;
            }
            chain.add(d.deptId());
            cur = d.parentId();
        }
        return chain;
    }

    /** 部门 id 与路径一并算好（团队档案保存校验 / 列表展示用）；部门不在副本中返回 {@code null}。 */
    public TeamDept deptOf(String corpid, String deptId) {
        String leaf = firstDeptId(deptId);
        if (corpid == null || corpid.isBlank() || leaf == null) {
            return null;
        }
        Map<String, ContactDirectoryDbService.DeptRow> tree = loadDeptTree(corpid.trim());
        ContactDirectoryDbService.DeptRow d = tree.get(leaf);
        if (d == null) {
            return null;
        }
        return new TeamDept(leaf, resolveDeptPath(corpid, leaf), "");
    }

    private static String firstDeptId(String deptIds) {
        if (deptIds == null || deptIds.isBlank()) {
            return null;
        }
        String first = deptIds.split(",")[0].trim();
        return first.isEmpty() ? null : first;
    }

    /**
     * 部门 id 串 → 完整路径名（如「示例甲/业务中心/诉讼二部」）。
     * 成员可能属于多个部门，取第一个（企微返回的第一个即主部门）。
     */
    public String resolveDeptPath(String corpid, String deptIds) {
        if (corpid == null || corpid.isBlank() || deptIds == null || deptIds.isBlank()) {
            return null;
        }
        String first = deptIds.split(",")[0].trim();
        if (first.isEmpty()) {
            return null;
        }
        Map<String, ContactDirectoryDbService.DeptRow> tree = loadDeptTree(corpid.trim());
        List<String> names = new ArrayList<>();
        String cur = first;
        int guard = 0;
        while (cur != null && !cur.isBlank() && !"0".equals(cur) && guard++ < MAX_DEPTH) {
            ContactDirectoryDbService.DeptRow d = tree.get(cur);
            if (d == null) {
                break;
            }
            if (d.name() != null && !d.name().isBlank()) {
                names.add(0, d.name());
            }
            cur = d.parentId();
        }
        return names.isEmpty() ? null : String.join("/", names);
    }

    /** 清空部门树缓存（通讯录同步完成后可调用，使页面立即读到新部门）。 */
    public void clearDeptCache() {
        deptCacheByCorpid.clear();
    }

    private Map<String, ContactDirectoryDbService.DeptRow> loadDeptTree(String corpid) {
        long now = System.currentTimeMillis();
        DeptCache cached = deptCacheByCorpid.get(corpid);
        if (cached != null && now < cached.expiresAtMillis()) {
            return cached.tree();
        }
        Map<String, ContactDirectoryDbService.DeptRow> tree = new HashMap<>();
        for (ContactDirectoryDbService.DeptRow d : directoryDb.loadDepartments(corpid)) {
            tree.put(d.deptId(), d);
        }
        deptCacheByCorpid.put(corpid, new DeptCache(tree, now + DEPT_CACHE_TTL_MS));
        return tree;
    }
}
