package com.tencent.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.tencent.db.ChatMessage;
import com.tencent.db.ChatMessageArchiveDbService;
import com.tencent.db.CustomerGroupDbService;
import com.tencent.db.CustomerGroupMemberRecord;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 告警收件人解析：配置为名单全员 + 群成员（方案5 双线），合并去重。
 *
 * <p>群成员线采用「最近发言员工 → 群内全部内部员工(type=1)」的优先级：
 * 当天有内部发言则只发给发言者，否则回退到群内全部成员；再叠加名单线全员。</p>
 *
 * <p><strong>灰度开关</strong> {@code wework.alert-receiver.group-members-enabled} 默认 false：
 * 关闭时原样返回名单，行为与改造前一致，便于单独发版验证。</p>
 *
 * <p><strong>两级缓存</strong>（按 corpid|roomid，生产实测取值）：
 * <ul>
 *   <li>群成员名单：源表每日 03:07 全量替换，缓存 60 分钟足够且安全；</li>
 *   <li>最近发言：发言密集（相邻中位数 0.5 分钟），缓存 5 分钟命中 77%，再长边际递减。</li>
 * </ul>
 * 缓存只影响群成员线；名单线始终实时取配置，不受缓存影响。</p>
 */
@Slf4j
@Service
public class AlertReceiverResolver {

    private final ObjectProvider<ChatMessageArchiveDbService> chatProvider;
    private final ObjectProvider<CustomerGroupDbService> groupDbProvider;
    private final boolean groupMembersEnabled;
    private final int speakWindowMinutes;
    private final long memberCacheTtlMs;
    private final long speakCacheTtlMs;

    /** 缓存条目：值 + 写入时刻(epoch ms) */
    private static final class CacheEntry {
        final Set<String> value;
        final long writtenAt;
        CacheEntry(Set<String> value, long writtenAt) {
            this.value = value;
            this.writtenAt = writtenAt;
        }
    }

    private final ConcurrentHashMap<String, CacheEntry> memberCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CacheEntry> speakCache = new ConcurrentHashMap<>();

    public AlertReceiverResolver(
            ObjectProvider<ChatMessageArchiveDbService> chatProvider,
            ObjectProvider<CustomerGroupDbService> groupDbProvider,
            @Value("${wework.alert-receiver.group-members-enabled:false}") boolean groupMembersEnabled,
            @Value("${wework.alert-receiver.speak-window-minutes:1440}") int speakWindowMinutes,
            @Value("${wework.alert-receiver.member-cache-minutes:60}") int memberCacheMinutes,
            @Value("${wework.alert-receiver.speak-cache-minutes:5}") int speakCacheMinutes) {
        this.chatProvider = chatProvider;
        this.groupDbProvider = groupDbProvider;
        this.groupMembersEnabled = groupMembersEnabled;
        this.speakWindowMinutes = Math.max(1, speakWindowMinutes);
        this.memberCacheTtlMs = Math.max(1, memberCacheMinutes) * 60_000L;
        this.speakCacheTtlMs = Math.max(1, speakCacheMinutes) * 60_000L;
        log.info("[告警收件人] groupMembersEnabled={} speakWindow={}min memberCache={}min speakCache={}min",
                groupMembersEnabled, this.speakWindowMinutes, memberCacheMinutes, speakCacheMinutes);
    }

    /**
     * 解析收件人：名单全员 + 群成员线（灰度开启时），并集去重。
     * 任何异常都安全降级为名单，绝不因解析失败而漏发名单告警。
     */
    public List<String> resolve(String corpid, String roomId, List<String> configuredNotifyUserIds) {
        Set<String> result = new LinkedHashSet<>();
        if (configuredNotifyUserIds != null) {
            for (String u : configuredNotifyUserIds) {
                if (u != null && !u.isBlank()) {
                    result.add(u.trim());
                }
            }
        }
        if (!groupMembersEnabled || roomId == null || roomId.isBlank()) {
            return new ArrayList<>(result);
        }
        try {
            Set<String> groupLine = resolveGroupLine(corpid, roomId.trim());
            result.addAll(groupLine);
        } catch (Exception e) {
            log.warn("[告警收件人] 群成员线解析失败，降级为仅名单 corpid={} roomid={} err={}",
                    corpid, roomId, e.getMessage());
        }
        return new ArrayList<>(result);
    }

    /** 群成员线：最近发言员工优先，否则群内全部内部员工。带两级缓存。 */
    private Set<String> resolveGroupLine(String corpid, String roomId) {
        String key = (corpid == null ? "" : corpid.trim()) + "|" + roomId;
        Set<String> speakers = cachedSpeakers(corpid, roomId, key);
        if (speakers != null && !speakers.isEmpty()) {
            return speakers;
        }
        return cachedMembers(corpid, roomId, key);
    }

    /** 最近发言员工（带 5 分钟缓存）；查询失败返回空集合（不抛异常，交由上层回退群成员）。 */
    private Set<String> cachedSpeakers(String corpid, String roomId, String key) {
        CacheEntry hit = speakCache.get(key);
        long now = System.currentTimeMillis();
        if (hit != null && now - hit.writtenAt < speakCacheTtlMs) {
            return hit.value;
        }
        Set<String> fresh;
        try {
            fresh = queryRecentInternalSenders(corpid, roomId);
        } catch (Exception e) {
            log.warn("[告警收件人] 最近发言查询失败 corpid={} roomid={} err={}", corpid, roomId, e.getMessage());
            fresh = Collections.emptySet();
        }
        speakCache.put(key, new CacheEntry(fresh, now));
        return fresh;
    }

    /** 群内全部内部员工（带 60 分钟缓存）。 */
    private Set<String> cachedMembers(String corpid, String roomId, String key) {
        CacheEntry hit = memberCache.get(key);
        long now = System.currentTimeMillis();
        if (hit != null && now - hit.writtenAt < memberCacheTtlMs) {
            return hit.value;
        }
        Set<String> fresh = queryGroupInternalMembers(corpid, roomId);
        memberCache.put(key, new CacheEntry(fresh, now));
        return fresh;
    }

    /** 查最近 N 小时内该群有内部发言的 userid（走 idx_roomid_msgtime）。 */
    private Set<String> queryRecentInternalSenders(String corpid, String roomId) {
        ChatMessageArchiveDbService chat = chatProvider.getIfAvailable();
        if (chat == null) {
            return Collections.emptySet();
        }
        LocalDateTime start = LocalDateTime.now().minusMinutes(speakWindowMinutes);
        List<ChatMessage> msgs = chat.query(corpid, roomId, null, start, null, 1, 500);
        Set<String> senders = new LinkedHashSet<>();
        for (ChatMessage m : msgs) {
            if (m != null && "INTERNAL".equalsIgnoreCase(m.getSenderRole())
                    && m.getSenderId() != null && !m.getSenderId().isBlank()) {
                senders.add(m.getSenderId().trim());
            }
        }
        return senders;
    }

    /** 查群内全部内部成员（type=1，走 idx_corpid_chat），供无发言时兜底。 */
    private Set<String> queryGroupInternalMembers(String corpid, String roomId) {
        CustomerGroupDbService db = groupDbProvider.getIfAvailable();
        if (db == null) {
            return Collections.emptySet();
        }
        List<CustomerGroupMemberRecord> members = db.queryMembers(roomId,
                corpid == null || corpid.isBlank() ? null : List.of(corpid.trim()));
        Set<String> result = new LinkedHashSet<>();
        for (CustomerGroupMemberRecord m : members) {
            if (m != null && m.getType() == 1 && m.getUserid() != null && !m.getUserid().isBlank()) {
                result.add(m.getUserid().trim());
            }
        }
        return result;
    }

    /** 供运维/探针查看缓存规模；不做清理，进程重启即失效。 */
    public String cacheStats() {
        return "memberCache=" + memberCache.size() + " speakCache=" + speakCache.size();
    }
}
