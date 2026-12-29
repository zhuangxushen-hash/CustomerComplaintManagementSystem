package com.tencent.service.finance;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;

/**
 * RSA {@code encrypt_random_key} 的并行解密。
 *
 * <p><strong>为什么单独抽出来</strong>：实测单条 RSA-2048 解密约 1ms，是会话存档拉取链路的
 * 绝对大头（1000 条约 979ms，占整体耗时 95%）。这部分是纯 CPU 数学运算，与企微 JNI 无关，
 * 因此可以安全地并行化，而<strong>不需要触碰 JNI 的串行约束</strong>。</p>
 *
 * <p><strong>并发安全</strong>：{@link Cipher} 非线程安全，因此每个工作线程持有自己的实例
 * （{@link ThreadLocal}），并按「私钥 + 填充模式」校验复用。企微绝大多数情况下使用
 * PKCS#1 v1.5，首次成功后该线程后续调用直接命中，不再走 OAEP 探测路径。</p>
 *
 * <p><strong>结果语义</strong>：逐条返回解密结果或错误原因，顺序与入参严格一致；
 * 单条失败不影响其它条目（与旧的逐条 try/catch 行为一致）。</p>
 */
@Slf4j
@Service
public class RsaDecryptService {

    private static final String PKCS1 = "RSA/ECB/PKCS1Padding";
    private static final String OAEP = "RSA/ECB/OAEPWithSHA-1AndMGF1Padding";

    /** 低于该条数直接串行，避免线程池调度开销盖过收益 */
    private static final int MIN_PARALLEL_SIZE = 24;

    /** 每个工作线程至少处理该条数，避免分片过碎 */
    private static final int MIN_CHUNK_SIZE = 24;

    private final ForkJoinPool pool;

    /** 单条解密结果：成功时 error 为 null，失败时 value 为 null */
    public record DecryptResult(String value, String error) {
        static DecryptResult ok(String value) {
            return new DecryptResult(value, null);
        }

        static DecryptResult fail(String error) {
            return new DecryptResult(null, error);
        }
    }

    public RsaDecryptService(
            @Value("${wework.finance.decrypt.parallelism:0}") int configuredParallelism) {
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = configuredParallelism > 0
                ? configuredParallelism
                : Math.max(1, cores - 1);
        this.pool = new ForkJoinPool(threads);
        log.info("[RSA解密] 并行线程数={}（可用核数={}，配置值={}）", threads, cores, configuredParallelism);
    }

    public int parallelism() {
        return pool.getParallelism();
    }

    /**
     * 并行解密一批 {@code encrypt_random_key}。
     *
     * @param encryptedKeys Base64 编码的密文列表，允许含 null
     * @param privateKey    租户私钥
     * @return 与入参等长、顺序一致的结果数组
     */
    public DecryptResult[] decryptAll(List<String> encryptedKeys, PrivateKey privateKey) {
        int n = encryptedKeys == null ? 0 : encryptedKeys.size();
        DecryptResult[] results = new DecryptResult[n];
        if (n == 0) {
            return results;
        }
        if (n < MIN_PARALLEL_SIZE || pool.getParallelism() <= 1) {
            for (int i = 0; i < n; i++) {
                results[i] = decryptOne(encryptedKeys.get(i), privateKey);
            }
            return results;
        }

        int chunks = Math.max(1, Math.min(pool.getParallelism() * 2, n / MIN_CHUNK_SIZE));
        int chunkSize = (n + chunks - 1) / chunks;
        List<Future<?>> futures = new ArrayList<>(chunks);
        for (int c = 0; c < chunks; c++) {
            final int from = c * chunkSize;
            final int to = Math.min(n, from + chunkSize);
            if (from >= to) {
                break;
            }
            futures.add(pool.submit(() -> {
                for (int i = from; i < to; i++) {
                    results[i] = decryptOne(encryptedKeys.get(i), privateKey);
                }
            }));
        }
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("[RSA解密] 并行解密被中断，剩余条目未处理");
                break;
            } catch (Exception e) {
                log.warn("[RSA解密] 并行任务异常：{}", e.getMessage());
            }
        }
        // 理论上分片任务不会遗漏，但中断场景下补齐，避免调用方拿到 null
        for (int i = 0; i < n; i++) {
            if (results[i] == null) {
                results[i] = DecryptResult.fail("并行解密未执行（任务被中断）");
            }
        }
        return results;
    }

    private DecryptResult decryptOne(String encryptedKeyBase64, PrivateKey privateKey) {
        if (encryptedKeyBase64 == null || encryptedKeyBase64.isEmpty()) {
            return DecryptResult.fail("encrypt_random_key 为空");
        }
        byte[] cipherBytes;
        try {
            cipherBytes = Base64.getDecoder().decode(encryptedKeyBase64);
        } catch (IllegalArgumentException e) {
            return DecryptResult.fail("encrypt_random_key 不是合法 Base64：" + e.getMessage());
        }

        Slot slot = SLOT.get();
        // 首次探测填充模式；一旦某个 key 验证过 OAEP，后续直接命中，不再重复试错
        String first = slot.preferred != null ? slot.preferred : PKCS1;
        try {
            return DecryptResult.ok(doFinal(slot, privateKey, first, cipherBytes));
        } catch (GeneralSecurityException firstFailure) {
            slot.cipher = null;
            String alternate = PKCS1.equals(first) ? OAEP : PKCS1;
            try {
                String value = doFinal(slot, privateKey, alternate, cipherBytes);
                slot.preferred = alternate;
                return DecryptResult.ok(value);
            } catch (GeneralSecurityException secondFailure) {
                slot.cipher = null;
                return DecryptResult.fail(
                        "RSA 解密失败（PKCS1 与 OAEP 均不可用）：" + secondFailure.getMessage());
            }
        }
    }

    private static String doFinal(Slot slot, PrivateKey key, String transform, byte[] cipherBytes)
            throws GeneralSecurityException {
        Cipher cipher = slot.cipher;
        if (cipher == null || slot.key != key || !transform.equals(slot.transform)) {
            cipher = Cipher.getInstance(transform);
            cipher.init(Cipher.DECRYPT_MODE, key);
            slot.cipher = cipher;
            slot.key = key;
            slot.transform = transform;
        }
        return new String(cipher.doFinal(cipherBytes), StandardCharsets.ISO_8859_1);
    }

    private static final ThreadLocal<Slot> SLOT = ThreadLocal.withInitial(Slot::new);

    /** 每个工作线程独占的 Cipher 缓存；preferred 记录该 key 下验证过的填充模式 */
    private static final class Slot {
        private Cipher cipher;
        private PrivateKey key;
        private String transform;
        private String preferred;
    }
}
