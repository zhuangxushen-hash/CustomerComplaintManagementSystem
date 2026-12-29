package com.tencent.db;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.tencent.service.finance.SessionArchiveMessageMeta;
import com.tencent.service.finance.SessionArchiveTextExtractor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 将单条「会话存档解密明文 JSON」解析为待入库的 {@link ChatMessage}。
 *
 * <p>仅作字段抽取，不修改现有敏感词 / SLA 逻辑：文本内容复用 {@link SessionArchiveTextExtractor}
 * 抽取（text/markdown/mixed），其它类型以原始 JSON 保留到 {@link ChatMessage#rawJson}。</p>
 */
public final class ChatMessageParser {

    private ChatMessageParser() {}

    /**
     * @param corpid      企业 ID
     * @param tenantName  企业微信租户展示名
     * @param plaintextJson 单条解密后的完整 JSON
     * @param msgid       企微消息 ID（可能为空）
     * @param seq         企微会话存档序号
     * @return 解析得到的消息实体；明文为空或无法解析时返回 null
     */
    public static ChatMessage parse(String corpid, String tenantName, String plaintextJson, String msgid, long seq) {
        if (plaintextJson == null || plaintextJson.isBlank()) {
            return null;
        }
        JSONObject root;
        try {
            root = JSON.parseObject(plaintextJson);
        } catch (Exception e) {
            return null;
        }
        if (root == null) {
            return null;
        }

        ChatMessage m = new ChatMessage();
        m.setCorpid(corpid != null ? corpid : "");
        m.setTenantName(tenantName != null ? tenantName : "");
        m.setRoomid(SessionArchiveTextExtractor.extractRoomId(plaintextJson) != null
                ? SessionArchiveTextExtractor.extractRoomId(plaintextJson) : "");
        m.setMsgid(msgid != null ? msgid : "");
        m.setSeq(seq);

        String msgtype = root.getString("msgtype");
        m.setMsgtype(msgtype != null ? msgtype : "");

        // 发送方角色与用户 ID：优先从 from 对象解析
        Object from = root.get("from");
        String role = "UNKNOWN";
        String senderId = "";
        if (from instanceof JSONObject jo) {
            if (jo.getString("external_userid") != null && !jo.getString("external_userid").isBlank()) {
                role = "EXTERNAL";
                senderId = jo.getString("external_userid");
            } else if (jo.getString("userid") != null && !jo.getString("userid").isBlank()) {
                role = "INTERNAL";
                senderId = jo.getString("userid");
            }
        } else if (from instanceof String s) {
            String t = s.trim();
            if (t.startsWith("wm") || t.startsWith("wo")) {
                role = "EXTERNAL";
            } else if (!t.isEmpty()) {
                role = "INTERNAL";
            }
            senderId = t;
        }
        m.setSenderRole(role);
        m.setSenderId(senderId);

        // 文本内容：text/markdown/mixed 抽取正文，其它类型记录类型说明
        List<String> segments = SessionArchiveTextExtractor.extractTextSegments(plaintextJson);
        if (!segments.isEmpty()) {
            m.setContent(String.join("\n", segments));
        } else {
            String content = buildTypeHint(root);
            m.setContent(content);
        }

        m.setRawJson(plaintextJson);

        // 消息时间：缺失时用当前时间
        long epochMs = SessionArchiveMessageMeta.extractMsgTimeMillis(plaintextJson).orElse(System.currentTimeMillis());
        m.setMsgTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault()));
        m.setCreateTime(LocalDateTime.now());
        return m;
    }

    /** 非文本类型：从报文各字段拼装一段可读描述（用于检索时了解消息内容）。 */
    private static String buildTypeHint(JSONObject root) {
        String msgtype = root.getString("msgtype");
        if (msgtype == null) {
            return "";
        }
        String sdkfileid = null;
        String name = null;
        String md5sum = null;
        JSONObject container = root.getJSONObject(msgtype);
        if (container != null) {
            sdkfileid = container.getString("sdkfileid");
            name = container.getString("name");
            md5sum = container.getString("md5sum");
        }
        StringBuilder sb = new StringBuilder("[" + msgtype + "]");
        if (name != null && !name.isBlank()) {
            sb.append(" ").append(name);
        }
        if (md5sum != null && !md5sum.isBlank()) {
            sb.append(" md5=").append(md5sum);
        }
        if (sdkfileid != null && !sdkfileid.isBlank()) {
            sb.append(" sdkfileid=").append(sdkfileid);
        }
        return sb.toString();
    }
}