package com.tencent.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.tencent.config.WeWorkHttpProperties;
import com.tencent.db.ContactDirectoryDbService;
import com.tencent.dto.CustomerGroupDetail;
import com.tencent.entity.BranchCompany;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 企业微信「客户联系」HTTP 接口；分公司经 Nginx 正向代理访问官方 {@code qyapi.weixin.qq.com}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WeWorkExternalContactClient {

    private final WeWorkHttpProperties httpProperties;

    private final RestTemplate directHttp = new RestTemplate();
    private final ConcurrentHashMap<String, RestTemplate> proxiedHttpByEndpoint = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, CachedToken> tokenByCred = new ConcurrentHashMap<>();

    /** 应用身份 jsapi_ticket 缓存（企业微信限频严格：每小时每企业 400 次、单应用 100 次，必须缓存）。 */
    private final ConcurrentHashMap<String, CachedTicket> ticketByCred = new ConcurrentHashMap<>();

    private record CachedToken(String accessToken, long expiresAtMillis) {}

    private record CachedTicket(String ticket, long expiresAtMillis) {}

    private static final int APPLICATION_TEXT_MAX_UTF8_BYTES = 2048;

    public Map<String, Object> probeCustomerGroupChat(
            BranchCompany branch, String corpid, String groupInfoSecret, String agentId, String chatId, int needName) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("corpid", corpid);
        out.put("agentId", agentId == null || agentId.isBlank() ? null : agentId.trim());
        out.put("chatId", chatId);
        if (branch == null) {
            out.put("ok", false);
            out.put("message", "分公司路由不可用，已跳过 HTTP 调用");
            return out;
        }
        out.put("apiBase", BranchApiRouting.resolveApiBase(branch, httpProperties));
        out.put("forwardProxy", BranchApiRouting.describeForwardProxy(branch, httpProperties));

        JSONObject tokenJson = fetchGetTokenJsonFromRemote(branch, corpid, groupInfoSecret);
        Map<String, Object> tokenInfo = new LinkedHashMap<>();
        if (tokenJson == null) {
            tokenInfo.put("ok", false);
            tokenInfo.put("errmsg", "gettoken 空响应或 JSON 解析失败");
            out.put("gettoken", tokenInfo);
            out.put("ok", false);
            out.put("message", "gettoken 失败");
            return out;
        }
        tokenInfo.put("errcode", tokenJson.getIntValue("errcode"));
        tokenInfo.put("errmsg", tokenJson.getString("errmsg"));
        boolean tokenOk = tokenJson.getIntValue("errcode") == 0;
        tokenInfo.put("ok", tokenOk);
        String at = tokenJson.getString("access_token");
        if (at != null && !at.isBlank()) {
            tokenInfo.put("access_token_preview", at.length() > 12 ? at.substring(0, 12) + "…" : at);
        }
        if (tokenJson.containsKey("expires_in")) {
            tokenInfo.put("expires_in", tokenJson.getIntValue("expires_in"));
        }
        out.put("gettoken", tokenInfo);

        if (!tokenOk) {
            out.put("ok", false);
            out.put("message", "gettoken 未成功，未调用客户群详情接口");
            return out;
        }

        String token = tokenJson.getString("access_token");
        String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
        String url =
                UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/externalcontact/groupchat/get")
                        .queryParam("access_token", token)
                        .encode()
                        .build()
                        .toUriString();

        JSONObject postBody = new JSONObject();
        postBody.put("chat_id", chatId);
        postBody.put("need_name", needName);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String rawGroup = httpPost(branch, "groupchat/get", url, new HttpEntity<>(postBody.toJSONString(), headers));

        Map<String, Object> groupBlock = new LinkedHashMap<>();
        groupBlock.put("request_need_name", needName);
        groupBlock.put("raw", rawGroup);
        if (rawGroup == null || rawGroup.isBlank()) {
            groupBlock.put("ok", false);
            out.put("groupchat_get", groupBlock);
            out.put("ok", false);
            out.put("message", "groupchat/get 空响应");
            return out;
        }
        JSONObject gresp = JSON.parseObject(rawGroup);
        if (gresp == null) {
            groupBlock.put("ok", false);
            out.put("groupchat_get", groupBlock);
            out.put("ok", false);
            out.put("message", "groupchat/get 响应无法解析为 JSON");
            return out;
        }
        groupBlock.put("errcode", gresp.getIntValue("errcode"));
        groupBlock.put("errmsg", gresp.getString("errmsg"));
        boolean groupOk = gresp.getIntValue("errcode") == 0;
        groupBlock.put("ok", groupOk);
        if (groupOk && gresp.containsKey("group_chat")) {
            groupBlock.put("group_chat_json", gresp.getJSONObject("group_chat").toJSONString());
        }
        out.put("groupchat_get", groupBlock);
        out.put("ok", groupOk);
        out.put(
                "message",
                groupOk ? "groupchat/get 成功（见 group_chat_json）" : "groupchat/get 返回非 0 errcode");
        return out;
    }

    public boolean sendApplicationTextMessage(
            BranchCompany branch,
            String corpid,
            String corpSecret,
            String agentId,
            Collection<String> notifyUserIds,
            String content) {
        if (branch == null) {
            log.warn("[应用消息] 分公司路由不可用，跳过发送");
            return false;
        }
        if (corpid == null || corpid.isBlank() || corpSecret == null || corpSecret.isBlank() || agentId == null || agentId.isBlank() || notifyUserIds == null || notifyUserIds.isEmpty()) {
            return false;
        }
        List<String> users = notifyUserIds.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().collect(Collectors.toList());
        if (users.isEmpty()) {
            return false;
        }
        final int agentNum;
        try {
            agentNum = Integer.parseInt(agentId.trim());
        } catch (NumberFormatException e) {
            log.warn("[应用消息] AgentId 非法，无法发送 corpid={} agentId={}", corpid, agentId.trim(), e);
            return false;
        }
        try {
            String token = getAccessToken(branch, corpid, corpSecret, agentId);
            if (token == null || token.isBlank()) {
                return false;
            }
            String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
            String url = UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/message/send").queryParam("access_token", token).encode().build().toUriString();
            JSONObject body = new JSONObject();
            body.put("touser", String.join("|", users));
            body.put("msgtype", "text");
            body.put("agentid", agentNum);
            JSONObject text = new JSONObject();
            text.put("content", utf8ByteTruncate(content, APPLICATION_TEXT_MAX_UTF8_BYTES));
            body.put("text", text);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            String raw = httpPost(branch, "message/send", url, new HttpEntity<>(body.toJSONString(), headers));
            if (raw == null || raw.isBlank()) {
                log.warn("[应用消息] 空响应 corpid={} agentId={}", corpid, blankToDash(agentId));
                return false;
            }
            JSONObject resp = JSON.parseObject(raw);
            if (resp == null) {
                return false;
            }
            int err = resp.getIntValue("errcode");
            if (err != 0) {
                log.warn("[应用消息] 发送失败 corpid={} agentId={} errcode={} errmsg={}", corpid, blankToDash(agentId), err, resp.getString("errmsg"));
                return false;
            }
            log.debug("[应用消息] 已发送 corpid={} agentId={} 接收人数={}", corpid, blankToDash(agentId), users.size());
            return true;
        } catch (Exception e) {
            log.warn("[应用消息] 请求异常 corpid={} agentId={}", corpid, blankToDash(agentId), e);
            return false;
        }
    }

    static String utf8ByteTruncate(String s, int maxUtf8Bytes) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        byte[] full = s.getBytes(StandardCharsets.UTF_8);
        if (full.length <= maxUtf8Bytes) {
            return s;
        }
        final String ellipsis = "…";
        byte[] ell = ellipsis.getBytes(StandardCharsets.UTF_8);
        int budget = maxUtf8Bytes - ell.length;
        if (budget <= 0) {
            return ellipsis;
        }
        int low = 0;
        int high = s.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (s.substring(0, mid).getBytes(StandardCharsets.UTF_8).length <= budget) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return s.substring(0, low) + ellipsis;
    }

    public String getCustomerGroupChatName(
            BranchCompany branch, String corpid, String groupInfoSecret, String agentId, String chatId) {
        if (branch == null) {
            return null;
        }
        if (corpid == null || corpid.isBlank() || groupInfoSecret == null || groupInfoSecret.isBlank()) {
            return null;
        }
        if (chatId == null || chatId.isBlank()) {
            return null;
        }
        try {
            String token = getAccessToken(branch, corpid, groupInfoSecret, agentId);
            if (token == null || token.isBlank()) {
                return null;
            }
            String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
            String url = UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/externalcontact/groupchat/get").queryParam("access_token", token).encode().build().toUriString();

            JSONObject body = new JSONObject();
            body.put("chat_id", chatId);
            body.put("need_name", 0);

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            String raw = httpPost(branch, "groupchat/get", url, new HttpEntity<>(body.toJSONString(), headers));
            if (raw == null || raw.isBlank()) {
                log.warn("[客户群详情] 空响应 chat_id={} corpid={} agentId={}", chatId, corpid, blankToDash(agentId));
                return null;
            }
            JSONObject resp = JSON.parseObject(raw);
            if (resp == null) {
                return null;
            }
            int err = resp.getIntValue("errcode");
            if (err != 0) {
                log.warn("[客户群详情] 拉取失败 chat_id={} errcode={} errmsg={} corpid={} agentId={}", chatId, err, resp.getString("errmsg"), corpid, blankToDash(agentId));
                return null;
            }
            JSONObject groupChat = resp.getJSONObject("group_chat");
            if (groupChat == null) {
                return null;
            }
            String name = groupChat.getString("name");
            if (name == null || name.isBlank()) {
                return null;
            }
            return name.trim();
        } catch (Exception e) {
            log.warn("[客户群详情] 请求异常 chat_id={} corpid={} agentId={}", chatId, corpid, blankToDash(agentId), e);
            return null;
        }
    }

    /**
     * 分页拉取该企业下的全部「客户群」chat_id 列表（status=0，含正常群）。
     * 复用 access_token 缓存与分公司代理路由。空参数或 token / 接口失败时返回空列表。
     */
    public List<String> listCustomerGroups(BranchCompany branch, String corpid, String groupInfoSecret, String agentId) {
        List<String> chatIds = new ArrayList<>();
        if (branch == null || corpid == null || corpid.isBlank() || groupInfoSecret == null || groupInfoSecret.isBlank()) {
            return chatIds;
        }
        String token = getAccessToken(branch, corpid, groupInfoSecret, agentId);
        if (token == null || token.isBlank()) {
            log.warn("[客户群列表] 获取 access_token 失败 corpid={}", corpid);
            return chatIds;
        }
        String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
        String url = UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/externalcontact/groupchat/list")
                .queryParam("access_token", token).encode().build().toUriString();
        String cursor = "";
        int safePages = 0;
        do {
            JSONObject body = new JSONObject();
            body.put("status", 0);
            body.put("cursor", cursor);
            body.put("limit", 1000);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            String raw = httpPost(branch, "groupchat/list", url, new HttpEntity<>(body.toJSONString(), headers));
            if (raw == null || raw.isBlank()) {
                log.warn("[客户群列表] 空响应 corpid={}", corpid);
                break;
            }
            JSONObject resp = JSON.parseObject(raw);
            if (resp == null || resp.getIntValue("errcode") != 0) {
                log.warn("[客户群列表] 拉取失败 corpid={} errcode={} errmsg={}",
                        corpid, resp != null ? resp.getIntValue("errcode") : -1, resp != null ? resp.getString("errmsg") : "null");
                break;
            }
            JSONArray list = resp.getJSONArray("group_chat_list");
            if (list != null) {
                for (int i = 0; i < list.size(); i++) {
                    JSONObject o = list.getJSONObject(i);
                    String cid = o.getString("chat_id");
                    if (cid != null && !cid.isBlank()) {
                        chatIds.add(cid);
                    }
                }
            }
            cursor = resp.getString("next_cursor");
            if (++safePages > 200) {
                log.warn("[客户群列表] 已达安全分页上限（200 页）停止 corpid={}", corpid);
                break;
            }
        } while (cursor != null && !cursor.isBlank());
        return chatIds;
    }

    /**
     * 获取单个客户群详情（创建时间、群主、成员列表），结构化返回 {@link CustomerGroupDetail}。
     * 失败或参数缺失时返回 {@code null}。
     */
    public CustomerGroupDetail getCustomerGroupDetail(BranchCompany branch, String corpid, String groupInfoSecret, String agentId, String chatId) {
        if (branch == null || corpid == null || corpid.isBlank() || groupInfoSecret == null || groupInfoSecret.isBlank()
                || chatId == null || chatId.isBlank()) {
            return null;
        }
        String token = getAccessToken(branch, corpid, groupInfoSecret, agentId);
        if (token == null || token.isBlank()) {
            log.warn("[客户群详情] 获取 access_token 失败 corpid={} chatId={}", corpid, chatId);
            return null;
        }
        String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
        String url = UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/externalcontact/groupchat/get")
                .queryParam("access_token", token).encode().build().toUriString();
        JSONObject body = new JSONObject();
        body.put("chat_id", chatId);
        body.put("need_name", 0);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String raw = httpPost(branch, "groupchat/get", url, new HttpEntity<>(body.toJSONString(), headers));
        if (raw == null || raw.isBlank()) {
            // 空响应：抛异常，交由扫描器按 FAIL 落库（区别于「前置条件不满足」的 null）
            throw new WeWorkApiException(-1, "groupchat/get 空响应");
        }
        JSONObject resp = JSON.parseObject(raw);
        if (resp == null) {
            throw new WeWorkApiException(-2, "groupchat/get 响应无法解析为 JSON");
        }
        int errcode = resp.getIntValue("errcode");
        if (errcode != 0) {
            // 非 0 errcode（60011 权限盲区 / 49008 已解散 / 90501 非外部群 等）：携带 errcode 抛出，
            // 扫描器据此把该群登记为 FAIL，使「总数 = 已监控 + 未覆盖」自洽。
            throw new WeWorkApiException(errcode, resp.getString("errmsg"));
        }
        JSONObject gc = resp.getJSONObject("group_chat");
        if (gc == null) {
            // errcode=0 但缺 group_chat：极少见，返回 null（扫描器登记为 NODATA 失败，不影响主流程）
            return null;
        }
        CustomerGroupDetail detail = new CustomerGroupDetail();
        detail.setChatId(gc.getString("chat_id"));
        detail.setName(gc.getString("name") == null ? "" : gc.getString("name"));
        detail.setOwner(gc.getString("owner") == null ? "" : gc.getString("owner"));
        detail.setCreateTime(gc.getLongValue("create_time"));
        JSONArray members = gc.getJSONArray("member_list");
        if (members != null) {
            for (int i = 0; i < members.size(); i++) {
                JSONObject m = members.getJSONObject(i);
                CustomerGroupDetail.Member mem = new CustomerGroupDetail.Member();
                mem.setUserid(m.getString("userid") == null ? "" : m.getString("userid"));
                mem.setType(m.getIntValue("type"));
                mem.setJoinTime(m.getLongValue("join_time"));
                mem.setJoinScene(m.getIntValue("join_scene"));
                JSONObject invitor = m.getJSONObject("invitor");
                mem.setInvitorUserid(invitor != null ? invitor.getString("userid") : null);
                detail.getMembers().add(mem);
            }
        }
        return detail;
    }

    /**
     * 拉取该企业完整部门树（{@code department/list}）。
     * <p>注意企微返回字段为 {@code parentid}（无下划线）与 {@code order}；
     * 根部门的 parentid 为 0，拼路径时遇到 0 即终止。</p>
     * 失败或参数缺失时返回空列表（调用方据此跳过本轮替换，避免把本地副本清空）。
     */
    public List<ContactDirectoryDbService.DeptRow> listDepartments(
            BranchCompany branch, String corpid, String corpSecret, String agentId) {
        List<ContactDirectoryDbService.DeptRow> out = new ArrayList<>();
        if (branch == null || corpid == null || corpid.isBlank() || corpSecret == null || corpSecret.isBlank()) {
            return out;
        }
        String token = getAccessToken(branch, corpid, corpSecret, agentId);
        if (token == null || token.isBlank()) {
            log.warn("[通讯录部门] 获取 access_token 失败 corpid={}", corpid);
            return out;
        }
        String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
        String url = UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/department/list")
                .queryParam("access_token", token).encode().build().toUriString();
        String raw = httpGet(branch, "department/list", url);
        if (raw == null || raw.isBlank()) {
            log.warn("[通讯录部门] 空响应 corpid={}", corpid);
            return out;
        }
        JSONObject resp = JSON.parseObject(raw);
        if (resp == null || resp.getIntValue("errcode") != 0) {
            log.warn("[通讯录部门] 拉取失败 corpid={} errcode={} errmsg={}",
                    corpid, resp != null ? resp.getIntValue("errcode") : -1, resp != null ? resp.getString("errmsg") : "null");
            return out;
        }
        JSONArray arr = resp.getJSONArray("department");
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.size(); i++) {
            JSONObject o = arr.getJSONObject(i);
            if (o == null) {
                continue;
            }
            String id = o.getString("id");
            if (id == null || id.isBlank()) {
                continue;
            }
            String parent = o.getString("parentid");
            out.add(new ContactDirectoryDbService.DeptRow(
                    id.trim(),
                    o.getString("name") == null ? "" : o.getString("name").trim(),
                    parent == null ? "" : parent.trim(),
                    o.getIntValue("order")));
        }
        return out;
    }

    /**
     * 拉取该企业全部成员及所属部门（{@code user/simplelist}，{@code fetch_child=1} 一次取全树）。
     * <p>成员可能属于多个部门，此处把部门 id 用逗号拼接存入 {@code dept_ids}。</p>
     * 失败或参数缺失时返回空列表。
     */
    public List<ContactDirectoryDbService.UserRow> listUsers(
            BranchCompany branch, String corpid, String corpSecret, String agentId, String rootDeptId) {
        List<ContactDirectoryDbService.UserRow> out = new ArrayList<>();
        if (branch == null || corpid == null || corpid.isBlank() || corpSecret == null || corpSecret.isBlank()) {
            return out;
        }
        String token = getAccessToken(branch, corpid, corpSecret, agentId);
        if (token == null || token.isBlank()) {
            log.warn("[通讯录成员] 获取 access_token 失败 corpid={}", corpid);
            return out;
        }
        String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
        String url = UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/user/simplelist")
                .queryParam("access_token", token)
                .queryParam("department_id", rootDeptId == null || rootDeptId.isBlank() ? "1" : rootDeptId.trim())
                .queryParam("fetch_child", 1)
                .encode().build().toUriString();
        String raw = httpGet(branch, "user/simplelist", url);
        if (raw == null || raw.isBlank()) {
            log.warn("[通讯录成员] 空响应 corpid={}", corpid);
            return out;
        }
        JSONObject resp = JSON.parseObject(raw);
        if (resp == null || resp.getIntValue("errcode") != 0) {
            log.warn("[通讯录成员] 拉取失败 corpid={} errcode={} errmsg={}",
                    corpid, resp != null ? resp.getIntValue("errcode") : -1, resp != null ? resp.getString("errmsg") : "null");
            return out;
        }
        JSONArray arr = resp.getJSONArray("userlist");
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.size(); i++) {
            JSONObject o = arr.getJSONObject(i);
            if (o == null) {
                continue;
            }
            String userid = o.getString("userid");
            if (userid == null || userid.isBlank()) {
                continue;
            }
            JSONArray depts = o.getJSONArray("department");
            StringBuilder sb = new StringBuilder();
            if (depts != null) {
                for (int j = 0; j < depts.size(); j++) {
                    if (sb.length() > 0) {
                        sb.append(',');
                    }
                    sb.append(depts.get(j));
                }
            }
            out.add(new ContactDirectoryDbService.UserRow(
                    userid.trim(),
                    o.getString("name") == null ? "" : o.getString("name").trim(),
                    sb.toString()));
        }
        return out;
    }

    private static String blankToDash(String s) {
        return s == null || s.isBlank() ? "—" : s.trim();
    }

    private JSONObject fetchGetTokenJsonFromRemote(BranchCompany branch, String corpid, String corpSecret) {
        if (branch == null) {
            return null;
        }
        String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
        try {
            String url =
                    UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/gettoken")
                            .queryParam("corpid", corpid)
                            .queryParam("corpsecret", corpSecret)
                            .encode()
                            .build()
                            .toUriString();
            String raw = httpGet(branch, "gettoken", url);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return JSON.parseObject(raw);
        } catch (Exception e) {
            log.warn(
                    "[access_token] gettoken 异常 corpid={} url={} forwardProxy={}",
                    corpid,
                    maskSecretsInUrl(urlForLog(apiBase, corpid, corpSecret)),
                    BranchApiRouting.describeForwardProxy(branch, httpProperties),
                    e);
            return null;
        }
    }

    private String httpGet(BranchCompany branch, String apiName, String url) {
        log.info(
                "[企微HTTP] {} GET url={} forwardProxy={}",
                apiName,
                maskSecretsInUrl(url),
                BranchApiRouting.describeForwardProxy(branch, httpProperties));
        return restTemplateFor(branch).getForObject(url, String.class);
    }

    private String httpPost(BranchCompany branch, String apiName, String url, HttpEntity<String> entity) {
        log.info(
                "[企微HTTP] {} POST url={} forwardProxy={}",
                apiName,
                maskSecretsInUrl(url),
                BranchApiRouting.describeForwardProxy(branch, httpProperties));
        return restTemplateFor(branch).postForObject(url, entity, String.class);
    }

    private RestTemplate restTemplateFor(BranchCompany branch) {
        Proxy proxy = BranchApiRouting.resolveHttpJavaProxy(branch, httpProperties);
        if (proxy == null) {
            return directHttp;
        }
        InetSocketAddress addr = (InetSocketAddress) proxy.address();
        String key = addr.getHostString() + ":" + addr.getPort();
        return proxiedHttpByEndpoint.computeIfAbsent(key, k -> createRestTemplateWithProxy(proxy));
    }

    private static RestTemplate createRestTemplateWithProxy(Proxy proxy) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setProxy(proxy);
        return new RestTemplate(factory);
    }

    private static String urlForLog(String apiBase, String corpid, String corpSecret) {
        return UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/gettoken")
                .queryParam("corpid", corpid)
                .queryParam("corpsecret", corpSecret)
                .encode()
                .build()
                .toUriString();
    }

    private static String maskSecretsInUrl(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        return url.replaceAll("([?&]access_token=)[^&]*", "$1***")
                .replaceAll("([?&]corpsecret=)[^&]*", "$1***");
    }

    private String getAccessToken(BranchCompany branch, String corpid, String corpSecret, String agentId) {
        long now = System.currentTimeMillis();
        String credKey = BranchApiRouting.credCacheKey(branch, corpid, corpSecret);
        CachedToken cached = tokenByCred.get(credKey);
        if (cached != null && now < cached.expiresAtMillis - 60_000L) {
            return cached.accessToken;
        }
        JSONObject resp = fetchGetTokenJsonFromRemote(branch, corpid, corpSecret);
        if (resp == null || resp.getIntValue("errcode") != 0) {
            log.warn(
                    "[access_token] 获取失败 corpid={} agentId={} errcode={} errmsg={} apiBase={} forwardProxy={}",
                    corpid,
                    blankToDash(agentId),
                    resp != null ? resp.getIntValue("errcode") : -1,
                    resp != null ? resp.getString("errmsg") : "null",
                    BranchApiRouting.resolveApiBase(branch, httpProperties),
                    BranchApiRouting.describeForwardProxy(branch, httpProperties));
            return null;
        }
        String token = resp.getString("access_token");
        int expiresIn = resp.getIntValue("expires_in");
        if (expiresIn <= 0) {
            expiresIn = 7200;
        }
        tokenByCred.put(credKey, new CachedToken(token, now + expiresIn * 1000L));
        return token;
    }

    /**
     * 获取「应用身份」jsapi_ticket（{@code type=agent_config}），供 H5 页 agentConfig 签名使用。
     * <p>与应用身份 access_token（{@link #getAccessToken}）配套；本地缓存 2 小时，避免触发企微严格限频。</p>
     *
     * @return ticket；失败返回 null
     */
    public String getAppJsapiTicket(BranchCompany branch, String corpid, String corpSecret, String agentId) {
        return fetchJsapiTicket(branch, corpid, corpSecret, agentId, "agent_config");
    }

    /**
     * 获取「企业身份」jsapi_ticket（{@code type=corp}），供侧边栏 H5 的 wx.config 签名使用。
     * 缓存 key 带 ticket 类型，避免与 agent_config ticket 互相覆盖。
     */
    public String getCorpJsapiTicket(BranchCompany branch, String corpid, String corpSecret, String agentId) {
        return fetchJsapiTicket(branch, corpid, corpSecret, agentId, "corp");
    }

    private String fetchJsapiTicket(BranchCompany branch, String corpid, String corpSecret, String agentId, String type) {
        long now = System.currentTimeMillis();
        String credKey = BranchApiRouting.credCacheKey(branch, corpid, corpSecret) + "::ticket::" + type;
        CachedTicket cached = ticketByCred.get(credKey);
        if (cached != null && cached.expiresAtMillis() > now) {
            return cached.ticket();
        }
        String token = getAccessToken(branch, corpid, corpSecret, agentId);
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
            // 企业级与企业微信应用级的 ticket 是两个不同接口：
            //   企业级：/cgi-bin/get_jsapi_ticket          （无 type 参数）
            //   应用级：/cgi-bin/ticket/get?type=agent_config
            String url = "corp".equals(type)
                    ? UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/get_jsapi_ticket")
                        .queryParam("access_token", token)
                        .encode()
                        .build()
                        .toUriString()
                    : UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/ticket/get")
                        .queryParam("access_token", token)
                        .queryParam("type", type)
                        .encode()
                        .build()
                        .toUriString();
            String raw = httpGet(branch, "ticket/get(" + type + ")", url);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            JSONObject resp = JSON.parseObject(raw);
            if (resp == null || resp.getIntValue("errcode") != 0) {
                log.warn("[jsapi_ticket] 获取失败 type={} corpid={} agentId={} errcode={} errmsg={}",
                        type, corpid, blankToDash(agentId), resp != null ? resp.getIntValue("errcode") : -1,
                        resp != null ? resp.getString("errmsg") : "null");
                return null;
            }
            String ticket = resp.getString("ticket");
            int expiresIn = resp.getIntValue("expires_in");
            if (expiresIn <= 0) {
                expiresIn = 7200;
            }
            ticketByCred.put(credKey, new CachedTicket(ticket, now + expiresIn * 1000L - 300_000L));
            return ticket;
        } catch (Exception e) {
            log.warn("[jsapi_ticket] 请求异常 type={} corpid={} agentId={}", type, corpid, blankToDash(agentId), e);
            return null;
        }
    }

    /**
     * OAuth2 静默授权拿到的 code 换 userid（{@code /cgi-bin/user/getuserinfo}）。
     * 用的是应用 access_token，与 OAuth2 网页授权本身不是一回事。
     */
    public String getUserIdByOAuthCode(BranchCompany branch, String corpid, String corpSecret,
                                       String agentId, String code) {
        String token = getAccessToken(branch, corpid, corpSecret, agentId);
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            String apiBase = BranchApiRouting.resolveApiBase(branch, httpProperties);
            String url = UriComponentsBuilder.fromHttpUrl(apiBase + "/cgi-bin/user/getuserinfo")
                    .queryParam("access_token", token)
                    .queryParam("code", code)
                    .encode()
                    .build()
                    .toUriString();
            String raw = httpGet(branch, "user/getuserinfo", url);
            JSONObject resp = JSON.parseObject(raw);
            if (resp == null || resp.getIntValue("errcode") != 0) {
                log.warn("[oauth] getuserinfo 失败 corpid={} errcode={} errmsg={}", corpid,
                        resp != null ? resp.getIntValue("errcode") : -1,
                        resp != null ? resp.getString("errmsg") : "null");
                return null;
            }
            return resp.getString("UserId");
        } catch (Exception e) {
            log.warn("[oauth] getuserinfo 异常 corpid={}", corpid, e);
            return null;
        }
    }
}
