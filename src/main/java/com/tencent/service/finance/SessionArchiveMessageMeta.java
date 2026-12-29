package com.tencent.service.finance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.springframework.util.StringUtils;

import java.util.Optional;

/**
 * 从会话存档单条解密 JSON 中读取 SLA 所需元数据：群 {@code roomid}、{@code msgtime}、发送方是否外部客户。
 *
 * <p>结构以企微文档「获取会话内容」为准（如 <a href="https://developer.work.weixin.qq.com/document/path/91774">91774</a>），
 * 线上字段若有差异需用真实明文校对。</p>
 */
public final class SessionArchiveMessageMeta {

    private SessionArchiveMessageMeta() {}

    /** 发送方角色：外部客户 / 企业内部成员。 */
    public enum SenderRole {
        EXTERNAL,
        INTERNAL,
        UNKNOWN
    }

    /**
     * @param msgid 来自 {@link com.tencent.dto.finance.FinanceArchiveDecryptedItem#msgid()}，明文内可能重复
     * @param msgType 明文根节点 {@code msgtype}（text / emotion / image / mixed 等；缺失为空串）
     * @param senderUserId INTERNAL 消息的发送者 userid；EXTERNAL 或 UNKNOWN 为空
     */
    public record Parsed(long msgTimeEpochMs, SenderRole senderRole, String roomId, String msgid, String msgType, String senderUserId) {}

    /** 从明文 JSON 读取 {@code msgtime}，成功则返回毫秒时间戳（不校验群聊、发送方等）。 */
    public static Optional<Long> extractMsgTimeMillis(String plaintextJson) {
        if (plaintextJson == null || plaintextJson.isBlank()) {
            return Optional.empty();
        }
        JSONObject root = JSON.parseObject(plaintextJson);
        return readMsgTimeMillis(root);
    }

    private static Optional<Long> readMsgTimeMillis(JSONObject root) {
        if (root == null) {
            return Optional.empty();
        }
        long rawTime = root.getLongValue("msgtime");
        if (rawTime == 0 && root.containsKey("msgtime")) {
            String s = root.getString("msgtime");
            if (s != null && !s.isBlank()) {
                try {
                    rawTime = Long.parseLong(s.trim());
                } catch (NumberFormatException ignored) {
                    return Optional.empty();
                }
            }
        }
        long msgMs = normalizeMsgTimeToMillis(rawTime);
        if (msgMs <= 0) {
            return Optional.empty();
        }
        return Optional.of(msgMs);
    }

    public static Optional<Parsed> parse(String plaintextJson, String msgid) {
        if (plaintextJson == null || plaintextJson.isBlank()) {
            return Optional.empty();
        }
        String roomId = SessionArchiveTextExtractor.extractRoomId(plaintextJson);
        if (!StringUtils.hasText(roomId)) {
            return Optional.empty();
        }
        JSONObject root = JSON.parseObject(plaintextJson);
        Optional<Long> msgMsOpt = readMsgTimeMillis(root);
        if (msgMsOpt.isEmpty()) {
            return Optional.empty();
        }
        long msgMs = msgMsOpt.get();
        FromInfo fromInfo = parseSenderRoleAndUserId(root.get("from"));
        if (fromInfo.role == SenderRole.UNKNOWN) {
            return Optional.empty();
        }
        String msgType = root.getString("msgtype");
        String userId = fromInfo.userId != null ? fromInfo.userId : "";
        return Optional.of(new Parsed(msgMs, fromInfo.role, roomId.trim(), msgid != null ? msgid : "",
                msgType != null ? msgType : "", userId));
    }

    /** 发送方角色 + userid 的组合返回。 */
    private record FromInfo(SenderRole role, String userId) {}

    /**
     * 企微部分版本为秒级时间戳，部分为毫秒；过小则按秒处理。
     */
    public static long normalizeMsgTimeToMillis(long raw) {
        if (raw <= 0) {
            return -1;
        }
        if (raw < 10_000_000_000L) {
            return raw * 1000L;
        }
        return raw;
    }

    private static FromInfo parseSenderRoleAndUserId(Object fromObj) {
        if (fromObj == null) {
            return new FromInfo(SenderRole.UNKNOWN, null);
        }
        if (fromObj instanceof JSONObject jo) {
            String externalUserid = jo.getString("external_userid");
            String internalUserid = jo.getString("userid");
            if (StringUtils.hasText(externalUserid)) {
                return new FromInfo(SenderRole.EXTERNAL, null);
            }
            if (StringUtils.hasText(internalUserid)) {
                return new FromInfo(SenderRole.INTERNAL, internalUserid);
            }
            return new FromInfo(SenderRole.UNKNOWN, null);
        }
        if (fromObj instanceof String s) {
            String t = s.trim();
            if (t.isEmpty()) {
                return new FromInfo(SenderRole.UNKNOWN, null);
            }
            if (t.startsWith("wm") || t.startsWith("wo")) {
                return new FromInfo(SenderRole.EXTERNAL, null);
            }
            return new FromInfo(SenderRole.INTERNAL, t);
        }
        return new FromInfo(SenderRole.UNKNOWN, null);
    }
}
