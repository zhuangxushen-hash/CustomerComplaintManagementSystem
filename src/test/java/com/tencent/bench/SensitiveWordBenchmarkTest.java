package com.tencent.bench;

import com.tencent.service.SensitiveWordIndex;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 性能基线对比：用真实词库与真实量级消息，量化改造前后的实际差距。
 *
 * <p>本类只做测量，不修改任何生产行为。跑法：
 * {@code mvn -q test -Dtest=SensitiveWordBenchmarkTest}</p>
 */
class SensitiveWordBenchmarkTest {

    private static final int CORPUS_SIZE = 20_000;

    // ---------------------------------------------------------------- 正确性

    @Test
    void ac_index_matches_linear_scan_exactly() throws Exception {
        List<String> words = loadWords();
        SensitiveWordIndex index = SensitiveWordIndex.of(words);
        List<String> corpus = buildCorpus(CORPUS_SIZE);

        int withHit = 0;
        for (String text : corpus) {
            List<String> expected = linearScan(words, text);
            List<String> actual = index.findAll(text);
            assertEquals(expected, actual, "命中结果与旧实现不一致：" + text);
            if (!expected.isEmpty()) {
                withHit++;
            }
        }
        System.out.printf("[correctness] 词数=%d 样本=%d 命中样本=%d 结果完全一致%n",
                index.size(), corpus.size(), withHit);
    }

    // ------------------------------------------------------------ 单线程扫描

    @Test
    void single_thread_scan_comparison() throws Exception {
        List<String> words = loadWords();
        SensitiveWordIndex index = SensitiveWordIndex.of(words);
        List<String> corpus = buildCorpus(CORPUS_SIZE);
        Object legacyLock = new Object();

        long legacy = 0;
        long modern = 0;
        // 预热 + 取最优轮次，避免 JIT 未编译导致的首轮噪声
        for (int round = 0; round < 4; round++) {
            long t0 = System.nanoTime();
            long sink = 0;
            for (String text : corpus) {
                synchronized (legacyLock) {
                    sink += linearScan(words, text).size();
                }
            }
            long t1 = System.nanoTime();
            long sink2 = 0;
            for (String text : corpus) {
                sink2 += index.findAll(text).size();
            }
            long t2 = System.nanoTime();
            if (round >= 2) {
                legacy = Math.min(legacy == 0 ? Long.MAX_VALUE : legacy, t1 - t0);
                modern = Math.min(modern == 0 ? Long.MAX_VALUE : modern, t2 - t1);
            }
            if (sink != sink2) {
                throw new IllegalStateException("命中数不一致");
            }
        }
        report("单线程", corpus.size(), legacy, modern);
    }

    // -------------------------------------------------------------- 并发争锁

    @Test
    void concurrent_scan_comparison() throws Exception {
        int threads = 8;
        int perThread = 2_500;
        List<String> words = loadWords();
        SensitiveWordIndex index = SensitiveWordIndex.of(words);
        List<String> corpus = buildCorpus(perThread);

        long legacy = runConcurrent(threads, corpus, words, null, true);
        long modern = runConcurrent(threads, corpus, words, index, false);
        report(threads + " 线程并发", (long) threads * perThread, legacy, modern);
    }

    private long runConcurrent(int threads, List<String> corpus, List<String> words,
            SensitiveWordIndex index, boolean useLegacy) throws Exception {
        long best = Long.MAX_VALUE;
        for (int round = 0; round < 4; round++) {
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            AtomicLong sink = new AtomicLong();
            long t0 = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        long local = 0;
                        for (String text : corpus) {
                            local += useLegacy ? linearScan(words, text).size() : index.findAll(text).size();
                        }
                        sink.addAndGet(local);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            done.await(5, TimeUnit.MINUTES);
            long elapsed = System.nanoTime() - t0;
            pool.shutdownNow();
            if (sink.get() == 0 && round == 0) {
                throw new IllegalStateException("并发测量未产生结果");
            }
            if (round >= 2) {
                best = Math.min(best, elapsed);
            }
        }
        return best;
    }

    // ---------------------------------------------------------- RSA 解密开销

    @Test
    void rsa_cipher_reuse_comparison() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();

        int samples = 1_000;
        List<String> encoded = new ArrayList<>(samples);
        Random random = new Random(42);
        for (int i = 0; i < samples; i++) {
            byte[] keyMaterial = new byte[32];
            random.nextBytes(keyMaterial);
            Cipher enc = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            enc.init(Cipher.ENCRYPT_MODE, pair.getPublic());
            encoded.add(Base64.getEncoder().encodeToString(enc.doFinal(keyMaterial)));
        }

        long legacy = 0;
        long modern = 0;
        for (int round = 0; round < 4; round++) {
            long t0 = System.nanoTime();
            int ok = 0;
            for (String cipherText : encoded) {
                // 现状：每条消息新建 Cipher，失败再新建一个 OAEP 重试
                try {
                    Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                    cipher.init(Cipher.DECRYPT_MODE, pair.getPrivate());
                    cipher.doFinal(Base64.getDecoder().decode(cipherText));
                    ok++;
                } catch (Exception e) {
                    Cipher retry = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding");
                    retry.init(Cipher.DECRYPT_MODE, pair.getPrivate());
                    retry.doFinal(Base64.getDecoder().decode(cipherText));
                    ok++;
                }
            }
            long t1 = System.nanoTime();
            int ok2 = 0;
            ThreadLocal<Cipher> cache = ThreadLocal.withInitial(() -> {
                try {
                    Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                    cipher.init(Cipher.DECRYPT_MODE, pair.getPrivate());
                    return cipher;
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            for (String cipherText : encoded) {
                cache.get().doFinal(Base64.getDecoder().decode(cipherText));
                ok2++;
            }
            long t2 = System.nanoTime();
            if (ok != ok2) {
                throw new IllegalStateException("解密条数不一致");
            }
            if (round >= 2) {
                legacy = Math.min(legacy == 0 ? Long.MAX_VALUE : legacy, t1 - t0);
                modern = Math.min(modern == 0 ? Long.MAX_VALUE : modern, t2 - t1);
            }
        }
        report("RSA 解密", samples, legacy, modern);
        System.out.println("[note] 解密属于纯 CPU 段，相对网络等待占比需在生产基线中确认");
    }

    // ------------------------------------------------------ 并行解密加速比

    @Test
    void parallel_rsa_decrypt_scaling() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();

        int total = 2_000;
        List<String> encoded = new ArrayList<>(total);
        Random random = new Random(11);
        for (int i = 0; i < total; i++) {
            byte[] keyMaterial = new byte[32];
            random.nextBytes(keyMaterial);
            Cipher enc = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            enc.init(Cipher.ENCRYPT_MODE, pair.getPublic());
            encoded.add(Base64.getEncoder().encodeToString(enc.doFinal(keyMaterial)));
        }

        long serial = timeSerialDecrypt(encoded, pair);
        System.out.printf("[scale] 串行解密 %d 条 = %.0fms (%.0fμs/条)%n",
                total, serial / 1e6, serial / 1000.0 / total);

        int cores = Runtime.getRuntime().availableProcessors();
        System.out.println("[scale] 本机可用核数 = " + cores);
        for (int threads : new int[] {2, 4, 8}) {
            if (threads > cores * 2) {
                continue;
            }
            long parallel = timeParallelDecrypt(encoded, pair, threads);
            System.out.printf("[scale] %d 线程并行 = %.0fms  加速比=%.2f×  有效核数=%.2f%n",
                    threads, parallel / 1e6, (double) serial / parallel,
                    (double) serial / parallel);
        }
    }

    private long timeSerialDecrypt(List<String> encoded, KeyPair pair) throws Exception {
        long best = Long.MAX_VALUE;
        for (int round = 0; round < 3; round++) {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.DECRYPT_MODE, pair.getPrivate());
            long t0 = System.nanoTime();
            for (String s : encoded) {
                cipher.doFinal(Base64.getDecoder().decode(s));
            }
            long elapsed = System.nanoTime() - t0;
            if (round >= 1) {
                best = Math.min(best, elapsed);
            }
        }
        return best;
    }

    private long timeParallelDecrypt(List<String> encoded, KeyPair pair, int threads) throws Exception {
        long best = Long.MAX_VALUE;
        for (int round = 0; round < 3; round++) {
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch done = new CountDownLatch(threads);
            int chunk = (encoded.size() + threads - 1) / threads;
            long t0 = System.nanoTime();
            for (int t = 0; t < threads; t++) {
                int from = t * chunk;
                int to = Math.min(encoded.size(), from + chunk);
                if (from >= to) {
                    done.countDown();
                    continue;
                }
                pool.submit(() -> {
                    try {
                        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                        cipher.init(Cipher.DECRYPT_MODE, pair.getPrivate());
                        for (int i = from; i < to; i++) {
                            cipher.doFinal(Base64.getDecoder().decode(encoded.get(i)));
                        }
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await(5, TimeUnit.MINUTES);
            long elapsed = System.nanoTime() - t0;
            pool.shutdownNow();
            if (round >= 1) {
                best = Math.min(best, elapsed);
            }
        }
        return best;
    }

    // -------------------------------------------------------------- 旧实现复刻

    private static List<String> linearScan(List<String> words, String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        List<String> matched = new ArrayList<>();
        for (String w : words) {
            if (w != null && !w.isEmpty() && text.contains(w)) {
                matched.add(w);
            }
        }
        return matched;
    }

    // ------------------------------------------------------------------ 辅助

    private static List<String> loadWords() throws Exception {
        Path path = Path.of("data/sensitive-words.txt");
        List<String> raw = Files.readAllLines(path, StandardCharsets.UTF_8);
        List<String> words = new ArrayList<>();
        for (String line : raw) {
            String w = line == null ? "" : line.trim();
            if (!w.isEmpty() && !w.startsWith("#") && !words.contains(w)) {
                words.add(w);
            }
        }
        return words;
    }

    private List<String> buildCorpus(int size) throws Exception {
        String[] templates = {
                "律师您好，我这个案子能追回多少钱？",
                "我交了钱你们就不管了，我要投诉你们",
                "对方一直拖着不给，我都快崩溃了",
                "请问起诉需要准备哪些材料，大概多久",
                "你们这个收费是怎么算的，能不能先说明白",
                "我朋友说你们就是骗子，退钱！",
                "合同我已经签了，接下来走什么流程",
                "法院那边什么时候能有结果",
                "我要举报你们虚假宣传，太气人了",
                "感谢律师，钱已经到账了",
                "这个月工资都被拖欠了，家里还有老人要养",
                "你们承诺的全额赔付呢？",
                "麻烦帮我看看这个判决书是什么意思",
                "证据我都有，聊天记录和转账凭证",
                "好的，那我再等等，有进展随时联系我",
        };
        String[] weakHits = {"垃圾", "骗子", "投诉", "退钱", "举报", "全额赔付", "12315", "他妈的"};
        Random random = new Random(7);
        List<String> corpus = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            String base = templates[random.nextInt(templates.length)];
            if (random.nextInt(10) == 0) {
                base = base + "，" + weakHits[random.nextInt(weakHits.length)];
            }
            corpus.add(base);
        }
        return corpus;
    }

    private static void report(String scene, long count, long legacyNanos, long modernNanos) {
        double legacyMs = legacyNanos / 1_000_000.0;
        double modernMs = modernNanos / 1_000_000.0;
        double speedup = modernNanos == 0 ? 0 : (double) legacyNanos / modernNanos;
        System.out.printf(
                "[bench] %-10s 样本=%d  旧=%.1fms(%.2fμs/条)  新=%.1fms(%.2fμs/条)  提升=%.2f×%n",
                scene, count, legacyMs, legacyMs * 1000 / count, modernMs, modernMs * 1000 / count, speedup);
    }
}
