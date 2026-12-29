package com.tencent.service;

import com.tencent.db.LocalDbService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 无效客户消息剔除规则集（白名单整条匹配，宁漏勿杀）。
 *
 * <p>规则文件 {@code data/invalid-msg-rules.txt}，与敏感词库同套路：按行 UTF-8、# 注释、热更新。
 * 运行模式由配置驱动：
 * <ul>
 *   <li>{@code enabled=false, shadow=true}（默认）：影子模式——只评估并打日志，不改变超时告警行为</li>
 *   <li>{@code enabled=true}：剔除生效——无效消息不刷新超时计时</li>
 *   <li>{@code enabled=false, shadow=false}：完全关闭，零评估开销</li>
 * </ul></p>
 */
@Slf4j
@Service
public class InvalidCustomerMsgService {

    private final LocalDbService localDbService;
    private final Path filePath;
    private final Object lock = new Object();
    /** 已归一化的白名单（比对与展示共用）。 */
    private final Set<String> whitelist = new LinkedHashSet<>();

    @Value("${wework.invalid-msg.enabled:false}")
    private boolean enabled;

    @Value("${wework.invalid-msg.shadow:true}")
    private boolean shadow;

    public InvalidCustomerMsgService(LocalDbService localDbService,
            @Value("${wework.invalid-msg.file-path:data/invalid-msg-rules.txt}") String filePathStr) {
        this.localDbService = localDbService;
        this.filePath = Path.of(filePathStr);
    }

    @PostConstruct
    void loadInitial() {
        synchronized (lock) {
            try {
                localDbService.ensureSensitiveWordFile(filePath);
                List<String> lines = localDbService.readAllLinesUtf8(filePath);
                whitelist.clear();
                for (String line : lines) {
                    String w = line != null ? line.trim() : "";
                    if (!w.isEmpty() && !w.startsWith("#")) {
                        String normalized = InvalidMsgEvaluator.normalizeRule(w);
                        if (!normalized.isEmpty()) {
                            whitelist.add(normalized);
                        }
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("加载无效消息规则文件失败", e);
            }
            log.info("[无效消息剔除] 规则加载完成 enabled={} shadow={} 白名单 {} 条 file={}", enabled, shadow, whitelist.size(), filePath);
        }
    }

    public String getFilePath() {
        return filePath.toAbsolutePath().normalize().toString();
    }

    /** 剔除是否生效（true = 无效消息不刷新超时计时）。 */
    public boolean isSuppressionActive() {
        return enabled;
    }

    /** 影子模式是否生效（enabled=false 且 shadow=true：只记录不改行为）。 */
    public boolean isShadowActive() {
        return !enabled && shadow;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isShadow() {
        return shadow;
    }

    public List<String> getAllRules() {
        synchronized (lock) {
            return whitelist.stream().collect(Collectors.toList());
        }
    }

    /**
     * 单条消息是否为「无效客户消息」。
     *
     * @param msgType       明文根节点 msgtype（来自 SessionArchiveMessageMeta.Parsed）
     * @param plaintextJson 明文 JSON（text/markdown/mixed 时抽取文本片段）
     */
    public boolean isInvalidMessage(String msgType, String plaintextJson) {
        List<String> segments;
        synchronized (lock) {
            if (!enabled && !shadow) {
                return false;
            }
            // 表情消息（emotion）没有文本片段，走不到白名单匹配；单独判为无效消息，
            // 避免客户只发一个表情就触发超时告警（2026-11-30 按周报 A2 口径加入）。
            // 只覆盖 emotion：图片/语音/文件仍正常计时，不当无效消息。
            if ("emotion".equalsIgnoreCase(msgType)) {
                return true;
            }
            // 视频号（sphfeed）消息：客户转发/点赞的视频号内容不是「催问」，不刷新超时计时。
            // 2026-12-07 按示例甲 12-06 的误报案例加入（客户连发 5 条 sphfeed 触发两次 120min 超时告警），
            // 口径与 emotion 一致：只覆盖 sphfeed，图片/语音/文件仍正常计时。
            if ("sphfeed".equalsIgnoreCase(msgType)) {
                return true;
            }
            segments = extractSegments(msgType, plaintextJson);
            return InvalidMsgEvaluator.isInvalid(msgType, segments, whitelist);
        }
    }

    private static List<String> extractSegments(String msgType, String plaintextJson) {
        if (!"text".equals(msgType) && !"markdown".equals(msgType) && !"mixed".equals(msgType)) {
            return List.of();
        }
        return com.tencent.service.finance.SessionArchiveTextExtractor.extractTextSegments(plaintextJson);
    }

    public int addRules(List<String> toAdd) {
        if (toAdd == null || toAdd.isEmpty()) {
            return 0;
        }
        synchronized (lock) {
            int before = whitelist.size();
            for (String raw : toAdd) {
                if (raw == null) {
                    continue;
                }
                String normalized = InvalidMsgEvaluator.normalizeRule(raw.trim());
                if (!normalized.isEmpty()) {
                    whitelist.add(normalized);
                }
            }
            int added = whitelist.size() - before;
            if (added > 0) {
                persistLocked();
            }
            return added;
        }
    }

    public boolean removeRule(String rule) {
        if (rule == null || rule.isBlank()) {
            return false;
        }
        synchronized (lock) {
            boolean removed = whitelist.remove(InvalidMsgEvaluator.normalizeRule(rule.trim()));
            if (removed) {
                persistLocked();
            }
            return removed;
        }
    }

    public int removeRules(List<String> toRemove) {
        if (toRemove == null || toRemove.isEmpty()) {
            return 0;
        }
        synchronized (lock) {
            int before = whitelist.size();
            for (String raw : toRemove) {
                if (raw != null) {
                    whitelist.remove(InvalidMsgEvaluator.normalizeRule(raw.trim()));
                }
            }
            int removed = before - whitelist.size();
            if (removed > 0) {
                persistLocked();
            }
            return removed;
        }
    }

    public boolean clearRules() {
        synchronized (lock) {
            if (whitelist.isEmpty()) {
                return true;
            }
            whitelist.clear();
            persistLocked();
            return true;
        }
    }

    private void persistLocked() {
        try {
            List<String> sorted = new ArrayList<>(whitelist);
            Collections.sort(sorted);
            localDbService.writeLinesUtf8(filePath, sorted);
        } catch (IOException e) {
            throw new UncheckedIOException("保存无效消息规则文件失败", e);
        }
    }
}
