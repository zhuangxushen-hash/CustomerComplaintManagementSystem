package com.tencent.service.shadow;

import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 影子对比结果的落盘器。
 *
 * <p><strong>影子模式的目的</strong>：新程序与旧实现在同一批真实数据上并行跑，
 * 若行为完全一致则安全切正。本组件只负责「记录」，不参与任何业务判断，也不改变主链路结果。</p>
 *
 * <p><strong>为什么不是起两个进程</strong>：{@code seq} 游标、SLA 状态文件、企微 {@code message/send}
 * 都是单写者设计。两个进程并行会互相推进游标导致漏拉、互相覆盖 pending 状态、把同一条告警发两遍。
 * 因此影子跑在同一进程内，数据只拉一次、状态只写一份、告警只发一次，仅算法跑两遍。</p>
 *
 * <p><strong>输出</strong>（目录见 {@code wework.shadow.compare.dir}）：</p>
 * <ul>
 *   <li>{@code {corpid}_diff.jsonl} —— 只记差异，一条一行，用于定位问题；</li>
 *   <li>{@code {corpid}_stats.jsonl} —— 每批一行统计，用于算覆盖率与差异率。</li>
 * </ul>
 *
 * <p>只写差异而非全量，避免一周写满磁盘；统计行保证分母可算，差异率不会失真。</p>
 */
@Slf4j
@Component
public class ShadowDiffRecorder {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final boolean enabled;
    private final boolean decryptCompare;
    private final boolean sensitiveCompare;
    private final Path dir;
    private final int maxSamplesPerCorpid;

    private final Object writeLock = new Object();
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicLong> sampleCounter =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final AtomicLong decryptDiffTotal = new AtomicLong();
    private final AtomicLong sensitiveDiffTotal = new AtomicLong();
    private final AtomicLong sensitiveComparedTotal = new AtomicLong();
    private final AtomicLong slaAnomalyTotal = new AtomicLong();

    public ShadowDiffRecorder(
            @Value("${wework.shadow.compare.enabled:false}") boolean enabled,
            @Value("${wework.shadow.compare.decrypt:true}") boolean decryptCompare,
            @Value("${wework.shadow.compare.sensitive:true}") boolean sensitiveCompare,
            @Value("${wework.shadow.compare.dir:data/shadow-diff}") String dir,
            @Value("${wework.shadow.compare.max-samples-per-corp:5000}") int maxSamplesPerCorpid) {
        this.enabled = enabled;
        this.decryptCompare = decryptCompare;
        this.sensitiveCompare = sensitiveCompare;
        this.dir = Path.of(dir);
        this.maxSamplesPerCorpid = Math.max(100, maxSamplesPerCorpid);
        if (enabled) {
            log.info("[影子对比] 已开启 dir={} decrypt={} sensitive={} 单企业差异样本上限={}",
                    this.dir.toAbsolutePath().normalize(), decryptCompare, sensitiveCompare, this.maxSamplesPerCorpid);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean decryptCompareEnabled() {
        return enabled && decryptCompare;
    }

    public boolean sensitiveCompareEnabled() {
        return enabled && sensitiveCompare;
    }

    /** 差异类型 */
    public enum DiffType {
        /** RSA 解密得到的明文不一致 */
        DECRYPT,
        /** 敏感词命中集合不一致 */
        SENSITIVE,
        /** SLA 异步任务异常（丢批 / 乱序 / 执行失败） */
        SLA
    }

    /**
     * 记录一条差异。命中样本上限后停止写明细，但仍在统计中计数。
     */
    public void diff(String corpid, DiffType type, String msgid, long seq,
            String legacyDigest, String currentDigest, String detail) {
        if (!enabled) {
            return;
        }
        if (type == DiffType.DECRYPT) {
            decryptDiffTotal.incrementAndGet();
        } else if (type == DiffType.SENSITIVE) {
            sensitiveDiffTotal.incrementAndGet();
        } else {
            slaAnomalyTotal.incrementAndGet();
        }
        // 明细有上限：真出现系统性差异时不至于一周写满磁盘；计数不受限，差异率仍然准确
        if (type != DiffType.SLA && !allowSampleDetail(corpid)) {
            return;
        }
        JSONObject row = new JSONObject(true);
        row.put("ts", LocalDateTime.now().format(TS));
        row.put("corpid", corpid);
        row.put("type", type.name());
        row.put("msgid", msgid);
        row.put("seq", seq);
        row.put("legacy", abbreviate(legacyDigest, 400));
        row.put("current", abbreviate(currentDigest, 400));
        if (detail != null) {
            row.put("detail", abbreviate(detail, 400));
        }
        append(resolve(corpid, "_diff.jsonl"), row.toJSONString());
    }

    /**
     * 记录一批的对比统计。每批一行，无论有没有差异都要写，否则差异率的分母会缺失。
     * 敏感词的对比量取本组件内部累计值（该层不感知批次边界）。
     */
    public void batchStats(String corpid, String tenant, int batchIndex,
            int messageCount, int decryptCompared, int decryptDiff) {
        if (!enabled) {
            return;
        }
        JSONObject row = new JSONObject(true);
        row.put("ts", LocalDateTime.now().format(TS));
        row.put("corpid", corpid);
        row.put("tenant", tenant);
        row.put("batch", batchIndex);
        row.put("messages", messageCount);
        row.put("decryptCompared", decryptCompared);
        row.put("decryptDiff", decryptDiff);
        row.put("sensitiveComparedTotal", sensitiveComparedTotal.get());
        row.put("sensitiveDiffTotal", sensitiveDiffTotal.get());
        append(resolve(corpid, "_stats.jsonl"), row.toJSONString());
    }

    /** 敏感词每做一次影子对比就调用一次，用于计算差异率的分母 */
    public void countSensitiveCompared() {
        if (enabled) {
            sensitiveComparedTotal.incrementAndGet();
        }
    }

    public long sensitiveComparedTotal() {
        return sensitiveComparedTotal.get();
    }

    public long decryptDiffTotal() {
        return decryptDiffTotal.get();
    }

    public long sensitiveDiffTotal() {
        return sensitiveDiffTotal.get();
    }

    public long slaAnomalyTotal() {
        return slaAnomalyTotal.get();
    }

    /** 每个企业的差异明细样本上限控制（与类型无关，共用一个额度） */
    private boolean allowSampleDetail(String corpid) {
        AtomicLong counter = sampleCounter.computeIfAbsent(corpid, k -> new AtomicLong());
        return counter.incrementAndGet() <= maxSamplesPerCorpid;
    }

    private Path resolve(String corpid, String suffix) {
        return dir.resolve(sanitize(corpid) + suffix);
    }

    private void append(Path path, String line) {
        synchronized (writeLock) {
            try {
                Files.createDirectories(path.getParent());
                Files.writeString(path, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                log.debug("[影子对比] 写入失败（忽略，不影响主链路）：{}", e.getMessage());
            }
        }
    }

    private static String sanitize(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        return value.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    /** 供外部构造命中集合的可比字符串（排序后拼接，避免顺序差异被误判为差异） */
    public static String digestHits(List<String> hits) {
        if (hits == null || hits.isEmpty()) {
            return "";
        }
        return hits.stream().filter(java.util.Objects::nonNull).sorted()
                .reduce((a, b) -> a + "|" + b).orElse("");
    }
}
