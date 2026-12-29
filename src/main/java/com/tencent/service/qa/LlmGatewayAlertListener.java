package com.tencent.service.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.event.LlmGatewayAlertEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 模型网关告警落地端：通过 Server酱 Turbo 把告警推到微信。
 *
 * <p>选 Server酱而非 SMTP：生产服务器 25/465/587 出站端口全被封，邮件直发不可行；
 * Server酱走 HTTPS，绕开端口限制，免费版每天 5 条，对低频故障告警足够。</p>
 *
 * <p><b>SendKey 绝不落盘到代码/日志/git</b>：只从环境变量 {@code SERVERCHAN_SENDKEY} 注入
 * （生产在 .env.qa，600 权限）。未配置时只写日志、不推送；推送失败也绝不抛异常
 * 影响模型调用主流程。</p>
 */
@Slf4j
@Component
public class LlmGatewayAlertListener {

    /** Server酱 Turbo：SCT 开头用 sctapi.ftqq.com；sctp 开头用 {uid}.push.ft07.com。 */
    @Value("${wework.qa.l2-shadow.serverchan-sendkey:${SERVERCHAN_SENDKEY:}}")
    private String sendKey;

    /** 推送标题前缀，便于在微信里识别来源。 */
    @Value("${wework.qa.l2-shadow.alert-title-prefix:QwMonitor}")
    private String titlePrefix;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8)).build();
    private final ObjectMapper objectMapper;

    public LlmGatewayAlertListener(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @EventListener
    public void onAlert(LlmGatewayAlertEvent event) {
        String title = "[" + event.level().name() + "] " + event.title();
        String body = title + "\n" + event.detail();
        // 无论是否发得出去，都先落日志，保证有迹可循（不含任何 key）
        log.warn("[L2网关告警] {}\n{}", title, event.detail());

        if (!StringUtils.hasText(sendKey)) {
            log.warn("[L2网关告警] 未配置 SERVERCHAN_SENDKEY，仅记录日志（微信推送未启用）");
            return;
        }
        try {
            String endpoint = endpointFor(sendKey.trim());
            String form = "title=" + enc(prefixedTitle(title, event.level()))
                    + "&desp=" + enc(event.detail());
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode root = objectMapper.readTree(resp.body());
            int code = root.path("code").asInt(-1);
            if (code != 0) {
                log.warn("[L2网关告警] Server酱返回非成功 code={} message={}", code, root.path("message").asText(""));
            } else {
                log.info("[L2网关告警] 微信推送成功");
            }
        } catch (Exception e) {
            // 告警发送失败绝不能影响模型调用主流程
            log.warn("[L2网关告警] 微信推送失败（忽略）：{}", e.getMessage());
        }
    }

    /** 标题最长 32 字且不能含换行，超长截断。 */
    private String prefixedTitle(String title, LlmGatewayAlertEvent.Level level) {
        String full = "[" + titlePrefix + "][" + level.name() + "] " + title;
        full = full.replace('\n', ' ').replace('\r', ' ');
        return full.length() <= 32 ? full : full.substring(0, 32);
    }

    /**
     * 根据 SendKey 前缀选择接口地址：
     * SCT 开头 → sctapi.ftqq.com；sctp{uid}t... → {uid}.push.ft07.com。
     */
    private static String endpointFor(String key) {
        if (key.startsWith("sctp")) {
            try {
                int t = key.indexOf('t', 4);
                if (t > 4) {
                    String uid = key.substring(4, t);
                    return "https://" + uid + ".push.ft07.com/send/" + key + ".send";
                }
            } catch (Exception ignore) { /* 落到默认地址 */ }
        }
        return "https://sctapi.ftqq.com/" + key + ".send";
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
