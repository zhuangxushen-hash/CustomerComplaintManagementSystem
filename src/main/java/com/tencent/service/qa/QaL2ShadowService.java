package com.tencent.service.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.db.QaL2DbService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * L2-K 影子运行：检索 + 重排 + 生成，<b>结果只落库，绝不发送</b>。
 *
 * <p><b>为什么是影子：</b>法务场景里错答的代价远高于不答。先用一周真实消息跑一遍，
 * 看检索准不准、会不会编、阈值定在哪，再决定要不要接入正式链路。</p>
 *
 * <p><b>检索链路（2026-12-02 合并为单链）：</b>
 * 「bge-m3 向量召回 topN → LLM 相关性二次重排选 1~3 条 → 依据选中的切片生成」。
 * 向量不可用时自动降级为字符二元组 Dice 召回，下游重排与生成完全一致，保证影子数据可比。
 * 每条记录用 recall_mode 标记实际走的是 VECTOR / DICE / DICE_FALLBACK。</p>
 *
 * <p><b>对主链路零影响：</b>独立线程池 + 队列满直接丢弃；任何异常只记一条 error，
 * 不修改也不阻塞 L1/L3 的既有行为。</p>
 */
@Slf4j
@ConditionalOnBean(name = "archiveJdbcTemplate")
@Service
public class QaL2ShadowService {

    /** 召回后交给二次重排的候选条数（向量召回与 Dice 降级共用）。 */
    @Value("${wework.qa.l2-shadow.rerank-candidates:20}")
    private int rerankCandidates;

    /** 重排得分（0~10）低于该值的切片不参与生成。 */
    @Value("${wework.qa.l2-shadow.min-rerank-score:6}")
    private double minRerankScore;

    /** 每分钟最多处理多少条，防止突发打爆模型端点。 */
    @Value("${wework.qa.l2-shadow.max-per-minute:40}")
    private int maxPerMinute;

    /** 是否用向量召回替代 Dice 粗筛；向量不可用时自动降级 Dice。 */
    @Value("${wework.qa.l2-shadow.vector-recall-enabled:true}")
    private boolean vectorRecallEnabled = true;

    /** 召回方式标记：VECTOR / DICE / DICE_FALLBACK（向量失败降级）。 */
    private static final String RECALL_VECTOR = "VECTOR";
    private static final String RECALL_DICE = "DICE";
    private static final String RECALL_DICE_FALLBACK = "DICE_FALLBACK";

    @Value("${wework.qa.l2-shadow.enabled:true}")
    private boolean enabled = true;

    private final QaL2DbService db;
    private final QaLlmClient llm;
    private final ObjectMapper objectMapper;

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(200),
            r -> {
                Thread t = new Thread(r, "qa-l2-shadow");
                t.setDaemon(true);
                return t;
            },
            (r, pool) -> log.debug("[L2影子] 队列已满，本次丢弃"));

    private final ConcurrentHashMap<String, List<QaL2DbService.ChunkRow>> chunkCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> chunkLoadedAt = new ConcurrentHashMap<>();

    /** 分钟级限流：记录当前分钟与计数。 */
    private final AtomicInteger minuteBucket = new AtomicInteger();
    private volatile long minuteStamp;

    @Autowired
    public QaL2ShadowService(QaL2DbService db, QaLlmClient llm, ObjectMapper objectMapper) {
        this.db = db;
        this.llm = llm;
        this.objectMapper = objectMapper;
    }

    /**
     * 提交一条影子任务。调用方是问答触发口，必须极快返回、绝不抛异常。
     */
    public void submit(String branchId, String corpid, String roomId, String msgId,
            String triggerType, String question) {
        if (!enabled || !llm.configured()) {
            return;
        }
        if (question == null || question.trim().length() < 4) {
            return;
        }
        if (!takeRateToken()) {
            log.debug("[L2影子] 触及每分钟上限，跳过 corpid={}", corpid);
            return;
        }
        executor.execute(() -> runOne(branchId, corpid, roomId, msgId, triggerType, question));
    }

    private void runOne(String branchId, String corpid, String roomId, String msgId,
            String triggerType, String question) {
        long t0 = System.currentTimeMillis();
        try {
            List<QaL2DbService.ChunkRow> chunks = chunks(branchId, corpid);
            if (chunks.isEmpty()) {
                db.insertShadow(branchId, corpid, roomId, msgId, triggerType, question, 0,
                        List.of(), List.of(), "", false, (int) (System.currentTimeMillis() - t0),
                        llm.model(), "NO_CHUNK", RECALL_DICE);
                return;
            }

            // 单链第一步：召回。优先向量（语义），失败/未就绪降级 Dice（字面）。
            // 召回只负责"挑候选"，相关性判断统一交给下一步的 LLM 二次重排。
            Recall recall = recall(branchId, corpid, question, chunks, Math.max(5, rerankCandidates));
            List<Candidate> rough = recall.candidates();

            // 单链第二步：LLM 二次重排（0~10 分），按门槛过滤。
            // 模型调用失败单独标记，不能混进"真无答案"污染一周评估数据。
            RerankOutcome outcome = rerank(question, rough);
            boolean llmFailed = outcome.llmFailed();
            List<Ranked> usable = new ArrayList<>();
            for (Ranked r : outcome.ranked()) {
                if (r.score() >= minRerankScore) {
                    usable.add(r);
                }
            }
            List<Long> ids = new ArrayList<>();
            List<Double> scores = new ArrayList<>();
            for (int i = 0; i < Math.min(3, usable.size()); i++) {
                ids.add(usable.get(i).chunk().id());
                scores.add(usable.get(i).score());
            }

            // 单链第三步：依据重排后的切片生成（内部强制 NO_ANSWER 闸门）。
            String answer = "";
            boolean noAnswer = usable.isEmpty();
            if (!noAnswer) {
                answer = generate(question, usable);
                if (answer == null) {
                    // 生成阶段的模型调用失败，同样单独标记
                    llmFailed = true;
                } else if (answer.isBlank() || answer.contains("NO_ANSWER")) {
                    noAnswer = true;
                }
                if (answer == null || noAnswer) {
                    answer = "";
                }
            }

            String error = llmFailed ? "LLM_UNAVAILABLE" : "";
            int latency = (int) (System.currentTimeMillis() - t0);
            long shadowId = db.insertShadow(branchId, corpid, roomId, msgId, triggerType, question, rough.size(),
                    ids, scores, answer, noAnswer, latency, llm.model(), error, recall.mode());

            // 向量召回的原始 top1 分数写回诊断列（与主链的二次重排分对比，判断阈值该看哪个）
            if (shadowId > 0 && RECALL_VECTOR.equals(recall.mode())) {
                db.updateVectorTopScore(shadowId, recall.vectorTopScore());
            }

            log.info("[L2影子] 完成 corpid={} 召回={} 候选={} 采用={} 无答案={} 用时={}ms",
                    corpid, recall.mode(), rough.size(), usable.size(), noAnswer, latency);
        } catch (Exception e) {
            db.insertShadow(branchId, corpid, roomId, msgId, triggerType, question, 0,
                    List.of(), List.of(), "", false, (int) (System.currentTimeMillis() - t0),
                    llm.model(), abbreviate(e.getClass().getSimpleName() + ":" + e.getMessage(), 200),
                    RECALL_DICE);
            log.warn("[L2影子] 处理异常（已记录，不影响主流程）：{}", e.getMessage());
        }
    }

    /** 召回阶段结果：候选 + 实际用的召回方式 + 向量原始 top1 分数（诊断用）。 */
    private record Recall(List<Candidate> candidates, String mode, double vectorTopScore) {
    }

    /**
     * 召回：优先 bge-m3 余弦召回；任何环节不可用就降级 Dice。
     *
     * <p>向量分数只用于排序挑候选，不作为"是否回答"的判据——判据统一是二次重排分，
     * 这样两种召回方式走完全相同的下游，影子数据才有可比性。</p>
     */
    private Recall recall(String branchId, String corpid, String question, List<QaL2DbService.ChunkRow> chunks, int topN) {
        if (vectorRecallEnabled && llm.embeddingConfigured()) {
            List<QaL2DbService.VectorChunk> vchunks = vectorChunks(branchId, corpid);
            if (!vchunks.isEmpty()) {
                List<List<Double>> vectors = llm.embed(List.of(QaText.prepare(question)));
                if (vectors != null && !vectors.isEmpty() && vectors.get(0) != null) {
                    List<Candidate> top = vectorRank(vectors.get(0), vchunks, topN);
                    if (!top.isEmpty()) {
                        return new Recall(top, RECALL_VECTOR, round2(top.get(0).roughScore()));
                    }
                }
            }
        }
        // 降级：向量未配置 / 调用失败 / 未向量化 / 结果为空
        return new Recall(coarseRank(question, chunks, topN),
                vectorRecallEnabled ? RECALL_DICE_FALLBACK : RECALL_DICE, 0d);
    }

    /** 向量召回：按余弦相似度倒序取 topN；纯函数，便于单测。 */
    static List<Candidate> vectorRank(List<Double> qv, List<QaL2DbService.VectorChunk> vchunks, int topN) {
        List<Candidate> out = new ArrayList<>();
        for (QaL2DbService.VectorChunk vc : vchunks) {
            double s = cosine(qv, vc.vector());
            out.add(new Candidate(new QaL2DbService.ChunkRow(vc.id(), vc.question(),
                    vc.answer(), "", ""), s));
        }
        out.sort(Comparator.comparingDouble(Candidate::roughScore).reversed());
        int n = Math.max(1, topN);
        return out.size() <= n ? out : new ArrayList<>(out.subList(0, n));
    }

    // ------------------------------------------------------------------
    // 召回与重排
    // ------------------------------------------------------------------

    record Candidate(QaL2DbService.ChunkRow chunk, double roughScore) {
    }

    private record Ranked(QaL2DbService.ChunkRow chunk, double score) {
    }

    /** 二次重排结果 + 模型是否调用成功（失败要单独标记，不能混进"真无答案"）。 */
    private record RerankOutcome(List<Ranked> ranked, boolean llmFailed) {
    }

    /** 粗筛：字符二元组 Dice 系数，不做语义判断。 */
    static List<Candidate> coarseRank(String question, List<QaL2DbService.ChunkRow> chunks, int topN) {
        String q = QaText.prepare(question);
        List<Candidate> all = new ArrayList<>(chunks.size());
        for (QaL2DbService.ChunkRow c : chunks) {
            String t = QaText.prepare(c.question() + " " + abbreviate(c.answer(), 120));
            all.add(new Candidate(c, dice(q, t)));
        }
        all.sort(Comparator.comparingDouble(Candidate::roughScore).reversed());
        return all.size() <= topN ? all : new ArrayList<>(all.subList(0, topN));
    }

    /** 字符二元组 Dice 系数：中文不依赖分词，短文本上比编辑距离稳。 */
    static double dice(String a, String b) {
        if (a == null || b == null || a.length() < 2 || b.length() < 2) {
            return 0d;
        }
        Set<String> ga = bigrams(a);
        Set<String> gb = bigrams(b);
        if (ga.isEmpty() || gb.isEmpty()) {
            return 0d;
        }
        int inter = 0;
        for (String g : ga) {
            if (gb.contains(g)) {
                inter++;
            }
        }
        return 2.0 * inter / (ga.size() + gb.size());
    }

    private static Set<String> bigrams(String s) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i + 1 < s.length(); i++) {
            out.add(s.substring(i, i + 2));
        }
        return out;
    }

    private RerankOutcome rerank(String question, List<Candidate> rough) {
        StringBuilder sb = new StringBuilder();
        for (Candidate c : rough) {
            sb.append("[").append(c.chunk().id()).append("] ")
                    .append(c.chunk().question()).append("｜")
                    .append(abbreviate(c.chunk().answer(), 100)).append("\n");
        }
        String system = "你是律所客服知识库的检索排序器。判断候选条目能否回答客户问题。"
                + "只输出 JSON 数组，元素形如 {\"id\":123,\"score\":8}，score 为 0-10 的整数，10=完全能回答。"
                + "最多给 3 条，不相关的一条都不要给。不要输出任何解释。";
        String user = "客户问题：" + question + "\n\n候选条目：\n" + sb;
        String raw = llm.chat(system, user);
        // 模型调用失败（隧道断/key失效/超时）→ 标记 llmFailed，与"真无答案"区分
        if (raw == null) {
            return new RerankOutcome(List.of(), true);
        }
        List<Ranked> out = new ArrayList<>();
        try {
            int start = raw.indexOf('[');
            int end = raw.lastIndexOf(']');
            if (start < 0 || end <= start) {
                return new RerankOutcome(List.of(), false);
            }
            JsonNode arr = objectMapper.readTree(raw.substring(start, end + 1));
            for (JsonNode n : arr) {
                long id = n.path("id").asLong(0);
                double score = n.path("score").asDouble(0);
                for (Candidate c : rough) {
                    if (c.chunk().id() == id) {
                        out.add(new Ranked(c.chunk(), score));
                        break;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[L2影子] 重排结果解析失败：{}", e.getMessage());
        }
        out.sort(Comparator.comparingDouble(Ranked::score).reversed());
        return new RerankOutcome(out, false);
    }

    private String generate(String question, List<Ranked> usable) {
        StringBuilder refs = new StringBuilder();
        for (Ranked r : usable) {
            refs.append("问题：").append(r.chunk().question()).append("\n")
                    .append("答案：").append(r.chunk().answer()).append("\n\n");
        }
        String system = "你是律所客服助理。只根据【参考资料】回答客户问题。"
                + "资料里没有的内容，直接输出 NO_ANSWER，不要推测、不要补充常识。"
                + "不得给出法律结论、胜诉可能性、具体金额、具体日期。"
                + "150 字以内，口语化，纯文本，不要 markdown。";
        String user = "【参考资料】\n" + refs + "【客户问题】\n" + question;
        return llm.chat(system, user);
    }

    // ------------------------------------------------------------------
    // 向量工具
    // ------------------------------------------------------------------

    /** 余弦相似度。向量长度不一致视为不相关。 */
    static double cosine(List<Double> a, List<Double> b) {
        if (a == null || b == null || a.isEmpty() || a.size() != b.size()) {
            return 0d;
        }
        double dot = 0d, na = 0d, nb = 0d;
        for (int i = 0; i < a.size(); i++) {
            double x = a.get(i), y = b.get(i);
            dot += x * y;
            na += x * x;
            nb += y * y;
        }
        if (na <= 0 || nb <= 0) {
            return 0d;
        }
        return dot / Math.sqrt(na * nb);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private final ConcurrentHashMap<String, List<QaL2DbService.VectorChunk>> vectorCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> vectorLoadedAt = new ConcurrentHashMap<>();

    private List<QaL2DbService.VectorChunk> vectorChunks(String branchId, String corpid) {
        String key = (branchId == null ? "" : branchId) + "::" + (corpid == null ? "" : corpid);
        Long at = vectorLoadedAt.get(key);
        long now = System.currentTimeMillis();
        if (at != null && now - at < 300_000L) {
            return vectorCache.getOrDefault(key, List.of());
        }
        List<QaL2DbService.VectorChunk> rows = db.loadVectorChunks(branchId, corpid);
        vectorCache.put(key, rows);
        vectorLoadedAt.put(key, now);
        return rows;
    }

    /** 供运维脚本调用：批量给未向量化的切片算向量（bge-m3）。 */
    public int indexChunks() {
        if (!llm.embeddingConfigured()) {
            log.warn("[L2影子] embedding 未配置，跳过切片索引");
            return 0;
        }
        List<QaL2DbService.ChunkRow> all = db.loadChunks("", "");
        int done = 0;
        for (QaL2DbService.ChunkRow c : all) {
            List<List<Double>> vs = llm.embed(List.of(c.question() + " " + c.answer()));
            if (vs == null || vs.isEmpty()) {
                continue;
            }
            try {
                String json = objectMapper.writeValueAsString(vs.get(0));
                if (db.saveChunkVector(c.id(), json) > 0) {
                    done++;
                }
            } catch (Exception e) {
                log.debug("[L2影子] 序列化向量失败 id={}: {}", c.id(), e.getMessage());
            }
        }
        vectorCache.clear();
        vectorLoadedAt.clear();
        log.info("[L2影子] 切片向量化完成 {}/{} 条 model={}", done, all.size(), llm.embeddingModel());
        return done;
    }

    // ------------------------------------------------------------------
    // 缓存与限流
    // ------------------------------------------------------------------

    private List<QaL2DbService.ChunkRow> chunks(String branchId, String corpid) {
        String key = (branchId == null ? "" : branchId) + "::" + (corpid == null ? "" : corpid);
        Long at = chunkLoadedAt.get(key);
        long now = System.currentTimeMillis();
        if (at != null && now - at < 300_000L) {
            return chunkCache.getOrDefault(key, List.of());
        }
        List<QaL2DbService.ChunkRow> rows = db.loadChunks(branchId, corpid);
        chunkCache.put(key, rows);
        chunkLoadedAt.put(key, now);
        return rows;
    }

    private boolean takeRateToken() {
        long minute = System.currentTimeMillis() / 60_000L;
        if (minute != minuteStamp) {
            synchronized (this) {
                if (minute != minuteStamp) {
                    minuteStamp = minute;
                    minuteBucket.set(0);
                }
            }
        }
        return minuteBucket.incrementAndGet() <= Math.max(1, maxPerMinute);
    }

    /** 后台改了切片后手动清缓存（当前没有管理页，留作扩展点）。 */
    public void invalidateChunks() {
        chunkCache.clear();
        chunkLoadedAt.clear();
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\n', ' ').trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
