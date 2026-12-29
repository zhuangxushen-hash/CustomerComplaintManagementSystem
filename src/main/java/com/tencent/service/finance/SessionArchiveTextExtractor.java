package com.tencent.service.finance;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 从「单条已解密」的会话存档 JSON 中抽取可供敏感词匹配的纯文本片段。
 *
 * <p>企业微信会话存档解密后的结构与 {@code msgtype} 强相关：文本类一般为 {@code text}、
 * {@code markdown}、或嵌套在 {@code mixed} 中的子消息。非文本类（图片、语音、视频等）
 * 不包含可直接做关键词匹配的明文正文，此处忽略。</p>
 */
public final class SessionArchiveTextExtractor {

    private SessionArchiveTextExtractor() {}

    /**
     * 读取会话存档解密 JSON 根目录下的 {@code roomid}。非群聊或未返回该字段时为 null。
     *
     * <p>企业微信「客户群」在通过 {@code /cgi-bin/externalcontact/groupchat/get} 查询详情时使用的
     * {@code chat_id}，与会话存档中的 {@code roomid} 一致（见官方文档）。</p>
     */
    public static String extractRoomId(String plaintextJson) {
        if (plaintextJson == null || plaintextJson.isBlank()) {
            return null;
        }
        JSONObject root = JSON.parseObject(plaintextJson);
        if (root == null) {
            return null;
        }
        String roomid = root.getString("roomid");
        if (roomid == null || roomid.isBlank()) {
            return null;
        }
        return roomid.trim();
    }

    /**
     * @param plaintextJson {@link com.tencent.wework.Finance#DecryptData} 得到的单条明文 JSON 字符串
     * @return 可用于敏感词子串匹配的文本片段列表（可能多条，例如混合消息）
     */
    public static List<String> extractTextSegments(String plaintextJson) {
        if (plaintextJson == null || plaintextJson.isBlank()) {
            return List.of();
        }
        JSONObject root = JSON.parseObject(plaintextJson);
        if (root == null) {
            return List.of();
        }
        String msgtype = root.getString("msgtype");
        if (msgtype == null) {
            return List.of();
        }
        List<String> segments = new ArrayList<>();
        switch (msgtype) {
            case "text" -> appendTextBlock(root.getJSONObject("text"), segments);
            case "markdown" -> appendMarkdownBlocks(root, segments);
            case "mixed" -> appendMixedBlocks(root, segments);
            default -> {
                /* 其它 msgtype：如 image / voice / video / file / revoke 等，不做文本关键词扫描 */
            }
        }
        return segments;
    }

    private static void appendTextBlock(JSONObject textObj, List<String> out) {
        if (textObj == null) {
            return;
        }
        String content = textObj.getString("content");
        if (content != null && !content.isBlank()) {
            out.add(content);
        }
    }

    /** markdown 在不同版本文档中可能挂在 {@code markdown.content} 或 {@code info.content} */
    private static void appendMarkdownBlocks(JSONObject root, List<String> out) {
        JSONObject markdown = root.getJSONObject("markdown");
        if (markdown != null) {
            String c = markdown.getString("content");
            if (c != null && !c.isBlank()) {
                out.add(c);
            }
        }
        JSONObject info = root.getJSONObject("info");
        if (info != null) {
            String c = info.getString("content");
            if (c != null && !c.isBlank()) {
                out.add(c);
            }
        }
    }

    /**
     * 混合消息：遍历内层数组，递归解析子项中的 text / markdown。
     * 若字段名与线上版本不一致导致解析为空，可在日志中看到未命中敏感词（无副作用）。
     */
    private static void appendMixedBlocks(JSONObject root, List<String> out) {
        JSONObject mixed = root.getJSONObject("mixed");
        if (mixed == null) {
            return;
        }
        JSONArray arr = firstNonNullArray(mixed, "item", "mixed_item", "mix_item");
        if (arr == null || arr.isEmpty()) {
            return;
        }
        for (int i = 0; i < arr.size(); i++) {
            Object el = arr.get(i);
            if (!(el instanceof JSONObject jo)) {
                continue;
            }
            String innerType = jo.getString("msgtype");
            if ("text".equals(innerType)) {
                appendTextBlock(jo.getJSONObject("text"), out);
            } else if ("markdown".equals(innerType)) {
                appendMarkdownBlocks(jo, out);
            }
        }
    }

    private static JSONArray firstNonNullArray(JSONObject mixed, String... keys) {
        for (String k : keys) {
            JSONArray a = mixed.getJSONArray(k);
            if (a != null && !a.isEmpty()) {
                return a;
            }
        }
        return null;
    }
}
