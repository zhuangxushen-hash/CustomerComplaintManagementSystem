package com.tencent.service.qa;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 执行端（机器人）账号登记表：知道「哪些企业微信账号是机器人」，@ 判定时按这些账号的姓名匹配。
 *
 * <p><b>为什么必须落盘：</b>客户端通过 poll 的 {@code excludedUserIds} 参数上报，原本只存在内存 Map 里，
 * 重启就没了。@ 触发不能等客户端下一次轮询才恢复，否则重启后一段时间内完全不响应。</p>
 *
 * <p><b>账号粒度（现在一个机器人，以后多个）：</b>当前按 corpid 全量返回；
 * 预留了 {@code roomId → userid} 的房间级绑定（{@link #byRoom}），
 * 将来一个分公司跑多个机器人时，只需让客户端在 {@code executorRooms} 参数里上报自己负责的群，
 * 触发判定即可从「按分公司」切到「按群」，触发链路不用改。</p>
 */
@Slf4j
@Service
public class BotExecutorRegistry {

    private final ObjectMapper objectMapper;
    private final Path file;

    /** corpid → 该企业下的机器人账号 userid 集合 */
    private final Map<String, Set<String>> byCorpid = new ConcurrentHashMap<>();

    /** roomId → 负责该群的机器人 userid（预留：当前不写入，多机器人时启用） */
    private final Map<String, String> byRoom = new ConcurrentHashMap<>();

    public BotExecutorRegistry(ObjectMapper objectMapper,
            @Value("${wework.qa.executor-file:data/bot-agents.json}") String path) {
        this.objectMapper = objectMapper;
        this.file = Path.of(path);
        load();
    }

    /**
     * 登记某企业的机器人账号（客户端 poll 时上报）。
     *
     * @param csv 逗号分隔的 userid
     */
    public void register(String corpid, String csv) {
        if (!StringUtils.hasText(corpid) || !StringUtils.hasText(csv)) {
            return;
        }
        Set<String> set = new LinkedHashSet<>();
        for (String s : csv.split("[,，]")) {
            String t = s.trim();
            if (!t.isEmpty()) {
                set.add(t);
            }
        }
        if (set.isEmpty()) {
            return;
        }
        Set<String> prev = byCorpid.put(corpid, set);
        if (!set.equals(prev)) {
            persist();
            log.info("[问答库] 机器人账号登记 corpid={} 共 {} 个", corpid, set.size());
        }
    }

    /**
     * 解析某群由哪些机器人账号负责。
     *
     * @return 可能为空集合（未上报过时），调用方据此直接跳过，不要误判
     */
    public Set<String> resolve(String corpid, String roomId) {
        if (!StringUtils.hasText(corpid)) {
            return Set.of();
        }
        // 预留：多机器人时先看房间级绑定
        if (StringUtils.hasText(roomId)) {
            String bound = byRoom.get(roomId);
            if (StringUtils.hasText(bound)) {
                return Set.of(bound);
            }
        }
        Set<String> set = byCorpid.get(corpid);
        return set == null ? Set.of() : set;
    }

    public boolean isEmpty() {
        return byCorpid.isEmpty();
    }

    // ------------------------------------------------------------------

    private void load() {
        try {
            if (!Files.exists(file)) {
                return;
            }
            byte[] bytes = Files.readAllBytes(file);
            if (bytes.length == 0) {
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> root = objectMapper.readValue(bytes, Map.class);

            Object corpids = root.get("corpids");
            if (corpids instanceof Map<?, ?> m) {
                m.forEach((k, v) -> {
                    if (k == null || !(v instanceof List<?> list)) {
                        return;
                    }
                    Set<String> set = new LinkedHashSet<>();
                    for (Object o : list) {
                        if (o != null && StringUtils.hasText(o.toString())) {
                            set.add(o.toString().trim());
                        }
                    }
                    if (!set.isEmpty()) {
                        byCorpid.put(k.toString(), set);
                    }
                });
            }

            Object rooms = root.get("rooms");
            if (rooms instanceof Map<?, ?> m) {
                m.forEach((k, v) -> {
                    if (k != null && v != null && StringUtils.hasText(v.toString())) {
                        byRoom.put(k.toString(), v.toString().trim());
                    }
                });
            }
            log.info("[问答库] 已加载机器人账号登记 corpid 数={} 房间绑定数={}", byCorpid.size(), byRoom.size());
        } catch (Exception e) {
            log.warn("[问答库] 读取机器人账号登记失败（忽略，等待客户端重新上报）: {}", e.getMessage());
        }
    }

    private void persist() {
        try {
            Map<String, Object> root = new LinkedHashMap<>();
            Map<String, List<String>> corpids = new LinkedHashMap<>();
            byCorpid.forEach((k, v) -> corpids.put(k, new ArrayList<>(v)));
            root.put("corpids", corpids);
            root.put("rooms", byRoom);

            Path dir = file.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.warn("[问答库] 持久化机器人账号登记失败: {}", e.getMessage());
        }
    }
}
