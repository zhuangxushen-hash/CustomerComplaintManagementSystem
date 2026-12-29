package com.tencent.service.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.event.LlmGatewayAlertEvent;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * OpenAI 兼容的模型客户端（只用到 chat completions）。
 *
 * <p><b>为什么不用 Spring AI 之类的框架：</b>这里只需要一个 POST，引框架反而多一层版本与配置负担；
 * 而 L2 是影子实验，随时可能关掉，保持最薄的一层更容易撤。</p>
 *
 * <p><b>Key 不落盘：</b>从环境变量读取，配置文件里只写占位符，日志里永远不打印 key 与完整请求体。</p>
 *
 * <p><b>主备 failover（2026-12-10）：</b>主端点（隧道网关）连续失败达阈值时自动切到备用端点
 * （公网硅基流动），并发布 {@link LlmGatewayAlertEvent} 告警；探测线程在主端点恢复后自动切回。
 * 401/403 判定为密钥失效，不做切换（切换掩盖不了问题），只告警。详见
 * docs/llm-gateway-resilience-design.md。</p>
 */
@Slf4j
@Service
public class QaLlmClient {

    private final ObjectMapper objectMapper;
    private final HttpClient http;
    private final ApplicationEventPublisher eventPublisher;

    @Value("${wework.qa.l2-shadow.base-url:http://127.0.0.1:8000/v1}")
    private String baseUrl;

    @Value("${wework.qa.l2-shadow.api-key:}")
    private String apiKey;

    @Value("${wework.qa.l2-shadow.model:deepseek-v4-flash}")
    private String model;

    @Value("${wework.qa.l2-shadow.timeout-seconds:30}")
    private int timeoutSeconds;

    /** 硅基流动 embedding：独立 base/key/model，密钥从环境文件注入。 */
    @Value("${wework.qa.l2-shadow.embedding-base-url:https://api.siliconflow.cn/v1}")
    private String embeddingBaseUrl;

    @Value("${wework.qa.l2-shadow.embedding-api-key:}")
    private String embeddingApiKey;

    @Value("${wework.qa.l2-shadow.embedding-model:BAAI/bge-m3}")
    private String embeddingModel;

    // ---------------- failover 配置 ----------------
    /** 备用端点总开关；默认关闭，配置备用地址后才生效。 */
    @Value("${wework.qa.l2-shadow.failover-enabled:false}")
    private boolean failoverEnabled;

    @Value("${wework.qa.l2-shadow.fallback-base-url:}")
    private String fallbackBaseUrl;

    @Value("${wework.qa.l2-shadow.fallback-api-key:}")
    private String fallbackApiKey;

    @Value("${wework.qa.l2-shadow.fallback-model:}")
    private String fallbackModel;

    /** 连续失败多少次才切换。 */
    @Value("${wework.qa.l2-shadow.failover-threshold:3}")
    private int failoverThreshold;

    /** 切换后至少多少分钟不再尝试主端点。 */
    @Value("${wework.qa.l2-shadow.failover-cooldown-minutes:10}")
    private int failoverCooldownMinutes;

    /** token 计量文件目录；为空则不记。 */
    @Value("${wework.qa.l2-shadow.usage-log-dir:data/qa-llm-usage}")
    private String usageLogDir;

    // ---------------- 状态 ----------------
    private volatile boolean useFallback = false;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile long lastSwitchAt = 0L;
    private volatile long lastAlertAt = 0L;
    private static final long ALERT_MERGE_WINDOW_MS = 10 * 60_000L;

    public QaLlmClient(ObjectMapper objectMapper, ApplicationEventPublisher eventPublisher) {
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @PostConstruct
    void logStartup() {
        // 只打印 base/model，绝不打印 key
        log.info("[L2影子] 模型客户端 configured={} base={} model={} embedding={} failover={}",
                configured(), baseUrl, model, embeddingConfigured(), failoverAvailable());
    }

    public boolean configured() {
        return StringUtils.hasText(baseUrl) && StringUtils.hasText(apiKey);
    }

    public String model() {
        return useFallback && StringUtils.hasText(fallbackModel) ? fallbackModel : model;
    }

    public boolean embeddingConfigured() {
        return StringUtils.hasText(embeddingBaseUrl) && StringUtils.hasText(embeddingApiKey);
    }

    public String embeddingModel() {
        return embeddingModel;
    }

    /** 是否具备可用的备用通道。 */
    public boolean failoverAvailable() {
        return failoverEnabled && StringUtils.hasText(fallbackBaseUrl) && StringUtils.hasText(fallbackApiKey);
    }

    /** 当前是否走在备用通道（供运维查询）。 */
    public boolean isUsingFallback() {
        return useFallback;
    }

    /** 探测主端点是否恢复，由外部调度器调用（见 LlmGatewayHealthChecker）。 */
    public boolean probePrimary() {
        if (!failoverAvailable() || !useFallback) {
            return false;
        }
        // 冷却期内不探测
        long cooldownMs = Math.max(1, failoverCooldownMinutes) * 60_000L;
        if (System.currentTimeMillis() - lastSwitchAt < cooldownMs) {
            return false;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(trimSlash(baseUrl) + "/models"))
                    .timeout(Duration.ofSeconds(Math.max(5, Math.min(10, timeoutSeconds))))
                    .header("Authorization", "Bearer " + apiKey)
                    .GET()
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 == 2) {
                switchBackToPrimary();
                return true;
            }
        } catch (Exception e) {
            log.debug("[L2影子] 主端点探测失败：{}", e.getMessage());
        }
        return false;
    }

    private void switchToFallback(String reason) {
        if (!failoverAvailable() || useFallback) {
            return;
        }
        useFallback = true;
        lastSwitchAt = System.currentTimeMillis();
        log.warn("[L2影子] 主端点不可用，已切换备用端点：{}", reason);
        publishAlert(LlmGatewayAlertEvent.Level.WARN, "模型主端点不可用，已切换备用",
                "主端点=" + baseUrl + "\n原因=" + reason + "\n备用=" + maskUrl(fallbackBaseUrl)
                        + "\n时间=" + java.time.LocalDateTime.now());
    }

    private void switchBackToPrimary() {
        if (!useFallback) {
            return;
        }
        useFallback = false;
        consecutiveFailures.set(0);
        log.info("[L2影子] 主端点已恢复，切回主端点 base={}", baseUrl);
        publishAlert(LlmGatewayAlertEvent.Level.RECOVERED, "模型主端点已恢复，已切回",
                "主端点=" + baseUrl + "\n时间=" + java.time.LocalDateTime.now());
    }

    private void publishAlert(LlmGatewayAlertEvent.Level level, String title, String detail) {
        long now = System.currentTimeMillis();
        // 告警合并只对 WARN 生效；恢复通知必须每次都发，否则运维不知道已经切回
        if (level == LlmGatewayAlertEvent.Level.WARN && now - lastAlertAt < ALERT_MERGE_WINDOW_MS) {
            log.debug("[L2影子] 告警合并，跳过重复推送：{}", title);
            return;
        }
        lastAlertAt = now;
        eventPublisher.publishEvent(new LlmGatewayAlertEvent(this, level, title, detail));
    }

    /** 判断一次 HTTP 失败是否属于「切端点也救不了」的密钥类错误。 */
    private static boolean isAuthError(int status) {
        return status == 401 || status == 403;
    }

    /** 记录一次失败；返回 true 表示本次失败触发了切换。 */
    private boolean recordFailure(String reason, boolean authError) {
        if (authError) {
            // 密钥失效：切端点没用，只告警（且走合并窗口）
            publishAlert(LlmGatewayAlertEvent.Level.WARN, "模型端点鉴权失败",
                    "端点=" + maskUrl(activeBaseUrl()) + "\n原因=" + reason
                            + "\n提示：请检查对应 API Key，自动切换不会处理鉴权错误");
            return false;
        }
        int n = consecutiveFailures.incrementAndGet();
        if (useFallback) {
            return false;
        }
        if (n >= Math.max(1, failoverThreshold)) {
            switchToFallback(reason);
            return true;
        }
        return false;
    }

    private void recordSuccess() {
        consecutiveFailures.set(0);
    }

    private String activeBaseUrl() {
        return useFallback ? fallbackBaseUrl : baseUrl;
    }

    private String activeApiKey() {
        return useFallback ? fallbackApiKey : apiKey;
    }

    /** 当前实际使用的模型 ID（备用可配不同模型）。 */
    private String activeModel() {
        return useFallback && StringUtils.hasText(fallbackModel) ? fallbackModel : model;
    }

    /**
     * 调 OpenAI 兼容的 /embeddings 接口。硅基流动的 bge-m3 免费且支持中文。
     * embedding 固定走公网端点，不参与 failover。
     *
     * @return 与输入同序的向量；失败返回 null
     */
    public List<List<Double>> embed(List<String> texts) {
        if (!embeddingConfigured() || texts == null || texts.isEmpty()) {
            return null;
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", embeddingModel);
            body.put("input", texts);
            body.put("encoding_format", "float");
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(trimSlash(embeddingBaseUrl) + "/embeddings"))
                    .timeout(Duration.ofSeconds(Math.max(10, timeoutSeconds)))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + embeddingApiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() / 100 != 2) {
                log.warn("[L2影子] embedding 返回非 2xx：status={}", resp.statusCode());
                return null;
            }
            JsonNode data = objectMapper.readTree(resp.body()).path("data");
            if (!data.isArray()) {
                return null;
            }
            List<List<Double>> out = new ArrayList<>();
            for (JsonNode row : data) {
                JsonNode arr = row.path("embedding");
                List<Double> vec = new ArrayList<>();
                if (arr.isArray()) {
                    arr.forEach(v -> vec.add(v.asDouble()));
                }
                out.add(vec);
            }
            return out;
        } catch (Exception e) {
            log.warn("[L2影子] embedding 调用失败：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 单轮对话。失败时若配置了备用端点会自动重试一次（切换后）。
     *
     * @return 模型输出；任何异常返回 {@code null}（调用方按"本次没结果"处理，不影响主流程）
     */
    public String chat(String systemPrompt, String userPrompt) {
        if (!configured()) {
            return null;
        }
        // 第一尝试：当前选中的端点
        String out = doChat(systemPrompt, userPrompt, false);
        if (out != null) {
            return out;
        }
        // 第二尝试：如果刚才触发了切换到备用，立即用备用重试一次，避免本次也丢
        if (useFallback && failoverAvailable()) {
            return doChat(systemPrompt, userPrompt, true);
        }
        return null;
    }

    /** 执行一次 chat 请求。@param retry 是否为切换后的重试（重试不再计失败/切端点） */
    private String doChat(String systemPrompt, String userPrompt, boolean retry) {
        long t0 = System.currentTimeMillis();
        int status = -1;
        String errMsg = "";
        try {
            List<Map<String, String>> messages = new ArrayList<>();
            messages.add(msg("system", systemPrompt));
            messages.add(msg("user", userPrompt));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", activeModel());
            body.put("messages", messages);
            body.put("temperature", 0.2);
            body.put("stream", false);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(trimSlash(activeBaseUrl()) + "/chat/completions"))
                    .timeout(Duration.ofSeconds(Math.max(5, timeoutSeconds)))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + activeApiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            status = resp.statusCode();
            if (status / 100 != 2) {
                log.warn("[L2影子] 模型返回非 2xx：status={} channel={}", status, channelName());
                if (!retry) {
                    recordFailure("HTTP " + status, isAuthError(status));
                }
                writeUsage(status, 0, 0, false, t0);
                return null;
            }
            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                if (!retry) {
                    recordFailure("响应无 choices", false);
                }
                writeUsage(status, 0, 0, false, t0);
                return null;
            }
            String content = choices.get(0).path("message").path("content").asText("");
            // token 计量：读 usage（字段缺失时记 0，不影响主流程）
            JsonNode usage = root.path("usage");
            int promptTokens = usage.path("prompt_tokens").asInt(0);
            int completionTokens = usage.path("completion_tokens").asInt(0);
            recordSuccess();
            writeUsage(status, promptTokens, completionTokens, true, t0);
            return content == null ? null : content.trim();
        } catch (Exception e) {
            errMsg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("[L2影子] 调用模型失败：{} channel={}", errMsg, channelName());
            if (!retry) {
                recordFailure(errMsg, false);
            }
            writeUsage(status, 0, 0, false, t0);
            return null;
        }
    }

    private String channelName() {
        return useFallback ? "fallback" : "primary";
    }

    /** token 用量落 jsonl（按天分片），失败不影响主流程。 */
    private void writeUsage(int status, int promptTokens, int completionTokens, boolean ok, long t0) {
        if (!StringUtils.hasText(usageLogDir)) {
            return;
        }
        try {
            Path dir = Paths.get(usageLogDir);
            Files.createDirectories(dir);
            Path file = dir.resolve("usage-" + LocalDate.now() + ".jsonl");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ts", java.time.LocalDateTime.now().toString());
            row.put("channel", channelName());
            row.put("model", activeModel());
            row.put("status", status);
            row.put("prompt_tokens", promptTokens);
            row.put("completion_tokens", completionTokens);
            row.put("ok", ok);
            row.put("latency_ms", System.currentTimeMillis() - t0);
            String line = objectMapper.writeValueAsString(row) + System.lineSeparator();
            synchronized (this) {
                Files.writeString(file, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (IOException ignore) {
            log.debug("[L2影子] usage 计量写入失败（忽略）：{}", ignore.getMessage());
        }
    }

    private static Map<String, String> msg(String role, String content) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private static String trimSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /** URL 脱敏：只保留协议+主机，隐藏路径中的 key。 */
    private static String maskUrl(String url) {
        if (!StringUtils.hasText(url)) {
            return "(未配置)";
        }
        try {
            URI u = URI.create(url);
            return u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + "/...";
        } catch (Exception e) {
            return "(无效地址)";
        }
    }
}
