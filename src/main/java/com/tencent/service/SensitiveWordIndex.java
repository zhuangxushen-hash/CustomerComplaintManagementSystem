package com.tencent.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

/**
 * 敏感词多模式匹配索引（Aho-Corasick 自动机）。
 *
 * <p>设计目标：替代 {@link SensitiveWordService#findMatchedWords} 中「持锁 + 对每个词做一次
 * {@code text.contains(w)}」的线性扫描。一次遍历文本即可找出全部命中词，复杂度从
 * <em>O(文本长度 × 词数)</em> 降到 <em>O(文本长度 + 命中数)</em>。</p>
 *
 * <p><strong>并发语义</strong>：本对象构造完成后完全不可变，所有字段 final 且内部结构不再修改，
 * 因此可以被任意多线程无锁并发读取（JMM 安全发布前提下）。这消除了原实现中跨租户共享的读锁。</p>
 *
 * <p><strong>结果语义与旧实现严格一致</strong>：</p>
 * <ul>
 *   <li>返回「在文本中至少出现一次」的词，同一个词只出现一次（去重）；</li>
 *   <li>返回顺序按词表插入顺序（即调用方传入的迭代顺序），与旧实现遍历顺序相同；</li>
 *   <li>null / 空文本 / 空词表返回空列表；</li>
 *   <li>空字符串词跳过（与旧实现 {@code !w.isEmpty()} 判定一致）。</li>
 * </ul>
 */
public final class SensitiveWordIndex {

    /** 自动机节点：子节点转移表、失败指针、该节点命中的模式下标 */
    private static final class Node {
        private final Map<Character, Node> next = new HashMap<>(2);
        private Node fail;
        private int[] outputs;
    }

    private final Node root;
    private final List<String> words;
    private final int size;

    private SensitiveWordIndex(List<String> rawWords) {
        List<String> valid = new ArrayList<>(rawWords.size());
        for (String w : rawWords) {
            if (w != null && !w.isEmpty()) {
                valid.add(w);
            }
        }
        this.words = List.copyOf(valid);
        this.size = this.words.size();
        this.root = new Node();
        for (int i = 0; i < size; i++) {
            insert(this.words.get(i), i);
        }
        buildFailureLinks();
    }

    /**
     * 由词表构建索引。构造开销与词表规模成正比，应在词表变更时整体重建，
     * 而不是每次查询时创建。
     *
     * @param rawWords 词表，顺序决定命中结果的返回顺序
     */
    public static SensitiveWordIndex of(Collection<String> rawWords) {
        if (rawWords == null) {
            return new SensitiveWordIndex(List.of());
        }
        return new SensitiveWordIndex(new ArrayList<>(rawWords));
    }

    /** 索引中的有效词数（已剔除 null 与空串） */
    public int size() {
        return size;
    }

    /** 索引是否为空（空索引下所有查询恒返回空列表） */
    public boolean isEmpty() {
        return size == 0;
    }

    /**
     * 找出文本中命中的全部敏感词。
     *
     * @param text 待匹配文本，null 或空串返回空列表
     * @return 去重后、按词表插入顺序排列的命中词
     */
    public List<String> findAll(String text) {
        if (text == null || text.isEmpty() || size == 0) {
            return List.of();
        }
        boolean[] hit = null;
        Node cur = root;
        final int n = text.length();
        for (int i = 0; i < n; i++) {
            char ch = text.charAt(i);
            while (cur != root && !cur.next.containsKey(ch)) {
                cur = cur.fail;
            }
            Node nx = cur.next.get(ch);
            cur = nx != null ? nx : root;
            if (cur.outputs != null) {
                if (hit == null) {
                    hit = new boolean[size];
                }
                for (int idx : cur.outputs) {
                    hit[idx] = true;
                }
            }
        }
        if (hit == null) {
            return List.of();
        }
        List<String> matched = new ArrayList<>(4);
        for (int i = 0; i < size; i++) {
            if (hit[i]) {
                matched.add(words.get(i));
            }
        }
        return matched;
    }

    /**
     * 只判断是否存在命中，不收集具体词。命中率高、调用方不关心命中项时更快
     * （找到第一个即可提前返回）。
     */
    public boolean containsAny(String text) {
        if (text == null || text.isEmpty() || size == 0) {
            return false;
        }
        Node cur = root;
        final int n = text.length();
        for (int i = 0; i < n; i++) {
            char ch = text.charAt(i);
            while (cur != root && !cur.next.containsKey(ch)) {
                cur = cur.fail;
            }
            Node nx = cur.next.get(ch);
            cur = nx != null ? nx : root;
            if (cur.outputs != null) {
                return true;
            }
        }
        return false;
    }

    private void insert(String word, int index) {
        Node cur = root;
        for (int i = 0; i < word.length(); i++) {
            char ch = word.charAt(i);
            cur = cur.next.computeIfAbsent(ch, k -> new Node());
        }
        cur.outputs = appendOutput(cur.outputs, index);
    }

    private void buildFailureLinks() {
        Queue<Node> queue = new ArrayDeque<>();
        root.fail = null;
        for (Node child : root.next.values()) {
            child.fail = root;
            queue.add(child);
        }
        while (!queue.isEmpty()) {
            Node cur = queue.poll();
            if (cur.fail != null && cur.fail.outputs != null) {
                cur.outputs = mergeOutputs(cur.outputs, cur.fail.outputs);
            }
            for (Map.Entry<Character, Node> entry : cur.next.entrySet()) {
                char ch = entry.getKey();
                Node child = entry.getValue();
                Node f = cur.fail;
                while (f != null && !f.next.containsKey(ch)) {
                    f = f.fail;
                }
                child.fail = (f == null) ? root : f.next.get(ch);
                queue.add(child);
            }
        }
    }

    private static int[] appendOutput(int[] existing, int value) {
        if (existing == null) {
            return new int[] {value};
        }
        int[] merged = new int[existing.length + 1];
        System.arraycopy(existing, 0, merged, 0, existing.length);
        merged[existing.length] = value;
        return merged;
    }

    private int[] mergeOutputs(int[] own, int[] inherited) {
        if (own == null) {
            return inherited.clone();
        }
        int[] merged = new int[own.length + inherited.length];
        int pos = 0;
        for (int v : own) {
            merged[pos++] = v;
        }
        outer:
        for (int v : inherited) {
            for (int i = 0; i < own.length; i++) {
                if (own[i] == v) {
                    continue outer;
                }
            }
            merged[pos++] = v;
        }
        if (pos == merged.length) {
            return merged;
        }
        int[] trimmed = new int[pos];
        System.arraycopy(merged, 0, trimmed, 0, pos);
        return trimmed;
    }
}
