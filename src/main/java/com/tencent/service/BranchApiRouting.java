package com.tencent.service;

import com.tencent.config.WeWorkHttpProperties;
import com.tencent.entity.BranchCompany;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.Objects;

/**
 * 按分公司主体解析企微 API 路由。
 * <p>
 * 示例甲公司（无 domain）：HTTP / JNI 均直连 {@code https://qyapi.weixin.qq.com}。
 * 分公司 Nginx 正向代理：HTTP 用 Java {@link Proxy} + 官方 URL；JNI {@code GetChatData} 用 {@code proxy=http://ip:port}。
 */
public final class BranchApiRouting {

    /** Finance SDK {@link com.tencent.wework.Finance#GetChatData} 对应的逻辑路径（SDK 内部 HTTP）。 */
    public static final String FINANCE_GET_CHATDATA_PATH = "/cgi-bin/msgaudit/get_chatdata";

    private BranchApiRouting() {}

    /**
     * 企微 HTTP 请求 URL 根地址（始终为腾讯官方域名；分公司经 Nginx 正向代理时在 RestTemplate 层设 Proxy）。
     */
    public static String resolveApiBase(BranchCompany branch, WeWorkHttpProperties httpProperties) {
        Objects.requireNonNull(branch, "branch");
        Objects.requireNonNull(httpProperties, "httpProperties");
        return normalizeBase(httpProperties.getDirectApiBase());
    }

    /** branch 为空时回退官方 API Base。 */
    public static String resolveApiBaseOrDirect(BranchCompany branch, WeWorkHttpProperties httpProperties) {
        Objects.requireNonNull(httpProperties, "httpProperties");
        return normalizeBase(httpProperties.getDirectApiBase());
    }

    /** 会话存档 JNI 日志用 URL（官方域名 + seq/limit）。 */
    public static String buildFinanceGetChatDataLogUrl(
            BranchCompany branch, WeWorkHttpProperties httpProperties, long seq, int limit) {
        return resolveApiBaseOrDirect(branch, httpProperties)
                + FINANCE_GET_CHATDATA_PATH
                + "?seq="
                + seq
                + "&limit="
                + limit;
    }

    /**
     * Finance SDK {@code GetChatData} 的 proxy 参数：{@code http://host:port}；直连时返回空字符串。
     * 代理 host 优先使用 {@link BranchCompany#getIp()}，其次 {@link BranchCompany#getDomain()}。
     */
    public static String resolveFinanceJniProxy(BranchCompany branch, WeWorkHttpProperties httpProperties) {
        if (branch == null || branch.isDirectTencent()) {
            return "";
        }
        Objects.requireNonNull(httpProperties, "httpProperties");
        String host = resolveProxyHost(branch);
        if (host == null) {
            return "";
        }
        int port = resolveProxyPort(branch, httpProperties);
        String scheme = normalizeScheme(httpProperties.getProxyScheme());
        return scheme + "://" + formatAuthority(host, port, scheme);
    }

    /** Finance SDK proxy 密码：{@code user:pass}；无鉴权时返回空字符串。 */
    public static String resolveFinanceJniProxyPasswd(BranchCompany branch) {
        if (branch == null || branch.isDirectTencent()) {
            return "";
        }
        String user = branch.getProxyUser();
        String pass = branch.getProxyPassword();
        if (user != null && !user.isBlank() && pass != null && !pass.isBlank()) {
            return user.trim() + ":" + pass;
        }
        return "";
    }

    /** RestTemplate 使用的 Nginx HTTP 正向代理；直连时返回 null。 */
    public static Proxy resolveHttpJavaProxy(BranchCompany branch, WeWorkHttpProperties httpProperties) {
        if (branch == null || branch.isDirectTencent()) {
            return null;
        }
        String host = resolveProxyHost(branch);
        if (host == null) {
            return null;
        }
        int port = resolveProxyPort(branch, httpProperties);
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(host, port));
    }

    public static String describeForwardProxy(BranchCompany branch, WeWorkHttpProperties httpProperties) {
        String jni = resolveFinanceJniProxy(branch, httpProperties);
        return jni.isBlank() ? "(直连)" : jni;
    }

    public static String formatFinanceSdkReturnCode(int code) {
        return switch (code) {
            case 0 -> "0（成功）";
            case 10000 -> "10000（请求参数错误，检查 corpid/secret/limit≤1000）";
            case 10001 -> "10001（网络请求错误，检查 Nginx 正向代理连通/allow/CONNECT 443）";
            case 10002 -> "10002（数据解析失败，建议重试）";
            case 10003 -> "10003（系统调用失败，建议重试）";
            case 10009 -> "10009（IP 非法，Nginx 出口 IP 须加入企微可信 IP）";
            case 10011 -> "10011（SSL 证书错误）";
            default -> code + "（参见企微 Finance SDK 错误码文档）";
        };
    }

    public static String credCacheKey(BranchCompany branch, String corpid, String corpSecret) {
        String branchKey = branch != null && branch.getId() != null ? branch.getId().trim() : "";
        return branchKey + "\0" + corpid + "\0" + corpSecret;
    }

    private static String resolveProxyHost(BranchCompany branch) {
        if (branch.getIp() != null && !branch.getIp().isBlank()) {
            return branch.getIp().trim();
        }
        if (branch.getDomain() != null && !branch.getDomain().isBlank()) {
            return branch.getDomain().trim();
        }
        return null;
    }

    private static int resolveProxyPort(BranchCompany branch, WeWorkHttpProperties httpProperties) {
        if (branch.getPort() != null && branch.getPort() > 0) {
            return branch.getPort();
        }
        return httpProperties.getDefaultPort();
    }

    private static String normalizeBase(String base) {
        if (base == null || base.isBlank()) {
            return "https://qyapi.weixin.qq.com";
        }
        return base.trim().replaceAll("/+$", "");
    }

    private static String normalizeScheme(String scheme) {
        if (scheme == null || scheme.isBlank()) {
            return "http";
        }
        return scheme.trim().toLowerCase();
    }

    private static String formatAuthority(String host, int port, String scheme) {
        if (isDefaultPort(scheme, port)) {
            return host;
        }
        return host + ":" + port;
    }

    private static boolean isDefaultPort(String scheme, int port) {
        return ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
    }
}
