package com.tencent.service;

import com.tencent.config.GroupJumpProperties;
import com.tencent.entity.BranchCompany;
import com.tencent.entity.WeWorkConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 企微应用文本消息通知：统一 {@link WeWorkExternalContactClient#sendApplicationTextMessage}，
 * 成功后才写入 {@link SensitiveHitNotifyRecordService} 流水。
 *
 * <p>若企业配置了跳群可信域名（{@link GroupJumpHostResolver}）且告警带 roomid，正文末尾会追加
 * 「点击进群」链接（企微 text 消息支持 &lt;a&gt; 标签）。链接拼入后统一按 2048 字节上限截断，
 * 保证不超企微应用消息限制。</p>
 */
@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class WeWorkNotifyService {

    /** 与 WeWorkExternalContactClient 一致的应用文本消息 UTF-8 字节上限。 */
    private static final int TEXT_MAX_UTF8_BYTES = 2048;

    private final WeWorkExternalContactClient externalContactClient;
    private final SensitiveHitNotifyRecordService notifyRecordService;
    private final GroupJumpProperties groupJumpProperties;
    private final GroupJumpHostResolver groupJumpHostResolver;
    private final WeWorkConfigService configService;

    /** 该企业是否启用预警消息（ALERT）。未登记/存量未配 messageTypes 视为启用，行为不变。 */
    private boolean alertsEnabled(String corpid) {
        if (corpid == null || corpid.isBlank()) {
            return true;
        }
        WeWorkConfig cfg = configService.findEnabledByCorpid(corpid.trim());
        return cfg == null || cfg.enabledMessageTypes().contains("ALERT");
    }

    /** 敏感词告警：元数据 + 已组好的正文 */
    public record SensitiveHitPayload(String tenantName, String corpid, String roomId, String groupName, List<String> hits,
                                      String textSummary, long seq, String msgid, List<String> notifyUserIds, String messageContent) {}

    /** 超时未跟提醒：元数据 + 已组好的正文 */
    public record ReplyTimeoutPayload(String tenantName, String corpid, String roomId, String groupName, int replyTimeoutMinutes,
                                      long customerLastMsgEpochMs, String customerMsgid, long customerSeq, String customerLastContentPreview,
                                      List<String> notifyUserIds, String messageContent) {}

    /** 发送敏感词告警；成功则写入 {@code sensitive_hit} 流水。 */
    public boolean sendSensitiveHit(
            BranchCompany branch,
            String corpid,
            String groupInfoSecret,
            String agentId,
            SensitiveHitPayload request) {
        if (!alertsEnabled(corpid)) {
            log.info("[应用消息] 企业 corpid={} 未启用预警消息(ALERT)，跳过敏感词告警", normalizedCorpid(corpid));
            return false;
        }
        String corpKey = normalizedCorpid(corpid);
        boolean sent = externalContactClient.sendApplicationTextMessage(
                branch,
                corpid != null ? corpid.trim() : "",
                groupInfoSecret != null ? groupInfoSecret.trim() : "",
                agentId,
                request.notifyUserIds(),
                withJumpLink(request.messageContent(), corpid, request.roomId()));
        if (sent) {
            notifyRecordService.appendAfterNotifyAttempt(request.tenantName(), corpKey, request.roomId(), request.groupName(),
                    request.hits(), request.textSummary(), request.seq(), request.msgid(), request.notifyUserIds(), true);
        }
        return sent;
    }

    /** 发送超时未跟提醒；成功则写入 {@code reply_timeout} 流水。 */
    public boolean sendReplyTimeout(
            BranchCompany branch,
            String corpid,
            String groupInfoSecret,
            String agentId,
            ReplyTimeoutPayload request) {
        if (!alertsEnabled(corpid)) {
            log.info("[应用消息] 企业 corpid={} 未启用预警消息(ALERT)，跳过超时告警", normalizedCorpid(corpid));
            return false;
        }
        String corpKey = normalizedCorpid(corpid);
        boolean sent = externalContactClient.sendApplicationTextMessage(
                branch,
                corpid != null ? corpid.trim() : "",
                groupInfoSecret != null ? groupInfoSecret.trim() : "",
                agentId,
                request.notifyUserIds(),
                withJumpLink(request.messageContent(), corpid, request.roomId()));
        if (sent) {
            notifyRecordService.appendReplyTimeoutNotify(request.tenantName(), corpKey, request.roomId(), request.groupName(), request.replyTimeoutMinutes(), request.customerLastMsgEpochMs(),
                    request.customerMsgid(), request.customerSeq(), request.customerLastContentPreview(), request.notifyUserIds(), true);
        }
        return sent;
    }

    /**
     * 在告警正文末尾追加「点击进群」链接。未启用 / 企业未配域名 / 无 roomid 时原样返回。
     * 追加后整体按 2048 UTF-8 字节截断（与发送端限制一致），避免链接被截断成无效文本。
     */
    private String withJumpLink(String body, String corpid, String roomId) {
        if (!groupJumpProperties.isEnabled()
                || !StringUtils.hasText(body)
                || !StringUtils.hasText(roomId)) {
            return body;
        }
        String host = groupJumpHostResolver.resolveHost(corpid);
        if (host == null) {
            return body;
        }
        String corpKey = normalizedCorpid(corpid);
        String url = "https://" + host + groupJumpProperties.getPagePath()
                + "?corp=" + urlEncode(corpKey) + "&room=" + urlEncode(roomId.trim());
        String link = "\n\n→ <a href=\"" + url + "\">点击进群</a>";
        return truncateUtf8(body + link, TEXT_MAX_UTF8_BYTES);
    }

    /** 轻量 URL 编码（corpid / roomid 均为 ASCII，只需处理少数特殊字符）。 */
    private static String urlEncode(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("%", "%25").replace("?", "%3F").replace("&", "%26")
                .replace("=", "%3D").replace("#", "%23").replace(" ", "%20");
    }

    /** 按 UTF-8 字节上限截断，尽量不切坏多字节字符。 */
    private static String truncateUtf8(String s, int maxBytes) {
        if (s == null) {
            return "";
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return s;
        }
        int end = maxBytes;
        // 回退到 UTF-8 字符边界
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    private static String normalizedCorpid(String corpid) {
        if (corpid == null) {
            return "";
        }
        return corpid.trim();
    }
}
