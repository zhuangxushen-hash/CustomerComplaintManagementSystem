package com.tencent.service;

import com.tencent.db.LocalDbService;
import jakarta.annotation.PostConstruct;
import lombok.Data;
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

@Data
@Service
public class SensitiveWordService {

    private final LocalDbService localDbService;
    private final com.tencent.service.shadow.ShadowDiffRecorder shadowDiffRecorder;
    private final Path filePath;
    private final Object lock = new Object();
    private final Set<String> words = new LinkedHashSet<>();

    /**
     * 不可变匹配索引；词表变更时整体替换，读侧完全无锁。
     * 见 {@link SensitiveWordIndex}：一次扫描命中全部词，替代原来「每词一次 contains」的线性遍历。
     */
    private volatile SensitiveWordIndex index = SensitiveWordIndex.of(List.of());

    @Value("${wework.sensitive-words.enabled:true}")
    private boolean enabled;

    public SensitiveWordService(LocalDbService localDbService,
            com.tencent.service.shadow.ShadowDiffRecorder shadowDiffRecorder,
            @Value("${wework.sensitive-words.file-path:data/sensitive-words.txt}") String filePathStr) {
        this.localDbService = localDbService;
        this.shadowDiffRecorder = shadowDiffRecorder;
        this.filePath = Path.of(filePathStr);
    }

    @PostConstruct
    void loadInitial() {
        synchronized (lock) {
            try {
                localDbService.ensureSensitiveWordFile(filePath);
                List<String> lines = localDbService.readAllLinesUtf8(filePath);
                words.clear();
                for (String line : lines) {
                    String w = line != null ? line.trim() : "";
                    if (!w.isEmpty() && !w.startsWith("#")) {
                        words.add(w);
                    }
                }
                rebuildIndexLocked();
            } catch (IOException e) {
                throw new UncheckedIOException("加载敏感词文件失败", e);
            }
        }
    }

    public String getFilePath() {
        return filePath.toAbsolutePath().normalize().toString();
    }

    public List<String> getAllSensitiveWords() {
        synchronized (lock) {
            return words.stream().sorted().collect(Collectors.toList());
        }
    }

    /**
     * 子串匹配：明文包含任意敏感词则收集命中项（模块关闭时返回空列表）。
     *
     * <p>走不可变 AC 自动机快照，<strong>不再持锁</strong>：RSA 解密并行化后会有多个线程
     * 同时扫描，原实现的跨线程共享读锁会成为竞争点。快照构造后不可变，读侧无需同步。</p>
     *
     * <p>结果语义与旧实现完全一致：去重、按词表插入顺序返回。</p>
     */
    public List<String> findMatchedWords(String text) {
        return findMatchedWords(text, null, null, -1L);
    }

    /**
     * 带上下文的重载：影子模式下会同时用旧实现（持锁线性遍历）跑一遍并比对命中集合，
     * 差异写入 {@code data/shadow-diff}。上下文仅用于定位差异来源，不参与匹配。
     */
    public List<String> findMatchedWords(String text, String corpid, String msgid, long seq) {
        if (!enabled || text == null || text.isEmpty()) {
            return List.of();
        }
        List<String> current = index.findAll(text);
        if (shadowDiffRecorder != null && shadowDiffRecorder.sensitiveCompareEnabled()) {
            shadowDiffRecorder.countSensitiveCompared();
            List<String> legacy = findMatchedWordsLegacy(text);
            if (!legacy.equals(current)) {
                shadowDiffRecorder.diff(corpid,
                        com.tencent.service.shadow.ShadowDiffRecorder.DiffType.SENSITIVE,
                        msgid, seq,
                        com.tencent.service.shadow.ShadowDiffRecorder.digestHits(legacy),
                        com.tencent.service.shadow.ShadowDiffRecorder.digestHits(current),
                        "命中集合或顺序不一致");
            }
        }
        return current;
    }

    /**
     * 改造前的实现，<strong>原样保留</strong>作为影子对照组：持锁 + 对每个词做一次
     * {@code text.contains(w)}。仅用于对比，不参与主链路。
     */
    List<String> findMatchedWordsLegacy(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        synchronized (lock) {
            List<String> matched = new ArrayList<>();
            for (String w : words) {
                if (w != null && !w.isEmpty() && text.contains(w)) {
                    matched.add(w);
                }
            }
            return matched;
        }
    }

    public int addSensitiveWords(List<String> toAdd) {
        if (toAdd == null || toAdd.isEmpty()) {
            return 0;
        }
        synchronized (lock) {
            int before = words.size();
            for (String raw : toAdd) {
                if (raw == null) {
                    continue;
                }
                String w = raw.trim();
                if (!w.isEmpty()) {
                    words.add(w);
                }
            }
            int added = words.size() - before;
            if (added > 0) {
                persistLocked();
            }
            return added;
        }
    }

    public boolean removeSensitiveWord(String word) {
        if (word == null || word.isBlank()) {
            return false;
        }
        synchronized (lock) {
            boolean removed = words.remove(word.trim());
            if (removed) {
                persistLocked();
            }
            return removed;
        }
    }

    public int removeSensitiveWords(List<String> toRemove) {
        if (toRemove == null || toRemove.isEmpty()) {
            return 0;
        }
        synchronized (lock) {
            int before = words.size();
            for (String raw : toRemove) {
                if (raw != null) {
                    words.remove(raw.trim());
                }
            }
            int removed = before - words.size();
            if (removed > 0) {
                persistLocked();
            }
            return removed;
        }
    }

    public boolean clearSensitiveWords() {
        synchronized (lock) {
            if (words.isEmpty()) {
                return true;
            }
            words.clear();
            persistLocked();
            return true;
        }
    }

    private void persistLocked() {
        try {
            List<String> sorted = new ArrayList<>(words);
            Collections.sort(sorted);
            localDbService.writeLinesUtf8(filePath, sorted);
        } catch (IOException e) {
            throw new UncheckedIOException("保存敏感词文件失败", e);
        } finally {
            rebuildIndexLocked();
        }
    }

    /** 词表变更后重建不可变索引；必须在持有 {@link #lock} 时调用。 */
    private void rebuildIndexLocked() {
        this.index = SensitiveWordIndex.of(words);
    }
}
