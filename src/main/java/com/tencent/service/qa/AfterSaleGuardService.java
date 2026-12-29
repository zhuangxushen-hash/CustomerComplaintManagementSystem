package com.tencent.service.qa;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 售后升级词「影子模式」。
 *
 * <p><b>为什么单独一套词表，不并进敏感词：</b>敏感词命中会立刻给 {@code notifyUserIds} 发应用消息，
 * 而售后词第一步只想<b>看误报量</b>。两套词共用一个文件会让"加词"和"发告警"绑死，没法只观察不打扰。</p>
 *
 * <p><b>影子期语义（用户 2026-12-02 确认）：</b></p>
 * <ol>
 *   <li>命中只写流水（{@code data/aftersale-hits/{corpid}.jsonl}），<b>不发应用消息</b>；</li>
 *   <li>问答库对这类消息<b>不自动回复</b>，日志记 {@code SKIPPED_HIGH_RISK}。
 *       安全网是既有的「超时未回复」告警——客户没人理时业务员仍会收到提醒；</li>
 *   <li>只扫客户（EXTERNAL）消息。既有敏感词扫描不区分发送人，员工说"退款"也会命中，
 *       售后词不能重复这个坑。</li>
 * </ol>
 *
 * <p>以后要正式开启，只需把 {@code wework.aftersale.notify-enabled} 改成 true 并补发消息逻辑，
 * 词表与命中口径不用动。</p>
 */
@Slf4j
@Service
public class AfterSaleGuardService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int SNIPPET_MAX = 120;

    /** 首次启动时写入的种子词表。两字词起步，避免「退」这种单字把「退回」也吃掉。 */
    private static final List<String> SEED_WORDS = List.of(
            "# 售后升级词（影子模式：命中只记录，不发应用消息）",
            "# 命中后问答库不自动回复，交给人工处理",
            "退款", "退费", "退钱", "退我", "什么时候退",
            "投诉", "举报", "报警", "起诉你们",
            "骗子", "骗钱",
            "解除委托", "解约", "不委托了");

    private final ObjectMapper objectMapper;

    /** 影子流水目录。 */
    private final Path hitsDir;
    private final Path wordsFile;

    @Value("${wework.aftersale.enabled:true}")
    private boolean enabled = true;

    /** 命中售后词后是否禁止问答库自动回复。影子期也建议开，避免机器人乱答退款。 */
    @Value("${wework.aftersale.block-qa-reply:true}")
    private boolean blockQaReply = true;

    /** 是否真的发应用消息。影子期 false。 */
    @Value("${wework.aftersale.notify-enabled:false}")
    private boolean notifyEnabled;

    private final Object lock = new Object();
    private final Set<String> words = new LinkedHashSet<>();

    public AfterSaleGuardService(ObjectMapper objectMapper,
            @Value("${wework.aftersale.words-file:data/aftersale-words.txt}") String wordsFile,
            @Value("${wework.aftersale.hits-dir:data/aftersale-hits}") String hitsDir) {
        this.objectMapper = objectMapper;
        this.wordsFile = Path.of(wordsFile);
        this.hitsDir = Path.of(hitsDir);
    }

    @jakarta.annotation.PostConstruct
    void load() {
        synchronized (lock) {
            try {
                if (!Files.exists(wordsFile)) {
                    Files.createDirectories(wordsFile.toAbsolutePath().getParent());
                    Files.writeString(wordsFile, String.join("\n", SEED_WORDS) + "\n", StandardCharsets.UTF_8);
                    log.info("[售后预警] 已生成种子词表 {}", wordsFile.toAbsolutePath().normalize());
                }
                words.clear();
                for (String line : Files.readAllLines(wordsFile, StandardCharsets.UTF_8)) {
                    String w = line == null ? "" : line.trim();
                    if (!w.isEmpty() && !w.startsWith("#")) {
                        words.add(w);
                    }
                }
                log.info("[售后预警] 加载售后词 {} 条，影子模式={}，拦截问答回复={}",
                        words.size(), !notifyEnabled, blockQaReply);
            } catch (IOException e) {
                // 读不到词表就退化成"不拦截"，不能因为文件问题把自动回复整体关掉
                words.clear();
                log.warn("[售后预警] 加载售后词表失败，本次按无词处理：{}", e.getMessage());
            }
        }
    }

    /** 子串匹配。模块关闭或无词时返回空。 */
    public List<String> match(String text) {
        if (!enabled || !StringUtils.hasText(text)) {
            return List.of();
        }
        synchronized (lock) {
            if (words.isEmpty()) {
                return List.of();
            }
            List<String> hits = new ArrayList<>();
            for (String w : words) {
                if (text.contains(w)) {
                    hits.add(w);
                }
            }
            return hits;
        }
    }

    /** 问答库是否应当对这条消息保持沉默。 */
    public boolean shouldBlockReply(String text) {
        return enabled && blockQaReply && !match(text).isEmpty();
    }

    public List<String> words() {
        synchronized (lock) {
            return new ArrayList<>(words);
        }
    }

    /**
     * 读最近 N 条影子流水（按时间倒序），供后台核对。文件不存在返回空列表。
     */
    public List<Map<String, Object>> recent(String corpid, int limit) {
        int cap = limit <= 0 ? 50 : Math.min(limit, 500);
        Path file = hitsDir.resolve((StringUtils.hasText(corpid) ? corpid : "unknown") + ".jsonl");
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<Map<String, Object>> out = new ArrayList<>();
            for (int i = lines.size() - 1; i >= 0 && out.size() < cap; i--) {
                String line = lines.get(i);
                if (!StringUtils.hasText(line)) {
                    continue;
                }
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> row = objectMapper.readValue(line, Map.class);
                    out.add(row);
                } catch (Exception ignore) {
                    // 单行损坏跳过，不影响整体
                }
            }
            return out;
        } catch (IOException e) {
            log.warn("[售后预警] 读取影子流水失败 corpid={}: {}", corpid, e.getMessage());
            return List.of();
        }
    }

    /**
     * 写一条影子流水。失败只记日志，绝不影响消息处理主流程。
     *
     * @param triggerType TIMEOUT / MENTION / SCAN（SCAN=落库时全量扫描）
     * @param action      QA_BLOCKED（问答库已拦截）/ OBSERVED（仅记录）
     */
    public void recordShadow(String branchId, String corpid, String roomId, String msgid,
            String triggerType, List<String> hits, String text, String action) {
        if (!enabled || hits == null || hits.isEmpty()) {
            return;
        }
        try {
            Files.createDirectories(hitsDir);
            Path file = hitsDir.resolve((StringUtils.hasText(corpid) ? corpid : "unknown") + ".jsonl");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts", LocalDateTime.now(ZoneId.of("Asia/Shanghai")).format(TS));
            row.put("epochMs", Instant.now().toEpochMilli());
            row.put("branchId", branchId == null ? "" : branchId);
            row.put("corpid", corpid == null ? "" : corpid);
            row.put("roomId", roomId == null ? "" : roomId);
            row.put("msgid", msgid == null ? "" : msgid);
            row.put("trigger", triggerType == null ? "" : triggerType);
            row.put("hits", hits);
            row.put("action", action == null ? "" : action);
            row.put("text", snippet(text));
            String line = objectMapper.writeValueAsString(row) + "\n";
            synchronized (lock) {
                Files.writeString(file, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            log.info("[售后预警][影子] 命中 {} 企业={} 群={} 触发={} 处理={}",
                    hits, corpid, roomId, triggerType, action);
        } catch (Exception e) {
            log.warn("[售后预警] 写影子流水失败（忽略）corpid={} roomId={}: {}", corpid, roomId, e.getMessage());
        }
    }

    private static String snippet(String text) {
        if (text == null) {
            return "";
        }
        String t = text.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() <= SNIPPET_MAX ? t : t.substring(0, SNIPPET_MAX) + "…";
    }
}
