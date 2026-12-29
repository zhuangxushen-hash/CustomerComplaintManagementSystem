package com.tencent.service.finance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.tencent.wework.Finance;
import com.tencent.wework.FinanceNativeLibrary;
import com.tencent.config.FinanceArchiveProperties;
import com.tencent.config.WeWorkHttpProperties;
import com.tencent.dto.finance.FinanceArchiveDecryptedItem;
import com.tencent.dto.finance.FinanceArchivePullResponse;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.WeWorkConfig;
import com.tencent.service.BranchApiRouting;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.Security;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 参照官方 Finance SDK demo：{@link Finance#GetChatData} 拉取密文，
 * RSA 解密 {@code encrypt_random_key}，再 {@link Finance#DecryptData}。
 *
 * <p>多租户场景下，解密私钥的业务配置保存在 {@code data/wework-configs.json}（{@link WeWorkConfig}），
 * 由 {@link com.tencent.schedule.FinanceArchiveTenantScheduleRegistrar} 等调用方读取该 JSON 后传入
 * {@link #pullDecrypt(long, int, String, String, String, int)}；本 Service 不直接解析该文件。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "wework.finance", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FinanceArchiveService {

    /**
     * 企业微信官方 Finance JNI 未声明多线程安全；多租户定时任务在同进程并发调用时易出现崩溃或返回异常。
     * 因此在同一 JVM 内将所有 {@link Finance#NewSdk()}～{@link Finance#DestroySdk(long)} 临界区串行化。
     */
    private static final Object FINANCE_JNI_MONITOR = new Object();

    private final FinanceArchiveProperties properties;
    private final WeWorkHttpProperties httpProperties;

    /**
     * RSA {@code encrypt_random_key} 并行解密。该段实测占整条链路约 95% 的耗时，
     * 且与企微 JNI 无关，可安全并行而不触碰 {@link #FINANCE_JNI_MONITOR} 的串行约束。
     */
    private final RsaDecryptService rsaDecryptService;

    /**
     * 影子对比记录器：开启后同一批密文会用旧实现（逐条新建 Cipher、顺序解密）再跑一遍，
     * 与并行结果逐条比对，差异落 {@code data/shadow-diff}。不改变任何主链路输出。
     */
    private final com.tencent.service.shadow.ShadowDiffRecorder shadowDiffRecorder;

    /** 解析后的 {@link PrivateKey} 缓存；key 为 {@code INLINE:sha256} 或 PEM 文件路径描述 */
    private final ConcurrentHashMap<String, PrivateKey> privateKeyCache = new ConcurrentHashMap<>();

    /**
     * 按指定企业凭证拉取会话存档并解密。
     *
     * <p><strong>租户解密私钥的数据来源</strong>应为持久化配置 {@code data/wework-configs.json}（即管理端维护的
     * {@link WeWorkConfig}）：调用方（如定时任务）先从该 JSON 读出 {@link WeWorkConfig#getPrivateKeyPem()}，
     * 再传入 {@code privateKeyPemOverride}。若为空则回退 {@code wework.finance.private-key-path}。
     * 本方法仅根据入参与全局属性解析密钥，不读取 {@code wework-configs.json}。</p>
     *
     * @param seq                   起始 seq（官方语义：从该 seq 之后拉取）
     * @param limit                 单次条数（≤1000）
     * @param corpid                企业 ID（通常来自 JSON 或 yml）
     * @param sessionArchiveSecret  会话存档 Secret（通常来自 JSON 或 yml 的 sessionArchiveSecret）
     * @param privateKeyPemOverride 通常对应 JSON 字段 {@code privateKeyPem}：非空则按 PEM 正文解析私钥；否则从全局路径加载
     * @param timeoutSeconds        JNI {@code GetChatData} 超时（秒）
     */
    public FinanceArchivePullResponse pullDecrypt(
            long seq,
            int limit,
            String corpid,
            String sessionArchiveSecret,
            String privateKeyPemOverride,
            int timeoutSeconds,
            BranchCompany branch) {
        if (corpid == null
                || corpid.isBlank()
                || sessionArchiveSecret == null
                || sessionArchiveSecret.isBlank()) {
            return FinanceArchivePullResponse.failure("corpid 或会话存档 secret 为空，无法初始化 Finance SDK");
        }
        FinanceNativeLibrary.ensureLoaded(properties.getNativeLibDir());
        synchronized (FINANCE_JNI_MONITOR) {
            return pullDecryptUnderJniLock(
                    seq, limit, corpid, sessionArchiveSecret, privateKeyPemOverride, timeoutSeconds, branch);
        }
    }

    /** 必须在持有 {@link #FINANCE_JNI_MONITOR} 时调用 */
    private FinanceArchivePullResponse pullDecryptUnderJniLock(
            long seq,
            int limit,
            String corpid,
            String sessionArchiveSecret,
            String privateKeyPemOverride,
            int timeoutSeconds,
            BranchCompany branch) {
        long sdk = Finance.NewSdk();
        try {
            int init = Finance.Init(sdk, corpid, sessionArchiveSecret);
            if (init != 0) {
                return FinanceArchivePullResponse.failure(
                        "Finance.Init 失败，返回码=" + BranchApiRouting.formatFinanceSdkReturnCode(init));
            }

            long slice = Finance.NewSlice();
            final String rawJson;
            try {
                String logUrl = BranchApiRouting.buildFinanceGetChatDataLogUrl(branch, httpProperties, seq, limit);
                String jniProxy = BranchApiRouting.resolveFinanceJniProxy(branch, httpProperties);
                String jniPasswd = BranchApiRouting.resolveFinanceJniProxyPasswd(branch);
                boolean jniAuth = jniPasswd != null && !jniPasswd.isBlank();
                log.info(
                        "[会话存档] GetChatData url={} corpid={} seq={} limit={} timeoutSec={} forwardProxy={} proxyAuth={}",
                        logUrl,
                        corpid,
                        seq,
                        limit,
                        timeoutSeconds,
                        jniProxy.isBlank() ? "(直连)" : jniProxy,
                        jniAuth ? "已配置" : "无");
                int ret =
                        Finance.GetChatData(
                                sdk,
                                seq,
                                limit,
                                jniProxy,
                                jniPasswd,
                                timeoutSeconds,
                                slice);
                if (ret != 0) {
                    return FinanceArchivePullResponse.failure(
                            "Finance.GetChatData 失败，返回码="
                                    + BranchApiRouting.formatFinanceSdkReturnCode(ret)
                                    + " corpid="
                                    + corpid
                                    + " forwardProxy="
                                    + (jniProxy.isBlank() ? "(直连)" : jniProxy));
                }
                rawJson = Finance.GetContentFromSlice(slice);
            } finally {
                Finance.FreeSlice(slice);
            }

            JSONObject root = JSON.parseObject(rawJson);
            Integer errcode = root.getInteger("errcode");
            if (errcode != null && errcode != 0) {
                String errmsg = root.getString("errmsg");
                return FinanceArchivePullResponse.failure(
                        "服务端返回错误 errcode=" + errcode + ", errmsg=" + errmsg);
            }

            JSONArray chatdata = root.getJSONArray("chatdata");
            if (chatdata == null || chatdata.isEmpty()) {
                return new FinanceArchivePullResponse(true, null, rawJson, 0, List.of(), -1L);
            }

            PrivateKey privateKey;
            try {
                privateKey = loadPrivateKeyCached(privateKeyPemOverride);
            } catch (Exception e) {
                return FinanceArchivePullResponse.failure("加载 RSA 私钥失败: " + e.getMessage());
            }

            // 阶段一：并行 RSA 解密。此段是纯 CPU 运算，实测占整体耗时约 95%（单条约 1ms）。
            // JNI 调用（GetChatData / DecryptData）仍保持原有全局串行约束，此处只并行与 JNI 无关的部分，
            // 因此不改变任何 JNI 调用时序，也不引入并发崩溃风险。
            final int rowCount = chatdata.size();
            List<String> encRandoms = new ArrayList<>(rowCount);
            for (int i = 0; i < rowCount; i++) {
                JSONObject row = chatdata.getJSONObject(i);
                encRandoms.add(row == null ? null : row.getString("encrypt_random_key"));
            }
            long decryptStartedNanos = System.nanoTime();
            RsaDecryptService.DecryptResult[] keyResults =
                    rsaDecryptService.decryptAll(encRandoms, privateKey);
            long decryptCostNanos = System.nanoTime() - decryptStartedNanos;
            if (rowCount > 0) {
                log.info("[会话存档][解密] corpid={} 条数={} 并行度={} 耗时={}ms 单条={}μs",
                        corpid,
                        rowCount,
                        rsaDecryptService.parallelism(),
                        String.format("%.1f", decryptCostNanos / 1_000_000.0),
                        String.format("%.1f", decryptCostNanos / 1000.0 / rowCount));
            }

            // ── 影子对比（全量双跑）：同一批密文用「改造前实现」再解一遍，逐条比对 encrypt_key ──
            // 旧实现 = 每条新建 Cipher、PKCS1 失败再切 OAEP，与改造前逐字一致。
            // 只读取结果、不改变任何输出；差异落 data/shadow-diff，供一周后统计。
            int shadowCompared = 0;
            int shadowDiffs = 0;
            if (shadowDiffRecorder.decryptCompareEnabled()) {
                long shadowStartedNanos = System.nanoTime();
                for (int i = 0; i < rowCount; i++) {
                    String encRandom = encRandoms.get(i);
                    if (encRandom == null || encRandom.isEmpty()) {
                        continue;
                    }
                    shadowCompared++;
                    String legacyKey;
                    String legacyFailure = null;
                    try {
                        legacyKey = legacyDecryptRandomKey(encRandom, privateKey);
                    } catch (Exception e) {
                        legacyKey = null;
                        legacyFailure = e.getMessage();
                    }
                    RsaDecryptService.DecryptResult current = keyResults[i];
                    String currentKey = current == null ? null : current.value();
                    if (!java.util.Objects.equals(legacyKey, currentKey)) {
                        shadowDiffs++;
                        JSONObject shadowRow = chatdata.getJSONObject(i);
                        long shadowSeq = shadowRow == null ? -1L : shadowRow.getLongValue("seq");
                        String shadowMsgid = shadowRow == null ? null : shadowRow.getString("msgid");
                        String detail = legacyFailure != null
                                ? "旧实现异常：" + legacyFailure
                                : (current != null && current.error() != null
                                        ? "新实现失败：" + current.error()
                                        : "两侧均成功但 encrypt_key 内容不同");
                        shadowDiffRecorder.diff(corpid,
                                com.tencent.service.shadow.ShadowDiffRecorder.DiffType.DECRYPT,
                                shadowMsgid, shadowSeq,
                                keyDigest(legacyKey), keyDigest(currentKey), detail);
                    }
                }
                log.info("[影子对比][解密] corpid={} 比对={} 差异={} 双跑额外耗时={}ms",
                        corpid, shadowCompared, shadowDiffs,
                        String.format("%.1f", (System.nanoTime() - shadowStartedNanos) / 1_000_000.0));
            }

            // 阶段二：逐条 JNI DecryptData（必须串行，受 FINANCE_JNI_MONITOR 保护）
            List<FinanceArchiveDecryptedItem> items = new ArrayList<>(rowCount);
            for (int i = 0; i < rowCount; i++) {
                JSONObject row = chatdata.getJSONObject(i);
                long rowSeq = row.getLongValue("seq");
                String msgid = row.getString("msgid");
                String encRandom = encRandoms.get(i);
                String encMsg = row.getString("encrypt_chat_msg");
                if (encRandom == null || encMsg == null) {
                    items.add(new FinanceArchiveDecryptedItem(rowSeq, msgid, null, "缺少 encrypt_random_key 或 encrypt_chat_msg"));
                    continue;
                }

                RsaDecryptService.DecryptResult keyResult = keyResults[i];
                if (keyResult == null || keyResult.error() != null) {
                    String reason = keyResult == null ? "未执行" : keyResult.error();
                    items.add(new FinanceArchiveDecryptedItem(rowSeq, msgid, null,
                            "RSA 解密 encrypt_random_key 失败: " + reason));
                    continue;
                }

                long msgSlice = Finance.NewSlice();
                try {
                    int dr = Finance.DecryptData(sdk, keyResult.value(), encMsg, msgSlice);
                    if (dr != 0) {
                        items.add(new FinanceArchiveDecryptedItem(rowSeq, msgid, null, "Finance.DecryptData 返回码: " + dr));
                    } else {
                        String plain = Finance.GetContentFromSlice(msgSlice);
                        items.add(new FinanceArchiveDecryptedItem(rowSeq, msgid, plain, null));
                    }
                } finally {
                    Finance.FreeSlice(msgSlice);
                }
            }

            int okCount = (int) items.stream().filter(m -> m.decryptError() == null).count();
            long vendorChatdataMaxSeq = maxVendorSeqFromChatdata(chatdata);
            if (vendorChatdataMaxSeq < 0) {
                vendorChatdataMaxSeq =
                        items.stream().mapToLong(FinanceArchiveDecryptedItem::seq).max().orElse(-1L);
            }
            shadowStatSink(corpid, rowCount, shadowCompared, shadowDiffs);
            return new FinanceArchivePullResponse(true, null, rawJson, okCount, items, vendorChatdataMaxSeq);
        } finally {
            Finance.DestroySdk(sdk);
        }
    }

    /** 把本批的影子比对结果写一行统计（分母与分子都要有，差异率才可算） */
    private void shadowStatSink(String corpid, int rowCount, int compared, int diffs) {
        if (!shadowDiffRecorder.isEnabled()) {
            return;
        }
        try {
            shadowDiffRecorder.batchStats(corpid, null, -1, rowCount, compared, diffs);
        } catch (Exception e) {
            log.debug("[影子对比] 统计落盘失败（忽略）：{}", e.getMessage());
        }
    }

    /**
     * 改造前的 RSA 解密实现，<strong>原样保留</strong>作为影子对照组：
     * 每条消息新建 Cipher，PKCS1 失败再新建 OAEP 重试。仅用于对比，不参与主链路。
     */
    private static String legacyDecryptRandomKey(String encryptRandomKeyBase64, PrivateKey privateKey)
            throws GeneralSecurityException {
        byte[] cipherBytes = java.util.Base64.getDecoder().decode(encryptRandomKeyBase64);
        byte[] plain;
        try {
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, privateKey);
            plain = cipher.doFinal(cipherBytes);
        } catch (GeneralSecurityException e) {
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, privateKey);
            plain = cipher.doFinal(cipherBytes);
        }
        return new String(plain, StandardCharsets.ISO_8859_1);
    }

    /** encrypt_key 是二进制安全的 ISO-8859-1 串，落盘前转可读摘要，避免把密钥材料写进日志文件 */
    private static String keyDigest(String key) {
        if (key == null) {
            return null;
        }
        return "len=" + key.length() + " hash=" + Integer.toHexString(key.hashCode());
    }

    /**
     * 仅依据腾讯 {@link Finance#GetChatData} 响应 JSON 中 {@code chatdata[*].seq} 计算「本次返回的最大 seq」，
     * 与官方文档「下次拉取传入上次返回的最大 seq」一致；不从本地推导 seq。
     *
     * @return 有效时为最大值；若数组中没有带 {@code seq} 的条目则为 {@code -1}
     */
    private static long maxVendorSeqFromChatdata(JSONArray chatdata) {
        if (chatdata == null || chatdata.isEmpty()) {
            return -1L;
        }
        boolean any = false;
        long max = Long.MIN_VALUE;
        for (int i = 0; i < chatdata.size(); i++) {
            JSONObject row = chatdata.getJSONObject(i);
            if (row == null || !row.containsKey("seq")) {
                continue;
            }
            any = true;
            max = Math.max(max, row.getLongValue("seq"));
        }
        return any ? max : -1L;
    }

    /**
     * 解析顺序：PEM 正文（多来自 {@code wework-configs.json} 的 {@code privateKeyPem}）
     * → {@code wework.finance.private-key-path}。
     */
    private PrivateKey loadPrivateKeyCached(String pemOverride)
            throws IOException, GeneralSecurityException {
        if (pemOverride != null && !pemOverride.isBlank()) {
            String pem = pemOverride.trim();
            String cacheKey = "INLINE:" + sha256Hex(pem);
            PrivateKey cached = privateKeyCache.get(cacheKey);
            if (cached != null) {
                return cached;
            }
            synchronized (privateKeyCache) {
                cached = privateKeyCache.get(cacheKey);
                if (cached != null) {
                    return cached;
                }
                PrivateKey loaded = parsePkcsPemPrivateKey(pem);
                privateKeyCache.put(cacheKey, loaded);
                return loaded;
            }
        }

        String effectivePath = properties.getPrivateKeyPath();
        PrivateKey cached = privateKeyCache.get(effectivePath);
        if (cached != null) {
            return cached;
        }
        synchronized (privateKeyCache) {
            cached = privateKeyCache.get(effectivePath);
            if (cached != null) {
                return cached;
            }
            PrivateKey loaded = loadPrivateKeyFromPath(effectivePath);
            privateKeyCache.put(effectivePath, loaded);
            return loaded;
        }
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static PrivateKey loadPrivateKeyFromPath(String path) throws IOException, GeneralSecurityException {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException(
                    "私钥未配置：请在管理端录入 privateKeyPem，或配置 wework.finance.private-key-path");
        }
        String pem;
        if (path.startsWith("classpath:")) {
            String rel = path.substring("classpath:".length()).trim();
            ClassPathResource res = new ClassPathResource(rel);
            pem = new String(res.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } else {
            pem = Files.readString(Path.of(path.trim()), StandardCharsets.UTF_8);
        }
        return parsePkcsPemPrivateKey(pem);
    }

    private static PrivateKey parsePkcsPemPrivateKey(String pem) throws IOException, GeneralSecurityException {
        Security.addProvider(new BouncyCastleProvider());
        try (PEMParser pemParser = new PEMParser(new StringReader(pem))) {
            Object obj = pemParser.readObject();
            JcaPEMKeyConverter converter =
                    new JcaPEMKeyConverter().setProvider(BouncyCastleProvider.PROVIDER_NAME);
            if (obj instanceof PEMKeyPair pair) {
                return converter.getKeyPair(pair).getPrivate();
            }
            if (obj instanceof PrivateKeyInfo pki) {
                return converter.getPrivateKey(pki);
            }
            throw new IllegalArgumentException("PEM 中不是 RSA 私钥（支持 PKCS#1 / PKCS#8）");
        }
    }
}
